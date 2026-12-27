# -*- coding: utf-8 -*-
"""
轻云签（Server / Windows）↔ Android 客户端端到端加密配对服务（零第三方新依赖）：

1. 离线 6 位配对码加密信封（`CCPAIR1.`）：
   - 适配 Windows 桌面版（`127.0.0.1`）及内网 HTTP 自部署环境，全程零明文暴露；
   - PBKDF2-HMAC-SHA256（200,000 次迭代，16B 随机盐）+ AES-256-GCM（12B IV，AAD=`cloudcheck-mobile-pair-v1`）；
   - 6 位数字配对码仅独立展示，绝不写入二维码或 `CCPAIR1.` 文本。
2. 在线单次 X25519 扫码认领（`ccpair://v1`）：
   - 仅限 HTTPS 站点；内存中生成 5 分钟有效的一次性会话（最多 3 次错误自动销毁、成功即原子弹出、并发上限 10）；
   - 客户端用临时 X25519 公钥 + HMAC-SHA256 证明认领，服务端复用 `seal_gric_payload` 返回 `CCSEAL1.` 密文。
"""
from __future__ import annotations

import base64
from datetime import datetime
import hashlib
import hmac
import json
import os
import re
import secrets as std_secrets
import threading
from typing import Any, Callable, Mapping
from urllib.parse import quote, urlparse

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from server.config import now_shanghai
from server.qr_svg import render_qr_data_uri
from server.services.app_secrets import AppSecretsService
from src.lynkco.common import register_secret_value
from src.lynkco.gric_seal import seal_gric_payload

PAIR_OFFLINE_PREFIX = "CCPAIR1."
PAIR_OFFLINE_VERSION = 1
PAIR_OFFLINE_AAD = b"cloudcheck-mobile-pair-v1"
PAIR_OFFLINE_KDF = "pbkdf2-sha256"
PAIR_OFFLINE_ITERATIONS = 200_000
PAIR_MAX_OFFLINE_TOKEN_LEN = 8192

PAIR_ONLINE_SCHEME = "ccpair://v1"
PAIR_ONLINE_TTL_SEC = 300
PAIR_ONLINE_MAX_ATTEMPTS = 3
PAIR_ONLINE_MAX_ACTIVE_SESSIONS = 10

_PIN_RE = re.compile(r"^\d{6}$")
_PAIR_ID_RE = re.compile(r"^[0-9a-f]{16}$")
_OFFLINE_TOKEN_RE = re.compile(r"CCPAIR1\.[A-Za-z0-9_-]{20,8192}")
_GRIC_SECRET_KEYS = ("gricSecret", "lynkcoAppsecret")
_APP_SECRET_KEYS = ("nativeAppKey", "nativeAppSecret", "nativeAppCode", "loginAppCode")
_ALL_PAIR_KEYS = _GRIC_SECRET_KEYS + _APP_SECRET_KEYS
_SENSITIVE_PAIR_KEYS = ("gricSecret", "lynkcoAppsecret", "nativeAppSecret", "nativeAppCode", "loginAppCode")


def _b64u_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).decode("ascii").rstrip("=")


def _b64u_decode(text: str) -> bytes:
    cleaned = str(text or "").strip()
    if not cleaned:
        raise ValueError("Base64URL 数据不能为空")
    padding = "=" * (-len(cleaned) % 4)
    return base64.urlsafe_b64decode((cleaned + padding).encode("ascii"))


def _validate_pin(pin: str) -> str:
    cleaned = str(pin or "").strip()
    if not _PIN_RE.fullmatch(cleaned):
        raise ValueError("配对码必须为 6 位数字")
    return cleaned


def _validate_https_server_base_url(raw_url: str) -> str:
    cleaned = str(raw_url or "").strip().rstrip("/")
    if not cleaned:
        raise ValueError("在线免输码配对需要有效的 HTTPS 站点地址")
    if any(ch.isspace() or ord(ch) < 32 or ch == "\\" for ch in cleaned):
        raise ValueError("站点地址包含非法字符")
    parsed = urlparse(cleaned)
    if parsed.scheme.lower() != "https":
        raise ValueError("在线免输码配对仅支持 HTTPS 站点；本地 HTTP / Windows 桌面版请改用离线加密二维码")
    if not parsed.hostname or parsed.username is not None or parsed.password is not None or "@" in parsed.netloc:
        raise ValueError("站点地址格式非法（禁止包含 userinfo@）")
    if parsed.query or parsed.fragment or parsed.params:
        raise ValueError("站点地址不能包含查询参数或片段")
    return cleaned


def compute_online_proof(pair_secret_b64: str, pair_id: str, client_pub_key: str) -> str:
    """计算在线扫码认领证明：`base64url_nopad(HMAC-SHA256(secret, f"{pair_id}:{client_pub_key}"))`。"""
    secret_bytes = _b64u_decode(pair_secret_b64)
    if len(secret_bytes) != 32:
        raise ValueError("pair_secret 长度非法")
    msg = f"{pair_id}:{client_pub_key}".encode("utf-8")
    digest = hmac.new(secret_bytes, msg, hashlib.sha256).digest()
    return _b64u_encode(digest)


def extract_offline_pair_token(raw: str) -> str:
    """从二维码内容或文本中提取 `CCPAIR1.` 离线加密配对令牌。"""
    text = str(raw or "").strip()
    if not text:
        raise ValueError("离线配对内容为空")
    match = _OFFLINE_TOKEN_RE.search(text)
    if match:
        return match.group(0)
    raise ValueError("未识别到有效的 CCPAIR1. 离线配对令牌")


def create_offline_pair_envelope(
    secrets_payload: Mapping[str, Any],
    *,
    pin: str | None = None,
    created_at_iso: str = "",
) -> tuple[str, str]:
    """使用 6 位数字配对码加密生成 `CCPAIR1.` 信封，返回 `(pair_token, pin)`。"""
    if not isinstance(secrets_payload, Mapping):
        raise TypeError("secrets_payload 必须为映射类型")
    use_pin = _validate_pin(pin) if pin is not None else f"{std_secrets.randbelow(1_000_000):06d}"
    register_secret_value(use_pin)

    inner: dict[str, Any] = {"v": PAIR_OFFLINE_VERSION}
    if created_at_iso:
        inner["createdAt"] = str(created_at_iso)
    has_secret = False
    for key in _ALL_PAIR_KEYS:
        val = str(secrets_payload.get(key) or "").strip()
        if val:
            inner[key] = val
            has_secret = True
            if key in _SENSITIVE_PAIR_KEYS:
                register_secret_value(val)
    if not has_secret:
        raise ValueError("未包含任何可导出的密钥字段")

    salt = os.urandom(16)
    iv = os.urandom(12)
    key = hashlib.pbkdf2_hmac(
        "sha256",
        use_pin.encode("utf-8"),
        salt,
        PAIR_OFFLINE_ITERATIONS,
        dklen=32,
    )
    plaintext = json.dumps(inner, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    ct = AESGCM(key).encrypt(iv, plaintext, PAIR_OFFLINE_AAD)

    envelope = {
        "v": PAIR_OFFLINE_VERSION,
        "kdf": PAIR_OFFLINE_KDF,
        "iter": PAIR_OFFLINE_ITERATIONS,
        "s": _b64u_encode(salt),
        "iv": _b64u_encode(iv),
        "ct": _b64u_encode(ct),
    }
    encoded = json.dumps(envelope, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    token = f"{PAIR_OFFLINE_PREFIX}{_b64u_encode(encoded)}"
    if len(token) > PAIR_MAX_OFFLINE_TOKEN_LEN:
        raise ValueError("离线配对信封体积超出上限")
    return token, use_pin


def unseal_offline_pair_envelope(token: str, pin: str) -> dict[str, Any]:
    """使用 6 位配对码解包 `CCPAIR1.` 离线信封。"""
    use_pin = _validate_pin(pin)
    cleaned = extract_offline_pair_token(token)
    if len(cleaned) > PAIR_MAX_OFFLINE_TOKEN_LEN:
        raise ValueError("离线配对信封长度非法")
    try:
        envelope = json.loads(_b64u_decode(cleaned[len(PAIR_OFFLINE_PREFIX) :]).decode("utf-8"))
    except Exception as exc:
        raise ValueError("离线配对信封格式损坏") from exc
    if not isinstance(envelope, dict):
        raise ValueError("离线配对信封结构非法")
    if envelope.get("v") != PAIR_OFFLINE_VERSION:
        raise ValueError("不支持的离线配对信封版本")
    if envelope.get("kdf") != PAIR_OFFLINE_KDF:
        raise ValueError("不支持的 KDF 算法")
    iters = envelope.get("iter")
    if not isinstance(iters, int) or isinstance(iters, bool) or iters != PAIR_OFFLINE_ITERATIONS:
        raise ValueError("离线配对迭代次数非法")
    try:
        salt = _b64u_decode(str(envelope.get("s") or ""))
        iv = _b64u_decode(str(envelope.get("iv") or ""))
        ct = _b64u_decode(str(envelope.get("ct") or ""))
    except Exception as exc:
        raise ValueError("离线配对信封 Base64 字段损坏") from exc
    if len(salt) != 16 or len(iv) != 12 or len(ct) < 16:
        raise ValueError("离线配对信封参数长度非法")

    key = hashlib.pbkdf2_hmac("sha256", use_pin.encode("utf-8"), salt, iters, dklen=32)
    try:
        plaintext = AESGCM(key).decrypt(iv, ct, PAIR_OFFLINE_AAD)
        data = json.loads(plaintext.decode("utf-8"))
    except Exception as exc:
        raise ValueError("配对码错误或离线信封已被篡改") from exc
    if not isinstance(data, dict):
        raise ValueError("离线配对载荷不是 JSON 对象")
    for key_name in _SENSITIVE_PAIR_KEYS:
        val = data.get(key_name)
        if isinstance(val, str) and val.strip():
            register_secret_value(val.strip())
    return data


class MobilePairService:
    """管理员生成手机端配对二维码（离线 `CCPAIR1.` + 在线单次 `ccpair://v1`）与公开认领服务。"""

    def __init__(
        self,
        secrets_svc: AppSecretsService,
        *,
        clock: Callable[[], datetime | float | int] | None = None,
    ) -> None:
        self.secrets_svc = secrets_svc
        self.clock = clock
        self._lock = threading.Lock()
        self._sessions: dict[str, dict[str, Any]] = {}

    def _now_ts(self) -> float:
        return float(now_shanghai(self.clock).timestamp())

    def _now_iso(self) -> str:
        return now_shanghai(self.clock).isoformat()

    def _purge_expired_locked(self, now_ts: float) -> None:
        expired = [pid for pid, s in self._sessions.items() if now_ts >= float(s["expires_at"])]
        for pid in expired:
            self._sessions.pop(pid, None)

    def _collect_selected_secrets(
        self,
        *,
        include_gric_secret: bool,
        include_app_secrets: bool,
    ) -> dict[str, str]:
        if not include_gric_secret and not include_app_secrets:
            raise ValueError("请至少勾选一项要同步的密钥（GRIC 车联密钥或应用签名密钥）")
        raw = self.secrets_svc.get_secrets() or {}
        selected: dict[str, str] = {}
        if include_gric_secret:
            for k in _GRIC_SECRET_KEYS:
                v = str(raw.get(k) or "").strip()
                if v:
                    selected[k] = v
                    register_secret_value(v)
        if include_app_secrets:
            for k in _APP_SECRET_KEYS:
                v = str(raw.get(k) or "").strip()
                if v:
                    selected[k] = v
                    if k in _SENSITIVE_PAIR_KEYS:
                        register_secret_value(v)
        if not selected:
            raise ValueError("当前后台尚未配置所选密钥，请先提取或手动保存后再生成配对二维码")
        return selected

    def create_pairing(
        self,
        mode: str,
        *,
        include_gric_secret: bool = True,
        include_app_secrets: bool = True,
        server_base_url: str = "",
    ) -> dict[str, Any]:
        cleaned_mode = str(mode or "").strip().lower()
        if cleaned_mode not in ("offline", "online"):
            raise ValueError("mode 仅支持 offline 或 online")

        payload = self._collect_selected_secrets(
            include_gric_secret=bool(include_gric_secret),
            include_app_secrets=bool(include_app_secrets),
        )
        included_keys = sorted(payload.keys())

        if cleaned_mode == "offline":
            token, pin = create_offline_pair_envelope(payload, created_at_iso=self._now_iso())
            qr_data_uri = render_qr_data_uri(token, scale=4)
            return {
                "ok": True,
                "mode": "offline",
                "pair_token": token,
                "pin": pin,
                "qr_data_uri": qr_data_uri,
                "included_keys": included_keys,
            }

        base_url = _validate_https_server_base_url(server_base_url)
        pair_id = std_secrets.token_hex(8)
        pair_secret_b64 = _b64u_encode(os.urandom(32))
        register_secret_value(pair_secret_b64)
        now_ts = self._now_ts()

        with self._lock:
            self._purge_expired_locked(now_ts)
            if len(self._sessions) >= PAIR_ONLINE_MAX_ACTIVE_SESSIONS:
                # 淘汰最早创建的会话，防止无限制堆内存
                oldest_pid = min(self._sessions, key=lambda k: float(self._sessions[k]["created_at"]))
                self._sessions.pop(oldest_pid, None)
            self._sessions[pair_id] = {
                "pair_id": pair_id,
                "pair_secret_b64": pair_secret_b64,
                "payload": dict(payload),
                "included_keys": included_keys,
                "created_at": now_ts,
                "expires_at": now_ts + PAIR_ONLINE_TTL_SEC,
                "attempts": 0,
            }

        pair_uri = f"{PAIR_ONLINE_SCHEME}?u={quote(base_url, safe='')}&id={pair_id}&k={pair_secret_b64}"
        qr_data_uri = render_qr_data_uri(pair_uri, scale=4)
        return {
            "ok": True,
            "mode": "online",
            "pair_id": pair_id,
            "pair_uri": pair_uri,
            "qr_data_uri": qr_data_uri,
            "expires_in_sec": PAIR_ONLINE_TTL_SEC,
            "included_keys": included_keys,
        }

    def create_user_pairing(
        self,
        mode: str = "offline",
        *,
        custom_secrets: Mapping[str, Any] | None = None,
        raw_json: str = "",
        use_server_secrets: bool = False,
        allow_server_secrets: bool = False,
        include_gric_secret: bool = True,
        include_app_secrets: bool = True,
        server_base_url: str = "",
    ) -> dict[str, Any]:
        """
        用户前端自助生成 `CCPAIR1.` / `ccpair://v1` 密钥同步二维码：
        - 公开模式（`allow_server_secrets=False`）严禁读取 `AppSecretsService`，若请求 `use_server_secrets=True` 直接抛 `PermissionError`；
        - 自部署模式（`allow_server_secrets=True`）允许一键带入后台已配置密钥，并支持用户手填/JSON 覆盖；
        - 全部敏感值立即登记至全局脱敏表。
        """
        cleaned_mode = str(mode or "offline").strip().lower()
        if cleaned_mode not in ("offline", "online"):
            raise ValueError("mode 仅支持 offline 或 online")

        if use_server_secrets and not allow_server_secrets:
            raise PermissionError("当前公开部署模式不允许导出站方系统密钥，请自行填写您的单机版密钥")

        payload: dict[str, str] = {}
        if use_server_secrets and allow_server_secrets:
            raw_srv = self.secrets_svc.get_secrets() or {}
            if include_gric_secret:
                for k in _GRIC_SECRET_KEYS:
                    v = str(raw_srv.get(k) or "").strip()
                    if v:
                        payload[k] = v
                        register_secret_value(v)
            if include_app_secrets:
                for k in _APP_SECRET_KEYS:
                    v = str(raw_srv.get(k) or "").strip()
                    if v:
                        payload[k] = v
                        if k in _SENSITIVE_PAIR_KEYS:
                            register_secret_value(v)

        # 解析用户粘贴的 JSON 密钥包（优先级高于服务端默认，低于单字段覆盖）
        cleaned_json = str(raw_json or "").strip()
        if cleaned_json:
            try:
                parsed_json = json.loads(cleaned_json)
            except Exception as exc:
                raise ValueError("粘贴的密钥 JSON 格式无效") from exc
            if not isinstance(parsed_json, dict):
                raise ValueError("粘贴的密钥 JSON 必须为对象")
            for k in _ALL_PAIR_KEYS:
                v = str(parsed_json.get(k) or "").strip()
                if v:
                    payload[k] = v
                    if k in _SENSITIVE_PAIR_KEYS:
                        register_secret_value(v)

        # 合并用户分字段手填值（最高优先级）
        if isinstance(custom_secrets, Mapping):
            for k in _ALL_PAIR_KEYS:
                v = str(custom_secrets.get(k) or "").strip()
                if v:
                    payload[k] = v
                    if k in _SENSITIVE_PAIR_KEYS:
                        register_secret_value(v)

        if not payload:
            raise ValueError("未填写任何可同步的密钥字段（请填写 GRIC 密钥或应用签名密钥）")

        included_keys = sorted(payload.keys())
        if cleaned_mode == "offline":
            token, pin = create_offline_pair_envelope(payload, created_at_iso=self._now_iso())
            qr_data_uri = render_qr_data_uri(token, scale=4)
            return {
                "ok": True,
                "mode": "offline",
                "pair_token": token,
                "pin": pin,
                "qr_data_uri": qr_data_uri,
                "included_keys": included_keys,
                "source": "server_and_user" if (use_server_secrets and (custom_secrets or cleaned_json)) else ("server" if use_server_secrets else "user"),
            }

        base_url = _validate_https_server_base_url(server_base_url)
        pair_id = std_secrets.token_hex(8)
        pair_secret_b64 = _b64u_encode(os.urandom(32))
        register_secret_value(pair_secret_b64)
        now_ts = self._now_ts()

        with self._lock:
            self._purge_expired_locked(now_ts)
            if len(self._sessions) >= PAIR_ONLINE_MAX_ACTIVE_SESSIONS:
                oldest_pid = min(self._sessions, key=lambda k: float(self._sessions[k]["created_at"]))
                self._sessions.pop(oldest_pid, None)
            self._sessions[pair_id] = {
                "pair_id": pair_id,
                "pair_secret_b64": pair_secret_b64,
                "payload": dict(payload),
                "included_keys": included_keys,
                "created_at": now_ts,
                "expires_at": now_ts + PAIR_ONLINE_TTL_SEC,
                "attempts": 0,
            }

        pair_uri = f"{PAIR_ONLINE_SCHEME}?u={quote(base_url, safe='')}&id={pair_id}&k={pair_secret_b64}"
        qr_data_uri = render_qr_data_uri(pair_uri, scale=4)
        return {
            "ok": True,
            "mode": "online",
            "pair_id": pair_id,
            "pair_uri": pair_uri,
            "qr_data_uri": qr_data_uri,
            "expires_in_sec": PAIR_ONLINE_TTL_SEC,
            "included_keys": included_keys,
        }

    def claim_online_pairing(
        self,
        *,
        pair_id: str,
        client_pub_key: str,
        proof: str,
    ) -> dict[str, Any]:
        pid = str(pair_id or "").strip().lower()
        if not _PAIR_ID_RE.fullmatch(pid):
            raise KeyError("配对会话不存在或已失效")
        pub_b64 = str(client_pub_key or "").strip()
        proof_b64 = str(proof or "").strip()
        if not pub_b64 or not proof_b64:
            raise ValueError("缺少客户端公钥或认领证明")

        now_ts = self._now_ts()
        with self._lock:
            self._purge_expired_locked(now_ts)
            session = self._sessions.get(pid)
            if session is None:
                raise KeyError("配对会话不存在、已使用或已过期")

            expected_proof = compute_online_proof(session["pair_secret_b64"], pid, pub_b64)
            if not hmac.compare_digest(expected_proof, proof_b64):
                session["attempts"] = int(session.get("attempts") or 0) + 1
                if session["attempts"] >= PAIR_ONLINE_MAX_ATTEMPTS:
                    self._sessions.pop(pid, None)
                    raise PermissionError("配对校验连续失败 3 次，会话已自动销毁")
                raise PermissionError("配对认领证明校验失败")

            # 校验通过后立即原子弹出，保证严格单次有效
            claimed = self._sessions.pop(pid)

        sealed_payload: dict[str, Any] = dict(claimed["payload"])
        sealed_payload["createdAt"] = self._now_iso()
        sealed_envelope = seal_gric_payload(pub_b64, sealed_payload, job_nonce=pid)
        return {
            "ok": True,
            "pair_id": pid,
            "sealed_envelope": sealed_envelope,
            "included_keys": list(claimed["included_keys"]),
        }
