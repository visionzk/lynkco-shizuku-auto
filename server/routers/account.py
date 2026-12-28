# -*- coding: utf-8 -*-
"""车友个人操作面板路由：配置、状态查验、立即执行（含冷却与日限流）、导出与物理销毁。"""
from __future__ import annotations

import asyncio
from typing import Any

from fastapi import APIRouter, Body, Depends, Query, Request, Response

from server.config import now_shanghai, today_shanghai_str
from server.legal import REMOTE_CONTROL_DISCLAIMER_VERSION
from server.models import (
    AccountMobilePairCreateRequest,
    AccountSettingsUpdateRequest,
    ChangePasswordRequest,
    DeparturePlanRunNowRequest,
    DeparturePlanSaveRequest,
    LegalAcceptRequest,
    LynkcoGeetestInitRequest,
    LynkcoSmsCompleteRequest,
    MobileLinkCreateRequest,
    PasswordConfirmRequest,
    RebindJsonRequest,
    RedeemCodeRequest,
    RemoteControlDisclaimerAcceptRequest,
    RemoteControlExecuteRequest,
    RemoteControlPollRequest,
    SmsSendRequest,
    VehicleBookingChargeRequest,
    VehicleChargingRecordsRequest,
    VehicleSnapshotRequest,
    VehicleTrackpointsRequest,
    VehicleTripsRequest,
    VehicleValleyChargeRequest,
    WebAuthnRegisterOptionsRequest,
    WebAuthnRegisterVerifyRequest,
)
from server.routers import (
    ADMIN_COOKIE_NAME,
    USER_COOKIE_NAME,
    USER_COOKIE_TTL_SEC,
    clear_user_session_cookie,
    get_http_session,
    get_user_session_remaining_ttl,
    get_user_vault_private_key,
    require_user_any_legal,
    require_user_latest_legal,
    resolve_client_ip,
    resolve_suggested_mobile_link_base_url,
    resolve_webauthn_origin,
    set_user_session_cookie,
    set_user_vault_cookie,
)
from server.services.errors import ServiceError
from src.lynkco.common import redact_text, register_secret_value
from src.lynkco.vehicle import REMOTE_CONTROL_ACTIONS, _validate_remote_control_params

router = APIRouter(prefix="/api/account", tags=["account"])

_REMOTE_CONTROL_COOLDOWN_SEC = 10
_REMOTE_CONTROL_DAILY_LIMIT = 30
_RC_RISKY_ACTIONS = frozenset({"unlock_doors", "unlock_trunk", "open_windows", "vent_windows"})
_RC_RISKY_COOLDOWN_SEC = 3
_RC_NORMAL_COOLDOWN_SEC = 1
_VEHICLE_REFRESH_BURST_LIMIT = 3
_VEHICLE_REFRESH_BURST_WINDOW_SEC = 15
_VEHICLE_REFRESH_COOLDOWN_SEC = 5


def _build_cooldowns(app_state: Any, account_id: str, *, now_ts: float | None = None) -> dict[str, Any]:
    ts = float(now_shanghai(app_state.clock).timestamp()) if now_ts is None else float(now_ts)
    cooldown_sec = int(app_state.config.manual_cooldown_sec)
    today_cst = today_shanghai_str(app_state.clock)
    daily_limit = int(app_state.config.manual_daily_limit)
    daily_used = app_state.limiter.get_hit_count(
        f"manual_daily:run_now:{today_cst}:{account_id}",
        window_sec=86400,
        now_ts=ts,
    )
    rc_daily_used = app_state.limiter.get_hit_count(
        f"manual_daily:remote_control:{today_cst}:{account_id}",
        window_sec=86400,
        now_ts=ts,
    )
    veh_cd_rem, veh_burst_used = app_state.limiter.get_burst_cooldown_state(
        f"veh_refresh_burst:{account_id}",
        burst_limit=_VEHICLE_REFRESH_BURST_LIMIT,
        burst_window_sec=_VEHICLE_REFRESH_BURST_WINDOW_SEC,
        now_ts=ts,
    )
    rc_risky_rem = app_state.limiter.get_retry_after(
        f"manual_cd:rc_risky:{account_id}",
        limit=1,
        window_sec=_RC_RISKY_COOLDOWN_SEC,
        now_ts=ts,
    )
    rc_normal_rem = app_state.limiter.get_retry_after(
        f"manual_cd:rc_normal:{account_id}",
        limit=1,
        window_sec=_RC_NORMAL_COOLDOWN_SEC,
        now_ts=ts,
    )
    return {
        "status_check_retry_after": app_state.limiter.get_retry_after(
            f"manual_cd:status_check:{account_id}",
            limit=1,
            window_sec=cooldown_sec,
            now_ts=ts,
        ),
        "run_now_retry_after": app_state.limiter.get_retry_after(
            f"manual_cd:run_now:{account_id}",
            limit=1,
            window_sec=cooldown_sec,
            now_ts=ts,
        ),
        "test_notify_retry_after": app_state.limiter.get_retry_after(
            f"manual_cd:test_notify:{account_id}",
            limit=1,
            window_sec=cooldown_sec,
            now_ts=ts,
        ),
        "coupon_check_retry_after": app_state.limiter.get_retry_after(
            f"manual_cd:coupon_check:{account_id}",
            limit=1,
            window_sec=cooldown_sec,
            now_ts=ts,
        ),
        "coupon_claim_retry_after": app_state.limiter.get_retry_after(
            f"manual_cd:coupon_claim:{account_id}",
            limit=1,
            window_sec=cooldown_sec,
            now_ts=ts,
        ),
        "vehicle_check_retry_after": veh_cd_rem,
        "vehicle_check_burst_used": veh_burst_used,
        "vehicle_check_burst_limit": _VEHICLE_REFRESH_BURST_LIMIT,
        "vehicle_check_cooldown_sec": _VEHICLE_REFRESH_COOLDOWN_SEC,
        "vehicle_trips_retry_after": app_state.limiter.get_retry_after(
            f"manual_cd:vehicle_trips:{account_id}",
            limit=1,
            window_sec=cooldown_sec,
            now_ts=ts,
        ),
        "vehicle_trackpoints_retry_after": app_state.limiter.get_retry_after(
            f"manual_cd:vehicle_trackpoints:{account_id}",
            limit=1,
            window_sec=cooldown_sec,
            now_ts=ts,
        ),
        "vehicle_charging_retry_after": app_state.limiter.get_retry_after(
            f"manual_cd:vehicle_charging:{account_id}",
            limit=1,
            window_sec=cooldown_sec,
            now_ts=ts,
        ),
        "remote_control_retry_after": max(rc_risky_rem, rc_normal_rem),
        "remote_control_risky_retry_after": rc_risky_rem,
        "remote_control_normal_retry_after": rc_normal_rem,
        "remote_control_risky_cooldown_sec": _RC_RISKY_COOLDOWN_SEC,
        "remote_control_normal_cooldown_sec": _RC_NORMAL_COOLDOWN_SEC,
        "remote_control_cooldown_sec": _RC_RISKY_COOLDOWN_SEC,
        "remote_control_daily_used": rc_daily_used,
        "remote_control_daily_limit": _REMOTE_CONTROL_DAILY_LIMIT,
        "manual_cooldown_sec": cooldown_sec,
        "manual_daily_used": daily_used,
        "manual_daily_limit": daily_limit,
        "server_now_ts": int(ts),
    }


def _ensure_active_lynkco_account(account: dict[str, Any], *, action_label: str) -> None:
    acct_status = str(account.get("status") or "")
    if acct_status == "lynkco_logged_out":
        raise ServiceError(
            409,
            "lynkco_logged_out",
            f"当前已手动登出领克 App，请先点击「登录领克 App」后再{action_label}",
        )
    if acct_status in ("auth_invalid", "disabled_by_admin"):
        raise ServiceError(
            409,
            "account_not_active",
            f"账号当前状态为 {acct_status}，无法{action_label}",
        )


def _enforce_manual_cooldown(
    app_state: Any,
    *,
    action: str,
    account_id: str,
    message: str,
) -> float:
    now_ts = float(now_shanghai(app_state.clock).timestamp())
    cooldown_sec = int(app_state.config.manual_cooldown_sec)
    if cooldown_sec > 0:
        allowed, retry_after = app_state.limiter.check_and_hit(
            f"manual_cd:{action}:{account_id}",
            limit=1,
            window_sec=cooldown_sec,
            now_ts=now_ts,
        )
        if not allowed:
            raise ServiceError(
                429,
                "manual_cooldown",
                f"{message}（请在 {retry_after} 秒后再试）",
                detail={
                    "retry_after": retry_after,
                    "action": action,
                    "cooldown_sec": cooldown_sec,
                    "server_now_ts": int(now_ts),
                },
            )
    return now_ts


@router.get("/me")
def get_me(
    request: Request,
    account: dict[str, Any] = Depends(require_user_any_legal),
) -> dict[str, Any]:
    """返回当前用户脱敏仪表盘摘要（含用户密钥解封数据、实时冷却余量与套餐有效期）。"""
    st = request.app.state
    account_id = str(account["id"])
    vault_priv_raw = get_user_vault_private_key(request, account)
    summary = st.account_svc.get_account_summary(
        account_id,
        vault_priv_raw=vault_priv_raw,
        preloaded_row=account,
    )
    summary["cooldowns"] = _build_cooldowns(st, account_id)
    return summary


@router.post("/vault/unlock")
def unlock_vault(
    req: PasswordConfirmRequest,
    request: Request,
    response: Response,
    account: dict[str, Any] = Depends(require_user_any_legal),
) -> dict[str, Any]:
    """验密解锁或初始化用户端 X25519 隐私库；Web 端签发 lky_user_vault Cookie（绝不回传 vault_token），纯 Bearer 端回传 vault_token。"""
    st = request.app.state
    account_id = str(account["id"])
    token_version = int(account["token_version"])
    priv_raw, summary = st.account_svc.unlock_vault(account_id, req.password)
    is_pure_bearer = bool(
        getattr(request.state, "auth_via_bearer", False)
        and USER_COOKIE_NAME not in request.cookies
        and ADMIN_COOKIE_NAME not in request.cookies
    )
    summary["cooldowns"] = _build_cooldowns(st, account_id)
    out = dict(summary)
    out["ok"] = True
    out["account"] = summary
    if is_pure_bearer:
        vault_token = st.crypto.wrap_session_vault_key(
            priv_raw,
            account_id=account_id,
            token_version=token_version,
        )
        register_secret_value(vault_token)
        out["vault_token"] = vault_token
    else:
        session_ttl = get_user_session_remaining_ttl(request)
        set_user_vault_cookie(
            response,
            st,
            account_id,
            token_version,
            priv_raw,
            ttl_sec=session_ttl,
        )
    return out


@router.post("/legal/accept")
def accept_legal(
    req: LegalAcceptRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_any_legal),
) -> dict[str, Any]:
    """老用户重新确认最新版合规与风险声明以解锁仪表盘操作。"""
    if not req.accepted:
        raise ServiceError(400, "legal_not_accepted", "请先勾选同意全部合规与风险声明")
    vault_priv_raw = get_user_vault_private_key(request, account)
    return request.app.state.account_svc.accept_legal(
        str(account["id"]),
        req.legal_version,
        vault_priv_raw=vault_priv_raw,
    )


@router.put("/settings")
def update_settings(
    req: AccountSettingsUpdateRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """增量更新偏好设置与通知渠道（留空保留原密文，仅 clear_* 擦除）。"""
    vault_priv_raw = get_user_vault_private_key(request, account)
    return request.app.state.account_svc.update_settings(
        str(account["id"]),
        req,
        vault_priv_raw=vault_priv_raw,
    )


@router.put("/password")
def update_password(
    req: ChangePasswordRequest,
    request: Request,
    response: Response,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """修改站内管理密码、重封装用户隐私库私钥并递增 token_version（吊销旧 Cookie 与旧 ccm_ 设备令牌）。"""
    st = request.app.state
    account_id = str(account["id"])
    new_tv, priv_raw = st.account_svc.change_password_with_vault(
        account_id,
        req.old_password,
        req.new_password,
    )
    if not getattr(request.state, "auth_via_bearer", False):
        remaining_ttl = get_user_session_remaining_ttl(request)
        remember_me = remaining_ttl is not None and remaining_ttl > USER_COOKIE_TTL_SEC
        ttl_sec = set_user_session_cookie(response, st, account_id, new_tv, remember_me=remember_me)
        set_user_vault_cookie(response, st, account_id, new_tv, priv_raw, ttl_sec=ttl_sec)
    return {"ok": True, "token_version": new_tv}


@router.post("/mobile-link/create")
def create_mobile_link(
    req: MobileLinkCreateRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """生成一次性 `cclink://v1` 端云零顶号扫码联动二维码（需登录 + Vault 已解锁 + CSRF）。"""
    st = request.app.state
    account_id = str(account["id"])
    vault_priv_raw = get_user_vault_private_key(request, account)
    if vault_priv_raw is None:
        raise ServiceError(
            403,
            "vault_locked",
            "个人数据端到端加密已锁定，请先输入站内密码解锁隐私库后再生成联动二维码",
        )
    base_url = req.server_base_url or resolve_suggested_mobile_link_base_url(request, st)
    try:
        return st.mobile_link_svc.create_link_session(
            account_id,
            int(account["token_version"]),
            vault_priv_raw,
            base_url=base_url,
            device_name=req.device_name,
        )
    except ValueError as exc:
        raise ServiceError(400, "invalid_mobile_link_request", redact_text(str(exc))) from None


@router.get("/mobile-devices")
def list_mobile_devices(
    request: Request,
    account: dict[str, Any] = Depends(require_user_any_legal),
) -> dict[str, Any]:
    """列出当前账号关联的移动端联动设备（不含任何令牌明文或哈希）。"""
    st = request.app.state
    devices = st.mobile_link_svc.list_devices(str(account["id"]))
    return {
        "devices": devices,
        "current_device_id": getattr(request.state, "mobile_device_id", None),
    }


@router.delete("/mobile-devices/{device_id}")
def revoke_mobile_device(
    device_id: str,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """吊销指定移动端设备令牌，使其立即返回 401。"""
    st = request.app.state
    revoked = st.mobile_link_svc.revoke_device(str(account["id"]), device_id)
    if not revoked:
        raise ServiceError(404, "mobile_device_not_found", "未找到该活跃设备或已被吊销")
    return {"ok": True, "device_id": device_id}


@router.post("/rebind-json")
async def rebind_json(
    req: RebindJsonRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """已登录用户粘贴最新迁移 JSON 恢复/更新自身凭据。"""
    st = request.app.state
    http_sess = get_http_session(request)
    vault_priv_raw = get_user_vault_private_key(request, account)
    return await asyncio.to_thread(
        st.account_svc.rebind_migration_json,
        str(account["id"]),
        req.raw_json,
        session=http_sess,
        vault_priv_raw=vault_priv_raw,
    )


@router.post("/lynkco/logout")
def lynkco_logout(
    request: Request,
    account: dict[str, Any] = Depends(require_user_any_legal),
) -> dict[str, Any]:
    """手动登出领克 App 托管凭据（保留平台账号、通知配置、隐私库密钥与历史日志，后台自动暂停）。"""
    st = request.app.state
    account_id = str(account["id"])
    vault_priv_raw = get_user_vault_private_key(request, account)
    summary = st.account_svc.logout_lynkco(account_id, vault_priv_raw=vault_priv_raw)
    summary["cooldowns"] = _build_cooldowns(st, account_id)
    return {"ok": True, "account": summary}


@router.post("/lynkco/check")
async def lynkco_check(
    request: Request,
    account: dict[str, Any] = Depends(require_user_any_legal),
) -> dict[str, Any]:
    """只读校验当前托管的领克 App 登录态是否仍在线（不签到、不发推送、不写运行日志）。"""
    st = request.app.state
    account_id = str(account["id"])
    now_ts = float(now_shanghai(st.clock).timestamp())
    allowed, retry_after = st.limiter.check_and_hit(
        f"lynkco_probe:{account_id}",
        limit=20,
        window_sec=3600,
        now_ts=now_ts,
    )
    if not allowed:
        raise ServiceError(
            429,
            "rate_limited",
            f"领克登录态检测过于频繁，请在 {retry_after} 秒后再试",
            detail={"retry_after": retry_after, "server_now_ts": int(now_ts)},
        )
    probe = await st.executor.probe_lynkco_session(account_id)
    vault_priv_raw = get_user_vault_private_key(request, account)
    summary = st.account_svc.get_account_summary(account_id, vault_priv_raw=vault_priv_raw)
    summary["cooldowns"] = _build_cooldowns(st, account_id)
    return {"lynkco_check": probe, "account": summary}


@router.post("/lynkco/geetest/init")
async def lynkco_geetest_init(
    req: LynkcoGeetestInitRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_any_legal),
) -> dict[str, Any]:
    """已登录平台用户发起领克 App 极验 v4 滑块初始化（免邀请码、不重置平台密码）。"""
    st = request.app.state
    client_ip = resolve_client_ip(request)
    http_sess = get_http_session(request)
    return await asyncio.to_thread(
        st.auth_svc.init_geetest_for_account,
        str(account["id"]),
        req,
        client_ip,
        session=http_sess,
    )


@router.post("/lynkco/sms/send")
async def lynkco_sms_send(
    req: SmsSendRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_any_legal),
) -> dict[str, Any]:
    """已登录平台用户完成滑块并发送领克 App 登录短信验证码。"""
    st = request.app.state
    client_ip = resolve_client_ip(request)
    http_sess = get_http_session(request)
    return await asyncio.to_thread(
        st.auth_svc.send_sms_for_account,
        str(account["id"]),
        req,
        client_ip,
        session=http_sess,
    )


@router.post("/lynkco/sms/complete")
async def lynkco_sms_complete(
    req: LynkcoSmsCompleteRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_any_legal),
) -> dict[str, Any]:
    """已登录平台用户提交领克短信验证码并恢复领克 App 托管（强制核对同一领克 UID）。"""
    st = request.app.state
    account_id = str(account["id"])
    client_ip = resolve_client_ip(request)
    http_sess = get_http_session(request)
    await asyncio.to_thread(
        st.auth_svc.complete_sms_relogin_for_account,
        account_id,
        req,
        client_ip,
        session=http_sess,
    )
    vault_priv_raw = get_user_vault_private_key(request, account)
    summary = st.account_svc.get_account_summary(account_id, vault_priv_raw=vault_priv_raw)
    summary["cooldowns"] = _build_cooldowns(st, account_id)
    return {"ok": True, "account": summary}


@router.post("/lynkco/rebind-json")
async def lynkco_rebind_json(
    req: RebindJsonRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_any_legal),
) -> dict[str, Any]:
    """已登录平台用户通过迁移 JSON 恢复领克 App 登录态（登录页弹窗/控制台通用）。"""
    st = request.app.state
    account_id = str(account["id"])
    http_sess = get_http_session(request)
    vault_priv_raw = get_user_vault_private_key(request, account)
    summary = await asyncio.to_thread(
        st.account_svc.rebind_migration_json,
        account_id,
        req.raw_json,
        session=http_sess,
        vault_priv_raw=vault_priv_raw,
    )
    summary["cooldowns"] = _build_cooldowns(st, account_id)
    return {"ok": True, "account": summary}


@router.post("/test-notify")
async def test_notify(
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """发送脱敏测试推送（受 manual_cooldown_sec 冷却限制）。"""
    st = request.app.state
    account_id = str(account["id"])
    _enforce_manual_cooldown(
        st,
        action="test_notify",
        account_id=account_id,
        message="测试推送冷却中",
    )
    http_sess = get_http_session(request)
    res = await asyncio.to_thread(st.account_svc.test_notify, account_id, session=http_sess)
    cds = _build_cooldowns(st, account_id)
    res["cooldown"] = {
        "action": "test_notify",
        "cooldown_sec": cds["manual_cooldown_sec"],
        "retry_after_sec": cds["test_notify_retry_after"],
        "server_now_ts": cds["server_now_ts"],
    }
    return res


@router.post("/status-check")
async def status_check(
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """只读查验线上签到状态、Co客积分、能量体、签到任务与分步诊断日志（不写防重锁、不发推送，受冷却限制）。"""
    st = request.app.state
    account_id = str(account["id"])
    _enforce_manual_cooldown(
        st,
        action="status_check",
        account_id=account_id,
        message="状态查询冷却中",
    )
    res = await st.executor.status_check(account_id)
    cds = _build_cooldowns(st, account_id)
    res["cooldown"] = {
        "action": "status_check",
        "cooldown_sec": cds["manual_cooldown_sec"],
        "retry_after_sec": cds["status_check_retry_after"],
        "server_now_ts": cds["server_now_ts"],
    }
    return res


@router.post("/run-now")
async def run_now(
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """手动立即执行一次每日签到与分享（返回全量脱敏参数、步骤日志与冷却余量）。"""
    st = request.app.state
    account_id = str(account["id"])
    acct_status = str(account.get("status") or "")
    if acct_status == "lynkco_logged_out":
        raise ServiceError(
            409,
            "lynkco_logged_out",
            "当前已手动登出领克 App，请先点击「登录领克 App」后再执行手动任务",
        )
    if acct_status in ("auth_invalid", "disabled_by_admin"):
        raise ServiceError(
            409,
            "account_not_active",
            f"账号当前状态为 {acct_status}，无法执行手动任务",
        )

    now_ts = _enforce_manual_cooldown(
        st,
        action="run_now",
        account_id=account_id,
        message="手动执行冷却中",
    )
    today_cst = today_shanghai_str(st.clock)
    daily_limit = int(st.config.manual_daily_limit)
    allowed_daily, retry_after = st.limiter.check_and_hit(
        f"manual_daily:run_now:{today_cst}:{account_id}",
        limit=daily_limit,
        window_sec=86400,
        now_ts=now_ts,
    )
    if not allowed_daily:
        raise ServiceError(
            429,
            "manual_daily_limit_exceeded",
            f"今日手动执行次数已达上限（{daily_limit} 次/天），请明日再试",
            detail={"retry_after": retry_after, "server_now_ts": int(now_ts)},
        )

    outcome = await st.executor.execute_account(
        account_id,
        trigger_source="manual",
        force=True,
    )
    cds = _build_cooldowns(st, account_id)
    return {
        "mode": "run_now",
        "outcome_kind": outcome.outcome_kind,
        "sign_ok": outcome.sign_ok,
        "share_ok": outcome.share_ok,
        "already_signed": outcome.already_signed,
        "point_before": outcome.point_before,
        "point_after": outcome.point_after,
        "point_delta": outcome.point_delta,
        "continue_days": outcome.continue_days,
        "sign_card_number": outcome.sign_card_number,
        "growth_level": outcome.growth_level,
        "growth_value": outcome.growth_value,
        "growth_before_value": outcome.growth_before_value,
        "growth_delta": outcome.growth_delta,
        "summary": outcome.summary,
        "biz_date": outcome.biz_date,
        "executed_at": outcome.executed_at,
        "duration_ms": outcome.duration_ms,
        "energy_delay_sec": outcome.energy_delay_sec,
        "token_status": outcome.token_status,
        "sign_detail": outcome.sign_detail,
        "share_detail": outcome.share_detail,
        "tasks_before": outcome.tasks_before,
        "tasks_after": outcome.tasks_after,
        "steps": outcome.steps or [],
        "report_markdown": outcome.report_markdown,
        "notify_result": outcome.notify_result,
        "cooldown": {
            "action": "run_now",
            "cooldown_sec": cds["manual_cooldown_sec"],
            "retry_after_sec": cds["run_now_retry_after"],
            "daily_used": cds["manual_daily_used"],
            "daily_limit": cds["manual_daily_limit"],
            "server_now_ts": cds["server_now_ts"],
        },
    }


@router.post("/coupons/aftersale/check")
async def check_aftersale_coupons(
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """只读巡检领券中心「售后服务」分类在架卡券（零领取写操作、零日志、零推送）。"""
    st = request.app.state
    account_id = str(account["id"])
    _enforce_manual_cooldown(
        st,
        action="coupon_check",
        account_id=account_id,
        message="售后券查询冷却中",
    )
    res = await st.executor.run_aftersale_coupons(
        account_id,
        dry_run=True,
        trigger_source="coupon_manual",
    )
    cds = _build_cooldowns(st, account_id)
    res["cooldown"] = {
        "action": "coupon_check",
        "cooldown_sec": cds["manual_cooldown_sec"],
        "retry_after_sec": cds["coupon_check_retry_after"],
        "server_now_ts": cds["server_now_ts"],
    }
    return res


@router.post("/coupons/aftersale/claim")
async def claim_aftersale_coupons(
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """立即扫描并自动领取「售后服务」分类下免费未领新券（严禁消耗积分）。"""
    st = request.app.state
    account_id = str(account["id"])
    acct_status = str(account.get("status") or "")
    if acct_status == "lynkco_logged_out":
        raise ServiceError(
            409,
            "lynkco_logged_out",
            "当前已手动登出领克 App，请先点击「登录领克 App」后再领取售后服务券",
        )
    if acct_status in ("auth_invalid", "disabled_by_admin"):
        raise ServiceError(
            409,
            "account_not_active",
            f"账号当前状态为 {acct_status}，无法执行售后服务券领取",
        )

    now_ts = _enforce_manual_cooldown(
        st,
        action="coupon_claim",
        account_id=account_id,
        message="售后券领取冷却中",
    )
    today_cst = today_shanghai_str(st.clock)
    daily_limit = int(st.config.manual_daily_limit)
    allowed_daily, retry_after = st.limiter.check_and_hit(
        f"manual_daily:coupon_claim:{today_cst}:{account_id}",
        limit=daily_limit,
        window_sec=86400,
        now_ts=now_ts,
    )
    if not allowed_daily:
        raise ServiceError(
            429,
            "manual_daily_limit_exceeded",
            f"今日手动领取售后券次数已达上限（{daily_limit} 次/天），请明日再试",
            detail={"retry_after": retry_after, "server_now_ts": int(now_ts)},
        )

    res = await st.executor.run_aftersale_coupons(
        account_id,
        dry_run=False,
        trigger_source="coupon_manual",
    )
    cds = _build_cooldowns(st, account_id)
    res["cooldown"] = {
        "action": "coupon_claim",
        "cooldown_sec": cds["manual_cooldown_sec"],
        "retry_after_sec": cds["coupon_claim_retry_after"],
        "server_now_ts": cds["server_now_ts"],
    }
    return res


@router.post("/vehicle/snapshot")
async def fetch_vehicle_snapshot(
    request: Request,
    req: VehicleSnapshotRequest | None = Body(default=None),
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """只读抓取领克车辆档案与 GRIC 实时车况；支持 mode='fast'|'full'，采用连续 3 次刷新触发 5s 冷却策略。"""
    st = request.app.state
    account_id = str(account["id"])
    _ensure_active_lynkco_account(account, action_label="抓取车辆参数")
    now_ts = float(now_shanghai(st.clock).timestamp())
    allowed, retry_after, burst_used = st.limiter.check_burst_cooldown(
        f"veh_refresh_burst:{account_id}",
        burst_limit=_VEHICLE_REFRESH_BURST_LIMIT,
        burst_window_sec=_VEHICLE_REFRESH_BURST_WINDOW_SEC,
        cooldown_sec=_VEHICLE_REFRESH_COOLDOWN_SEC,
        now_ts=now_ts,
    )
    if not allowed:
        raise ServiceError(
            429,
            "manual_cooldown",
            f"连续刷新次数已达 {_VEHICLE_REFRESH_BURST_LIMIT} 次，请在 {retry_after} 秒后再试",
            detail={
                "retry_after": retry_after,
                "action": "vehicle_check",
                "burst_used": burst_used,
                "burst_limit": _VEHICLE_REFRESH_BURST_LIMIT,
                "cooldown_sec": _VEHICLE_REFRESH_COOLDOWN_SEC,
                "server_now_ts": int(now_ts),
            },
        )
    vault_priv_raw = get_user_vault_private_key(request, account)
    req_mode = req.mode if req is not None else "full"
    res = await st.executor.run_vehicle_snapshot(
        account_id,
        mode=req_mode,
        vault_priv_raw=vault_priv_raw,
    )
    cds = _build_cooldowns(st, account_id)
    res["cooldown"] = {
        "action": "vehicle_check",
        "cooldown_sec": _VEHICLE_REFRESH_COOLDOWN_SEC,
        "retry_after_sec": cds["vehicle_check_retry_after"],
        "burst_used": cds["vehicle_check_burst_used"],
        "burst_limit": _VEHICLE_REFRESH_BURST_LIMIT,
        "server_now_ts": cds["server_now_ts"],
    }
    return res


@router.post("/vehicle/notices")
async def fetch_vehicle_notices(
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """只读获取当前账号的原车提醒和报警，不更新整车快照或操作已读状态。"""
    st = request.app.state
    account_id = str(account["id"])
    _ensure_active_lynkco_account(account, action_label="查询原车通知")
    if get_user_vault_private_key(request, account) is None:
        raise ServiceError(403, "vault_locked", "请先解锁隐私库后再查看原车通知")
    _enforce_manual_cooldown(
        st, action="vehicle_notices", account_id=account_id, message="原车通知查询冷却中",
    )
    return await st.executor.run_vehicle_notices(account_id)


@router.post("/vehicle/trips")
async def fetch_vehicle_trips(
    req: VehicleTripsRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """只读分页查询 GRIC 行车日志与驾驶排行（完整未脱敏，仅本人可见）。"""
    st = request.app.state
    account_id = str(account["id"])
    _ensure_active_lynkco_account(account, action_label="查询行车日志")
    _enforce_manual_cooldown(
        st,
        action="vehicle_trips",
        account_id=account_id,
        message="行车日志查询冷却中",
    )
    res = await st.executor.run_vehicle_trips(
        account_id,
        page_num=req.page_num,
        page_size=req.page_size,
    )
    cds = _build_cooldowns(st, account_id)
    res["cooldown"] = {
        "action": "vehicle_trips",
        "cooldown_sec": cds["manual_cooldown_sec"],
        "retry_after_sec": cds["vehicle_trips_retry_after"],
        "server_now_ts": cds["server_now_ts"],
    }
    return res


@router.post("/vehicle/trips/trackpoints")
async def fetch_vehicle_trip_trackpoints(
    req: VehicleTrackpointsRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """只读查询指定行程的完整 GPS 轨迹点。"""
    st = request.app.state
    account_id = str(account["id"])
    _ensure_active_lynkco_account(account, action_label="查询行程轨迹")
    _enforce_manual_cooldown(
        st,
        action="vehicle_trackpoints",
        account_id=account_id,
        message="行程轨迹查询冷却中",
    )
    res = await st.executor.run_vehicle_trip_trackpoints(
        account_id,
        trip_id=req.trip_id,
        trip_report_time=req.trip_report_time,
    )
    cds = _build_cooldowns(st, account_id)
    res["cooldown"] = {
        "action": "vehicle_trackpoints",
        "cooldown_sec": cds["manual_cooldown_sec"],
        "retry_after_sec": cds["vehicle_trackpoints_retry_after"],
        "server_now_ts": cds["server_now_ts"],
    }
    return res


@router.post("/vehicle/charging-records")
async def fetch_vehicle_charging_records(
    req: VehicleChargingRecordsRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """只读分页查询历史充电记录。"""
    st = request.app.state
    account_id = str(account["id"])
    _ensure_active_lynkco_account(account, action_label="查询历史充电记录")
    _enforce_manual_cooldown(
        st,
        action="vehicle_charging",
        account_id=account_id,
        message="充电记录查询冷却中",
    )
    res = await st.executor.run_vehicle_charging_records(
        account_id,
        page_num=req.page_num,
        page_size=req.page_size,
    )
    cds = _build_cooldowns(st, account_id)
    res["cooldown"] = {
        "action": "vehicle_charging",
        "cooldown_sec": cds["manual_cooldown_sec"],
        "retry_after_sec": cds["vehicle_charging_retry_after"],
        "server_now_ts": cds["server_now_ts"],
    }
    return res


@router.post("/vehicle/control/disclaimer/start")
def start_remote_control_disclaimer(
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """开始远程车控 50 秒风险免责声明服务端强制计时，返回条款全文与剩余秒数。"""
    return request.app.state.account_svc.start_remote_control_disclaimer(str(account["id"]))


@router.post("/vehicle/control/disclaimer/accept")
def accept_remote_control_disclaimer(
    req: RemoteControlDisclaimerAcceptRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """提交远程车控免责声明同意（服务端强制校验 >= 50 秒阅读时长）。"""
    st = request.app.state
    account_id = str(account["id"])
    vault_priv_raw = get_user_vault_private_key(request, account)
    res = st.account_svc.accept_remote_control_disclaimer(
        account_id,
        req.version,
        req.accepted,
        vault_priv_raw=vault_priv_raw,
    )
    res["account"]["cooldowns"] = _build_cooldowns(st, account_id)
    return res


@router.post("/vehicle/control/execute")
async def execute_remote_control(
    req: RemoteControlExecuteRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """
    执行远程车控指令：
    严格按序校验：管理员总开关 -> 用户 50s 免责同意 -> 用户个人开关 -> 二次风险确认 ->
    活跃领克账号 & gricSecret -> 指令白名单 -> 10s 冷却 + 30 次/日限流。
    """
    st = request.app.state
    account_id = str(account["id"])

    if not st.account_svc.is_remote_control_admin_enabled():
        raise ServiceError(
            403,
            "remote_control_disabled_by_admin",
            "管理员已在后台关闭全站远程车控功能，当前不可执行控车指令",
        )
    if (
        str(account.get("remote_control_disclaimer_version") or "").strip()
        != REMOTE_CONTROL_DISCLAIMER_VERSION
    ):
        raise ServiceError(
            403,
            "remote_control_disclaimer_required",
            "请先完成 50 秒远程车控风险免责声明阅读与同意",
        )
    if int(account.get("remote_control_enabled_by_user") or 0) != 1:
        raise ServiceError(
            403,
            "remote_control_disabled_by_user",
            "本账号远程车控开关处于关闭状态，请先开启后再操作",
        )
    if not req.confirm_ack:
        raise ServiceError(
            400,
            "remote_control_confirm_required",
            "执行远程车控指令前必须完成二次风险确认（confirm_ack=true）",
        )

    _ensure_active_lynkco_account(account, action_label="执行远程车控指令")

    if not st.secrets_svc.get_status().get("has_gric_secret"):
        raise ServiceError(
            503,
            "gric_not_configured",
            "服务端尚未配置 gricSecret，无法调用 GRIC 远程车控接口",
        )
    if req.action not in REMOTE_CONTROL_ACTIONS:
        raise ServiceError(
            400,
            "unknown_remote_control_action",
            f"不支持的远程车控指令：{req.action}",
        )
    try:
        _validate_remote_control_params(req.action, req.params)
    except ValueError as exc:
        raise ServiceError(400, "invalid_request_params", redact_text(str(exc))) from None

    vault_priv_raw = get_user_vault_private_key(request, account)
    if str(account.get("user_vault_pub_key") or "").strip() and vault_priv_raw is None:
        raise ServiceError(
            403,
            "vault_locked",
            "个人数据端到端加密已锁定，请先输入站内密码解锁隐私库后再执行远程车控",
        )

    now_ts = float(now_shanghai(st.clock).timestamp())
    is_risky_action = req.action in _RC_RISKY_ACTIONS
    action_cd_sec = _RC_RISKY_COOLDOWN_SEC if is_risky_action else _RC_NORMAL_COOLDOWN_SEC
    cd_bucket = (
        f"manual_cd:rc_risky:{account_id}"
        if is_risky_action
        else f"manual_cd:rc_normal:{account_id}"
    )
    allowed_cd, cd_retry = st.limiter.check_and_hit(
        cd_bucket,
        limit=1,
        window_sec=action_cd_sec,
        now_ts=now_ts,
    )
    if not allowed_cd:
        raise ServiceError(
            429,
            "remote_control_rate_limited",
            f"远程车控指令发送过于频繁，请在 {cd_retry} 秒后再试",
            detail={
                "retry_after": cd_retry,
                "action": "remote_control",
                "risk_tier": "risky" if is_risky_action else "normal",
                "cooldown_sec": action_cd_sec,
                "server_now_ts": int(now_ts),
            },
        )

    today_cst = today_shanghai_str(st.clock)
    allowed_daily, daily_retry = st.limiter.check_and_hit(
        f"manual_daily:remote_control:{today_cst}:{account_id}",
        limit=_REMOTE_CONTROL_DAILY_LIMIT,
        window_sec=86400,
        now_ts=now_ts,
    )
    if not allowed_daily:
        raise ServiceError(
            429,
            "remote_control_rate_limited",
            f"今日远程车控次数已达上限（{_REMOTE_CONTROL_DAILY_LIMIT} 次/天），请明日再试",
            detail={
                "retry_after": daily_retry,
                "action": "remote_control_daily",
                "daily_limit": _REMOTE_CONTROL_DAILY_LIMIT,
                "server_now_ts": int(now_ts),
            },
        )

    res = await st.executor.run_vehicle_remote_control(
        account_id,
        action=req.action,
        params=req.params,
        pin_code=req.pin_code,
        vault_priv_raw=vault_priv_raw,
    )
    cds = _build_cooldowns(st, account_id)
    res["cooldown"] = {
        "action": "remote_control",
        "risk_tier": "risky" if is_risky_action else "normal",
        "cooldown_sec": action_cd_sec,
        "retry_after_sec": (
            cds["remote_control_risky_retry_after"]
            if is_risky_action
            else cds["remote_control_normal_retry_after"]
        ),
        "daily_used": cds["remote_control_daily_used"],
        "daily_limit": _REMOTE_CONTROL_DAILY_LIMIT,
        "server_now_ts": cds["server_now_ts"],
    }
    return res


@router.post("/vehicle/control/poll")
async def poll_remote_control(
    req: RemoteControlPollRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """轮询指定远程车控指令的异步执行结果。"""
    st = request.app.state
    account_id = str(account["id"])

    if not st.account_svc.is_remote_control_admin_enabled():
        raise ServiceError(
            403,
            "remote_control_disabled_by_admin",
            "管理员已在后台关闭全站远程车控功能",
        )
    if (
        str(account.get("remote_control_disclaimer_version") or "").strip()
        != REMOTE_CONTROL_DISCLAIMER_VERSION
    ):
        raise ServiceError(
            403,
            "remote_control_disclaimer_required",
            "请先完成 50 秒远程车控风险免责声明阅读与同意",
        )
    _ensure_active_lynkco_account(account, action_label="查询远程车控状态")
    if not st.secrets_svc.get_status().get("has_gric_secret"):
        raise ServiceError(
            503,
            "gric_not_configured",
            "服务端尚未配置 gricSecret，无法查询 GRIC 车控状态",
        )

    return await st.executor.poll_vehicle_remote_control(
        account_id,
        session_id=req.session_id,
    )


def _require_remote_control_gates(
    st: Any,
    account: dict[str, Any],
    *,
    action_label: str,
    confirm_ack: bool,
) -> None:
    if not st.account_svc.is_remote_control_admin_enabled():
        raise ServiceError(
            403,
            "remote_control_disabled_by_admin",
            "管理员已在后台关闭全站远程车控功能，当前不可执行预约出行操作",
        )
    if (
        str(account.get("remote_control_disclaimer_version") or "").strip()
        != REMOTE_CONTROL_DISCLAIMER_VERSION
    ):
        raise ServiceError(
            403,
            "remote_control_disclaimer_required",
            "请先完成 50 秒远程车控风险免责声明阅读与同意",
        )
    if int(account.get("remote_control_enabled_by_user") or 0) != 1:
        raise ServiceError(
            403,
            "remote_control_disabled_by_user",
            "本账号远程车控开关处于关闭状态，请先开启后再操作",
        )
    if not confirm_ack:
        raise ServiceError(
            400,
            "remote_control_confirm_required",
            "执行预约出行设置或试跑前必须完成二次风险确认（confirm_ack=true）",
        )
    _ensure_active_lynkco_account(account, action_label=action_label)
    if not st.secrets_svc.get_status().get("has_gric_secret"):
        raise ServiceError(
            503,
            "gric_not_configured",
            "服务端尚未配置 gricSecret，无法调用 GRIC 预约出行与控车接口",
        )


@router.post("/vehicle/departure-plan")
async def save_departure_plan(
    req: DeparturePlanSaveRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """保存预约出行计划：优先尝试原车 setTravelPlan 接口，不可用时自动激活云端定时舒适控制冗余。"""
    st = request.app.state
    account_id = str(account["id"])
    _require_remote_control_gates(
        st,
        account,
        action_label="保存预约出行计划",
        confirm_ack=req.confirm_ack,
    )
    now_ts = float(now_shanghai(st.clock).timestamp())
    allowed_cd, cd_retry = st.limiter.check_and_hit(
        f"manual_cd:departure_save:{account_id}",
        limit=1,
        window_sec=3,
        now_ts=now_ts,
    )
    if not allowed_cd:
        raise ServiceError(
            429,
            "remote_control_rate_limited",
            f"操作过于频繁，请在 {cd_retry} 秒后再试",
            detail={
                "retry_after": cd_retry,
                "action": "departure_save",
                "cooldown_sec": 3,
                "server_now_ts": int(now_ts),
            },
        )
    return await st.executor.save_and_sync_departure_plan(account_id, req)


@router.post("/vehicle/departure-plan/run-now")
async def run_departure_plan_now(
    req: DeparturePlanRunNowRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """手动立即试跑一次当前保存的云端预约出行舒适准备组合。"""
    st = request.app.state
    account_id = str(account["id"])
    _require_remote_control_gates(
        st,
        account,
        action_label="试跑云端预约出行准备",
        confirm_ack=req.confirm_ack,
    )
    now_ts = float(now_shanghai(st.clock).timestamp())
    allowed_cd, cd_retry = st.limiter.check_and_hit(
        f"manual_cd:remote_control:{account_id}",
        limit=1,
        window_sec=_REMOTE_CONTROL_COOLDOWN_SEC,
        now_ts=now_ts,
    )
    if not allowed_cd:
        raise ServiceError(
            429,
            "remote_control_rate_limited",
            f"远程车控指令发送过于频繁，请在 {cd_retry} 秒后再试",
            detail={
                "retry_after": cd_retry,
                "action": "remote_control",
                "cooldown_sec": _REMOTE_CONTROL_COOLDOWN_SEC,
                "server_now_ts": int(now_ts),
            },
        )
    today_cst = today_shanghai_str(st.clock)
    allowed_daily, daily_retry = st.limiter.check_and_hit(
        f"manual_daily:remote_control:{today_cst}:{account_id}",
        limit=_REMOTE_CONTROL_DAILY_LIMIT,
        window_sec=86400,
        now_ts=now_ts,
    )
    if not allowed_daily:
        raise ServiceError(
            429,
            "remote_control_rate_limited",
            f"今日远程车控次数已达上限（{_REMOTE_CONTROL_DAILY_LIMIT} 次/天），请明日再试",
            detail={
                "retry_after": daily_retry,
                "action": "remote_control_daily",
                "daily_limit": _REMOTE_CONTROL_DAILY_LIMIT,
                "server_now_ts": int(now_ts),
            },
        )
    return await st.executor.run_vehicle_departure_plan(
        account_id,
        trigger_source="departure_manual",
    )


@router.post("/redeem-code")
def redeem_code(
    req: RedeemCodeRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """已登录用户兑换 20 位加密注册码进行套餐续费或顺延。"""
    st = request.app.state
    account_id = str(account["id"])
    now_ts = float(now_shanghai(st.clock).timestamp())
    allowed, retry_after = st.limiter.check_and_hit(
        f"redeem_code:{account_id}",
        limit=15,
        window_sec=3600,
        now_ts=now_ts,
    )
    if not allowed:
        raise ServiceError(
            429,
            "rate_limited",
            f"兑换操作过于频繁，请在 {retry_after} 秒后再试",
            detail={"retry_after": retry_after, "server_now_ts": int(now_ts)},
        )
    vault_priv_raw = get_user_vault_private_key(request, account)
    res = st.account_svc.redeem_renewal_code(
        account_id,
        req.code,
        vault_priv_raw=vault_priv_raw,
    )
    res["account"]["cooldowns"] = _build_cooldowns(st, account_id)
    return res


@router.post("/clear-today-lock")
def clear_today_lock(
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """清除今日完成防重锁与自动重试计时器。"""
    request.app.state.account_svc.clear_today_lock(str(account["id"]))
    return {"ok": True}


@router.get("/logs")
def list_logs(
    request: Request,
    limit: int = Query(default=30, ge=1, le=100),
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """返回最近 N 条脱敏运行日志。"""
    logs = request.app.state.account_svc.list_logs(str(account["id"]), limit=limit)
    return {"logs": logs}


@router.post("/export-migration")
def export_migration(
    req: PasswordConfirmRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """二次验密后导出用户自有迁移 JSON（绝不含服务端 system_secrets）。"""
    return request.app.state.account_svc.export_migration_json(str(account["id"]), req.password)


@router.delete("/me")
def destroy_me(
    req: PasswordConfirmRequest,
    request: Request,
    response: Response,
    account: dict[str, Any] = Depends(require_user_any_legal),
) -> dict[str, Any]:
    """二次验密后物理彻底销毁账号、日志与全部密文并清除会话 Cookie。"""
    st = request.app.state
    st.account_svc.destroy_account(str(account["id"]), req.password)
    clear_user_session_cookie(response, st)
    return {"ok": True, "destroyed": True}


@router.post("/webauthn/register/options")
def user_webauthn_register_options(
    request: Request,
    req: WebAuthnRegisterOptionsRequest | None = None,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """生成当前用户绑定通行密钥（Passkey）的挑战参数。"""
    if getattr(request.state, "auth_via_bearer", False):
        raise ServiceError(403, "browser_session_required", "通行密钥仅支持在浏览器登录态下管理")
    st = request.app.state
    rp_id, origin = resolve_webauthn_origin(request, st.config)
    account_id = str(account["id"])
    display_label = str(account.get("display_label") or account_id)
    return st.webauthn_svc.begin_registration(
        role="user",
        account_id=account_id,
        user_name=account_id,
        user_display_name=display_label,
        rp_id=rp_id,
        origin=origin,
    )


@router.post("/webauthn/register/verify")
def user_webauthn_register_verify(
    req: WebAuthnRegisterVerifyRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """校验并绑定当前用户的通行密钥。"""
    if getattr(request.state, "auth_via_bearer", False):
        raise ServiceError(403, "browser_session_required", "通行密钥仅支持在浏览器登录态下管理")
    st = request.app.state
    rp_id, origin = resolve_webauthn_origin(request, st.config)
    cred = st.webauthn_svc.verify_registration(
        challenge_id=req.challenge_id,
        role="user",
        account_id=str(account["id"]),
        credential=req.credential,
        label=req.label,
        rp_id=rp_id,
        origin=origin,
    )
    return {"ok": True, "credential": cred}


@router.get("/webauthn/credentials")
def user_webauthn_list_credentials(
    request: Request,
    account: dict[str, Any] = Depends(require_user_any_legal),
) -> dict[str, Any]:
    """列出当前用户已绑定的通行密钥（绝不返回公钥明文）。"""
    if getattr(request.state, "auth_via_bearer", False):
        raise ServiceError(403, "browser_session_required", "通行密钥仅支持在浏览器登录态下管理")
    creds = request.app.state.webauthn_svc.list_credentials(
        role="user",
        account_id=str(account["id"]),
    )
    return {"credentials": creds}


@router.delete("/webauthn/credentials/{credential_id}")
def user_webauthn_delete_credential(
    credential_id: str,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """移除当前用户指定的通行密钥。"""
    if getattr(request.state, "auth_via_bearer", False):
        raise ServiceError(403, "browser_session_required", "通行密钥仅支持在浏览器登录态下管理")
    deleted = request.app.state.webauthn_svc.delete_credential(
        role="user",
        account_id=str(account["id"]),
        credential_row_id=credential_id,
    )
    if not deleted:
        raise ServiceError(404, "webauthn_credential_not_found", "通行密钥不存在或已移除")
    return {"ok": True, "id": credential_id}


@router.post("/vehicle/charge/valley")
async def query_vehicle_valley_charge(
    request: Request,
    req: VehicleValleyChargeRequest | None = Body(default=None),
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """查询车辆所在地峰谷电价最优波谷充电时段（一键峰谷）。"""
    st = request.app.state
    account_id = str(account["id"])
    _ensure_active_lynkco_account(account, action_label="查询一键峰谷电价")
    if not st.secrets_svc.get_status().get("has_gric_secret"):
        raise ServiceError(
            503,
            "gric_not_configured",
            "服务端尚未配置 gricSecret，无法查询波谷充电时段",
        )
    body = req if req is not None else VehicleValleyChargeRequest()
    return await st.executor.run_vehicle_valley_charge(
        account_id,
        latitude=body.latitude,
        longitude=body.longitude,
        month=body.month,
        coord_type=body.coord_type,
    )


@router.post("/vehicle/charge/booking")
async def save_vehicle_booking_charge(
    req: VehicleBookingChargeRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """设置原车预约充电（v2 ZAZ 优先，自动降级 v1 setChargingPlan；复用车控门禁与 1s 非风险冷却）。"""
    st = request.app.state
    account_id = str(account["id"])
    _require_remote_control_gates(
        st,
        account,
        action_label="设置预约充电",
        confirm_ack=req.confirm_ack,
    )
    _ensure_active_lynkco_account(account, action_label="设置预约充电")
    if not st.secrets_svc.get_status().get("has_gric_secret"):
        raise ServiceError(
            503,
            "gric_not_configured",
            "服务端尚未配置 gricSecret，无法设置预约充电",
        )
    now_ts = float(now_shanghai(st.clock).timestamp())
    allowed_cd, cd_retry = st.limiter.check_and_hit(
        f"manual_cd:rc_normal:{account_id}",
        limit=1,
        window_sec=_RC_NORMAL_COOLDOWN_SEC,
        now_ts=now_ts,
    )
    if not allowed_cd:
        raise ServiceError(
            429,
            "remote_control_rate_limited",
            f"操作过于频繁，请在 {cd_retry} 秒后再试",
            detail={"retry_after": cd_retry, "cooldown_sec": _RC_NORMAL_COOLDOWN_SEC, "server_now_ts": int(now_ts)},
        )
    vault_priv_raw = get_user_vault_private_key(request, account)
    return await st.executor.run_vehicle_booking_charge(
        account_id,
        enabled=req.enabled,
        start_time=req.start_time,
        end_time=req.end_time,
        priority_to_soc=req.priority_to_soc,
        repeat=req.repeat,
        group_id=req.group_id,
        vault_priv_raw=vault_priv_raw,
    )


@router.post("/mobile-pair/create")
def create_user_mobile_pair(
    req: AccountMobilePairCreateRequest,
    request: Request,
    account: dict[str, Any] = Depends(require_user_latest_legal),
) -> dict[str, Any]:
    """
    用户前端生成「仅同步密钥（单机版使用 · CCPAIR1. / ccpair://v1）」二维码：
    - 公开模式（public）严禁携带站方 system_secrets（use_server_secrets=True 返回 403），仅允许用户自填；
    - 自部署模式（self_hosted）允许一键带入服务端已配置密钥并支持用户字段覆盖。
    """
    st = request.app.state
    allow_server_secrets = st.config.run_mode == "self_hosted"
    base_url = req.server_base_url or resolve_suggested_mobile_link_base_url(request, st)
    try:
        return st.mobile_pair_svc.create_user_pairing(
            req.mode,
            custom_secrets=req.secrets,
            raw_json=req.raw_json,
            use_server_secrets=req.use_server_secrets,
            allow_server_secrets=allow_server_secrets,
            include_gric_secret=req.include_gric_secret,
            include_app_secrets=req.include_app_secrets,
            server_base_url=base_url,
        )
    except PermissionError as exc:
        raise ServiceError(403, "server_secrets_export_forbidden", redact_text(str(exc))) from None
    except ValueError as exc:
        raise ServiceError(400, "invalid_mobile_pair_request", redact_text(str(exc))) from None
