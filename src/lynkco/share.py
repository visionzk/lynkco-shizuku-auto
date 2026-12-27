# -*- coding: utf-8 -*-
"""
领克 App 每日帖子/文章分享任务模块：
- 自动翻页拉取探索广场最新「文章」ID，避免固定文章下架失效；
- 分享码和上报回执分步识别。遇到验证请求或不明回执，停止重复提交。
"""
from __future__ import annotations

import json
import re
import sys
import time
from typing import Any, Mapping

from loguru import logger
import requests

from .common import (
    APP_VERSION,
    BASE_URL,
    build_ios_security_info,
    build_ios_signature,
    load_project_env,
    mask_sensitive,
    register_secret_value,
    request_with_retry,
    setup_logging,
)
from .login import _build_client_native_headers, _resolve_secret_pair, load_token

EP_GET_SHARE_CODE = "/app/v1/task/getShareCode"
EP_SHARE_LOOKUP = "/app/v1/task/shareCodeToUserId"
EP_SHARE_CHECK = "/app/v1/task/shareContentContectCheck"
EP_SHARE_REPORT = "/app/v1/task/shareContentContectReporting"
EP_SHARE_REPORTING_SIMPLE = "/app/v1/task/shareReporting"
EP_EXPLORE_SQUARE_INDEX = "/app/explore/home-page/square/index2"
EXPLORE_SQUARE_PAGE_COUNT = 5

H5_SHARE_ORIGIN = "https://h5.lynkco.com"
DEFAULT_SHARE_ARTICLE_ID = "2075054309774663680"


# Log only a stage, status and description. Response bodies, redirect URLs and codes
# can contain private links, credentials or a one-time verification challenge.
_SHARE_STAGES = {
    EP_GET_SHARE_CODE: "获取分享码 getShareCode",
    EP_SHARE_REPORTING_SIMPLE: "分享上报 shareReporting",
    EP_SHARE_LOOKUP: "查验分享码 shareCodeToUserId",
    EP_SHARE_CHECK: "核对分享内容 shareContentContectCheck",
    EP_SHARE_REPORT: "分享上报 shareContentContectReporting",
    EP_EXPLORE_SQUARE_INDEX: "读取文章列表",
}
_REPORT_PATHS = {EP_SHARE_REPORTING_SIMPLE, EP_SHARE_REPORT}
_TASK_NAMES = {"分享热爱", "每日分享", "每日分享文章", "每日文章分享"}
SHARE_RULE = "“分享热爱”需车主当日首次分享内容且当日被浏览，奖励以领克 App 为准。"


class _ShareError(RuntimeError):
    def __init__(
        self, path: str, reason: str, *, state: str = "response_invalid",
        status: int | None = None, kind: str = "", retryable: bool = False,
    ) -> None:
        prefix = _SHARE_STAGES[path]
        if status is not None:
            prefix += f"（HTTP {status}）"
        self.detail = {
            "stage": path.rsplit("/", 1)[-1], "http_status": status,
            "response_type": kind, "message": f"{prefix}，{reason}",
        }
        self.state = state
        self.retryable = retryable
        super().__init__(self.detail["message"])


def _requires_verification(value: Any) -> bool:
    if isinstance(value, Mapping):
        return any(_requires_verification(value.get(k)) for k in (
            "code", "errorCode", "msg", "message", "errMsg", "errorMessage", "shareCode", "data"
        ))
    if not isinstance(value, str):
        return False
    text = value.lower()
    return any(x in text for x in ("need.validate.check", "请先完成安全验证", "需要安全验证", "请完成安全验证"))


def _request_share_response(*args: Any, **kwargs: Any) -> requests.Response:
    try:
        return request_with_retry(*args, **kwargs)
    except requests.HTTPError as exc:
        # The server's observed session raises on 403/429/5xx before a normal JSON parse.
        # Preserve the actual response for classification, never its URL or error text.
        if exc.response is None or 200 <= exc.response.status_code < 300:
            raise
        return exc.response


def _parse_share_response(path: str, response: requests.Response) -> dict[str, Any]:
    status = response.status_code
    try:
        payload = json.loads(response.text.lstrip("\ufeff")) if response.text.startswith("\ufeff") else response.json()
    except ValueError:
        text = response.text.lstrip("\ufeff \t\r\n")
        if _requires_verification(text):
            raise _ShareError(path, "请在领克 App 完成分享验证", state="verification_required",
                              status=status, kind="verification") from None
        if not text:
            reason, kind = "返回空响应", "empty"
        elif text.startswith("<"):
            reason, kind = "返回 HTML 或标记页面", "html"
        else:
            reason, kind = "未返回有效 JSON", "non_json"
        if path in _REPORT_PATHS:
            reason += "，上报结果待核对"
        raise _ShareError(path, reason, state="unconfirmed" if path in _REPORT_PATHS else "response_invalid",
                          status=status, kind=kind) from None
    if _requires_verification(payload):
        raise _ShareError(path, "请在领克 App 完成分享验证", state="verification_required",
                          status=status, kind="json")
    if not 200 <= status < 300 or not isinstance(payload, dict):
        raise _ShareError(path, "返回异常状态或数据格式", status=status, kind="json",
                          retryable=path not in _REPORT_PATHS and 500 <= status < 600,
                          state="unconfirmed" if path in _REPORT_PATHS else "response_invalid")
    return payload


def _business_ok(data: Mapping[str, Any]) -> bool:
    if "success" in data and data["success"] is not True:
        return False
    code = str(data.get("code", "")).strip().lower()
    return code in {"success", "200", "0"} or (not code and data.get("success") is True)


def _share_code(reply: Mapping[str, Any]) -> str:
    data = reply.get("data")
    code = data.get("shareCode") if isinstance(data, Mapping) else data
    if not _business_ok(reply) or not isinstance(code, str) or code.strip().lower() in ("", "null"):
        raise _ShareError(EP_GET_SHARE_CODE, "未取得有效分享码", state="failed",
                          kind="json", retryable=str(reply.get("code")) in {"500", "502", "503", "504"})
    return code.strip()


def daily_share_complete(*responses: Any) -> bool | None:
    """Read only explicitly named daily tasks. A streak or balance change is not a share receipt."""
    def rows(value: Any, depth: int = 0):
        if depth > 4:
            return
        if isinstance(value, list):
            for item in value:
                yield from rows(item, depth + 1)
        elif isinstance(value, Mapping):
            if str(value.get("taskName") or value.get("name") or "").strip() in _TASK_NAMES:
                yield value
            for key in ("taskList", "dailyTasks", "dailyTaskList", "tasks", "list", "rows"):
                yield from rows(value.get(key), depth + 1)

    states: set[bool] = set()
    for response in responses:
        if not isinstance(response, Mapping) or not _business_ok(response):
            continue
        for row in rows(response.get("data")):
            for key in ("taskProcess", "statusText", "buttonText", "taskStatusName"):
                text = str(row.get(key) or "").strip()
                if text in ("已完成", "去完成", "未完成"):
                    states.add(text == "已完成")
                elif match := re.fullmatch(r"([0-9]{1,3})\s*/\s*([0-9]{1,3})次?", text):
                    have, need = map(int, match.groups())
                    if need:
                        states.add(have >= need)
            if isinstance(row.get("completed"), bool):
                states.add(row["completed"])
    return next(iter(states)) if len(states) == 1 else None


def article_share_url(article_id: str) -> str:
    """构造文章分享落地页 URL。"""
    return (
        "https://h5.lynkco.com/app-h5/dist/web/pages/exploration/article/index.html"
        f"?id={article_id}&isShare=lynkco%3A%2F%2Fwx%2F%3FrouteUrl%3D%2Fpages%2Fexploration%2Farticle%2Findex.js%3Fid%3D{article_id}"
    )


def _find_article(value: Any) -> dict[str, str]:
    """递归查找广场文章流中第一篇『文章』类型内容。"""
    if isinstance(value, dict):
        article_id = value.get("articleId")
        content_type = value.get("contentType") or value.get("contentTypeCode")
        if article_id and (not content_type or content_type in ("文章", "article")):
            return {"articleId": str(article_id), "title": str(value.get("title") or "")}
        for child in value.values():
            found = _find_article(child)
            if found:
                return found
    elif isinstance(value, list):
        for item in value:
            found = _find_article(item)
            if found:
                return found
    return {}


class LynkCoShareClient:
    """每日分享任务客户端。"""

    def __init__(
        self,
        token: str,
        *,
        session: requests.Session | None = None,
        device_id: str | None = None,
        secrets: Mapping[str, str] | None = None,
    ) -> None:
        if not token:
            raise ValueError("token 不能为空")
        self.token = token if token.startswith("bearer") else f"bearer{token}"
        register_secret_value(self.token)
        self.device_id = device_id
        self.secrets = dict(secrets) if secrets is not None else None
        if self.secrets is not None:
            _resolve_secret_pair(self.secrets)
        self.session = session if session is not None else requests.Session()

    def _request(self, method: str, path: str, **kwargs: Any) -> dict[str, Any]:
        extra_headers = kwargs.pop("extra_headers", {})
        json_body = kwargs.pop("json", None)
        body = (
            json.dumps(json_body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
            if json_body is not None
            else None
        )
        app_key, app_secret = _resolve_secret_pair(self.secrets)
        url = BASE_URL + path
        resp = _request_share_response(
            self.session,
            method,
            url,
            build_headers=lambda: {
                **build_ios_signature(
                    method,
                    path,
                    token=self.token,
                    query=kwargs.get("params"),
                    accept="application/json",
                    content_type="application/json; charset=UTF-8",
                    body=body,
                    app_key=app_key,
                    app_secret=app_secret,
                ),
                "ca_version": "1",
                "x-requiretoken": "false",
                **_build_client_native_headers(
                    device_id=self.device_id, secrets=self.secrets, token=self.token
                ),
                "Origin": "https://h5.lynkco.cn",
                "Referer": "https://h5.lynkco.cn/",
                **extra_headers,
            },
            data=body,
            retries=0 if path in _REPORT_PATHS else None,
            allow_redirects=False,
            **kwargs,
        )
        return _parse_share_response(path, resp)

    def _native_request(
        self,
        method: str,
        path: str,
        extra_headers: dict[str, str] | None = None,
        **kwargs: Any,
    ) -> dict[str, Any]:
        extra = extra_headers or {}
        app_key, app_secret = _resolve_secret_pair(self.secrets)
        url = BASE_URL + path
        resp = _request_share_response(
            self.session,
            method,
            url,
            build_headers=lambda: {
                **build_ios_signature(
                    method,
                    path,
                    token=self.token,
                    query=kwargs.get("params"),
                    accept="application/json",
                    content_type="application/json; charset=UTF-8",
                    app_key=app_key,
                    app_secret=app_secret,
                ),
                "ca_version": "1",
                "appversion": APP_VERSION,
                **_build_client_native_headers(
                    device_id=self.device_id, secrets=self.secrets, token=self.token
                ),
                **extra,
            },
            allow_redirects=False,
            **kwargs,
        )
        return _parse_share_response(path, resp)

    def get_latest_article(self) -> dict[str, str]:
        """翻页查找探索广场最新『文章』内容，未命中返回空 dict。"""
        for page_no in range(1, EXPLORE_SQUARE_PAGE_COUNT + 1):
            try:
                body = {
                    "dynamicSort": "new",
                    "uniqueId": "",
                    "refreshType": "MORE",
                    "pageNo": page_no,
                }
                resp_json = self._request("POST", EP_EXPLORE_SQUARE_INDEX, json=body)
                found = _find_article(resp_json)
                if found:
                    return found
                logger.warning(
                    "get_latest_article: 第 {} 页未命中文章，code={!r}",
                    page_no,
                    resp_json.get("code"),
                )
            except _ShareError as exc:
                logger.warning("读取文章列表异常 {}", str(exc))
                if exc.state == "verification_required" or exc.detail.get("http_status") in (401, 403, 429):
                    raise
                break
            except Exception as exc:
                logger.warning("读取文章列表失败，异常类型 {}", type(exc).__name__)
                continue
        logger.warning(
            "get_latest_article: 翻完 {} 页未命中文章，回退默认文章 ID",
            EXPLORE_SQUARE_PAGE_COUNT,
        )
        return {}

    def get_share_code(
        self, article_id: str | None = None, account_id: str | None = None
    ) -> dict[str, Any]:
        """获取本次分享的一次性 shareCode。"""
        target_article = article_id or DEFAULT_SHARE_ARTICLE_ID
        share_content_url = article_share_url(target_article)
        risk_request_info = json.dumps(
            {
                "openTimeStamp": time.strftime("%Y-%m-%d %H:%M:%S"),
                "shareContentType": 1,
                "shareContentURL": share_content_url,
            },
            ensure_ascii=False,
            separators=(",", ":"),
        )
        if self.secrets is None or (self.device_id and self.device_id.strip()):
            security_info = build_ios_security_info(device_id=self.device_id)
        else:
            sec_payload = json.loads(build_ios_security_info(device_id="_"))
            sec_payload["geelyDeviceId"] = ""
            sec_payload["deviceUUID"] = ""
            security_info = json.dumps(sec_payload, ensure_ascii=False, separators=(",", ":"))
        extra_headers = {
            "risk_type": "1",
            "risk_request_info": risk_request_info,
            "sweet_security_info": security_info,
            "os": "13",
        }
        if account_id:
            extra_headers["gl_user_id"] = account_id
        return self._native_request("GET", EP_GET_SHARE_CODE, extra_headers=extra_headers)

    def share_reporting(
        self,
        share_code: str,
        business_no: str | None = None,
        first_classification: str = "文章",
        second_classification: str = "",
    ) -> dict[str, Any]:
        """简化版单账号分享上报。"""
        target_business_no = business_no or DEFAULT_SHARE_ARTICLE_ID
        body = {
            "businessNo": target_business_no,
            "eventData": {
                "firstClassification": first_classification,
                "secondClassification": second_classification,
            },
        }
        return self._request(
            "POST",
            EP_SHARE_REPORTING_SIMPLE,
            params={"shareCode": share_code},
            json=body,
            extra_headers={"Origin": H5_SHARE_ORIGIN, "Referer": H5_SHARE_ORIGIN + "/"},
        )

    def share_lookup(self, share_code: str) -> dict[str, Any]:
        return self._request("POST", EP_SHARE_LOOKUP, json={"shareCode": share_code})

    def share_check(self, content_id: str, share_code: str) -> dict[str, Any]:
        return self._request(
            "POST",
            EP_SHARE_CHECK,
            json={"contentId": content_id, "shareCode": share_code},
        )

    def share_report(self, content_id: str, share_code: str) -> dict[str, Any]:
        return self._request(
            "POST",
            EP_SHARE_REPORT,
            json={"contentId": content_id, "shareCode": share_code},
        )

    def do_share(
        self,
        article_id: str | None = None,
        account_id: str | None = None,
        content_id: str | None = None,
        use_simple: bool = True,
    ) -> dict[str, Any]:
        """Submit once. The daily workflow independently checks reward task progress."""
        article_title = ""
        if not article_id:
            try:
                latest = self.get_latest_article()
            except _ShareError as exc:
                return {"ok": False, "state": exc.state, "retryable": exc.retryable, "detail": exc.detail}
            article_id = latest.get("articleId") or DEFAULT_SHARE_ARTICLE_ID
            article_title = latest.get("title", "")

        via = "simple" if use_simple else "full"
        path = EP_GET_SHARE_CODE

        def outcome(ok: bool, state: str, detail: dict[str, Any], *, retryable: bool = False) -> dict[str, Any]:
            return {
                "ok": ok, "state": state, "via": via, "retryable": retryable,
                "articleId": article_id, "articleTitle": article_title, "detail": detail,
            }

        def accepted(reply: Mapping[str, Any]) -> bool:
            return _business_ok(reply) or any(marker in str(reply.get("message") or "") for marker in (
                "已分享", "已完成分享", "分享已完成", "分享奖励已领取", "已领取分享奖励"
            ))

        def reported() -> dict[str, Any]:
            return outcome(True, "reported", {
                "stage": path.rsplit("/", 1)[-1], "message": "已上报，浏览及奖励待核对"
            })

        try:
            if use_simple:
                code = _share_code(self.get_share_code(article_id=article_id, account_id=account_id))
                path = EP_SHARE_REPORTING_SIMPLE
                try:
                    result = self.share_reporting(code, business_no=article_id)
                except _ShareError:
                    raise
                except RuntimeError as exc:
                    if _requires_verification(str(exc)):
                        raise _ShareError(path, "请在领克 App 完成分享验证", state="verification_required") from None
                    if not content_id:
                        raise
                    result = {}
                if accepted(result):
                    return reported()
                if not content_id:
                    raise _ShareError(path, "领克未接受分享上报", state="failed", kind="json",
                                      retryable=str(result.get("code")) in {"500", "502", "503", "504"})

            if not content_id:
                raise _ShareError(path, "缺少分享内容", state="failed")
            via = "full"
            path = EP_GET_SHARE_CODE
            code = _share_code(self.get_share_code(article_id=article_id, account_id=account_id))
            path = EP_SHARE_LOOKUP
            if not _business_ok(self.share_lookup(code)):
                raise _ShareError(path, "分享码未通过核对", state="failed")
            path = EP_SHARE_CHECK
            if not _business_ok(self.share_check(content_id, code)):
                raise _ShareError(path, "分享内容未通过核对", state="failed")
            path = EP_SHARE_REPORT
            if accepted(self.share_report(content_id, code)):
                return reported()
            raise _ShareError(path, "领克未接受分享上报", state="failed")
        except _ShareError as exc:
            logger.warning("分享未完成 {}", str(exc))
            return outcome(False, exc.state, exc.detail, retryable=exc.retryable)
        except Exception as exc:
            resp = getattr(exc, "response", None)
            status = getattr(resp, "status_code", None)
            uncertain = path in _REPORT_PATHS
            failure = _ShareError(
                path, "上报结果待核对" if uncertain else "请求未完成",
                status=status if isinstance(status, int) else None, kind="transport",
                state="unconfirmed" if uncertain else "failed",
                retryable=not uncertain and (status is None or (isinstance(status, int) and status >= 500)),
            )
            return outcome(False, failure.state, failure.detail, retryable=failure.retryable)


def run_auto_share(
    token: str,
    *,
    session: requests.Session | None = None,
    device_id: str | None = None,
    secrets: Mapping[str, str] | None = None,
) -> dict[str, Any]:
    """执行一次分享并输出脱敏日志。"""
    logger.info("开始执行分享任务...")
    client = LynkCoShareClient(token, session=session, device_id=device_id, secrets=secrets)
    try:
        share_result = client.do_share()
        logger.info("分享结果: {}", json.dumps(mask_sensitive(share_result), ensure_ascii=False))
        return share_result
    except Exception as exc:
        logger.warning("分享任务异常，异常类型 {}", type(exc).__name__)
        return {"ok": False, "detail": {"message": "分享结果暂未确认，请在领克 App 核对"}}


def main() -> int:
    load_project_env()
    setup_logging()
    try:
        token = load_token()
    except RuntimeError as exc:
        logger.error("加载凭据失败: {}", exc)
        return 1
    result = run_auto_share(token)
    return 0 if result.get("ok") else 1


if __name__ == "__main__":
    sys.exit(main())
