# -*- coding: utf-8 -*-
"""公开元信息与容器健康检查路由。"""
from __future__ import annotations

import sqlite3
from typing import Any

from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse

from server.legal import (
    REMOTE_CONTROL_DISCLAIMER_VERSION,
    REMOTE_CONTROL_DISCLAIMER_WAIT_SEC,
    get_legal_document,
)
from server.models import (
    PublicMobileLinkClaimRequest,
    PublicMobileLinkReauthRequest,
    PublicMobilePairClaimRequest,
)
from server.routers import resolve_client_ip, resolve_suggested_mobile_link_base_url
from server.services.errors import ServiceError
from server.version import APP_VERSION
from src.lynkco.common import redact_text

router = APIRouter(prefix="/api", tags=["public"])


def _is_truthy(raw: str) -> bool:
    return str(raw or "").strip().lower() in ("1", "true", "yes", "on")


@router.get("/public/info")
def get_public_info(request: Request) -> dict[str, Any]:
    """返回站点运行模式、名额余量、密钥就绪态、公告与合规条款全文。"""
    st = request.app.state
    with st.db.connect() as conn:
        accounts_count = int(conn.execute("SELECT COUNT(*) FROM accounts").fetchone()[0])
        smap = st.db.get_settings_map(
            ("max_accounts", "scheduler_paused", "announcement", "require_invite_code", "remote_control_enabled"),
            conn=conn,
        )
        secrets_status = st.secrets_svc.get_status(conn=conn)

    raw_max = smap.get("max_accounts", "")
    try:
        max_accounts = max(1, int(raw_max)) if raw_max else int(st.config.max_accounts)
    except ValueError:
        max_accounts = int(st.config.max_accounts)
    if "require_invite_code" in smap:
        require_invite = _is_truthy(smap["require_invite_code"])
    else:
        require_invite = bool(st.config.require_invite_code)
    scheduler_paused = _is_truthy(smap.get("scheduler_paused", "0"))
    announcement = smap.get("announcement", "")
    remote_control_enabled = _is_truthy(smap.get("remote_control_enabled", "0"))

    return {
        "run_mode": st.config.run_mode,
        "require_invite_code": require_invite,
        "accounts_count": accounts_count,
        "max_accounts": max_accounts,
        "remaining_slots": max(0, max_accounts - accounts_count),
        "secrets_ready": bool(secrets_status.get("configured")),
        "scheduler_paused": scheduler_paused,
        "announcement": announcement,
        "legal": get_legal_document(),
        "allow_custom_time": st.config.run_mode == "self_hosted",
        "allow_user_server_pair_secrets": (
            st.config.run_mode == "self_hosted"
            and (bool(secrets_status.get("configured")) or bool(secrets_status.get("has_gric_secret")))
        ),
        "manual_cooldown_sec": st.config.manual_cooldown_sec,
        "manual_daily_limit": st.config.manual_daily_limit,
        "remote_control_enabled": remote_control_enabled,
        "remote_control_disclaimer_version": REMOTE_CONTROL_DISCLAIMER_VERSION,
        "remote_control_disclaimer_wait_sec": REMOTE_CONTROL_DISCLAIMER_WAIT_SEC,
    }


@router.get("/health")
def get_health(request: Request) -> JSONResponse:
    """检查 SQLite 可读性与后台调度器状态。"""
    st = request.app.state
    try:
        with st.db.connect() as conn:
            conn.execute("SELECT 1").fetchone()
            scheduler_paused = _is_truthy(st.db.get_setting("scheduler_paused", "0", conn=conn))
            secrets_ready = bool(st.secrets_svc.get_status(conn=conn).get("configured"))
    except sqlite3.Error:
        return JSONResponse(
            status_code=503,
            content={"ok": False, "db_ok": False, "error": "database_unavailable"},
        )

    ota_svc = getattr(st, "ota_svc", None)
    runtime_mode = ota_svc.runtime_mode if ota_svc is not None else "source"
    return JSONResponse(
        status_code=200,
        content={
            "ok": True,
            "db_ok": True,
            "version": APP_VERSION,
            "runtime_mode": runtime_mode,
            "run_mode": st.config.run_mode,
            "scheduler_running": st.scheduler.is_running(),
            "scheduler_paused": scheduler_paused,
            "secrets_ready": secrets_ready,
        },
    )


@router.post("/public/mobile-pair/claim")
def claim_mobile_pair(
    req: PublicMobilePairClaimRequest,
    request: Request,
) -> dict[str, Any]:
    """手机端凭一次性 X25519 公钥与 HMAC 证明认领配对密钥（5 分钟单次有效、IP 限流 15 次/分钟）。"""
    st = request.app.state
    client_ip = resolve_client_ip(request)
    allowed, retry_after = st.limiter.check_and_hit(
        f"mobile_pair_claim:{client_ip}",
        limit=15,
        window_sec=60,
    )
    if not allowed:
        raise ServiceError(
            429,
            "rate_limited",
            f"配对认领过于频繁，请在 {retry_after} 秒后重试",
        )
    try:
        return st.mobile_pair_svc.claim_online_pairing(
            pair_id=req.pair_id,
            client_pub_key=req.client_pub_key,
            proof=req.proof,
        )
    except KeyError as exc:
        raise ServiceError(404, "mobile_pair_not_found", redact_text(str(exc.args[0] if exc.args else exc))) from None
    except PermissionError as exc:
        raise ServiceError(403, "mobile_pair_forbidden", redact_text(str(exc))) from None
    except ValueError as exc:
        raise ServiceError(400, "invalid_mobile_pair_claim", redact_text(str(exc))) from None


@router.post("/public/mobile-link/claim")
def claim_mobile_link(
    req: PublicMobileLinkClaimRequest,
    request: Request,
) -> dict[str, Any]:
    """移动端凭一次性 X25519 公钥与 HMAC 证明认领 `cclink://v1` 联动令牌（豁免 CSRF，IP 限流 15 次/分钟）。"""
    st = request.app.state
    client_ip = resolve_client_ip(request)
    allowed, retry_after = st.limiter.check_and_hit(
        f"mobile_link_claim:{client_ip}",
        limit=15,
        window_sec=60,
    )
    if not allowed:
        raise ServiceError(
            429,
            "rate_limited",
            f"联动认领过于频繁，请在 {retry_after} 秒后重试",
        )
    try:
        return st.mobile_link_svc.claim_link_session(
            session_id=req.session_id,
            proof=req.proof,
            client_pub_x25519=req.client_pub_x25519,
            device_name=req.device_name,
            client_ip=client_ip,
        )
    except KeyError as exc:
        raise ServiceError(404, "mobile_link_not_found", redact_text(str(exc.args[0] if exc.args else exc))) from None
    except PermissionError as exc:
        raise ServiceError(403, "mobile_link_forbidden", redact_text(str(exc))) from None
    except ValueError as exc:
        raise ServiceError(400, "invalid_mobile_link_claim", redact_text(str(exc))) from None


@router.post("/public/mobile-link/reauth")
def reauth_mobile_link(
    req: PublicMobileLinkReauthRequest,
    request: Request,
) -> dict[str, Any]:
    """移动端改密/吊销后凭账号密码重新验证并经 X25519 `CCSEAL1.` 信封换发新 `ccm_` 与 `vault_token`（豁免 CSRF）。"""
    st = request.app.state
    client_ip = resolve_client_ip(request)
    allowed, retry_after = st.limiter.check_and_hit(
        f"mobile_link_reauth:{client_ip}",
        limit=20,
        window_sec=60,
    )
    if not allowed:
        raise ServiceError(
            429,
            "rate_limited",
            f"重新验证过于频繁，请在 {retry_after} 秒后重试",
        )
    base_url = resolve_suggested_mobile_link_base_url(
        request,
        st,
        only_when_pub_empty_or_loopback=True,
    )
    try:
        return st.mobile_link_svc.reauth_mobile_device(
            identifier=req.identifier,
            password=req.password,
            device_name=req.device_name,
            client_pub_x25519=req.client_pub_x25519,
            client_ip=client_ip,
            base_url=base_url,
        )
    except ValueError as exc:
        raise ServiceError(400, "invalid_mobile_link_reauth", redact_text(str(exc))) from None
