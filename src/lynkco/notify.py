# -*- coding: utf-8 -*-
"""
多渠道通知模块：保留 Bark、飞书、钉钉、企业微信 4 个渠道，显式禁用桌面代理继承，
单个渠道推送失败不影响主任务结果。
Bark 默认使用 GET 模式对齐 `https://api.day.app/<key>/<title>/<body>?group=...&ttl=...`，
并支持通过 `LYNKCO_BARK_METHOD=post` 切换为 JSON POST 模式。
"""
from __future__ import annotations

from email.message import EmailMessage
import ipaddress
import re
import smtplib
import socket
import ssl
from typing import Any, Callable, Mapping
from urllib.parse import quote

from loguru import logger
import requests

from .share import SHARE_RULE

from .common import env_value, redact_text, register_secret_value

BARK_DEFAULT_BASE = "https://api.day.app"
BARK_DEFAULT_GROUP = "example"
BARK_DEFAULT_TTL = 600
BARK_DEFAULT_METHOD = "get"
BARK_CONNECT_TIMEOUT = 5
BARK_READ_TIMEOUT = 15

EMAIL_SMTP_TIMEOUT = 15
EMAIL_MAX_RECIPIENTS = 5
EMAIL_SMTP_PRESETS: dict[str, dict[str, Any]] = {
    "qq": {
        "host": "smtp.qq.com",
        "port": 465,
        "security": "ssl",
        "label": "QQ 邮箱",
    },
    "outlook": {
        "host": "smtp-mail.outlook.com",
        "port": 587,
        "security": "starttls",
        "label": "Outlook / Hotmail",
    },
    "custom": {
        "host": "",
        "port": 465,
        "security": "ssl",
        "label": "自定义 SMTP",
    },
}

_EMAIL_VALID_SECURITIES = ("ssl", "starttls", "none")
_EMAIL_DEFAULT_PORTS = {"ssl": 465, "starttls": 587, "none": 25}
_EMAIL_CGNAT_NETWORK = ipaddress.ip_network("100.64.0.0/10")
_EMAIL_METADATA_HOSTNAMES = frozenset(
    {
        "169.254.169.254",
        "metadata.google.internal",
        "metadata.goog",
        "metadata",
        "instance-data",
        "100.100.100.200",
        "fd00:ec2::254",
    }
)
_EMAIL_PUBLIC_BLOCKED_HOSTNAMES = frozenset(
    {
        "localhost",
        "local",
        "internal",
        "localdomain",
    }
)
_EMAIL_PUBLIC_BLOCKED_SUFFIXES = (
    ".localhost",
    ".local",
    ".internal",
    ".localdomain",
    ".metadata.google.internal",
)
_EMAIL_ADDR_RE = re.compile(
    r"^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]{1,64}@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$"
)
_EMAIL_SPLIT_RE = re.compile(r"[,;\s]+")

_NOTIFY_ENV_SPECS: dict[str, tuple[str, ...]] = {
    "bark": ("LYNKCO_BARK_KEY",),
    "feishu": ("LYNKCO_FEISHU_WEBHOOK", "PUSH_FEI_SHU_WEBHOOK"),
    "dingtalk": ("LYNKCO_DINGTALK_WEBHOOK", "PUSH_DING_TALK_WEBHOOK"),
    "wecom": ("LYNKCO_WECOM_WEBHOOK", "PUSH_WE_COM_WEBHOOK"),
}


def _notify_value(env_names: tuple[str, ...]) -> str:
    for env_name in env_names:
        val = env_value(env_name)
        if val:
            register_secret_value(val)
            return val
    return ""


def _resolve_bark_group(group: str | None) -> str:
    if isinstance(group, str) and group.strip():
        return group.strip()
    return env_value("LYNKCO_BARK_GROUP", BARK_DEFAULT_GROUP)


def _resolve_bark_ttl(ttl: int | str | None) -> int | None:
    raw = ttl if ttl is not None else env_value("LYNKCO_BARK_TTL")
    if raw in (None, ""):
        return BARK_DEFAULT_TTL
    raw_str = str(raw).strip().lower()
    if raw_str in ("0", "none", "off", "false"):
        return None
    try:
        parsed = int(raw_str)
        return parsed if parsed > 0 else None
    except ValueError:
        logger.warning("LYNKCO_BARK_TTL 配置值非法（{}），已回退默认值 {}", raw, BARK_DEFAULT_TTL)
        return BARK_DEFAULT_TTL


def _resolve_bark_method(method: str | None) -> str:
    raw = (method or env_value("LYNKCO_BARK_METHOD", BARK_DEFAULT_METHOD)).strip().lower()
    return "post" if raw == "post" else "get"


def get_configured_notify_channels() -> dict[str, bool]:
    """返回 4 个推送渠道的配置就绪状态（绝不返回明文 Key/Webhook）。"""
    return {
        channel: bool(_notify_value(env_names))
        for channel, env_names in _NOTIFY_ENV_SPECS.items()
    }


def _get_json(
    url: str,
    *,
    params: dict[str, Any] | None = None,
    session: requests.Session | None = None,
) -> dict[str, Any]:
    created_session = session is None
    sess = session if session is not None else requests.Session()
    try:
        sess.trust_env = False
        response = sess.get(
            url,
            params=params,
            timeout=(BARK_CONNECT_TIMEOUT, BARK_READ_TIMEOUT),
            allow_redirects=False,
        )
        if isinstance(response.status_code, int) and 300 <= response.status_code < 400:
            raise RuntimeError(f"通知请求遭遇重定向拦截（HTTP {response.status_code}）")
        response.raise_for_status()
        try:
            return response.json()
        except ValueError:
            return {"status_code": response.status_code}
    finally:
        if created_session:
            sess.close()


def _post_json(
    url: str,
    payload: dict[str, Any],
    *,
    params: dict[str, Any] | None = None,
    session: requests.Session | None = None,
) -> dict[str, Any]:
    created_session = session is None
    sess = session if session is not None else requests.Session()
    try:
        sess.trust_env = False
        response = sess.post(
            url,
            params=params,
            json=payload,
            headers={"Content-Type": "application/json; charset=utf-8"},
            timeout=(BARK_CONNECT_TIMEOUT, BARK_READ_TIMEOUT),
            allow_redirects=False,
        )
        if isinstance(response.status_code, int) and 300 <= response.status_code < 400:
            raise RuntimeError(f"通知请求遭遇重定向拦截（HTTP {response.status_code}）")
        response.raise_for_status()
        try:
            return response.json()
        except ValueError:
            return {"status_code": response.status_code}
    finally:
        if created_session:
            sess.close()


_TASK_TOTAL_DAYS_RE = re.compile(r"(\d+)\s*天")


def format_task_progress(name: str, process: str) -> tuple[str, bool]:
    """
    解析并格式化领克签到任务进度：
    - `getTaskList` 的 `taskProcess` 为「距离完成还差的天数」（0 表示已完成）；
    - 同时兼容形如 `X/Y` 的分数格式（如单元测试或扩展任务）。
    返回 `(可读进度文案, 是否已完成)`。
    """
    proc = str(process or "").strip()
    if not proc or proc == "?":
        return "未知", False
    if proc in ("已完成", "去完成", "未完成"):
        return ("已完成", True) if proc == "已完成" else ("未完成", False)
    if str(name).strip() in {"分享热爱", "每日分享", "每日分享文章", "每日文章分享"}:
        counts = re.fullmatch(r"([0-9]{1,3})\s*/\s*([0-9]{1,3})次?", proc)
        if not counts or int(counts[2]) == 0:
            return "待核对", False
        return proc, int(counts[1]) >= int(counts[2])
    if "/" in proc:
        left, right = [part.strip() for part in proc.split("/", 1)]
        done = bool(left and right and left == right and right != "0")
        return proc, done
    if re.fullmatch(r"\d+", proc):
        remaining = int(proc)
        if remaining == 0:
            return "已完成", True
        match = _TASK_TOTAL_DAYS_RE.search(str(name or ""))
        if match:
            total = int(match.group(1))
            if 0 < remaining <= total:
                completed = total - remaining
                return f"{completed}/{total} 天（还差 {remaining} 天）", False
        return f"还差 {remaining} 天", False
    return proc, False


def _extract_point(energy_resp: dict[str, Any]) -> str:
    """从 /app/energy/myEnergy 响应中提取 Co客积分（data.point）。"""
    raw = (energy_resp.get("data") or {}).get("point")
    return "?" if raw in (None, "") else str(raw)


def _extract_growth(growth_resp: dict[str, Any]) -> tuple[str, str]:
    """从 /app/energy/my/growth 响应中提取能量体等级（name）与能量体数值（growth）。"""
    data = growth_resp.get("data") or {}
    level = data.get("accountLevelVo") or data
    raw_name = level.get("name")
    raw_growth = level.get("growth")
    return (
        "?" if raw_name in (None, "") else str(raw_name),
        "?" if raw_growth in (None, "") else str(raw_growth),
    )


def _extract_tasks(tasks_resp: dict[str, Any]) -> list[dict[str, str]]:
    raw_tasks = tasks_resp.get("data") or []
    if not isinstance(raw_tasks, list):
        return []
    tasks: list[dict[str, str]] = []
    for task in raw_tasks:
        if not isinstance(task, dict):
            continue
        rewards = task.get("rewardContent") or []
        reward = (
            ", ".join(str(item) for item in rewards)
            if isinstance(rewards, list)
            else str(rewards)
        )
        raw_proc = task.get("taskProcess")
        if raw_proc in (None, ""):
            raw_proc = task.get("statusText") or task.get("buttonText") or task.get("taskStatusName")
        proc_str = "?" if raw_proc in (None, "") else str(raw_proc)
        tasks.append(
            {
                "name": str(task.get("taskName") or "?"),
                "process": proc_str,
                "reward": reward or "无奖励字段",
            }
        )
    return tasks


def _format_numeric_delta(before: str, after: str) -> str:
    try:
        delta = int(after) - int(before)
        if delta > 0:
            return f"（+{delta}）"
        if delta < 0:
            return f"（{delta}）"
        return "（无变化）"
    except (ValueError, TypeError):
        return ""


def build_markdown_report(result: dict[str, Any]) -> str:
    """将每日任务结果组装为统一 Markdown 推送正文（术语对齐领克官方 App：Co客积分 / 能量体 / 补签卡）。"""
    lines: list[str] = []

    if result.get("already_signed"):
        lines.append("### 签到")
        lines.append("- 今日已签到，无需重复签到")
    else:
        sign_result = result.get("sign_result") or {}
        sign_ok = sign_result.get("success") is not False and (
            sign_result.get("success") is True or str(sign_result.get("code")).lower() in {"success", "200", "0"}
        )
        sign_data = sign_result.get("data") if isinstance(sign_result.get("data"), Mapping) else {}
        if sign_result.get("code") == "status_unknown":
            lines.append("### 签到状态待核对")
            lines.append("- 本次未提交签到")
        elif sign_ok:
            lines.append("### 签到成功")
            reward_parts: list[str] = []
            reward_energy = sign_data.get("rewardEnergyNumber")
            reward_points = sign_data.get("rewardPointNumber")
            reward_card = sign_data.get("rewardSignCardNumber")
            if reward_energy not in (None, "", 0, "0"):
                reward_parts.append(f"能量体 +{reward_energy}")
            if reward_points not in (None, "", 0, "0"):
                reward_parts.append(f"Co客积分 +{reward_points}")
            if reward_card not in (None, "", 0, "0"):
                reward_parts.append(f"补签卡 +{reward_card} 张")
            if reward_parts:
                lines.append(f"- 本次签到奖励：**{'、'.join(reward_parts)}**")
        else:
            lines.append("### 签到失败")
            lines.append(f"- {sign_result.get('message', '未知错误')}")

    continue_data = (result.get("continue_info") or {}).get("data") or {}
    continue_days = continue_data.get("continueDays")
    sign_card = continue_data.get("signCardNumber")
    if continue_days is not None:
        lines.append(f"- 连续签到：**{continue_days} 天**")
    if sign_card is not None:
        lines.append(f"- 补签卡剩余：**{sign_card} 张**")

    share_result = result.get("share_result")
    if share_result is not None:
        lines.append("\n### 分享任务")
        detail = share_result.get("detail") or {}
        state = share_result.get("state")
        if state == "completed":
            lines.append("- 分享热爱已完成")
        elif state == "reported":
            lines.append("- 已上报，浏览及奖励待核对")
        elif state in {"verification_required", "response_invalid", "unconfirmed", "incomplete", "skipped"}:
            lines.append(f"- {detail.get('message') or '请在领克 App 核对分享进度'}")
        elif share_result.get("ok"):
            lines.append("- 状态：**上报成功**")
        else:
            lines.append(f"- 状态：**失败**（{detail.get('message', '详情见日志')}）")
        if share_result.get("articleTitle"):
            lines.append(f"- 分享文章：{share_result['articleTitle']}")
        if state and state != "completed":
            lines.append(f"- {SHARE_RULE}")

    point_before = _extract_point(result.get("energy_before") or {})
    point_after = _extract_point(result.get("energy_after") or {})
    lines.append("\n### Co客积分变化")
    point_delta_str = _format_numeric_delta(point_before, point_after)
    lines.append(f"- {point_before} -> **{point_after}** {point_delta_str}".rstrip())

    level_before, energy_before = _extract_growth(result.get("growth_before") or {})
    level_after, energy_after = _extract_growth(result.get("growth_after") or {})
    lines.append("\n### 能量体与等级")
    energy_delta_str = _format_numeric_delta(energy_before, energy_after)
    lines.append(f"- 能量体：{energy_before} -> **{energy_after}** {energy_delta_str}".rstrip())
    if level_before != "?" and level_after != "?" and level_before != level_after:
        lines.append(f"- 能量体等级：{level_before} -> **{level_after}**")
    else:
        shown_level = level_after if level_after != "?" else level_before
        lines.append(f"- 能量体等级：**{shown_level}**")

    tasks = _extract_tasks(result.get("tasks_after") or result.get("tasks_before") or {})
    if tasks:
        lines.append("\n### 签到任务进度")
        for task in tasks:
            proc_display, _ = format_task_progress(task["name"], task["process"])
            lines.append(f"- {task['name']}：`{proc_display}`（{task['reward']}）")

    return "\n".join(lines)


def send_bark_notification(
    title: str,
    markdown_body: str,
    group: str | None = None,
    icon: str | None = None,
    level: str = "active",
    bark_key: str | None = None,
    open_url: str | None = None,
    *,
    ttl: int | str | None = None,
    method: str | None = None,
    base_url: str | None = None,
    session: requests.Session | None = None,
) -> dict[str, Any]:
    """
    发送 Bark 推送通知：
    - 默认 `GET` 模式：`https://api.day.app/<key>/<quote(title)>/<quote(body)>?group=...&ttl=...`
    - 可选 `POST` 模式（`LYNKCO_BARK_METHOD=post`）：`POST https://api.day.app/<key>` 携带 JSON 体与 `group`/`ttl`。
    """
    key = bark_key or _notify_value(_NOTIFY_ENV_SPECS["bark"])
    if not key:
        return {"skipped": True}
    register_secret_value(key)

    resolved_group = _resolve_bark_group(group)
    resolved_ttl = _resolve_bark_ttl(ttl)
    resolved_method = _resolve_bark_method(method)
    resolved_base = (
        base_url.strip() if isinstance(base_url, str) and base_url.strip() else BARK_DEFAULT_BASE
    ).rstrip("/")
    encoded_key = quote(str(key), safe="")

    if resolved_method == "get":
        encoded_title = quote(str(title), safe="")
        encoded_body = quote(str(markdown_body), safe="")
        url = f"{resolved_base}/{encoded_key}/{encoded_title}/{encoded_body}"
        params: dict[str, Any] = {"group": resolved_group}
        if resolved_ttl is not None:
            params["ttl"] = str(resolved_ttl)
        if icon:
            params["icon"] = icon
        if open_url:
            params["url"] = open_url
        if level and level != "active":
            params["level"] = level
        return _get_json(url, params=params, session=session)

    url = f"{resolved_base}/{encoded_key}"
    payload: dict[str, Any] = {
        "title": title,
        "markdown": markdown_body,
        "group": resolved_group,
        "level": level,
    }
    if resolved_ttl is not None:
        payload["ttl"] = resolved_ttl
    if icon:
        payload["icon"] = icon
    if open_url:
        payload["url"] = open_url
    return _post_json(url, payload, session=session)


def send_wecom_notification(
    title: str,
    markdown_body: str,
    webhook: str | None = None,
    open_url: str | None = None,
    *,
    session: requests.Session | None = None,
) -> dict[str, Any]:
    url = webhook or _notify_value(_NOTIFY_ENV_SPECS["wecom"])
    if not url:
        return {"skipped": True}
    register_secret_value(url)
    body = f"# {title}\n\n{markdown_body}"
    if open_url:
        body += f"\n\n[打开详情]({open_url})"
    return _post_json(url, {"msgtype": "markdown", "markdown": {"content": body}}, session=session)


def send_dingtalk_notification(
    title: str,
    markdown_body: str,
    webhook: str | None = None,
    open_url: str | None = None,
    *,
    session: requests.Session | None = None,
) -> dict[str, Any]:
    url = webhook or _notify_value(_NOTIFY_ENV_SPECS["dingtalk"])
    if not url:
        return {"skipped": True}
    register_secret_value(url)
    body = f"# {title}\n\n{markdown_body}"
    if open_url:
        body += f"\n\n[打开详情]({open_url})"
    return _post_json(
        url,
        {"msgtype": "markdown", "markdown": {"title": title, "text": body}},
        session=session,
    )


def send_feishu_notification(
    title: str,
    markdown_body: str,
    webhook: str | None = None,
    open_url: str | None = None,
    *,
    session: requests.Session | None = None,
) -> dict[str, Any]:
    url = webhook or _notify_value(_NOTIFY_ENV_SPECS["feishu"])
    if not url:
        return {"skipped": True}
    register_secret_value(url)
    body = markdown_body
    if open_url:
        body += f"\n\n打开详情：{open_url}"
    payload = {
        "msg_type": "post",
        "content": {
            "post": {
                "zh_cn": {
                    "title": title,
                    "content": [[{"tag": "text", "text": body}]],
                }
            }
        },
    }
    return _post_json(url, payload, session=session)


def _dispatch_channels(
    senders: Mapping[str, Callable[[], dict[str, Any]]],
    *,
    extra_secrets: tuple[str, ...] = (),
) -> dict[str, dict[str, Any]]:
    results: dict[str, dict[str, Any]] = {}
    for channel, sender in senders.items():
        try:
            results[channel] = sender()
        except Exception as exc:
            safe_err = redact_text(str(exc), extra_secrets=extra_secrets)
            logger.warning("{} 推送失败（不影响任务结果）: {}", channel, safe_err)
            results[channel] = {"skipped": True, "error": safe_err}

    if all(item.get("skipped") for item in results.values()):
        logger.info("未配置任何通知渠道，已跳过推送。")
    return results


def _clean_cfg_str(value: Any) -> str:
    if value is None or isinstance(value, bool):
        return ""
    return str(value).strip()


def _sanitize_email_header(value: str) -> str:
    return re.sub(r"[\r\n\x00]+", " ", str(value or "")).strip()


def _parse_ip_literal_or_obfuscated(
    raw_host: str,
) -> ipaddress.IPv4Address | ipaddress.IPv6Address | None:
    candidate = raw_host.strip("[]").rstrip(".").lower()
    if "%" in candidate:
        candidate = candidate.split("%", 1)[0]
    try:
        return ipaddress.ip_address(candidate)
    except ValueError:
        pass
    try:
        packed = socket.inet_aton(candidate)
        return ipaddress.IPv4Address(packed)
    except OSError:
        return None


def _check_email_ip_allowed(
    ip_obj: ipaddress.IPv4Address | ipaddress.IPv6Address,
    *,
    run_mode: str,
    source_desc: str,
) -> None:
    target: ipaddress.IPv4Address | ipaddress.IPv6Address = ip_obj
    if isinstance(target, ipaddress.IPv6Address) and target.ipv4_mapped is not None:
        target = target.ipv4_mapped

    # 两种运行模式均始终阻断云元数据 / 链路本地 / 未指定 / 组播地址
    if (
        target.is_link_local
        or target.is_unspecified
        or target.is_multicast
        or str(target) in _EMAIL_METADATA_HOSTNAMES
    ):
        raise ValueError(f"SMTP 禁止访问链路本地/元数据或未指定 IP（{source_desc} -> {target}）")

    if run_mode == "public":
        in_cgnat = target.version == 4 and target in _EMAIL_CGNAT_NETWORK
        if (
            target.is_loopback
            or target.is_private
            or target.is_reserved
            or in_cgnat
        ):
            raise ValueError(
                f"公网模式禁止 SMTP 指向私网、回环、保留或 CGNAT 地址（{source_desc} -> {target}）"
            )


def _default_dns_resolver(host: str, port: int = 465) -> list[str]:
    infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    ips: list[str] = []
    for info in infos:
        sockaddr = info[4]
        if sockaddr and isinstance(sockaddr[0], str):
            ip_str = sockaddr[0].strip()
            if ip_str and ip_str not in ips:
                ips.append(ip_str)
    return ips


def parse_email_recipients(raw: Any) -> list[str]:
    """解析并校验收件邮箱列表（最多 5 个，自动去重保序）。"""
    items: list[str] = []
    if isinstance(raw, str):
        parts = _EMAIL_SPLIT_RE.split(raw.strip())
    elif isinstance(raw, (list, tuple)):
        parts = [str(item).strip() for item in raw if item is not None]
    else:
        raise ValueError("收件邮箱格式非法")

    seen: set[str] = set()
    for part in parts:
        cleaned = part.strip()
        if not cleaned:
            continue
        if any(ord(ch) < 32 or ord(ch) == 127 for ch in cleaned):
            raise ValueError("收件邮箱包含非法控制字符")
        if len(cleaned) > 254 or not _EMAIL_ADDR_RE.fullmatch(cleaned):
            raise ValueError(f"收件邮箱地址格式非法：{cleaned}")
        lowered = cleaned.lower()
        if lowered not in seen:
            seen.add(lowered)
            items.append(cleaned)

    if not items:
        raise ValueError("请至少填写 1 个有效的收件邮箱")
    if len(items) > EMAIL_MAX_RECIPIENTS:
        raise ValueError(f"收件邮箱最多支持 {EMAIL_MAX_RECIPIENTS} 个")
    return items


def mask_email_address(value: str) -> str:
    """脱敏显示邮箱或用户名，绝不暴露完整地址。"""
    cleaned = str(value or "").strip()
    if not cleaned:
        return ""
    if "@" not in cleaned:
        if len(cleaned) <= 2:
            return "*" * len(cleaned)
        return f"{cleaned[:2]}***"
    local, domain = cleaned.split("@", 1)
    if len(local) <= 1:
        masked_local = "*"
    elif len(local) <= 3:
        masked_local = f"{local[0]}***"
    else:
        masked_local = f"{local[:2]}****{local[-2:]}"
    return f"{masked_local}@{domain}"


def _extract_email_field(cfg: Mapping[str, Any], *keys: str) -> Any:
    for key in keys:
        if key in cfg and cfg[key] is not None:
            return cfg[key]
    return None


def _validate_and_resolve_email_smtp_config(
    cfg: Mapping[str, Any],
    *,
    run_mode: str = "self_hosted",
    dns_resolver: Callable[[str], list[str]] | None = None,
) -> tuple[dict[str, Any], list[str]]:
    """
    校验并规范化 SMTP 邮箱推送配置，并返回 `(normalized_cfg, validated_ips)`：
    - `self_hosted`: 允许局域网/Docker 内部地址与 `security="none"`，仍始终阻断云元数据地址；
    - `public`: 拒绝 `security="none"`、字面或 DNS 解析后落入 loopback/private/link_local/reserved/CGNAT/multicast/unspecified 的目标。
    """
    if not isinstance(cfg, Mapping):
        raise ValueError("邮箱 SMTP 配置必须为对象")

    mode = str(run_mode or "self_hosted").strip().lower()
    if mode not in ("self_hosted", "public"):
        raise ValueError(f"不支持的运行模式：{run_mode}")

    raw_password = _extract_email_field(cfg, "password", "email_password", "emailPassword")
    password = "" if raw_password is None else str(raw_password)
    if any(ch in password for ch in ("\r", "\n", "\x00")):
        raise ValueError("SMTP 授权码/密码包含非法控制字符")
    password = password.strip()
    if len(password) > 512:
        raise ValueError("SMTP 授权码/密码长度不能超过 512")
    if password:
        register_secret_value(password)

    raw_preset = _extract_email_field(cfg, "preset", "email_preset", "emailPreset")
    preset = str(raw_preset or "").strip().lower()
    if not preset:
        preset = "custom"
    if preset not in EMAIL_SMTP_PRESETS:
        raise ValueError(f"不支持的邮箱预设：{preset}（仅支持 qq / outlook / custom）")
    preset_defaults = EMAIL_SMTP_PRESETS[preset]

    raw_host = _extract_email_field(cfg, "host", "email_host", "emailHost")
    host = str(raw_host or "").strip()
    if not host:
        host = str(preset_defaults.get("host") or "").strip()
    if not host:
        raise ValueError("自定义 SMTP 必须填写服务器主机名（host）")
    if (
        any(ch.isspace() or ord(ch) < 32 or ord(ch) == 127 for ch in host)
        or "://" in host
        or "/" in host
        or "@" in host
    ):
        raise ValueError("SMTP 服务器主机名格式非法")
    normalized_host = host.strip("[]").rstrip(".").lower()
    if not normalized_host or len(normalized_host) > 253:
        raise ValueError("SMTP 服务器主机名非法或过长")

    raw_security = _extract_email_field(cfg, "security", "email_security", "emailSecurity")
    security = str(raw_security or "").strip().lower()
    if not security:
        security = str(preset_defaults.get("security") or "ssl")
    if security not in _EMAIL_VALID_SECURITIES:
        raise ValueError(f"不支持的 SMTP 加密模式：{security}（仅支持 ssl / starttls / none）")
    if mode == "public" and security == "none":
        raise ValueError("公网模式禁止使用明文 SMTP（security=none），请启用 ssl 或 starttls")

    raw_port = _extract_email_field(cfg, "port", "email_port", "emailPort")
    if raw_port in (None, ""):
        if raw_security not in (None, "") and preset == "custom":
            port = _EMAIL_DEFAULT_PORTS[security]
        else:
            port = int(preset_defaults.get("port") or _EMAIL_DEFAULT_PORTS[security])
    elif isinstance(raw_port, bool):
        raise ValueError("SMTP 端口号必须为整数")
    else:
        try:
            port = int(str(raw_port).strip())
        except ValueError as exc:
            raise ValueError(f"SMTP 端口号非法：{raw_port}") from exc
    if not (1 <= port <= 65535):
        raise ValueError("SMTP 端口号须在 1-65535 之间")

    # 始终阻断云元数据主机名
    if (
        normalized_host in _EMAIL_METADATA_HOSTNAMES
        or normalized_host.endswith(".metadata.google.internal")
    ):
        raise ValueError(f"SMTP 禁止访问云元数据主机：{normalized_host}")

    if mode == "public" and (
        normalized_host in _EMAIL_PUBLIC_BLOCKED_HOSTNAMES
        or normalized_host.endswith(_EMAIL_PUBLIC_BLOCKED_SUFFIXES)
    ):
        raise ValueError(f"公网模式禁止 SMTP 访问本机或内网域名：{normalized_host}")

    validated_ips: list[str] = []
    literal_ip = _parse_ip_literal_or_obfuscated(normalized_host)
    if literal_ip is not None:
        _check_email_ip_allowed(literal_ip, run_mode=mode, source_desc=normalized_host)
        normalized_host = str(literal_ip)
        validated_ips.append(normalized_host)
    else:
        # 域名校验：public 模式强制 fail-closed 解析并核查全部返回 IP；
        # self_hosted 若显式注入 dns_resolver，也执行元数据/链路本地核查。
        resolver = dns_resolver
        if mode == "public" and resolver is None:
            resolver = lambda h: _default_dns_resolver(h, port)
        if resolver is not None:
            try:
                resolved_ips = list(resolver(normalized_host) or [])
            except ValueError:
                raise
            except Exception as exc:
                raise ValueError(
                    f"SMTP 域名 DNS 解析失败：{normalized_host}（{redact_text(str(exc))}）"
                ) from None
            if mode == "public" and not resolved_ips:
                raise ValueError(f"SMTP 域名未解析出有效 IP 地址：{normalized_host}")
            for raw_ip in resolved_ips:
                ip_obj = _parse_ip_literal_or_obfuscated(str(raw_ip or "").strip())
                if ip_obj is None:
                    if mode == "public":
                        raise ValueError(f"SMTP 域名解析返回非法 IP：{normalized_host} -> {raw_ip}")
                    continue
                _check_email_ip_allowed(ip_obj, run_mode=mode, source_desc=normalized_host)
                ip_str = str(ip_obj)
                if ip_str not in validated_ips:
                    validated_ips.append(ip_str)
            if mode == "public" and not validated_ips:
                raise ValueError(f"SMTP 域名未解析出有效 IP 地址：{normalized_host}")

    raw_username = _extract_email_field(cfg, "username", "email_username", "emailUsername")
    username = str(raw_username or "").strip()
    if any(ord(ch) < 32 or ord(ch) == 127 for ch in username):
        raise ValueError("SMTP 用户名包含非法控制字符")
    if len(username) > 254:
        raise ValueError("SMTP 用户名长度不能超过 254")

    raw_recipients = _extract_email_field(cfg, "recipients", "email_recipients", "emailRecipients")
    if raw_recipients is None:
        raise ValueError("请至少填写 1 个有效的收件邮箱")
    recipients = parse_email_recipients(raw_recipients)

    raw_from = _extract_email_field(cfg, "from_addr", "fromAddr", "email_from")
    from_addr = str(raw_from or "").strip()
    if from_addr:
        if any(ord(ch) < 32 or ord(ch) == 127 for ch in from_addr) or not _EMAIL_ADDR_RE.fullmatch(from_addr):
            raise ValueError(f"发件邮箱地址格式非法：{from_addr}")
    elif username and _EMAIL_ADDR_RE.fullmatch(username):
        from_addr = username
    else:
        from_addr = recipients[0]

    return (
        {
            "preset": preset,
            "host": normalized_host,
            "port": port,
            "security": security,
            "username": username,
            "password": password,
            "recipients": recipients,
            "from_addr": from_addr,
        },
        validated_ips,
    )


def validate_email_smtp_config(
    cfg: Mapping[str, Any],
    *,
    run_mode: str = "self_hosted",
    dns_resolver: Callable[[str], list[str]] | None = None,
) -> dict[str, Any]:
    """
    校验并规范化 SMTP 邮箱推送配置，执行双模式 SSRF 防护：
    - `self_hosted`: 允许局域网/Docker 内部地址与 `security="none"`，仍始终阻断云元数据地址；
    - `public`: 拒绝 `security="none"`、字面或 DNS 解析后落入 loopback/private/link_local/reserved/CGNAT/multicast/unspecified 的目标。
    """
    validated, _ = _validate_and_resolve_email_smtp_config(
        cfg,
        run_mode=run_mode,
        dns_resolver=dns_resolver,
    )
    return validated


def summarize_email_smtp_config(cfg: Any) -> dict[str, Any]:
    """生成严格脱敏的邮箱 SMTP 配置摘要（永不含明文授权码或完整邮箱地址）。"""
    if not isinstance(cfg, Mapping):
        return {
            "configured": False,
            "preset": "",
            "host": "",
            "port": None,
            "security": "",
            "username_masked": "",
            "recipients_masked": [],
            "has_password": False,
        }
    preset = str(cfg.get("preset") or "").strip().lower()
    host = str(cfg.get("host") or "").strip()
    raw_port = cfg.get("port")
    try:
        port: int | None = int(raw_port) if raw_port not in (None, "") else None
    except (TypeError, ValueError):
        port = None
    security = str(cfg.get("security") or "").strip().lower()
    username = str(cfg.get("username") or "").strip()
    has_password = bool(str(cfg.get("password") or "").strip())
    raw_recipients = cfg.get("recipients")
    rec_list: list[str] = []
    if isinstance(raw_recipients, (list, tuple)):
        rec_list = [str(r).strip() for r in raw_recipients if str(r).strip()]
    elif isinstance(raw_recipients, str) and raw_recipients.strip():
        rec_list = [p.strip() for p in _EMAIL_SPLIT_RE.split(raw_recipients.strip()) if p.strip()]
    recipients_masked = [mask_email_address(r) for r in rec_list]
    configured = bool(host and rec_list)
    return {
        "configured": configured,
        "preset": preset,
        "host": host,
        "port": port,
        "security": security,
        "username_masked": mask_email_address(username),
        "recipients_masked": recipients_masked,
        "has_password": has_password,
    }


def merge_email_smtp_config(
    existing: Mapping[str, Any] | None,
    *,
    preset: str | None = None,
    host: str | None = None,
    port: int | None = None,
    security: str | None = None,
    username: str | None = None,
    password: str | None = None,
    recipients: str | None = None,
    clear: bool = False,
    run_mode: str = "self_hosted",
    dns_resolver: Callable[[str], list[str]] | None = None,
    host_checker: Callable[[str], None] | None = None,
) -> tuple[bool, dict[str, Any] | None]:
    """
    增量合并 SMTP 邮箱配置并完成校验：
    - `clear=True` 返回 `(True, None)` 表示清空；
    - 未传任何邮箱字段时返回 `(False, None)` 表示保持原值不动；
    - `password` 为 `None` 或空串时完整保留原加密授权码。
    """
    if clear:
        return True, None

    has_any_update = any(
        val not in (None, "")
        for val in (preset, host, security, username, password, recipients)
    ) or (port is not None)
    if not has_any_update:
        return False, None

    cur = dict(existing) if isinstance(existing, Mapping) else {}
    cur_preset = str(cur.get("preset") or "").strip().lower()

    new_preset = str(preset or "").strip().lower() if preset not in (None, "") else (cur_preset or "custom")
    if new_preset not in EMAIL_SMTP_PRESETS:
        raise ValueError(f"不支持的邮箱预设：{new_preset}（仅支持 qq / outlook / custom）")
    preset_changed = bool(preset not in (None, "") and new_preset != cur_preset)
    preset_defaults = EMAIL_SMTP_PRESETS[new_preset]

    if isinstance(host, str) and host.strip():
        merged_host = host.strip()
    elif preset_changed and new_preset in ("qq", "outlook"):
        merged_host = str(preset_defaults["host"])
    else:
        merged_host = str(cur.get("host") or preset_defaults.get("host") or "")

    if host_checker is not None and merged_host.strip():
        host_checker(merged_host.strip())

    if port is not None:
        merged_port: Any = port
    elif preset_changed and new_preset in ("qq", "outlook"):
        merged_port = int(preset_defaults["port"])
    else:
        merged_port = cur.get("port")

    if isinstance(security, str) and security.strip():
        merged_security = security.strip().lower()
    elif preset_changed and new_preset in ("qq", "outlook"):
        merged_security = str(preset_defaults["security"])
    else:
        merged_security = str(cur.get("security") or preset_defaults.get("security") or "")

    merged_username = (
        username.strip() if isinstance(username, str) and username.strip() else str(cur.get("username") or "")
    )
    cur_password = str(cur.get("password") or "").strip()
    cur_norm_host = str(cur.get("host") or "").strip().strip("[]").rstrip(".").lower()
    new_norm_host = merged_host.strip().strip("[]").rstrip(".").lower()
    cur_username = str(cur.get("username") or "").strip()
    if isinstance(password, str) and password.strip():
        merged_password = password.strip()
        register_secret_value(merged_password)
    elif cur_password:
        if (
            new_norm_host != cur_norm_host
            or merged_username != cur_username
            or merged_security == "none"
        ):
            raise ValueError("修改 SMTP 主机、用户名或加密模式时请重新填写授权码/密码")
        merged_password = cur_password
        register_secret_value(merged_password)
    else:
        merged_password = ""

    merged_recipients: Any = (
        recipients.strip()
        if isinstance(recipients, str) and recipients.strip()
        else cur.get("recipients")
    )

    candidate = {
        "preset": new_preset,
        "host": merged_host,
        "port": merged_port,
        "security": merged_security,
        "username": merged_username,
        "password": merged_password,
        "recipients": merged_recipients,
    }
    validated = validate_email_smtp_config(
        candidate,
        run_mode=run_mode,
        dns_resolver=dns_resolver,
    )
    return True, validated


_REAL_SMTP = smtplib.SMTP
_REAL_SMTP_SSL = smtplib.SMTP_SSL


def _dial_pinned_ips(
    pinned_ips: list[str],
    port: int,
    timeout: Any,
    source_address: Any,
) -> socket.socket:
    last_err: OSError | None = None
    for ip_str in pinned_ips:
        try:
            return socket.create_connection((ip_str, port), timeout, source_address)
        except OSError as exc:
            last_err = exc
    if last_err is not None:
        raise last_err
    raise OSError("没有可用的已校验 SMTP 目标 IP")


class _PinnedSMTP(smtplib.SMTP):
    """直连已校验 IP 的 SMTP 客户端，消除 DNS 重绑定 TOCTOU，同时保留 self._host 供 STARTTLS SNI/证书校验。"""

    def __init__(
        self,
        pinned_ips: list[str],
        host: str,
        port: int,
        *,
        timeout: float = EMAIL_SMTP_TIMEOUT,
    ) -> None:
        self._pinned_ips = list(pinned_ips)
        self._host = host
        super().__init__(host=host, port=port, timeout=timeout)

    def _get_socket(self, host: str, port: int, timeout: Any) -> socket.socket:
        self._host = host
        return _dial_pinned_ips(self._pinned_ips, port, timeout, self.source_address)


class _PinnedSMTPSSL(smtplib.SMTP_SSL):
    """直连已校验 IP 的 SMTP_SSL 客户端，消除 DNS 重绑定 TOCTOU，同时保留 self._host 供 TLS SNI/证书校验。"""

    def __init__(
        self,
        pinned_ips: list[str],
        host: str,
        port: int,
        *,
        timeout: float = EMAIL_SMTP_TIMEOUT,
        context: ssl.SSLContext | None = None,
    ) -> None:
        self._pinned_ips = list(pinned_ips)
        self._host = host
        super().__init__(host=host, port=port, timeout=timeout, context=context)

    def _get_socket(self, host: str, port: int, timeout: Any) -> socket.socket:
        self._host = host
        raw_sock = _dial_pinned_ips(self._pinned_ips, port, timeout, self.source_address)
        return self.context.wrap_socket(raw_sock, server_hostname=self._host)


def send_email_notification(
    cfg: Mapping[str, Any],
    title: str,
    body: str,
    *,
    run_mode: str = "self_hosted",
    smtp_factory: Callable[..., Any] | None = None,
    dns_resolver: Callable[[str], list[str]] | None = None,
) -> dict[str, Any]:
    """
    使用 Python 标准库 `smtplib` + `ssl.create_default_context()` 发送邮件通知。
    连接与读取超时固定 15 秒；所有异常与日志均经过 `redact_text` 脱敏。
    在已完成 DNS 校验时直连已校验 IP（消除 DNS 重绑定 TOCTOU），同时保留原始主机名用于 TLS SNI 与证书校验。
    """
    raw_pwd = ""
    if isinstance(cfg, Mapping):
        for key in ("password", "email_password", "emailPassword"):
            val = cfg.get(key)
            if isinstance(val, str) and val.strip():
                raw_pwd = val.strip()
                register_secret_value(raw_pwd)
                break

    validated, validated_ips = _validate_and_resolve_email_smtp_config(
        cfg,
        run_mode=run_mode,
        dns_resolver=dns_resolver,
    )
    password = str(validated["password"] or "")
    extra_secrets = tuple(s for s in (raw_pwd, password) if s)
    for s in extra_secrets:
        register_secret_value(s)

    host = validated["host"]
    port = int(validated["port"])
    security = validated["security"]
    username = validated["username"]
    recipients = validated["recipients"]
    from_addr = validated["from_addr"]

    safe_title = _sanitize_email_header(redact_text(str(title or "轻云签通知"), extra_secrets=extra_secrets))
    safe_body = redact_text(str(body or ""), extra_secrets=extra_secrets)

    msg = EmailMessage()
    msg["Subject"] = safe_title
    msg["From"] = _sanitize_email_header(from_addr)
    msg["To"] = ", ".join(_sanitize_email_header(addr) for addr in recipients)
    msg.set_content(safe_body)

    ssl_context = ssl.create_default_context() if security in ("ssl", "starttls") else None
    client: Any = None
    try:
        if smtp_factory is not None:
            client = smtp_factory(
                use_ssl=(security == "ssl"),
                host=host,
                port=port,
                timeout=EMAIL_SMTP_TIMEOUT,
                context=ssl_context,
            )
        elif security == "ssl":
            if smtplib.SMTP_SSL is _REAL_SMTP_SSL and validated_ips:
                client = _PinnedSMTPSSL(
                    validated_ips,
                    host,
                    port,
                    timeout=EMAIL_SMTP_TIMEOUT,
                    context=ssl_context,
                )
            else:
                client = smtplib.SMTP_SSL(
                    host,
                    port,
                    timeout=EMAIL_SMTP_TIMEOUT,
                    context=ssl_context,
                )
        else:
            if smtplib.SMTP is _REAL_SMTP and validated_ips:
                client = _PinnedSMTP(
                    validated_ips,
                    host,
                    port,
                    timeout=EMAIL_SMTP_TIMEOUT,
                )
            else:
                client = smtplib.SMTP(host, port, timeout=EMAIL_SMTP_TIMEOUT)

        if security == "starttls":
            client.ehlo()
            client.starttls(context=ssl_context)
            client.ehlo()

        if username and password:
            client.login(username, password)

        client.send_message(msg)
        return {
            "ok": True,
            "preset": validated["preset"],
            "host": host,
            "port": port,
            "security": security,
            "recipients_count": len(recipients),
        }
    except Exception as exc:
        safe_err = redact_text(str(exc), extra_secrets=extra_secrets)
        raise RuntimeError(f"SMTP 邮件发送失败：{safe_err}") from None
    finally:
        if client is not None:
            try:
                client.quit()
            except Exception:
                pass


def send_notifications_for_account(
    title: str,
    markdown_body: str,
    notify_config: Mapping[str, Any],
    *,
    bark_base_url: str | None = None,
    level: str = "active",
    open_url: str | None = None,
    run_mode: str = "self_hosted",
    smtp_factory: Callable[..., Any] | None = None,
    dns_resolver: Callable[[str], list[str]] | None = None,
    session: requests.Session | None = None,
) -> dict[str, dict[str, Any]]:
    """
    多账号隔离推送入口：仅读取 `notify_config` 显式配置，绝不读取环境变量兜底；
    强制设置 `trust_env=False` 与 `allow_redirects=False`，单渠道失败互不影响。
    """
    if session is not None:
        session.trust_env = False

    cfg = notify_config if isinstance(notify_config, Mapping) else {}
    bark_key = _clean_cfg_str(cfg.get("barkKey"))
    feishu_webhook = _clean_cfg_str(cfg.get("feishuWebhook"))
    dingtalk_webhook = _clean_cfg_str(cfg.get("dingtalkWebhook"))
    wecom_webhook = _clean_cfg_str(cfg.get("wecomWebhook"))
    raw_email = cfg.get("email")
    email_cfg = raw_email if isinstance(raw_email, Mapping) else {}
    email_password = _clean_cfg_str(email_cfg.get("password")) if email_cfg else ""

    extra_secrets = tuple(
        val
        for val in (bark_key, feishu_webhook, dingtalk_webhook, wecom_webhook, email_password)
        if val
    )
    for secret_val in extra_secrets:
        register_secret_value(secret_val)

    def _send_bark() -> dict[str, Any]:
        if not bark_key:
            return {"skipped": True}
        bark_group = _clean_cfg_str(cfg.get("barkGroup")) or BARK_DEFAULT_GROUP
        bark_icon = _clean_cfg_str(cfg.get("barkIcon")) or None
        bark_method = _clean_cfg_str(cfg.get("barkMethod")) or BARK_DEFAULT_METHOD
        raw_ttl = cfg.get("barkTtl")
        is_blank_ttl = raw_ttl is None or (isinstance(raw_ttl, str) and not raw_ttl.strip())
        bark_ttl: int | str = BARK_DEFAULT_TTL if is_blank_ttl else raw_ttl
        return send_bark_notification(
            title,
            markdown_body,
            group=bark_group,
            icon=bark_icon,
            level=level,
            bark_key=bark_key,
            open_url=open_url,
            ttl=bark_ttl,
            method=bark_method,
            base_url=bark_base_url,
            session=session,
        )

    senders: dict[str, Callable[[], dict[str, Any]]] = {
        "bark": _send_bark,
        "feishu": (
            (
                lambda: send_feishu_notification(
                    title,
                    markdown_body,
                    webhook=feishu_webhook,
                    open_url=open_url,
                    session=session,
                )
            )
            if feishu_webhook
            else (lambda: {"skipped": True})
        ),
        "dingtalk": (
            (
                lambda: send_dingtalk_notification(
                    title,
                    markdown_body,
                    webhook=dingtalk_webhook,
                    open_url=open_url,
                    session=session,
                )
            )
            if dingtalk_webhook
            else (lambda: {"skipped": True})
        ),
        "wecom": (
            (
                lambda: send_wecom_notification(
                    title,
                    markdown_body,
                    webhook=wecom_webhook,
                    open_url=open_url,
                    session=session,
                )
            )
            if wecom_webhook
            else (lambda: {"skipped": True})
        ),
    }
    if email_cfg and any(email_cfg.get(k) for k in ("host", "preset", "recipients")):
        email_body = markdown_body
        if open_url:
            email_body = f"{markdown_body}\n\n打开详情：{open_url}"
        senders["email"] = lambda: send_email_notification(
            email_cfg,
            title,
            email_body,
            run_mode=run_mode,
            smtp_factory=smtp_factory,
            dns_resolver=dns_resolver,
        )
    return _dispatch_channels(senders, extra_secrets=extra_secrets)


def send_notifications(
    title: str,
    markdown_body: str,
    *,
    group: str | None = None,
    ttl: int | str | None = None,
    icon: str | None = None,
    open_url: str | None = None,
    session: requests.Session | None = None,
) -> dict[str, dict[str, Any]]:
    """按配置推送至已启用的渠道（Bark / 飞书 / 钉钉 / 企业微信）。"""
    senders = {
        "bark": lambda: send_bark_notification(
            title,
            markdown_body,
            group=group,
            ttl=ttl,
            icon=icon,
            open_url=open_url,
            session=session,
        ),
        "feishu": lambda: send_feishu_notification(
            title, markdown_body, open_url=open_url, session=session
        ),
        "dingtalk": lambda: send_dingtalk_notification(
            title, markdown_body, open_url=open_url, session=session
        ),
        "wecom": lambda: send_wecom_notification(
            title, markdown_body, open_url=open_url, session=session
        ),
    }
    return _dispatch_channels(senders)


def build_aftersale_coupon_markdown_report(result: Mapping[str, Any]) -> str:
    """将售后服务券巡检/领取结果组装为 Markdown 推送正文。"""
    counts = result.get("counts") or {}
    claimed = result.get("claimed") or []
    already_submit = result.get("already_claimed_on_submit") or []
    ineligible = result.get("ineligible") or []
    unavailable = result.get("unavailable") or []
    failed = result.get("failed") or []
    risk_stopped = bool(result.get("risk_stopped"))

    lines: list[str] = []
    if claimed:
        lines.append(f"### 成功领取 {len(claimed)} 张售后服务券")
        for item in claimed:
            if not isinstance(item, Mapping):
                continue
            name = str(item.get("name") or "售后服务券")
            val = str(item.get("value") or "").strip()
            validity = str(item.get("validity") or "").strip()
            label = f"{name}（{val}）" if val else name
            if validity:
                lines.append(f"- **{label}** · {validity}")
            else:
                lines.append(f"- **{label}**")
    elif risk_stopped:
        lines.append("### 售后服务券巡检已中止（风控/验证码）")
    else:
        lines.append("### 售后服务券巡检结果")
        lines.append("- 本次未新增领取售后服务券")

    if risk_stopped:
        err_msg = redact_text(str(result.get("error_message") or "触发风控或验证码拦截"))
        lines.append(f"\n> ⚠️ 已立即中止后续领取：{err_msg}（本工具不绕过验证码，请稍后或手动前往 App 查看）")

    lines.append("\n### 巡检统计")
    lines.append(f"- 在架售后券总数：**{int(counts.get('total') or 0)}**")
    skipped_paid = int(counts.get("skipped_paid") or 0)
    already_cnt = int(counts.get("already_claimed") or 0) + len(already_submit)
    inelig_cnt = int(counts.get("ineligible_cached") or 0) + len(ineligible)
    if already_cnt:
        lines.append(f"- 已领跳过：{already_cnt}")
    if skipped_paid:
        lines.append(f"- 非免费/积分券跳过：{skipped_paid}")
    if inelig_cnt:
        lines.append(f"- 不符合资格跳过：{inelig_cnt}")
    if unavailable:
        lines.append(f"- 暂不可领：{len(unavailable)}")
    if failed:
        lines.append(f"- 领取失败：{len(failed)}")

    return "\n".join(lines)

