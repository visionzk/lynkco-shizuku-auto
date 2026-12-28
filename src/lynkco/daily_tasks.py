# -*- coding: utf-8 -*-
"""
领克 App 每日任务顶层编排入口：
- `python -m src.lynkco.daily_tasks`             执行每日签到 + 分享 + 状态对比 + 通知推送
- `python -m src.lynkco.daily_tasks --dry-run`   离线全量配置、状态机、通知与签名请求预览（严禁发起网络请求）
- `python -m src.lynkco.daily_tasks --status-only` 仅校验续期与查询当前签到/Co客积分/能量体状态（不执行写操作）
"""
from __future__ import annotations

import argparse
from datetime import date, datetime, timedelta, timezone
import json
from pathlib import Path
import sys
import time
from typing import Any, Callable, Mapping

from loguru import logger
import requests

from .common import (
    BASE_URL,
    DEFAULT_ENV_FILE,
    build_ios_security_info,
    build_ios_signature,
    build_native_app_headers,
    env_bool_str,
    env_value,
    get_energy_delay,
    get_log_dir,
    get_retries,
    get_secret,
    get_state_file,
    get_timeout,
    inspect_secrets_status,
    load_project_env,
    mask_sensitive,
    resolve_credentials,
    setup_logging,
)
from .login import load_token
from .notify import (
    build_markdown_report,
    get_configured_notify_channels,
    send_notifications,
)
from .share import EP_GET_SHARE_CODE, LynkCoShareClient, daily_share_complete
from .sign import EP_SIGN_DAY_INFO, EP_SIGN_UPGRADE, LynkCoSignClient

_SHANGHAI_TZ = timezone(timedelta(hours=8))


def day_sign_status(day_info: Mapping[str, Any]) -> int | None:
    """Return only an explicit status. A missing day record does not authorize a second sign."""
    if not isinstance(day_info, Mapping) or day_info.get("success") is False:
        return None
    if str(day_info.get("code", "")).strip().lower() not in ("", "success", "200", "0"):
        return None
    data = day_info.get("data")
    status = str(data.get("signStatus")).strip() if isinstance(data, Mapping) else ""
    return int(status) if status in ("0", "1") else None


def get_my_energy(client: LynkCoSignClient) -> dict[str, Any]:
    """查询当前账号 Co客积分（/app/energy/myEnergy）。"""
    return client.get_my_energy()


def _read_after_report(read: Callable[[], dict[str, Any]]) -> dict[str, Any]:
    # A failed follow-up GET must not trigger a retry of the entire workflow.
    try:
        return read()
    except (requests.RequestException, RuntimeError, ValueError) as exc:
        logger.warning("分享后查询未成功，异常类型 {}", type(exc).__name__)
        return {}


def _settle_share(client: LynkCoSignClient, result: dict[str, Any], today: date) -> bool | None:
    """Recheck a lagging daily mission without replaying either task."""
    if result["share_result"].get("task_completed") is True:
        return True
    if datetime.now(_SHANGHAI_TZ).date() != today:
        return None
    readers = {
        "tasks_after": client.get_task_list,
        "growth_after": client.get_growth,
        "energy_after": client.get_my_energy,
    }
    completed = daily_share_complete(*(result[key] for key in readers))
    if result["share_result"].get("state") not in {"reported", "unconfirmed"}:
        return completed

    for pause in (1.5, 3.0):
        if completed is not False:
            break
        time.sleep(pause)
        if datetime.now(_SHANGHAI_TZ).date() != today:
            break
        updates: dict[str, Any] = {}
        for key, read in readers.items():
            if daily_share_complete(result[key]) is not False:
                continue
            latest = _read_after_report(read)
            if daily_share_complete(latest) is not None:
                updates[key] = latest
        if datetime.now(_SHANGHAI_TZ).date() != today:
            break
        result.update(updates)
        completed = daily_share_complete(*(result[key] for key in readers))
    if completed is True and daily_share_complete(result["energy_after"]) is None:
        latest = _read_after_report(client.get_my_energy)
        if (datetime.now(_SHANGHAI_TZ).date() == today
                and isinstance(latest, Mapping) and isinstance(latest.get("data"), Mapping)
                and latest["data"].get("point") is not None and latest.get("success") is not False
                and str(latest.get("code", "")).strip().lower() in ("", "200", "success", "0")):
            result["energy_after"] = latest
            completed = daily_share_complete(*(result[key] for key in readers))
    return completed


def run_daily_tasks(
    token: str,
    *,
    do_share: bool = True,
    session: requests.Session | None = None,
    device_id: str | None = None,
    secrets: Mapping[str, str] | None = None,
    energy_delay: float | None = None,
) -> dict[str, Any]:
    """编排执行『查 Co客积分与能量体 -> 查签到状态 -> 签到 -> 分享 -> 延迟后复查』完整流程。"""
    today = datetime.now(_SHANGHAI_TZ).date()
    result: dict[str, Any] = {}
    sign_client = LynkCoSignClient(
        token, session=session, device_id=device_id, secrets=secrets
    )

    result["energy_before"] = get_my_energy(sign_client)
    result["growth_before"] = sign_client.get_growth()

    day_info = sign_client.get_sign_day_info()
    result["day_info"] = day_info

    sign_status = day_sign_status(day_info)
    already_signed = sign_status == 1
    result["already_signed"] = already_signed

    if sign_status is None:
        result["sign_result"] = {"success": False, "code": "status_unknown",
                                 "message": "签到状态待核对，本次未提交签到"}
        result["share_result"] = {
            "ok": False, "state": "skipped", "retryable": False,
            "detail": {"message": "未查到当天签到状态，本次未发起分享", "stage": "precheck"},
        } if do_share else None
        return result
    if already_signed:
        result["sign_result"] = None
    else:
        result["sign_result"] = sign_client.do_sign()

    result["continue_info"] = sign_client.get_continue_days()
    result["tasks_before"] = sign_client.get_task_list()

    if do_share and datetime.now(_SHANGHAI_TZ).date() != today:
        result["share_result"] = {
            "ok": False, "state": "skipped", "retryable": False,
            "detail": {"message": "已跨日，未发起分享", "stage": "precheck"},
        }
    elif do_share and daily_share_complete(
        result["tasks_before"], result["energy_before"], result["growth_before"]
    ) is True:
        result["share_result"] = {
            "ok": True, "state": "completed", "task_completed": True, "retryable": False,
            "detail": {"message": "分享热爱已完成，跳过重复提交", "stage": "precheck"},
        }
    elif do_share:
        share_client = LynkCoShareClient(
            token, session=session, device_id=device_id, secrets=secrets
        )
        try:
            result["share_result"] = share_client.do_share()
        except Exception as exc:
            logger.warning("分享任务异常，异常类型 {}", type(exc).__name__)
            result["share_result"] = {
                "ok": False, "state": "unconfirmed", "retryable": False,
                "detail": {"message": "分享结果暂未确认，请在领克 App 核对"},
            }
    else:
        result["share_result"] = None

    delay = get_energy_delay() if energy_delay is None else float(energy_delay)
    if delay > 0 and (
        not already_signed or (do_share and (result.get("share_result") or {}).get("ok"))
    ):
        time.sleep(delay)

    share_result = result.get("share_result")
    if share_result and share_result.get("state") in {"reported", "unconfirmed"}:
        result["energy_after"] = _read_after_report(sign_client.get_my_energy)
        result["growth_after"] = _read_after_report(sign_client.get_growth)
        result["tasks_after"] = _read_after_report(sign_client.get_task_list)
    else:
        result["energy_after"] = get_my_energy(sign_client)
        result["growth_after"] = sign_client.get_growth()
        result["tasks_after"] = sign_client.get_task_list()
    if share_result is not None:
        completed = _settle_share(sign_client, result, today)
        if completed is not None:
            share_result["task_completed"] = completed
        detail = share_result.setdefault("detail", {})
        if completed is True:
            share_result.update(ok=True, state="completed", retryable=False)
            detail["message"] = "领克任务中心已确认分享热爱完成"
        elif completed is False and share_result.get("ok"):
            share_result.update(ok=False, state="incomplete", retryable=False)
            detail["message"] = "分享已上报，任务仍未完成，请核对当天的浏览和奖励"
    return result


def run_status_only(
    token: str | None = None,
    *,
    session: requests.Session | None = None,
    state_path: Path | str | None = None,
    device_id: str | None = None,
    secrets: Mapping[str, str] | None = None,
) -> dict[str, Any]:
    """
    只读状态查验模式：仅校验凭据续期并查询当前签到状态、Co客积分、能量体与签到任务进度，
    绝不执行签到、分享写操作或推送通知。
    """
    active_token = token or load_token(session=session, state_path=state_path)
    sign_client = LynkCoSignClient(
        active_token, session=session, device_id=device_id, secrets=secrets
    )

    energy = get_my_energy(sign_client)
    day_info = sign_client.get_sign_day_info()
    continue_info = sign_client.get_continue_days()
    growth = sign_client.get_growth()
    tasks = sign_client.get_task_list()

    status_result = {
        "mode": "status_only",
        "already_signed": day_sign_status(day_info) == 1,
        "energy": energy,
        "day_info": day_info,
        "continue_info": continue_info,
        "growth": growth,
        "tasks": tasks,
        "share_task_completed": daily_share_complete(tasks, energy, growth),
    }
    logger.info(
        "只读状态查验完成: {}",
        json.dumps(mask_sensitive(status_result), ensure_ascii=False),
    )
    return status_result


def run_dry_run(
    *,
    env_file: Path | str | None = None,
    state_path: Path | str | None = None,
) -> dict[str, Any]:
    """
    离线 Dry-run 校验：完整检查 `.env`、状态文件路径与凭据优先级状态机、签名密钥就绪度、
    通知渠道开关，并本地构造脱敏后的签名请求头预览（严禁发起任何网络请求）。
    """
    resolved_env_file = Path(env_file) if env_file is not None else DEFAULT_ENV_FILE
    resolved_state_file = Path(state_path) if state_path is not None else get_state_file()

    creds = resolve_credentials(state_path=resolved_state_file, persist=False)
    secrets_status = inspect_secrets_status()
    notify_status = get_configured_notify_channels()

    has_refresh_pair = bool(creds.get("refreshToken") and creds.get("deviceId"))
    has_static_token = bool(creds.get("token"))
    has_sign_secrets = (
        secrets_status["NATIVE_APP_KEY"]["configured"]
        and secrets_status["NATIVE_APP_SECRET"]["configured"]
    )

    missing_required: list[str] = []
    if not (has_refresh_pair or has_static_token):
        missing_required.append("LYNKCO_REFRESH_TOKEN + LYNKCO_DEVICE_ID (或 LYNKCO_TOKEN)")
    if not secrets_status["NATIVE_APP_KEY"]["configured"]:
        missing_required.append("LYNKCO_NATIVE_APP_KEY (或 LYNKCO_APP_SECRETS.nativeAppKey)")
    if not secrets_status["NATIVE_APP_SECRET"]["configured"]:
        missing_required.append("LYNKCO_NATIVE_APP_SECRET (或 LYNKCO_APP_SECRETS.nativeAppSecret)")
    if has_refresh_pair and not secrets_status["NATIVE_APP_CODE"]["configured"]:
        missing_required.append("LYNKCO_NATIVE_APP_CODE (推荐，用于 refreshToken 方案一)")

    # 本地构造签名请求预览（未配置密钥时采用离线占位符验证签名链路，零外网调用）
    if has_sign_secrets:
        preview_mode = "configured_secrets"
        preview_key = get_secret("NATIVE_APP_KEY")
        preview_secret = get_secret("NATIVE_APP_SECRET")
    else:
        preview_mode = "placeholder_secrets"
        preview_key = "DRY_RUN_APP_KEY"
        preview_secret = "DRY_RUN_APP_SECRET"

    preview_token = "bearerDRY_RUN_TOKEN_PLACEHOLDER"
    preview_device_id = creds.get("deviceId") or "dry_run_device_id"

    def _build_preview(method: str, path: str, body: bytes | None = None) -> dict[str, Any]:
        sig_headers = build_ios_signature(
            method,
            path,
            token=preview_token,
            body=body,
            app_key=preview_key,
            app_secret=preview_secret,
        )
        full_headers = {
            **sig_headers,
            "ca_version": "1",
            "x-requiretoken": "false",
            **build_native_app_headers(device_id=preview_device_id, token=preview_token),
        }
        return {
            "method": method,
            "url": BASE_URL + path,
            "hasContentMd5": "content-md5" in sig_headers,
            "signatureGenerated": bool(sig_headers.get("x-ca-signature")),
            "headers": mask_sensitive(full_headers),
        }

    request_previews = [
        _build_preview("GET", EP_SIGN_DAY_INFO),
        _build_preview("POST", EP_SIGN_UPGRADE, body=b"{}"),
        _build_preview("GET", EP_GET_SHARE_CODE),
    ]

    security_info_preview = json.loads(build_ios_security_info(device_id=preview_device_id))

    report = {
        "mode": "dry_run",
        "networkCalls": 0,
        "readyForLiveRun": len(missing_required) == 0,
        "missingRequired": missing_required,
        "paths": {
            "envFile": str(resolved_env_file),
            "envFileExists": resolved_env_file.is_file(),
            "stateFile": str(resolved_state_file),
            "stateFileExists": resolved_state_file.is_file(),
            "logDir": str(get_log_dir()),
        },
        "credentials": {
            "decision": creds["decision"],
            "envRefreshTokenUpdated": creds["envRefreshTokenUpdated"],
            "hasRefreshToken": bool(creds.get("refreshToken")),
            "hasDeviceId": bool(creds.get("deviceId")),
            "hasStaticOrCachedToken": bool(creds.get("token")),
            "tokenExpireAt": creds.get("tokenExpireAt"),
        },
        "secrets": secrets_status,
        "notifyChannels": notify_status,
        "runtime": {
            "timeout": get_timeout(),
            "retries": get_retries(),
            "energyDelay": get_energy_delay(),
            "isUsingVpn": env_bool_str("LYNKCO_IS_USING_VPN", default=False),
            "isSetProxy": env_bool_str("LYNKCO_IS_SET_PROXY", default=False),
        },
        "securityInfoPreview": {
            "isUsingVpn": security_info_preview["isUsingVpn"],
            "isSetProxy": security_info_preview["isSetProxy"],
            "appVersion": security_info_preview["appVersion"],
        },
        "signaturePreviewMode": preview_mode,
        "requestPreviews": request_previews,
    }

    logger.info("Dry-run 离线检查完成（networkCalls=0，readyForLiveRun={}）", report["readyForLiveRun"])
    if missing_required:
        logger.warning("实跑前尚缺以下配置项: {}", ", ".join(missing_required))
    logger.info(
        "Dry-run 摘要:\n{}",
        json.dumps(mask_sensitive(report), ensure_ascii=False, indent=2),
    )
    return report


def run_and_notify(
    *,
    do_share: bool = True,
    do_notify: bool = True,
    session: requests.Session | None = None,
    state_path: Path | str | None = None,
) -> dict[str, Any]:
    """完整生产入口：加载/续期 token -> 执行每日任务 -> 组装报告 -> 按配置推送。"""
    token = load_token(session=session, state_path=state_path)

    logger.info("开始执行每日任务（do_share={}）...", do_share)
    result = run_daily_tasks(token, do_share=do_share, session=session)
    logger.info("任务执行结果: {}", json.dumps(mask_sensitive(result), ensure_ascii=False))

    markdown_body = build_markdown_report(result)
    logger.info("推送正文预览:\n{}", markdown_body)

    if do_notify:
        icon = env_value("LYNKCO_BARK_ICON") or None
        try:
            notify_result = send_notifications(
                title="领克App · 每日任务",
                markdown_body=markdown_body,
                icon=icon,
                session=session,
            )
        except Exception as exc:
            logger.warning("通知推送异常（不影响任务结果）: {}", exc)
            notify_result = {"skipped": True, "error": str(exc)}
    else:
        notify_result = {"skipped": True}

    logger.info("通知推送结果: {}", json.dumps(mask_sensitive(notify_result), ensure_ascii=False))
    result["notify_result"] = notify_result
    return result


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="python -m src.lynkco.daily_tasks",
        description="领克 App 每日签到与分享任务编排入口",
    )
    mode_group = parser.add_mutually_exclusive_group()
    mode_group.add_argument(
        "--dry-run",
        action="store_true",
        help="离线校验配置、状态机、通知渠道与签名请求预览（严禁发起任何真实网络请求）",
    )
    mode_group.add_argument(
        "--status-only",
        action="store_true",
        help="仅校验凭据续期与查询当前签到/Co客积分/能量体状态，不执行签到与分享写操作",
    )
    parser.add_argument(
        "--strict",
        action="store_true",
        help="与 --dry-run 配合使用：存在未配置必填项时返回非零退出码",
    )
    parser.add_argument("--no-share", action="store_true", help="跳过分享任务")
    parser.add_argument("--no-notify", action="store_true", help="跳过消息推送")
    parser.add_argument("--no-file-log", action="store_true", help="仅输出控制台日志，不写文件")
    return parser


def main(argv: list[str] | None = None) -> int:
    load_project_env()
    parser = build_parser()
    args = parser.parse_args(argv)
    setup_logging(enable_file=not args.no_file_log)

    try:
        if args.dry_run:
            report = run_dry_run()
            if args.strict and not report["readyForLiveRun"]:
                return 2
            return 0
        if args.status_only:
            run_status_only()
            return 0
        run_and_notify(do_share=not args.no_share, do_notify=not args.no_notify)
        return 0
    except RuntimeError as exc:
        logger.error("执行终止: {}", exc)
        return 1
    except Exception as exc:
        logger.exception("未捕获异常: {}", exc)
        return 1


if __name__ == "__main__":
    sys.exit(main())
