# -*- coding: utf-8 -*-
"""
系统级 WebAuthn Passkeys 服务（基于官方 `webauthn` / py_webauthn）：
- 支持 Windows Hello / Apple Touch ID / Face ID / Google Password Manager；
- 内存一次性 Challenge 存储（TTL=120s），验证前先 pop 防重放；
- 管理员与用户凭据严格按 (role, account_id) 隔离，永不返回公钥明文；
- 支持注入 verify_registration_fn / verify_authentication_fn 以便 100% 离线单测。
"""
from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
import json
import secrets
import sqlite3
import threading
import time
from typing import Any, Callable

import webauthn
from webauthn.helpers import base64url_to_bytes, bytes_to_base64url, options_to_json_dict
from webauthn.helpers.exceptions import WebAuthnException
from webauthn.helpers.structs import (
    AuthenticatorSelectionCriteria,
    AuthenticatorTransport,
    PublicKeyCredentialDescriptor,
    ResidentKeyRequirement,
    UserVerificationRequirement,
)

from server.config import now_shanghai
from server.db import Database
from server.routers import is_secure_webauthn_origin
from server.services.errors import ServiceError
from src.lynkco.common import redact_text

CHALLENGE_TTL_SEC = 120
MAX_PENDING_CHALLENGES = 512
MAX_CREDENTIALS_PER_OWNER = 10
ADMIN_OWNER_ID = "admin"
_VALID_ROLES = frozenset({"admin", "user"})
_VALID_TRANSPORTS = frozenset(item.value for item in AuthenticatorTransport)


@dataclass
class _ChallengeEntry:
    challenge_bytes: bytes
    purpose: str  # "register" | "login"
    role: str  # "admin" | "user"
    account_id: str  # "admin" for admin, account id for user, "" for discoverable user login
    rp_id: str
    origin: str
    expires_at: float


def _normalize_b64u(raw: str) -> str:
    cleaned = (raw or "").strip()
    if not cleaned:
        raise ValueError("credential id is empty")
    return bytes_to_base64url(base64url_to_bytes(cleaned))


def _parse_transports_for_descriptor(raw_json: str) -> list[AuthenticatorTransport] | None:
    try:
        items = json.loads(raw_json or "[]")
    except (ValueError, TypeError):
        return None
    if not isinstance(items, list):
        return None
    out: list[AuthenticatorTransport] = []
    for item in items:
        if isinstance(item, str) and item in _VALID_TRANSPORTS:
            out.append(AuthenticatorTransport(item))
    return out or None


def _extract_transports_from_credential(credential: dict[str, Any]) -> list[str]:
    resp = credential.get("response")
    if not isinstance(resp, dict):
        return []
    raw_list = resp.get("transports")
    if not isinstance(raw_list, list):
        return []
    out: list[str] = []
    for item in raw_list:
        if isinstance(item, str):
            cleaned = item.strip().lower()
            if cleaned and cleaned in _VALID_TRANSPORTS and cleaned not in out:
                out.append(cleaned)
    return out


def _serialize_credential_row(row: sqlite3.Row) -> dict[str, Any]:
    try:
        transports = json.loads(str(row["transports_json"] or "[]"))
        if not isinstance(transports, list):
            transports = []
    except (ValueError, TypeError):
        transports = []
    return {
        "id": str(row["id"]),
        "role": str(row["role"]),
        "label": str(row["label"] or ""),
        "sign_count": int(row["sign_count"] or 0),
        "transports": [str(t) for t in transports if isinstance(t, str)],
        "created_at": str(row["created_at"]),
        "last_used_at": row["last_used_at"],
    }


def _check_origin_security(origin: str, rp_id: str) -> None:
    from urllib.parse import urlparse

    parsed = urlparse((origin or "").strip())
    scheme = (parsed.scheme or "").lower()
    host = (parsed.hostname or "").lower()
    if not is_secure_webauthn_origin(scheme, host):
        raise ServiceError(
            400,
            "webauthn_insecure_origin",
            "通行密钥（Passkey）仅支持 HTTPS 或 http://localhost 访问；请勿使用局域网 IP 或 127.0.0.1 明文地址",
        )
    if host != (rp_id or "").lower():
        raise ServiceError(400, "webauthn_origin_mismatch", "rp_id 与请求来源 Origin 不匹配")


class WebAuthnService:
    """管理员与用户双域隔离的 WebAuthn Passkey 服务。"""

    def __init__(
        self,
        db: Database,
        *,
        rp_name: str = "轻云签 · CloudCheck",
        challenge_ttl_sec: int = CHALLENGE_TTL_SEC,
        max_credentials_per_owner: int = MAX_CREDENTIALS_PER_OWNER,
        clock: Callable[[], datetime | float | int] | None = None,
        verify_registration_fn: Callable[..., Any] | None = None,
        verify_authentication_fn: Callable[..., Any] | None = None,
    ) -> None:
        self.db = db
        self.rp_name = rp_name
        self.challenge_ttl_sec = max(30, int(challenge_ttl_sec))
        self.max_credentials_per_owner = max(1, int(max_credentials_per_owner))
        self._clock = clock
        self._verify_registration_fn = (
            verify_registration_fn
            if verify_registration_fn is not None
            else webauthn.verify_registration_response
        )
        self._verify_authentication_fn = (
            verify_authentication_fn
            if verify_authentication_fn is not None
            else webauthn.verify_authentication_response
        )
        self._lock = threading.Lock()
        self._challenges: dict[str, _ChallengeEntry] = {}

    def _now_ts(self) -> float:
        if self._clock is not None:
            val = self._clock()
            if isinstance(val, datetime):
                return float(val.timestamp())
            return float(val)
        return float(time.time())

    def _now_iso(self) -> str:
        return now_shanghai(self._clock).isoformat()

    @staticmethod
    def _validate_role(role: str) -> str:
        cleaned = (role or "").strip().lower()
        if cleaned not in _VALID_ROLES:
            raise ServiceError(400, "webauthn_invalid_role", f"不支持的通行密钥角色：{cleaned}")
        return cleaned

    def _prune_challenges_locked(self, now_ts: float) -> None:
        expired = [cid for cid, entry in self._challenges.items() if entry.expires_at < now_ts]
        for cid in expired:
            self._challenges.pop(cid, None)
        while len(self._challenges) >= MAX_PENDING_CHALLENGES:
            oldest_key = next(iter(self._challenges))
            self._challenges.pop(oldest_key, None)

    def _issue_challenge(
        self,
        *,
        purpose: str,
        role: str,
        account_id: str,
        rp_id: str,
        origin: str,
    ) -> tuple[str, bytes]:
        now_ts = self._now_ts()
        challenge_id = secrets.token_urlsafe(18)
        challenge_bytes = secrets.token_bytes(32)
        entry = _ChallengeEntry(
            challenge_bytes=challenge_bytes,
            purpose=purpose,
            role=role,
            account_id=account_id,
            rp_id=rp_id,
            origin=origin,
            expires_at=now_ts + self.challenge_ttl_sec,
        )
        with self._lock:
            self._prune_challenges_locked(now_ts)
            self._challenges[challenge_id] = entry
        return challenge_id, challenge_bytes

    def _consume_challenge(
        self,
        challenge_id: str,
        *,
        purpose: str,
        role: str,
        account_id: str | None,
        rp_id: str,
        origin: str,
    ) -> _ChallengeEntry:
        cid = (challenge_id or "").strip()
        if not cid:
            raise ServiceError(400, "webauthn_challenge_invalid", "通行密钥挑战凭据缺失或已失效")
        with self._lock:
            entry = self._challenges.pop(cid, None)
        if entry is None:
            raise ServiceError(400, "webauthn_challenge_invalid", "通行密钥挑战已使用或不存在，请重试")
        now_ts = self._now_ts()
        if now_ts > entry.expires_at:
            raise ServiceError(400, "webauthn_challenge_expired", "通行密钥验证已超时，请重试")
        if entry.purpose != purpose or entry.role != role:
            raise ServiceError(400, "webauthn_challenge_invalid", "通行密钥挑战上下文不匹配")
        if account_id is not None and entry.account_id != account_id:
            raise ServiceError(400, "webauthn_challenge_invalid", "通行密钥挑战所属账号不匹配")
        if entry.origin != origin or entry.rp_id != rp_id:
            raise ServiceError(400, "webauthn_origin_mismatch", "通行密钥请求来源 Origin 不匹配")
        return entry

    def _build_descriptors(self, rows: list[sqlite3.Row]) -> list[PublicKeyCredentialDescriptor]:
        out: list[PublicKeyCredentialDescriptor] = []
        for row in rows:
            try:
                cred_bytes = base64url_to_bytes(str(row["credential_id_b64"]))
            except Exception:
                continue
            transports = _parse_transports_for_descriptor(str(row["transports_json"] or "[]"))
            out.append(PublicKeyCredentialDescriptor(id=cred_bytes, transports=transports))
        return out

    def begin_registration(
        self,
        *,
        role: str,
        account_id: str,
        user_name: str,
        user_display_name: str,
        rp_id: str,
        origin: str,
    ) -> dict[str, Any]:
        clean_role = self._validate_role(role)
        _check_origin_security(origin, rp_id)
        owner_id = ADMIN_OWNER_ID if clean_role == "admin" else str(account_id).strip()
        if not owner_id:
            raise ServiceError(400, "webauthn_invalid_account", "缺少账号标识")

        with self.db.connect() as conn:
            rows = conn.execute(
                """
                SELECT id, credential_id_b64, transports_json
                FROM webauthn_credentials
                WHERE role = ? AND account_id = ?
                """,
                (clean_role, owner_id),
            ).fetchall()

        if len(rows) >= self.max_credentials_per_owner:
            raise ServiceError(
                400,
                "webauthn_limit_reached",
                f"每个账号最多绑定 {self.max_credentials_per_owner} 个通行密钥，请先移除旧密钥",
            )

        challenge_id, challenge_bytes = self._issue_challenge(
            purpose="register",
            role=clean_role,
            account_id=owner_id,
            rp_id=rp_id,
            origin=origin,
        )
        user_id_bytes = f"{clean_role}:{owner_id}".encode("utf-8")
        exclude_creds = self._build_descriptors(rows)
        opts = webauthn.generate_registration_options(
            rp_id=rp_id,
            rp_name=self.rp_name,
            user_id=user_id_bytes,
            user_name=user_name or owner_id,
            user_display_name=user_display_name or user_name or owner_id,
            challenge=challenge_bytes,
            timeout=self.challenge_ttl_sec * 1000,
            exclude_credentials=exclude_creds or None,
            authenticator_selection=AuthenticatorSelectionCriteria(
                resident_key=ResidentKeyRequirement.PREFERRED,
                user_verification=UserVerificationRequirement.REQUIRED,
            ),
        )
        return {
            "challenge_id": challenge_id,
            "options": options_to_json_dict(opts),
            "expires_in": self.challenge_ttl_sec,
        }

    def verify_registration(
        self,
        *,
        challenge_id: str,
        role: str,
        account_id: str,
        credential: dict[str, Any],
        label: str = "",
        rp_id: str,
        origin: str,
    ) -> dict[str, Any]:
        clean_role = self._validate_role(role)
        _check_origin_security(origin, rp_id)
        owner_id = ADMIN_OWNER_ID if clean_role == "admin" else str(account_id).strip()
        entry = self._consume_challenge(
            challenge_id,
            purpose="register",
            role=clean_role,
            account_id=owner_id,
            rp_id=rp_id,
            origin=origin,
        )
        try:
            verified = self._verify_registration_fn(
                credential=credential,
                expected_challenge=entry.challenge_bytes,
                expected_rp_id=entry.rp_id,
                expected_origin=entry.origin,
                require_user_verification=True,
            )
        except (WebAuthnException, ValueError, TypeError, KeyError) as exc:
            raise ServiceError(
                400,
                "webauthn_verify_failed",
                f"通行密钥绑定校验失败：{redact_text(str(exc))}",
            ) from None

        cred_id_b64 = bytes_to_base64url(verified.credential_id)
        pub_key_b64 = bytes_to_base64url(verified.credential_public_key)
        transports = _extract_transports_from_credential(credential)
        clean_label = (label or "").strip()[:64] or "通行密钥"
        row_id = f"pk_{secrets.token_hex(8)}"
        now_iso = self._now_iso()

        try:
            with self.db.transaction() as conn:
                cnt_row = conn.execute(
                    """
                    SELECT COUNT(*) AS c
                    FROM webauthn_credentials
                    WHERE role = ? AND account_id = ?
                    """,
                    (clean_role, owner_id),
                ).fetchone()
                if int(cnt_row["c"] or 0) >= self.max_credentials_per_owner:
                    raise ServiceError(
                        400,
                        "webauthn_limit_reached",
                        f"每个账号最多绑定 {self.max_credentials_per_owner} 个通行密钥，请先移除旧密钥",
                    )
                conn.execute(
                    """
                    INSERT INTO webauthn_credentials (
                        id, role, account_id, credential_id_b64, public_key_b64,
                        sign_count, transports_json, label, created_at, last_used_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL)
                    """,
                    (
                        row_id,
                        clean_role,
                        owner_id,
                        cred_id_b64,
                        pub_key_b64,
                        int(getattr(verified, "sign_count", 0) or 0),
                        json.dumps(transports, ensure_ascii=False),
                        clean_label,
                        now_iso,
                    ),
                )
                row = conn.execute(
                    """
                    SELECT id, role, label, sign_count, transports_json, created_at, last_used_at
                    FROM webauthn_credentials
                    WHERE id = ?
                    """,
                    (row_id,),
                ).fetchone()
        except sqlite3.IntegrityError:
            raise ServiceError(409, "webauthn_credential_exists", "该通行密钥已被绑定") from None

        assert row is not None
        return _serialize_credential_row(row)

    def begin_authentication(
        self,
        *,
        role: str,
        account_id: str | None = None,
        rp_id: str,
        origin: str,
        include_allow_credentials: bool = True,
    ) -> dict[str, Any]:
        clean_role = self._validate_role(role)
        _check_origin_security(origin, rp_id)
        target_account = ADMIN_OWNER_ID if clean_role == "admin" else (account_id or "").strip()

        allow_creds: list[PublicKeyCredentialDescriptor] | None = None
        if target_account and (clean_role == "admin" or include_allow_credentials):
            with self.db.connect() as conn:
                rows = conn.execute(
                    """
                    SELECT id, credential_id_b64, transports_json
                    FROM webauthn_credentials
                    WHERE role = ? AND account_id = ?
                    """,
                    (clean_role, target_account),
                ).fetchall()
            if clean_role == "admin" and not rows:
                raise ServiceError(
                    404,
                    "webauthn_no_credentials",
                    "尚未绑定管理员通行密钥，请先使用管理员令牌登录并在设置中绑定",
                )
            built = self._build_descriptors(rows)
            allow_creds = built or None

        challenge_id, challenge_bytes = self._issue_challenge(
            purpose="login",
            role=clean_role,
            account_id=target_account,
            rp_id=rp_id,
            origin=origin,
        )
        opts = webauthn.generate_authentication_options(
            rp_id=rp_id,
            challenge=challenge_bytes,
            timeout=self.challenge_ttl_sec * 1000,
            allow_credentials=allow_creds,
            user_verification=UserVerificationRequirement.REQUIRED,
        )
        return {
            "challenge_id": challenge_id,
            "options": options_to_json_dict(opts),
            "expires_in": self.challenge_ttl_sec,
        }

    def verify_authentication(
        self,
        *,
        challenge_id: str,
        role: str,
        credential: dict[str, Any],
        rp_id: str,
        origin: str,
    ) -> dict[str, Any]:
        clean_role = self._validate_role(role)
        _check_origin_security(origin, rp_id)
        entry = self._consume_challenge(
            challenge_id,
            purpose="login",
            role=clean_role,
            account_id=None,
            rp_id=rp_id,
            origin=origin,
        )
        raw_cred_id = str(credential.get("rawId") or credential.get("id") or "").strip()
        try:
            cred_id_b64 = _normalize_b64u(raw_cred_id)
        except Exception:
            raise ServiceError(400, "webauthn_verify_failed", "无效的通行密钥标识") from None

        with self.db.connect() as conn:
            row = conn.execute(
                """
                SELECT id, role, account_id, public_key_b64, sign_count, label
                FROM webauthn_credentials
                WHERE credential_id_b64 = ? AND role = ?
                """,
                (cred_id_b64, clean_role),
            ).fetchone()

        if row is None:
            raise ServiceError(401, "webauthn_credential_not_found", "未找到匹配的通行密钥")
        if entry.account_id and str(row["account_id"]) != entry.account_id:
            raise ServiceError(401, "webauthn_credential_not_found", "通行密钥与当前账号不匹配")

        try:
            pub_key_bytes = base64url_to_bytes(str(row["public_key_b64"]))
            verified = self._verify_authentication_fn(
                credential=credential,
                expected_challenge=entry.challenge_bytes,
                expected_rp_id=entry.rp_id,
                expected_origin=entry.origin,
                credential_public_key=pub_key_bytes,
                credential_current_sign_count=int(row["sign_count"] or 0),
                require_user_verification=True,
            )
        except (WebAuthnException, ValueError, TypeError, KeyError) as exc:
            raise ServiceError(
                401,
                "webauthn_verify_failed",
                f"通行密钥登录校验失败：{redact_text(str(exc))}",
            ) from None

        new_sign_count = int(getattr(verified, "new_sign_count", row["sign_count"]) or 0)
        now_iso = self._now_iso()
        with self.db.transaction() as conn:
            conn.execute(
                """
                UPDATE webauthn_credentials
                SET sign_count = ?, last_used_at = ?
                WHERE id = ?
                """,
                (new_sign_count, now_iso, str(row["id"])),
            )
        return {
            "id": str(row["id"]),
            "role": str(row["role"]),
            "account_id": str(row["account_id"]),
            "label": str(row["label"] or ""),
            "sign_count": new_sign_count,
            "last_used_at": now_iso,
        }

    def list_credentials(self, *, role: str, account_id: str) -> list[dict[str, Any]]:
        clean_role = self._validate_role(role)
        owner_id = ADMIN_OWNER_ID if clean_role == "admin" else str(account_id).strip()
        with self.db.connect() as conn:
            rows = conn.execute(
                """
                SELECT id, role, label, sign_count, transports_json, created_at, last_used_at
                FROM webauthn_credentials
                WHERE role = ? AND account_id = ?
                ORDER BY created_at DESC
                """,
                (clean_role, owner_id),
            ).fetchall()
        return [_serialize_credential_row(r) for r in rows]

    def delete_credential(self, *, role: str, account_id: str, credential_row_id: str) -> bool:
        clean_role = self._validate_role(role)
        owner_id = ADMIN_OWNER_ID if clean_role == "admin" else str(account_id).strip()
        with self.db.transaction() as conn:
            cur = conn.execute(
                """
                DELETE FROM webauthn_credentials
                WHERE id = ? AND role = ? AND account_id = ?
                """,
                (str(credential_row_id), clean_role, owner_id),
            )
            return cur.rowcount > 0
