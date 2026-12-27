# -*- coding: utf-8 -*-
"""服务端路由包与共享认证/Cookie/客户端 IP 解析辅助函数。"""
from __future__ import annotations

import ipaddress
from typing import Any
from urllib.parse import urlparse

from fastapi import Depends, Request, Response

from server.config import now_shanghai
from server.legal import LEGAL_VERSION
from server.services.errors import ServiceError

USER_COOKIE_NAME = "lky_user_session"
USER_VAULT_COOKIE_NAME = "lky_user_vault"
ADMIN_COOKIE_NAME = "lky_admin_session"
CSRF_COOKIE_NAME = "lky_csrf"
VAULT_TOKEN_HEADER_NAME = "x-cloudcheck-vault"
BEARER_DEVICE_PREFIX = "ccm_"

USER_COOKIE_TTL_SEC = 7 * 24 * 3600
USER_COOKIE_REMEMBER_TTL_SEC = 30 * 24 * 3600
ADMIN_COOKIE_TTL_SEC = 12 * 3600
ADMIN_COOKIE_REMEMBER_TTL_SEC = 30 * 24 * 3600


def is_trusted_proxy_peer(host: str) -> bool:
    """判断直连对端是否为本机测试客户端、回环地址或内网反代节点。"""
    cleaned = (host or "").strip().strip("[]")
    if not cleaned:
        return False
    if cleaned == "testclient":
        return True
    try:
        ip_obj = ipaddress.ip_address(cleaned)
    except ValueError:
        return False
    if isinstance(ip_obj, ipaddress.IPv6Address) and ip_obj.ipv4_mapped is not None:
        ip_obj = ip_obj.ipv4_mapped
    return bool(ip_obj.is_loopback or ip_obj.is_private)


def _parse_valid_ip(raw: str) -> str | None:
    cleaned = (raw or "").strip().strip("[]")
    if not cleaned or any(ch.isspace() or ord(ch) < 32 for ch in cleaned):
        return None
    try:
        return str(ipaddress.ip_address(cleaned))
    except ValueError:
        return None


def resolve_client_ip(request: Request) -> str:
    """安全解析客户端 IP：仅在直连对端为可信反代时采信 X-Real-IP / X-Forwarded-For 首跳。"""
    peer_host = request.client.host if request.client else ""
    if is_trusted_proxy_peer(peer_host):
        real_ip = _parse_valid_ip(request.headers.get("x-real-ip", ""))
        if real_ip:
            return real_ip
        xff = request.headers.get("x-forwarded-for", "")
        if xff:
            first_hop = _parse_valid_ip(xff.split(",", 1)[0])
            if first_hop:
                return first_hop
    return peer_host or "127.0.0.1"


def get_http_session(request: Request) -> Any:
    """从 app.state 获取注入的 HTTP Session（生产返回 None 由底层自建，测试返回 Mock）。"""
    factory = getattr(request.app.state, "session_factory", None)
    return factory() if factory is not None else None


def _set_auth_cookie(
    response: Response,
    *,
    name: str,
    payload: dict[str, Any],
    max_age: int,
    app_state: Any,
) -> None:
    token = app_state.crypto.sign_session(payload)
    response.set_cookie(
        key=name,
        value=token,
        max_age=max_age,
        httponly=True,
        samesite="lax",
        secure=bool(app_state.config.cookie_secure),
        path="/",
    )


def _clear_auth_cookie(response: Response, *, name: str, app_state: Any) -> None:
    response.delete_cookie(
        key=name,
        path="/",
        httponly=True,
        samesite="lax",
        secure=bool(app_state.config.cookie_secure),
    )


def set_user_session_cookie(
    response: Response,
    app_state: Any,
    account_id: str,
    token_version: int,
    *,
    remember_me: bool = False,
) -> int:
    """签发用户端 HttpOnly 会话 Cookie（默认 7 天；勾选保持登录时为 30 天）。"""
    ttl_sec = USER_COOKIE_REMEMBER_TTL_SEC if remember_me else USER_COOKIE_TTL_SEC
    now_ts = int(now_shanghai(app_state.clock).timestamp())
    _set_auth_cookie(
        response,
        name=USER_COOKIE_NAME,
        payload={
            "role": "user",
            "sub": account_id,
            "tv": int(token_version),
            "exp": now_ts + ttl_sec,
        },
        max_age=ttl_sec,
        app_state=app_state,
    )
    return ttl_sec


def set_user_vault_cookie(
    response: Response,
    app_state: Any,
    account_id: str,
    token_version: int,
    priv_raw: bytes,
    *,
    ttl_sec: int | None = None,
) -> None:
    """签发用户隐私库私钥 HttpOnly 会话 Cookie（默认 7 天，可与用户登录会话同步 TTL）。"""
    effective_ttl = USER_COOKIE_TTL_SEC if ttl_sec is None else max(1, int(ttl_sec))
    wrapped = app_state.crypto.wrap_session_vault_key(
        priv_raw,
        account_id=account_id,
        token_version=int(token_version),
    )
    response.set_cookie(
        key=USER_VAULT_COOKIE_NAME,
        value=wrapped,
        max_age=effective_ttl,
        httponly=True,
        samesite="lax",
        secure=bool(app_state.config.cookie_secure),
        path="/",
    )


def get_user_session_remaining_ttl(request: Request) -> int | None:
    """读取当前有效用户会话 Cookie 的剩余秒数；未携带或无效时返回 None。"""
    app_state = request.app.state
    cookie_val = request.cookies.get(USER_COOKIE_NAME) or ""
    if not cookie_val:
        return None
    now_ts = int(now_shanghai(app_state.clock).timestamp())
    payload = app_state.crypto.verify_session(cookie_val, now_ts=now_ts)
    if not isinstance(payload, dict) or payload.get("role") != "user":
        return None
    exp = payload.get("exp")
    if isinstance(exp, bool) or not isinstance(exp, (int, float)):
        return None
    return max(1, int(exp) - now_ts)


def clear_user_vault_cookie(response: Response, app_state: Any) -> None:
    """清除用户隐私库私钥 Cookie。"""
    _clear_auth_cookie(response, name=USER_VAULT_COOKIE_NAME, app_state=app_state)


def clear_user_session_cookie(response: Response, app_state: Any) -> None:
    """清除用户端会话 Cookie 并同步清除用户隐私库私钥 Cookie。"""
    _clear_auth_cookie(response, name=USER_COOKIE_NAME, app_state=app_state)
    clear_user_vault_cookie(response, app_state)


def extract_pure_bearer_device_token(request: Request) -> str | None:
    """仅当请求不携带任何浏览器会话 Cookie 且包含 Authorization: Bearer ccm_... 时返回原始令牌。"""
    if USER_COOKIE_NAME in request.cookies or ADMIN_COOKIE_NAME in request.cookies:
        return None
    auth_hdr = (request.headers.get("authorization") or "").strip()
    if not auth_hdr.startswith(f"Bearer {BEARER_DEVICE_PREFIX}"):
        return None
    return auth_hdr[7:].strip()


def _parse_origin_tuple(raw: str) -> tuple[str, str, int] | None:
    cleaned = (raw or "").strip()
    if not cleaned or cleaned.lower() == "null":
        return None
    try:
        parsed = urlparse(cleaned)
    except ValueError:
        return None
    scheme = (parsed.scheme or "").lower()
    host = (parsed.hostname or "").lower()
    if scheme not in ("http", "https") or not host:
        return None
    try:
        port = parsed.port
    except ValueError:
        return None
    if port is None:
        port = 443 if scheme == "https" else 80
    return scheme, host, int(port)


def _allowed_origins(request: Request, config: Any) -> set[tuple[str, str, int]]:
    allowed: set[tuple[str, str, int]] = set()
    req_origin = _parse_origin_tuple(str(request.base_url))
    if req_origin is not None:
        allowed.add(req_origin)

    peer_host = request.client.host if request.client else ""
    trusted_proxy = is_trusted_proxy_peer(peer_host)
    raw_host_hdr = (
        request.headers.get("x-forwarded-host") if trusted_proxy else None
    ) or request.headers.get("host", "")
    host_hdr = raw_host_hdr.split(",", 1)[0].strip()
    if host_hdr:
        proto = (
            request.headers.get("x-forwarded-proto", "").split(",", 1)[0].strip().lower()
            if trusted_proxy
            else ""
        )
        scheme = proto if proto in ("http", "https") else request.url.scheme.lower()
        parsed_host = _parse_origin_tuple(f"{scheme}://{host_hdr}")
        if parsed_host is not None:
            allowed.add(parsed_host)

    pub_base = str(getattr(config, "public_base_url", "") or "").strip()
    if pub_base:
        pub_origin = _parse_origin_tuple(pub_base)
        if pub_origin is not None:
            allowed.add(pub_origin)
    return allowed


def _format_origin_tuple(origin_tuple: tuple[str, str, int]) -> str:
    scheme, host, port = origin_tuple
    host_fmt = f"[{host}]" if ":" in host else host
    default_port = 443 if scheme == "https" else 80
    if port == default_port:
        return f"{scheme}://{host_fmt}"
    return f"{scheme}://{host_fmt}:{port}"


def is_secure_webauthn_origin(scheme: str, host: str) -> bool:
    """WebAuthn 仅允许 https:// 域名或 http://localhost（拒绝任何 IPv4/IPv6 字面量，即使为 HTTPS）。"""
    s = (scheme or "").lower()
    h = (host or "").lower().strip("[]")
    if not h:
        return False
    try:
        ipaddress.ip_address(h)
        return False
    except ValueError:
        pass
    if s == "https":
        return True
    return s == "http" and h == "localhost"


def resolve_webauthn_origin(request: Request, config: Any) -> tuple[str, str]:
    """解析并校验 WebAuthn (rp_id, origin)，非安全明文 HTTP IP 源拒绝返回 400 webauthn_insecure_origin。"""
    origin_hdr = request.headers.get("origin")
    origin_tuple: tuple[str, str, int] | None = None
    if origin_hdr is not None and origin_hdr.strip():
        origin_tuple = _parse_origin_tuple(origin_hdr)
        if origin_tuple is None:
            raise ServiceError(400, "webauthn_invalid_origin", "无效的请求来源 Origin")
        allowed = _allowed_origins(request, config)
        if origin_tuple not in allowed:
            raise ServiceError(400, "webauthn_origin_mismatch", "通行密钥请求来源与当前站点不匹配")
    else:
        peer_host = request.client.host if request.client else ""
        trusted_proxy = is_trusted_proxy_peer(peer_host)
        raw_host_hdr = (
            request.headers.get("x-forwarded-host") if trusted_proxy else None
        ) or request.headers.get("host", "")
        host_hdr = raw_host_hdr.split(",", 1)[0].strip()
        if host_hdr:
            proto = (
                request.headers.get("x-forwarded-proto", "").split(",", 1)[0].strip().lower()
                if trusted_proxy
                else ""
            )
            scheme = proto if proto in ("http", "https") else request.url.scheme.lower()
            origin_tuple = _parse_origin_tuple(f"{scheme}://{host_hdr}")
        if origin_tuple is None:
            origin_tuple = _parse_origin_tuple(str(request.base_url))
        if origin_tuple is None:
            raise ServiceError(400, "webauthn_invalid_origin", "无法解析当前请求来源")

    scheme, host, _ = origin_tuple
    if not is_secure_webauthn_origin(scheme, host):
        raise ServiceError(
            400,
            "webauthn_insecure_origin",
            "通行密钥（Passkey）仅支持 HTTPS 或 http://localhost 访问；请勿使用局域网 IP 或 127.0.0.1 明文地址",
        )
    return host, _format_origin_tuple(origin_tuple)


def enforce_webauthn_rate_limit(
    request: Request,
    bucket_prefix: str,
    *,
    limit: int = 20,
    window_sec: int = 60,
) -> None:
    """对 Passkey 登录接口执行按客户端 IP 的滑动窗口限流（默认 20 次 / 60 秒）。"""
    st = request.app.state
    client_ip = resolve_client_ip(request)
    now_ts = float(now_shanghai(st.clock).timestamp())
    allowed, retry_after = st.limiter.check_and_hit(
        f"{bucket_prefix}:{client_ip}",
        limit=limit,
        window_sec=window_sec,
        now_ts=now_ts,
    )
    if not allowed:
        raise ServiceError(
            429,
            "rate_limited",
            f"通行密钥验证请求过于频繁，请在 {retry_after} 秒后再试",
            detail={"retry_after": retry_after, "server_now_ts": int(now_ts)},
        )


def compute_suggested_link_base_url(
    *,
    external_url: str,
    lan_access: bool,
    lan_url: str,
    public_base_url: str,
) -> str:
    """按优先级计算联动二维码推荐基地址：external_url > lan_url（当开启局域网）> public_base_url。"""
    ext = (external_url or "").strip().rstrip("/")
    if ext:
        return ext
    lan = (lan_url or "").strip().rstrip("/")
    if lan_access and lan:
        return lan
    return (public_base_url or "").strip().rstrip("/")


def _resolve_desktop_link_port(app_state: Any) -> int:
    controller = getattr(app_state, "desktop_controller", None)
    if controller is not None:
        return int(controller.port)
    cfg = getattr(app_state, "config", None)
    pub = str(getattr(cfg, "public_base_url", "") or "").strip()
    if pub:
        try:
            parsed_port = urlparse(pub).port
            if parsed_port is not None:
                return int(parsed_port)
        except ValueError:
            pass
    return int(getattr(cfg, "desktop_port", 8100) or 8100)


def resolve_suggested_mobile_link_base_url(
    request: Request,
    app_state: Any,
    *,
    only_when_pub_empty_or_loopback: bool = False,
) -> str:
    """解析移动端联动推荐基地址：desktop_external_url > lan_url（仅开启时探测）> public_base_url > 请求基地址。"""
    cfg = getattr(app_state, "config", None)
    controller = getattr(app_state, "desktop_controller", None)
    external_url = str(getattr(cfg, "desktop_external_url", "") or "").strip().rstrip("/")
    public_base_url = str(getattr(cfg, "public_base_url", "") or "").strip().rstrip("/")
    if controller is not None:
        lan_access = bool(controller.desired_lan_enabled)
    else:
        lan_access = bool(getattr(cfg, "desktop_lan_access", False))

    use_desktop_override = True
    if only_when_pub_empty_or_loopback and public_base_url:
        try:
            parsed_host = (urlparse(public_base_url).hostname or "").strip("[]").lower()
        except ValueError:
            parsed_host = ""
        use_desktop_override = parsed_host in ("", "localhost", "127.0.0.1", "::1")

    if use_desktop_override:
        lan_url = ""
        if not external_url and lan_access:
            from server import desktop_win

            lan_ip = str(desktop_win.detect_active_lan_ipv4() or "").strip()
            if lan_ip:
                lan_url = f"http://{lan_ip}:{_resolve_desktop_link_port(app_state)}"
        suggested = compute_suggested_link_base_url(
            external_url=external_url,
            lan_access=lan_access,
            lan_url=lan_url,
            public_base_url=public_base_url,
        )
        if suggested:
            return suggested
    return resolve_request_base_url(request, cfg)


def resolve_request_base_url(request: Request, config: Any = None) -> str:
    """解析用于生成移动端联动 URI 的服务基地址（优先 PUBLIC_BASE_URL）。"""
    pub = str(getattr(config, "public_base_url", "") or "").strip().rstrip("/")
    if pub:
        return pub
    peer_host = request.client.host if request.client else ""
    trusted_proxy = is_trusted_proxy_peer(peer_host)
    raw_host_hdr = (
        request.headers.get("x-forwarded-host") if trusted_proxy else None
    ) or request.headers.get("host", "")
    host_hdr = raw_host_hdr.split(",", 1)[0].strip()
    if host_hdr:
        proto = (
            request.headers.get("x-forwarded-proto", "").split(",", 1)[0].strip().lower()
            if trusted_proxy
            else ""
        )
        scheme = proto if proto in ("http", "https") else request.url.scheme.lower()
        return f"{scheme}://{host_hdr}".rstrip("/")
    return str(request.base_url).rstrip("/")


def get_user_vault_private_key(
    request: Request,
    account: dict[str, Any],
) -> bytes | None:
    """从当前请求解包并校验用户 32 字节隐私库私钥：纯 Bearer 读 X-CloudCheck-Vault 头，浏览器读 Cookie。"""
    req_state = getattr(request, "state", None)
    if req_state is not None and getattr(req_state, "auth_via_bearer", False):
        vault_hdr = (request.headers.get(VAULT_TOKEN_HEADER_NAME) or "").strip()
        if not vault_hdr:
            return None
        return request.app.state.crypto.unwrap_session_vault_key(
            vault_hdr,
            account_id=str(account["id"]),
            token_version=int(account["token_version"]),
        )
    cookie_val = request.cookies.get(USER_VAULT_COOKIE_NAME) or ""
    if not cookie_val:
        return None
    return request.app.state.crypto.unwrap_session_vault_key(
        cookie_val,
        account_id=str(account["id"]),
        token_version=int(account["token_version"]),
    )


def set_admin_session_cookie(
    response: Response,
    app_state: Any,
    *,
    remember_me: bool = False,
) -> int:
    """签发管理员端 HttpOnly 会话 Cookie（默认 12 小时；勾选保持登录时为 30 天）。"""
    ttl_sec = ADMIN_COOKIE_REMEMBER_TTL_SEC if remember_me else ADMIN_COOKIE_TTL_SEC
    now_ts = int(now_shanghai(app_state.clock).timestamp())
    _set_auth_cookie(
        response,
        name=ADMIN_COOKIE_NAME,
        payload={
            "role": "admin",
            "sub": "admin",
            "tv": 1,
            "exp": now_ts + ttl_sec,
        },
        max_age=ttl_sec,
        app_state=app_state,
    )
    return ttl_sec


def clear_admin_session_cookie(response: Response, app_state: Any) -> None:
    """清除管理员端会话 Cookie。"""
    _clear_auth_cookie(response, name=ADMIN_COOKIE_NAME, app_state=app_state)


def _authenticate_user_cookie(
    request: Request,
    *,
    require_latest_legal: bool,
) -> dict[str, Any]:
    app_state = request.app.state
    cookie_val = request.cookies.get(USER_COOKIE_NAME) or ""
    if not cookie_val:
        raise ServiceError(401, "unauthorized", "请先登录后再访问")

    now_ts = int(now_shanghai(app_state.clock).timestamp())
    payload = app_state.crypto.verify_session(cookie_val, now_ts=now_ts)
    if not isinstance(payload, dict) or payload.get("role") != "user":
        raise ServiceError(401, "unauthorized", "登录态无效或已过期，请重新登录")

    account_id = str(payload.get("sub") or "").strip()
    tv = payload.get("tv")
    if not account_id or isinstance(tv, bool) or not isinstance(tv, int):
        raise ServiceError(401, "unauthorized", "无效的会话凭证")

    row = app_state.account_svc.get_account_row(account_id)
    if row is None or int(row["token_version"]) != tv:
        raise ServiceError(401, "session_revoked", "登录凭证已失效或已修改密码，请重新登录")

    if require_latest_legal and str(row.get("legal_accepted_version") or "") != LEGAL_VERSION:
        raise ServiceError(
            403,
            "legal_reconsent_required",
            f"合规与风险声明已更新至 {LEGAL_VERSION}，请阅读并确认新版条款后继续操作",
        )
    return row


def _authenticate_user_request(
    request: Request,
    *,
    require_latest_legal: bool,
) -> dict[str, Any]:
    request.state.auth_via_bearer = False
    request.state.mobile_device_id = None

    raw_bearer = extract_pure_bearer_device_token(request)
    if raw_bearer is not None:
        app_state = request.app.state
        mobile_link_svc = getattr(app_state, "mobile_link_svc", None)
        auth_res = (
            mobile_link_svc.authenticate_bearer_token(
                raw_bearer,
                client_ip=resolve_client_ip(request),
            )
            if mobile_link_svc is not None
            else None
        )
        if auth_res is None:
            raise ServiceError(
                401,
                "session_revoked",
                "设备令牌已失效、已吊销或已修改密码，请重新验证",
            )
        row = auth_res["account"]
        if require_latest_legal and str(row.get("legal_accepted_version") or "") != LEGAL_VERSION:
            raise ServiceError(
                403,
                "legal_reconsent_required",
                f"合规与风险声明已更新至 {LEGAL_VERSION}，请阅读并确认新版条款后继续操作",
            )
        request.state.auth_via_bearer = True
        request.state.mobile_device_id = str(auth_res["device"]["id"])
        return row

    return _authenticate_user_cookie(request, require_latest_legal=require_latest_legal)


def require_user_any_legal(request: Request) -> dict[str, Any]:
    """鉴权依赖：允许旧版本合规声明账号访问（用于 /me、/legal/accept、DELETE /me）。"""
    return _authenticate_user_request(request, require_latest_legal=False)


def require_user_latest_legal(request: Request) -> dict[str, Any]:
    """鉴权依赖：强校验用户已确认最新合规声明版本（决策 2A）。"""
    return _authenticate_user_request(request, require_latest_legal=True)


def require_admin_session(request: Request) -> dict[str, Any]:
    """管理员会话鉴权依赖，严格隔离 lky_admin_session Cookie。"""
    app_state = request.app.state
    cookie_val = request.cookies.get(ADMIN_COOKIE_NAME) or ""
    if not cookie_val:
        raise ServiceError(401, "admin_unauthorized", "请先使用管理员令牌登录")

    now_ts = int(now_shanghai(app_state.clock).timestamp())
    payload = app_state.crypto.verify_session(cookie_val, now_ts=now_ts)
    if (
        not isinstance(payload, dict)
        or payload.get("role") != "admin"
        or payload.get("sub") != "admin"
        or payload.get("tv") != 1
    ):
        raise ServiceError(401, "admin_unauthorized", "管理员会话已失效，请重新登录")
    return payload


CurrentAccountAnyLegal = Depends(require_user_any_legal)
CurrentAccountStrict = Depends(require_user_latest_legal)
CurrentAdmin = Depends(require_admin_session)
