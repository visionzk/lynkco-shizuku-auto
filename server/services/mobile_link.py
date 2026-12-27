# -*- coding: utf-8 -*-
"""
端云零顶号联动服务（`cclink://v1` + `mobile_devices`）：
- 内存一次性扫码会话（TTL=300s、最多 3 次错误自动销毁、每账号最多 10 个并发会话）；
- 绝不将 User Vault 私钥写入 SQLite，也绝不用 SERVER_MASTER_KEY 封装存入数据库；
- 设备令牌 `ccm_<43B>` 仅在 SQLite 中保存 SHA-256 哈希，校验使用恒定时间 `hmac.compare_digest`；
- `reauth_mobile_device` 复用 `AuthService.login_with_password` 的限流与防暴力锁定语义；
- 所有敏感凭据均通过 `register_secret_value` 注册脱敏，并通过 X25519 `CCSEAL1.` 信封端到端交付。
"""
from __future__ import annotations

import base64
from datetime import datetime, timedelta
import hashlib
import hmac
import os
import re
import secrets as std_secrets
import threading
from typing import Any, Callable
from urllib.parse import quote, urlparse
import uuid

from server.config import SHANGHAI_TZ, now_shanghai
from server.crypto import CryptoBox
from server.db import Database
from server.models import LoginRequest
from server.qr_svg import render_qr_data_uri
from server.services.auth_service import AuthService
from server.services.errors import ServiceError
from src.lynkco.common import register_secret_value
from src.lynkco.gric_seal import seal_gric_payload

LINK_SCHEME = "cclink://v1"
LINK_TTL_SEC = 300
LINK_MAX_ATTEMPTS = 3
LINK_MAX_PER_ACCOUNT = 10
LINK_MAX_TOTAL_SESSIONS = 500

DEVICE_TOKEN_PREFIX = "ccm_"
LAST_SEEN_THROTTLE_SEC = 60.0
MAX_ACTIVE_DEVICES_PER_ACCOUNT = 20
MAX_REVOKED_DEVICES_RETENTION = 20
API_VERSION = 2

_SESSION_ID_RE = re.compile(r"^[0-9a-f]{16}$")
_DEVICE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
_DEFAULT_DEVICE_NAME = "Android 设备"


def _b64u_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def _b64u_decode(text: str) -> bytes:
    cleaned = str(text or "").strip()
    if not cleaned:
        raise ValueError("Base64URL 数据不能为空")
    padding = "=" * (-len(cleaned) % 4)
    return base64.urlsafe_b64decode((cleaned + padding).encode("ascii"))


def _sanitize_device_name(raw: str) -> str:
    cleaned = "".join(ch for ch in str(raw or "") if ord(ch) >= 32 and ord(ch) != 127).strip()
    if not cleaned:
        return _DEFAULT_DEVICE_NAME
    return cleaned[:64]


def _validate_base_url(raw_url: str) -> str:
    cleaned = str(raw_url or "").strip().rstrip("/")
    if not cleaned:
        raise ValueError("站点地址不能为空")
    if any(ch.isspace() or ord(ch) < 32 or ord(ch) == 127 or ch == "\\" for ch in cleaned):
        raise ValueError("站点地址包含非法字符")
    parsed = urlparse(cleaned)
    if parsed.scheme.lower() not in ("http", "https"):
        raise ValueError("站点地址仅支持 http:// 或 https:// 协议")
    if (
        not parsed.hostname
        or parsed.username is not None
        or parsed.password is not None
        or "@" in parsed.netloc
    ):
        raise ValueError("站点地址格式非法（禁止包含 userinfo@）")
    if parsed.query or parsed.fragment or parsed.params:
        raise ValueError("站点地址不能包含查询参数或片段")
    return cleaned


def _validate_client_pub_x25519(client_pub_x25519: str) -> str:
    pub_b64 = str(client_pub_x25519 or "").strip()
    if not pub_b64:
        raise ValueError("缺少客户端 X25519 公钥")
    try:
        pub_raw = _b64u_decode(pub_b64)
    except Exception as exc:
        raise ValueError("客户端 X25519 公钥 Base64URL 格式非法") from exc
    if len(pub_raw) != 32:
        raise ValueError("客户端 X25519 公钥必须解码为 32 字节")
    return pub_b64


def hash_device_token(raw_token: str) -> str:
    """计算 `ccm_` 设备令牌的 SHA-256 十六进制摘要（永不落盘明文）。"""
    return hashlib.sha256(raw_token.encode("utf-8")).hexdigest()


def compute_link_proof(secret_b64: str, session_id: str, client_pub_x25519: str) -> str:
    """计算 `cclink://v1` 认领证明：`base64url_nopad(HMAC-SHA256(secret, f"{session_id}:{client_pub_x25519}"))`。"""
    secret_bytes = _b64u_decode(secret_b64)
    if len(secret_bytes) != 32:
        raise ValueError("link secret 长度非法")
    msg = f"{session_id}:{client_pub_x25519}".encode("utf-8")
    digest = hmac.new(secret_bytes, msg, hashlib.sha256).digest()
    return _b64u_encode(digest)


def _parse_iso_ts(raw: Any) -> float | None:
    if not raw:
        return None
    text = str(raw).strip()
    if not text:
        return None
    try:
        dt = datetime.fromisoformat(text)
    except ValueError:
        return None
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=SHANGHAI_TZ)
    return float(dt.timestamp())


class MobileLinkService:
    """端云零顶号扫码联动、可吊销设备令牌与改密恢复服务。"""

    def __init__(
        self,
        db: Database,
        crypto: CryptoBox,
        auth_svc: AuthService,
        *,
        clock: Callable[[], datetime | float | int] | None = None,
    ) -> None:
        self.db = db
        self.crypto = crypto
        self.auth_svc = auth_svc
        self.clock = clock
        self._lock = threading.Lock()
        self._sessions: dict[str, dict[str, Any]] = {}

    def _now_dt(self) -> datetime:
        return now_shanghai(self.clock)

    def _now_ts(self) -> float:
        return float(self._now_dt().timestamp())

    def _purge_expired_locked(self, now_ts: float) -> None:
        expired = [sid for sid, sess in self._sessions.items() if now_ts >= float(sess["expires_at"])]
        for sid in expired:
            self._sessions.pop(sid, None)

    def _issue_device_credentials(
        self,
        *,
        account_id: str,
        token_version: int,
        vault_priv_raw: bytes,
        device_name: str,
        client_ip: str,
    ) -> tuple[str, str, str, str]:
        """生成新设备记录（仅存 token_hash）及临时 `vault_token`，返回 `(device_id, raw_device_token, vault_token, clean_name)`。"""
        if not isinstance(vault_priv_raw, (bytes, bytearray)) or len(vault_priv_raw) != 32:
            raise ValueError("用户隐私库私钥必须为 32 字节")
        device_id = str(uuid.uuid4())
        raw_device_token = f"{DEVICE_TOKEN_PREFIX}{std_secrets.token_urlsafe(32)}"
        token_hash = hash_device_token(raw_device_token)
        register_secret_value(raw_device_token)

        vault_token = self.crypto.wrap_session_vault_key(
            bytes(vault_priv_raw),
            account_id=account_id,
            token_version=int(token_version),
        )
        register_secret_value(vault_token)

        clean_name = _sanitize_device_name(device_name)
        clean_ip = str(client_ip or "").strip()[:64]
        now_iso = self._now_dt().isoformat()

        with self.db.transaction() as conn:
            # 限制每账号活跃设备数上限：超过时自动吊销最早的活跃设备（留出 1 个新设备名额）
            active_rows = conn.execute(
                """
                SELECT id FROM mobile_devices
                WHERE account_id = ? AND revoked_at IS NULL
                ORDER BY created_at ASC, id ASC
                """,
                (account_id,),
            ).fetchall()
            excess_active = len(active_rows) - (MAX_ACTIVE_DEVICES_PER_ACCOUNT - 1)
            if excess_active > 0:
                to_revoke = [str(r["id"]) for r in active_rows[:excess_active]]
                placeholders = ",".join("?" for _ in to_revoke)
                conn.execute(
                    f"UPDATE mobile_devices SET revoked_at = ? WHERE id IN ({placeholders})",
                    (now_iso, *to_revoke),
                )

            conn.execute(
                """
                INSERT INTO mobile_devices (
                    id, account_id, device_name, token_hash, token_version,
                    last_seen_at, last_ip, created_at, revoked_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL)
                """,
                (
                    device_id,
                    account_id,
                    clean_name,
                    token_hash,
                    int(token_version),
                    now_iso,
                    clean_ip,
                    now_iso,
                ),
            )

            # 修剪历史已吊销设备记录，避免重认证/换机导致单账号行数无限增长
            revoked_rows = conn.execute(
                """
                SELECT id FROM mobile_devices
                WHERE account_id = ? AND revoked_at IS NOT NULL
                ORDER BY revoked_at DESC, created_at DESC, id DESC
                """,
                (account_id,),
            ).fetchall()
            if len(revoked_rows) > MAX_REVOKED_DEVICES_RETENTION:
                to_delete = [str(r["id"]) for r in revoked_rows[MAX_REVOKED_DEVICES_RETENTION:]]
                placeholders = ",".join("?" for _ in to_delete)
                conn.execute(
                    f"DELETE FROM mobile_devices WHERE id IN ({placeholders})",
                    tuple(to_delete),
                )
        return device_id, raw_device_token, vault_token, clean_name

    def create_link_session(
        self,
        account_id: str,
        token_version: int,
        vault_priv_raw: bytes,
        *,
        base_url: str,
        device_name: str = "",
    ) -> dict[str, Any]:
        """在内存中创建 5 分钟有效的 `cclink://v1` 扫码会话（绝不将 Vault 私钥写入 SQLite）。"""
        if not isinstance(vault_priv_raw, (bytes, bytearray)) or len(vault_priv_raw) != 32:
            raise ValueError("用户隐私库私钥必须为 32 字节")
        validated_base_url = _validate_base_url(base_url)
        clean_name = _sanitize_device_name(device_name) if device_name else ""

        session_id = std_secrets.token_hex(8)
        proof_secret_b64 = _b64u_encode(os.urandom(32))
        register_secret_value(proof_secret_b64)

        now_dt = self._now_dt()
        now_ts = float(now_dt.timestamp())
        expires_at_dt = now_dt + timedelta(seconds=LINK_TTL_SEC)
        expires_ts = now_ts + LINK_TTL_SEC

        with self._lock:
            self._purge_expired_locked(now_ts)
            acct_sids = [
                sid for sid, sess in self._sessions.items() if sess["account_id"] == account_id
            ]
            while len(acct_sids) >= LINK_MAX_PER_ACCOUNT:
                oldest = min(acct_sids, key=lambda k: float(self._sessions[k]["created_at"]))
                self._sessions.pop(oldest, None)
                acct_sids.remove(oldest)
            while len(self._sessions) >= LINK_MAX_TOTAL_SESSIONS:
                oldest = min(self._sessions, key=lambda k: float(self._sessions[k]["created_at"]))
                self._sessions.pop(oldest, None)

            self._sessions[session_id] = {
                "session_id": session_id,
                "account_id": str(account_id),
                "token_version": int(token_version),
                "vault_priv_raw": bytes(vault_priv_raw),
                "proof_secret_b64": proof_secret_b64,
                "base_url": validated_base_url,
                "device_name": clean_name,
                "created_at": now_ts,
                "expires_at": expires_ts,
                "attempts": 0,
            }

        link_uri = (
            f"{LINK_SCHEME}?u={quote(validated_base_url, safe='')}"
            f"&id={session_id}&k={proof_secret_b64}"
        )
        qr_svg_data_uri = render_qr_data_uri(link_uri, scale=4)
        return {
            "ok": True,
            "session_id": session_id,
            "link_uri": link_uri,
            "qr_svg_data_uri": qr_svg_data_uri,
            "expires_at": expires_at_dt.isoformat(),
            "expires_in_sec": LINK_TTL_SEC,
        }

    def claim_link_session(
        self,
        session_id: str,
        proof: str,
        client_pub_x25519: str,
        device_name: str = "",
        *,
        client_ip: str = "",
    ) -> dict[str, Any]:
        """校验一次性 HMAC 证明与 X25519 公钥，原子弹出内存会话并返回 `CCSEAL1.` 密文信封。"""
        sid = str(session_id or "").strip().lower()
        if not _SESSION_ID_RE.fullmatch(sid):
            raise KeyError("联动会话不存在或已失效")
        pub_b64 = _validate_client_pub_x25519(client_pub_x25519)
        proof_b64 = str(proof or "").strip()
        if not proof_b64:
            raise ValueError("缺少认领证明")

        now_ts = self._now_ts()
        with self._lock:
            self._purge_expired_locked(now_ts)
            sess = self._sessions.get(sid)
            if sess is None:
                raise KeyError("联动会话不存在、已使用或已过期")

            expected_proof = compute_link_proof(sess["proof_secret_b64"], sid, pub_b64)
            if not hmac.compare_digest(expected_proof, proof_b64):
                sess["attempts"] = int(sess.get("attempts") or 0) + 1
                if sess["attempts"] >= LINK_MAX_ATTEMPTS:
                    self._sessions.pop(sid, None)
                    raise PermissionError("联动校验连续失败 3 次，会话已自动销毁")
                raise PermissionError("联动认领证明校验失败")

            # 校验通过后立即原子弹出，严格单次有效
            claimed = self._sessions.pop(sid)

        account_id = str(claimed["account_id"])
        expected_tv = int(claimed["token_version"])
        with self.db.connect() as conn:
            acct_row = conn.execute(
                "SELECT id, token_version, display_label FROM accounts WHERE id = ?",
                (account_id,),
            ).fetchone()
        if acct_row is None:
            raise KeyError("账号不存在或已销毁")
        if int(acct_row["token_version"]) != expected_tv:
            raise ServiceError(401, "session_revoked", "账号密码已变更，请重新生成联动二维码")

        device_id, raw_device_token, vault_token, clean_name = self._issue_device_credentials(
            account_id=account_id,
            token_version=expected_tv,
            vault_priv_raw=claimed["vault_priv_raw"],
            device_name=device_name or claimed["device_name"] or _DEFAULT_DEVICE_NAME,
            client_ip=client_ip,
        )

        inner_payload = {
            "device_token": raw_device_token,
            "vault_token": vault_token,
            "account_id": account_id,
            "account_label": str(acct_row["display_label"] or ""),
            "server_base_url": str(claimed["base_url"]),
            "api_version": API_VERSION,
            "device_id": device_id,
            "device_name": clean_name,
        }
        sealed_envelope = seal_gric_payload(pub_b64, inner_payload, job_nonce=sid)
        return {
            "ok": True,
            "session_id": sid,
            "device_id": device_id,
            "sealed_envelope": sealed_envelope,
            "api_version": API_VERSION,
        }

    def reauth_mobile_device(
        self,
        identifier: str,
        password: str,
        device_name: str,
        client_pub_x25519: str,
        *,
        client_ip: str = "",
        base_url: str = "",
    ) -> dict[str, Any]:
        """改密/令牌吊销后凭账号密码恢复：复用 `AuthService.login_with_password` 防暴力锁定语义并封包 `CCSEAL1.`。"""
        pub_b64 = _validate_client_pub_x25519(client_pub_x25519)
        validated_base_url = _validate_base_url(base_url) if base_url else ""

        login_res = self.auth_svc.login_with_password(
            LoginRequest(identifier=identifier, password=password, remember_me=True),
            client_ip,
        )
        vault_priv_raw = login_res.get("vault_priv_raw")
        if not isinstance(vault_priv_raw, (bytes, bytearray)) or len(vault_priv_raw) != 32:
            raise ServiceError(500, "vault_init_failed", "隐私库密钥解包失败，请稍后重试")

        account_id = str(login_res["account_id"])
        token_version = int(login_res["token_version"])
        account_label = str(login_res.get("display_label") or "")

        device_id, raw_device_token, vault_token, clean_name = self._issue_device_credentials(
            account_id=account_id,
            token_version=token_version,
            vault_priv_raw=bytes(vault_priv_raw),
            device_name=device_name,
            client_ip=client_ip,
        )

        nonce = std_secrets.token_hex(8)
        inner_payload: dict[str, Any] = {
            "device_token": raw_device_token,
            "vault_token": vault_token,
            "account_id": account_id,
            "account_label": account_label,
            "server_base_url": validated_base_url,
            "api_version": API_VERSION,
            "device_id": device_id,
            "device_name": clean_name,
        }
        sealed_envelope = seal_gric_payload(pub_b64, inner_payload, job_nonce=nonce)
        return {
            "ok": True,
            "nonce": nonce,
            "device_id": device_id,
            "sealed_envelope": sealed_envelope,
            "api_version": API_VERSION,
        }

    def authenticate_bearer_token(
        self,
        raw_token: str,
        *,
        client_ip: str = "",
    ) -> dict[str, Any] | None:
        """恒定时间校验 `ccm_` 设备令牌哈希、未吊销状态及 `token_version` 一致性，60s 节流更新活跃信息。"""
        cleaned = str(raw_token or "").strip()
        if not cleaned.startswith(DEVICE_TOKEN_PREFIX) or not (40 <= len(cleaned) <= 128):
            return None

        candidate_hash = hash_device_token(cleaned)
        with self.db.connect() as conn:
            dev_row = conn.execute(
                """
                SELECT id, account_id, device_name, token_hash, token_version,
                       last_seen_at, last_ip, created_at, revoked_at
                FROM mobile_devices
                WHERE token_hash = ?
                """,
                (candidate_hash,),
            ).fetchone()
            if dev_row is None:
                return None

            stored_hash = str(dev_row["token_hash"] or "")
            if not stored_hash or not hmac.compare_digest(stored_hash, candidate_hash):
                return None
            if dev_row["revoked_at"] is not None:
                return None

            acct_row = conn.execute(
                "SELECT * FROM accounts WHERE id = ?",
                (str(dev_row["account_id"]),),
            ).fetchone()
            if acct_row is None:
                return None
            if int(acct_row["token_version"]) != int(dev_row["token_version"]):
                return None

        dev_dict = dict(dev_row)
        acct_dict = dict(acct_row)
        now_dt = self._now_dt()
        now_ts = float(now_dt.timestamp())
        last_seen_ts = _parse_iso_ts(dev_dict.get("last_seen_at"))
        if last_seen_ts is None or (now_ts - last_seen_ts) >= LAST_SEEN_THROTTLE_SEC:
            now_iso = now_dt.isoformat()
            clean_ip = str(client_ip or "").strip()[:64]
            try:
                with self.db.transaction() as conn:
                    conn.execute(
                        """
                        UPDATE mobile_devices
                        SET last_seen_at = ?, last_ip = ?
                        WHERE id = ? AND revoked_at IS NULL
                        """,
                        (now_iso, clean_ip, str(dev_dict["id"])),
                    )
                dev_dict["last_seen_at"] = now_iso
                dev_dict["last_ip"] = clean_ip
            except Exception:
                pass

        # 绝不向外暴露 token_hash
        dev_dict.pop("token_hash", None)
        return {"device": dev_dict, "account": acct_dict}

    def list_devices(self, account_id: str) -> list[dict[str, Any]]:
        """列出账号名下所有联动设备（绝不包含 token_hash）。"""
        with self.db.connect() as conn:
            acct = conn.execute(
                "SELECT token_version FROM accounts WHERE id = ?",
                (account_id,),
            ).fetchone()
            if acct is None:
                return []
            current_tv = int(acct["token_version"])
            rows = conn.execute(
                """
                SELECT id, device_name, token_version, last_seen_at, last_ip, created_at, revoked_at
                FROM mobile_devices
                WHERE account_id = ?
                ORDER BY created_at DESC, id DESC
                """,
                (account_id,),
            ).fetchall()

        out: list[dict[str, Any]] = []
        for r in rows:
            dev_tv = int(r["token_version"])
            revoked_at = r["revoked_at"]
            out.append(
                {
                    "id": str(r["id"]),
                    "device_name": str(r["device_name"] or ""),
                    "token_version": dev_tv,
                    "last_seen_at": r["last_seen_at"],
                    "last_ip": str(r["last_ip"] or ""),
                    "created_at": str(r["created_at"] or ""),
                    "revoked_at": revoked_at,
                    "active": (revoked_at is None and dev_tv == current_tv),
                }
            )
        return out

    def revoke_device(self, account_id: str, device_id: str) -> bool:
        """吊销指定设备令牌（即时失效）。"""
        did = str(device_id or "").strip()
        if not _DEVICE_ID_RE.fullmatch(did):
            return False
        now_iso = self._now_dt().isoformat()
        with self.db.transaction() as conn:
            cur = conn.execute(
                """
                UPDATE mobile_devices
                SET revoked_at = ?, token_hash = token_hash
                WHERE id = ? AND account_id = ? AND revoked_at IS NULL
                """,
                (now_iso, did, account_id),
            )
            return cur.rowcount > 0
