# -*- coding: utf-8 -*-
"""认证接入、极验滑块、短信登录、迁移 JSON 导入与站内登录/登出路由。"""
from __future__ import annotations

import asyncio
from typing import Any

from fastapi import APIRouter, Request, Response

from server.models import (
    GeetestInitRequest,
    ImportJsonRequest,
    InviteCheckRequest,
    LoginRequest,
    SmsCompleteRequest,
    SmsSendRequest,
    WebAuthnLoginOptionsRequest,
    WebAuthnLoginVerifyRequest,
)
from server.routers import (
    clear_user_session_cookie,
    clear_user_vault_cookie,
    enforce_webauthn_rate_limit,
    get_http_session,
    resolve_client_ip,
    resolve_webauthn_origin,
    set_user_session_cookie,
    set_user_vault_cookie,
)
from server.services.errors import ServiceError
import re

_WA_MOBILE_RE = re.compile(r"^1[3-9]\d{9}$")
_WA_USERNAME_RE = re.compile(r"^[A-Za-z0-9_-]{4,32}$")

router = APIRouter(prefix="/api/auth", tags=["auth"])


@router.post("/invite/check")
def check_invite(req: InviteCheckRequest, request: Request) -> dict[str, Any]:
    """预检邀请码有效性与剩余可用次数。"""
    client_ip = resolve_client_ip(request)
    return request.app.state.auth_svc.check_invite(req.code, client_ip)


@router.post("/geetest/init")
async def geetest_init(req: GeetestInitRequest, request: Request) -> dict[str, Any]:
    """初始化极验 v4 验证会话，校验合规版本、邀请码与剩余名额。"""
    st = request.app.state
    client_ip = resolve_client_ip(request)
    http_sess = get_http_session(request)
    return await asyncio.to_thread(
        st.auth_svc.init_geetest,
        req,
        client_ip,
        session=http_sess,
    )


@router.post("/sms/send")
async def sms_send(req: SmsSendRequest, request: Request) -> dict[str, Any]:
    """校验极验滑块凭证并发送领克登录短信验证码。"""
    st = request.app.state
    client_ip = resolve_client_ip(request)
    http_sess = get_http_session(request)
    return await asyncio.to_thread(
        st.auth_svc.send_sms,
        req,
        client_ip,
        session=http_sess,
    )


@router.post("/sms/complete")
async def sms_complete(
    req: SmsCompleteRequest,
    request: Request,
    response: Response,
) -> dict[str, Any]:
    """完成短信验证码登录并签发 lky_user_session Cookie。"""
    st = request.app.state
    client_ip = resolve_client_ip(request)
    http_sess = get_http_session(request)
    res = await asyncio.to_thread(
        st.auth_svc.complete_sms_login,
        req,
        client_ip,
        session=http_sess,
    )
    vault_priv_raw = res.pop("vault_priv_raw", None)
    ttl_sec = set_user_session_cookie(response, st, res["account_id"], int(res["token_version"]))
    if isinstance(vault_priv_raw, (bytes, bytearray)) and len(vault_priv_raw) == 32:
        set_user_vault_cookie(
            response,
            st,
            res["account_id"],
            int(res["token_version"]),
            bytes(vault_priv_raw),
            ttl_sec=ttl_sec,
        )
    return res


@router.post("/import-json")
async def import_json(
    req: ImportJsonRequest,
    request: Request,
    response: Response,
) -> dict[str, Any]:
    """通过迁移 JSON + 自定义站内用户名注册托管并签发会话 Cookie。"""
    st = request.app.state
    client_ip = resolve_client_ip(request)
    http_sess = get_http_session(request)
    res = await asyncio.to_thread(
        st.auth_svc.import_migration_json,
        req,
        client_ip,
        session=http_sess,
    )
    vault_priv_raw = res.pop("vault_priv_raw", None)
    ttl_sec = set_user_session_cookie(response, st, res["account_id"], int(res["token_version"]))
    if isinstance(vault_priv_raw, (bytes, bytearray)) and len(vault_priv_raw) == 32:
        set_user_vault_cookie(
            response,
            st,
            res["account_id"],
            int(res["token_version"]),
            bytes(vault_priv_raw),
            ttl_sec=ttl_sec,
        )
    return res


@router.post("/login")
async def login_password(
    req: LoginRequest,
    request: Request,
    response: Response,
) -> dict[str, Any]:
    """使用手机号或站内用户名 + 管理密码登录，签发会话 Cookie 并执行一次只读领克登录态校验。"""
    st = request.app.state
    client_ip = resolve_client_ip(request)
    res = st.auth_svc.login_with_password(req, client_ip)
    vault_priv_raw = res.pop("vault_priv_raw", None)
    remember_me = bool(req.remember_me)
    ttl_sec = set_user_session_cookie(
        response,
        st,
        res["account_id"],
        int(res["token_version"]),
        remember_me=remember_me,
    )
    if isinstance(vault_priv_raw, (bytes, bytearray)) and len(vault_priv_raw) == 32:
        set_user_vault_cookie(
            response,
            st,
            res["account_id"],
            int(res["token_version"]),
            bytes(vault_priv_raw),
            ttl_sec=ttl_sec,
        )
    probe = await st.executor.probe_lynkco_session(res["account_id"])
    if probe.get("status"):
        res["status"] = str(probe["status"])
    res["need_lynkco_login"] = bool(probe.get("need_lynkco_login"))
    res["lynkco_check"] = probe
    res["session_ttl_sec"] = ttl_sec
    res["remember_me"] = remember_me
    return res


@router.post("/logout")
def logout(request: Request, response: Response) -> dict[str, Any]:
    """清除当前用户会话 Cookie。"""
    clear_user_session_cookie(response, request.app.state)
    return {"ok": True}


def _resolve_user_account_id_for_passkey(app_state: Any, identifier: str) -> str | None:
    cleaned = (identifier or "").strip()
    if not cleaned:
        return None
    if _WA_MOBILE_RE.fullmatch(cleaned):
        login_hash = app_state.crypto.blind_index("mobile", cleaned)
    elif _WA_USERNAME_RE.fullmatch(cleaned):
        login_hash = app_state.crypto.blind_index("user", cleaned.lower())
    else:
        return None
    with app_state.db.connect() as conn:
        row = conn.execute(
            "SELECT id FROM accounts WHERE login_id_hash = ?",
            (login_hash,),
        ).fetchone()
    return str(row["id"]) if row is not None else None


@router.post("/webauthn/login/options")
def user_webauthn_login_options(
    request: Request,
    req: WebAuthnLoginOptionsRequest | None = None,
) -> dict[str, Any]:
    """生成用户端通行密钥登录挑战参数（不泄露账号存在性，IP 限流 20 次 / 60 秒）。"""
    st = request.app.state
    enforce_webauthn_rate_limit(request, "webauthn_user_login_opts")
    rp_id, origin = resolve_webauthn_origin(request, st.config)
    identifier = (req.identifier if req is not None else "").strip()
    if identifier:
        matched_id = _resolve_user_account_id_for_passkey(st, identifier)
        # 未命中时绑定哨兵标识，防止空字符串退化为跨账号 discoverable 登录
        account_id = matched_id if matched_id is not None else "__unknown_identifier__"
    else:
        account_id = None
    return st.webauthn_svc.begin_authentication(
        role="user",
        account_id=account_id,
        rp_id=rp_id,
        origin=origin,
        include_allow_credentials=False,
    )


@router.post("/webauthn/login/verify")
def user_webauthn_login_verify(
    req: WebAuthnLoginVerifyRequest,
    request: Request,
    response: Response,
) -> dict[str, Any]:
    """
    校验用户端通行密钥并仅签发 lky_user_session Cookie（默认 30 天记忆可选）：
    严禁签发 lky_user_vault Cookie，保持 User Vault E2EE 锁定，需站内密码单独解锁个人数据。
    """
    st = request.app.state
    enforce_webauthn_rate_limit(request, "webauthn_user_login_verify")
    rp_id, origin = resolve_webauthn_origin(request, st.config)
    verified = st.webauthn_svc.verify_authentication(
        challenge_id=req.challenge_id,
        role="user",
        credential=req.credential,
        rp_id=rp_id,
        origin=origin,
    )
    account_id = str(verified["account_id"])
    row = st.account_svc.get_account_row(account_id)
    if row is None:
        raise ServiceError(401, "unauthorized", "关联账号不存在或已注销")

    remember_me = bool(req.remember_me)
    ttl_sec = set_user_session_cookie(
        response,
        st,
        account_id,
        int(row["token_version"]),
        remember_me=remember_me,
    )
    # 明确清除可能残留的旧隐私库 Cookie，确保 Passkey 绝不绕过 Vault E2EE
    clear_user_vault_cookie(response, st)
    return {
        "ok": True,
        "account_id": account_id,
        "display_label": str(row.get("display_label") or ""),
        "status": str(row.get("status") or ""),
        "token_version": int(row["token_version"]),
        "vault_locked": True,
        "vault_unlocked": False,
        "session_ttl_sec": ttl_sec,
        "remember_me": remember_me,
        "credential": {
            "id": verified["id"],
            "label": verified["label"],
            "last_used_at": verified["last_used_at"],
        },
    }
