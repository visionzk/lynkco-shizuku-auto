# -*- coding: utf-8 -*-
"""
离线单元测试（二）：
覆盖网络重试与刷新回退、每日签到/分享编排、多渠道通知隔离、
`--status-only` 只读约束以及 `--dry-run` 严格零外网请求验证。
"""
from __future__ import annotations

import os
from pathlib import Path
import socket
import tempfile
import unittest
from unittest import mock
from urllib.parse import quote

from loguru import logger
import requests

from src.lynkco import common, daily_tasks, login, notify, share, vehicle


def _mock_json_response(payload: dict, status_code: int = 200) -> mock.MagicMock:
    resp = mock.MagicMock()
    resp.status_code = status_code
    resp.json.return_value = payload
    resp.text = str(payload)
    resp.raise_for_status.return_value = None
    return resp


class TestRetryAndTokenRefresh(unittest.TestCase):
    def tearDown(self) -> None:
        common.clear_registered_secrets()

    def test_request_with_retry_regenerates_headers_and_succeeds(self) -> None:
        seen_nonces: list[str] = []
        counter = {"n": 0}

        def fake_request(method, url, headers=None, timeout=None, **kwargs):
            seen_nonces.append(headers["X-Ca-Nonce"])
            counter["n"] += 1
            if counter["n"] == 1:
                raise requests.exceptions.ReadTimeout("simulated timeout")
            return _mock_json_response({"code": "success"})

        sess = mock.MagicMock()
        sess.request.side_effect = fake_request

        nonce_iter = iter(["nonce-1", "nonce-2"])
        resp = common.request_with_retry(
            sess,
            "GET",
            "https://example.invalid/test",
            build_headers=lambda: {"X-Ca-Nonce": next(nonce_iter)},
            retries=2,
            timeout=5,
            retry_delay=0.0,
        )
        self.assertEqual(resp.json()["code"], "success")
        self.assertEqual(seen_nonces, ["nonce-1", "nonce-2"])

    def test_refresh_token_falls_back_from_appcode_to_signature(self) -> None:
        with mock.patch.dict(
            os.environ,
            {
                "LYNKCO_NATIVE_APP_KEY": "k1",
                "LYNKCO_NATIVE_APP_SECRET": "secret_fallback_1234",
                "LYNKCO_NATIVE_APP_CODE": "code_primary_1234",
            },
            clear=True,
        ):
            sess = mock.MagicMock()
            sess.get.side_effect = [
                requests.exceptions.ConnectionError("appcode endpoint failed"),
                _mock_json_response(
                    {
                        "code": "success",
                        "data": {
                            "centerTokenDto": {
                                "token": "bearerNEW-AT-SIG",
                                "refreshToken": "bearerNEW-RT-SIG",
                                "expireAt": 9999999999000,
                                "refreshExpireAt": 9999999999999,
                            }
                        },
                    }
                ),
            ]
            refreshed = login.refresh_token("bearerOLD-RT", "dev-1", session=sess)
            self.assertEqual(refreshed["token"], "bearerNEW-AT-SIG")
            self.assertEqual(refreshed["refreshToken"], "bearerNEW-RT-SIG")
            self.assertEqual(sess.get.call_count, 2)

    def test_load_token_uses_unexpired_cache_without_network(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            state_file = Path(tmp) / "state.json"
            common.save_state(
                {
                    "user": {
                        "token": "bearerCACHED-VALID-123",
                        "refreshToken": "bearerRT-CACHED-123",
                        "deviceId": "dev-cache",
                        "tokenExpireAt": 9999999999000,
                    },
                    "meta": {"source": "refresh"},
                },
                state_path=state_file,
            )
            sess = mock.MagicMock()
            sess.get.side_effect = AssertionError("不应触发网络请求")
            with mock.patch.dict(
                os.environ, {"LYNKCO_STATE_FILE": str(state_file)}, clear=True
            ):
                tok = login.load_token(session=sess, state_path=state_file)
                self.assertEqual(tok, "bearerCACHED-VALID-123")


class TestOrchestrationAndNotifications(unittest.TestCase):
    def setUp(self) -> None:
        self.base_env = {
            "LYNKCO_NATIVE_APP_KEY": "test_key",
            "LYNKCO_NATIVE_APP_SECRET": "test_secret_value_123",
            "LYNKCO_ENERGY_DELAY": "0",
            "LYNKCO_DEVICE_ID": "dev-orchestrate",
        }

    def test_run_daily_tasks_unsigned_executes_sign_and_simple_share(self) -> None:
        called_paths: list[tuple[str, str]] = []

        def fake_request(method, url, headers=None, timeout=None, **kwargs):
            path = url.replace(common.BASE_URL, "")
            called_paths.append((method, path))
            if path == "/app/energy/myEnergy":
                point = 100 if called_paths.count(("GET", path)) == 1 else 115
                return _mock_json_response({"code": "success", "data": {"point": point}})
            if path == "/up/api/v1/user/sign/day/info":
                return _mock_json_response({"success": True, "data": {"signStatus": 0}})
            if path == "/up/api/v1/user/sign/upgrade":
                self.assertEqual(kwargs.get("data"), b"{}")
                self.assertIn("content-md5", headers)
                return _mock_json_response(
                    {"success": True, "data": {"rewardEnergyNumber": 10}}
                )
            if path == "/up/api/v1/userReward/getContinueDaysAndSignCard":
                return _mock_json_response(
                    {"code": "success", "data": {"continueDays": 12, "signCardNumber": 2}}
                )
            if path == "/app/energy/my/growth":
                return _mock_json_response(
                    {"code": "success", "data": {"accountLevelVo": {"name": "二级", "growth": 500}}}
                )
            if path == "/up/api/v1/userReward/getTaskList":
                return _mock_json_response({"code": "success", "data": []})
            if path == "/app/explore/home-page/square/index2":
                return _mock_json_response(
                    {
                        "code": "success",
                        "data": [{"articleId": "99887766", "contentType": "文章", "title": "测试文章"}],
                    }
                )
            if path == "/app/v1/task/getShareCode":
                return _mock_json_response({"code": "success", "data": "SHARECODE123456"})
            if path == "/app/v1/task/shareReporting":
                return _mock_json_response({"code": "success", "message": "ok"})
            raise AssertionError(f"Unexpected path: {path}")

        sess = mock.MagicMock()
        sess.request.side_effect = fake_request

        with tempfile.TemporaryDirectory() as tmp:
            env = {**self.base_env, "LYNKCO_STATE_FILE": str(Path(tmp) / "state.json")}
            with mock.patch.dict(os.environ, env, clear=True):
                result = daily_tasks.run_daily_tasks("bearerTEST-AT", do_share=True, session=sess)

        self.assertFalse(result["already_signed"])
        self.assertTrue(result["sign_result"]["success"])
        self.assertTrue(result["share_result"]["ok"])
        self.assertEqual(result["share_result"]["via"], "simple")
        self.assertEqual(result["share_result"]["articleTitle"], "测试文章")
        report_md = notify.build_markdown_report(result)
        self.assertIn("100 -> **115** （+15）", report_md)

    def test_run_daily_tasks_skips_sign_when_already_signed(self) -> None:
        called_paths: list[str] = []

        def fake_request(method, url, headers=None, timeout=None, **kwargs):
            path = url.replace(common.BASE_URL, "")
            called_paths.append(path)
            if path == "/up/api/v1/user/sign/day/info":
                return _mock_json_response({"success": True, "data": {"signStatus": 1}})
            return _mock_json_response({"code": "success", "data": {}})

        sess = mock.MagicMock()
        sess.request.side_effect = fake_request

        with tempfile.TemporaryDirectory() as tmp:
            env = {**self.base_env, "LYNKCO_STATE_FILE": str(Path(tmp) / "state.json")}
            with mock.patch.dict(os.environ, env, clear=True):
                result = daily_tasks.run_daily_tasks("bearerTEST-AT", do_share=False, session=sess)

        self.assertTrue(result["already_signed"])
        self.assertIsNone(result["sign_result"])
        self.assertNotIn("/up/api/v1/user/sign/upgrade", called_paths)

    def test_share_parses_nested_or_string_code_once_without_exposing_the_receipt(self) -> None:
        for data in ("PRIVATE_SHARING_CODE", {"shareCode": "PRIVATE_SHARING_CODE"}):
            with self.subTest(data_type=type(data).__name__), mock.patch.dict(os.environ, self.base_env, clear=True):
                session = mock.MagicMock()
                code = _mock_json_response({"code": "success", "data": data})
                report = _mock_json_response({"code": 200, "success": True})
                session.request.side_effect = [code, report]
                result = share.LynkCoShareClient("bearerTEST-AT", session=session).do_share(article_id="x")
                self.assertEqual("reported", result["state"])
                self.assertTrue(result["ok"])
                code.json.assert_called_once()
                report.json.assert_called_once()
                self.assertEqual({"shareCode": "PRIVATE_SHARING_CODE"}, session.request.call_args.kwargs["params"])
                self.assertNotIn("PRIVATE_SHARING_CODE", repr(result))

    def test_verification_in_either_step_stops_even_when_legacy_content_id_is_available(self) -> None:
        good = _mock_json_response({"code": "success", "data": "PRIVATE_SHARING_CODE"})
        for key, replies in (
            ("getShareCode", [_mock_json_response({"code": "share.need.validate.check", "data": "DONT_REPORT_ME"})]),
            ("getShareCode", [_mock_json_response({"code": "200", "data": {"shareCode": "share.need.validate.check"}})]),
            ("shareReporting", [good, _mock_json_response({"success": False, "data": {"errorCode": "share.need.validate.check"}})]),
        ):
            with self.subTest(key=key), mock.patch.dict(os.environ, self.base_env, clear=True):
                session = mock.MagicMock()
                session.request.side_effect = replies
                result = share.LynkCoShareClient("bearerTEST-AT", session=session).do_share(article_id="x", content_id="x")
                self.assertEqual("verification_required", result["state"])
                self.assertEqual(key, result["detail"]["stage"])
                self.assertFalse(result["ok"])
                self.assertFalse(result["retryable"])
                self.assertNotIn("DONT_REPORT_ME", str(result))
                self.assertEqual(len(replies), session.request.call_count)

    def test_http_verification_gate_stops_article_lookup_and_code_requests(self) -> None:
        for article, stage in (("", "index2"), ("x", "getShareCode")):
            with self.subTest(stage=stage), mock.patch.dict(os.environ, self.base_env, clear=True):
                session = mock.MagicMock()
                response = _mock_json_response({"code": "share.need.validate.check", "message": "sensitive_body"}, 403)
                session.request.side_effect = requests.HTTPError("restricted", response=response)
                result = share.LynkCoShareClient("bearerTEST-AT", session=session).do_share(article_id=article)
                self.assertEqual("verification_required", result["state"])
                self.assertEqual(stage, result["detail"]["stage"])
                self.assertEqual(403, result["detail"]["http_status"])
                self.assertNotIn("sensitive_body", repr(result))
                self.assertEqual(1, session.request.call_count)

    def test_bom_in_json_does_not_discard_a_valid_share_receipt(self) -> None:
        with mock.patch.dict(os.environ, self.base_env, clear=True):
            session = mock.MagicMock()
            response = requests.Response()
            response.status_code = 200
            response.encoding = "utf-8"
            response._content = b'\xef\xbb\xbf{"code":200,"data":{"shareCode":"PRIVATE_SHARING_CODE"}}'
            session.request.side_effect = [response, _mock_json_response({"code": 200})]
            result = share.LynkCoShareClient("bearerTEST-AT", session=session).do_share(article_id="x")
            self.assertEqual("reported", result["state"])
            self.assertNotIn("PRIVATE_SHARING_CODE", repr(result))
            self.assertEqual(2, session.request.call_count)

    def test_ambiguous_success_and_invalid_response_never_count_as_completed_share(self) -> None:
        for reply in (
            {"code": "200", "success": False, "message": "校验失败"},
            {"code": "500", "message": "今日已达到上限"},
            {"code": "500", "message": "活动已结束"},
            {"code": "fail", "message": "已领取签到奖励"},
        ):
            with self.subTest(reply=reply), mock.patch.dict(os.environ, self.base_env, clear=True):
                session = mock.MagicMock()
                session.request.side_effect = [
                    _mock_json_response({"code": "success", "data": "SYNTHETIC_SHARE"}),
                    _mock_json_response(reply),
                ]
                result = share.LynkCoShareClient("bearerTEST-AT", session=session).do_share(article_id="x")
                self.assertFalse(result["ok"])
                self.assertEqual("failed", result["state"])
                self.assertEqual(2, session.request.call_count)

    def test_timeout_after_share_does_not_repeat_request_or_log_share_code(self) -> None:
        with mock.patch.dict(os.environ, self.base_env, clear=True):
            session = mock.MagicMock()
            session.request.side_effect = [
                _mock_json_response({"code": "success", "data": "PRIVATE_SHARE_CODE"}),
                requests.ReadTimeout("POST /app/v1/task/shareReporting?shareCode=PRIVATE_SHARE_CODE"),
            ]
            lines = []
            sink = logger.add(lines.append, format="{message}")
            try:
                result = share.LynkCoShareClient("bearerTEST-AT", session=session).do_share(article_id="x", content_id="x")
            finally:
                logger.remove(sink)
            self.assertEqual("unconfirmed", result["state"])
            self.assertFalse(result["retryable"])
            self.assertNotIn("PRIVATE_SHARE_CODE", str(lines) + str(result))
            self.assertEqual(2, session.request.call_count)

    def test_share_settles_by_reading_late_task_and_balance_without_resubmitting(self) -> None:
        for final, expected in (("1/1", "completed"), ("0/1", "incomplete"), (None, "incomplete")):
            with self.subTest(final=final), mock.patch("src.lynkco.daily_tasks.LynkCoSignClient") as sign, \
                    mock.patch("src.lynkco.daily_tasks.LynkCoShareClient") as shares, \
                    mock.patch("src.lynkco.daily_tasks.time.sleep"):
                def task(progress):
                    return {"code": 0, "data": [{"taskName": "分享热爱", "taskProcess": progress}]}

                client = sign.return_value
                client.get_sign_day_info.return_value = {"success": True, "data": {"signStatus": 1}}
                client.get_growth.return_value = {"code": "success", "data": {}}
                client.get_continue_days.return_value = {"code": "success", "data": {}}
                client.get_task_list.side_effect = [
                    task("0/1"), task("0/1"), task(final) if final else requests.ReadTimeout(), task("0/1")
                ]
                client.get_my_energy.side_effect = [
                    {"code": 0, "data": {"point": n}} for n in (5, 5, 20)
                ]
                shares.return_value.do_share.return_value = {
                    "ok": True, "state": "reported", "retryable": False, "detail": {}
                }
                result = daily_tasks.run_daily_tasks("bearerTEST-AT", energy_delay=1)
                self.assertEqual(expected, result["share_result"]["state"])
                self.assertEqual(20 if final == "1/1" else 5, result["energy_after"]["data"]["point"])
                self.assertEqual(3 if final == "1/1" else 4, client.get_task_list.call_count)
                self.assertIs(result["share_result"]["retryable"], False)
                client.do_sign.assert_not_called()
                shares.return_value.do_share.assert_called_once()

    def test_readback_timeout_or_next_day_cannot_replay_or_confirm_a_report(self) -> None:
        for midnight in (False, True):
            with self.subTest(midnight=midnight), mock.patch.object(daily_tasks, "datetime") as clock, \
                    mock.patch.object(daily_tasks, "LynkCoSignClient") as sign, \
                    mock.patch.object(daily_tasks, "LynkCoShareClient") as shares:
                clock.now.return_value.date.return_value = "2026-12-28"
                client = sign.return_value
                client.get_sign_day_info.return_value = {"success": True, "data": {"signStatus": 1}}
                client.get_growth.return_value = client.get_my_energy.return_value = {"code": 0, "data": {}}

                def progress():
                    if not shares.return_value.do_share.called:
                        return {"code": 0, "data": []}
                    if not midnight:
                        raise requests.ReadTimeout()
                    clock.now.return_value.date.return_value = "2026-12-29"
                    return {"code": 0, "data": [{"taskName": "分享热爱", "completed": True}]}

                client.get_task_list.side_effect = progress
                shares.return_value.do_share.return_value = {
                    "ok": True, "state": "reported", "retryable": False, "detail": {}
                }
                result = daily_tasks.run_daily_tasks("bearerTEST-AT", energy_delay=0)
                self.assertEqual("reported", result["share_result"]["state"])
                self.assertNotIn("task_completed", result["share_result"])
                shares.return_value.do_share.assert_called_once()
                client.do_sign.assert_not_called()

    def test_only_explicit_named_view_task_is_share_progress(self) -> None:
        def nested(text):
            return {"code": "200", "data": {"dailyTaskList": [{"taskName": "分享热爱", "buttonText": text}]}}
        self.assertIs(True, share.daily_share_complete(nested("已完成")))
        self.assertIs(False, share.daily_share_complete(nested("去完成")))
        self.assertIsNone(share.daily_share_complete(nested("去完成"), nested("已完成")))
        self.assertIsNone(share.daily_share_complete(nested("0")))
        self.assertIsNone(share.daily_share_complete({**nested("已完成"), "success": False}))
        self.assertIsNone(share.daily_share_complete({"code": "success", "data": [
            {"taskName": "签到", "taskProcess": "已完成"}, {"taskName": "评论加精", "taskProcess": "1/1"}
        ]}))
        for progress in ("0", "0/0", "/", "x/x"):
            self.assertEqual(("待核对", False), notify.format_task_progress("分享热爱", progress))
        self.assertTrue(notify.format_task_progress("分享热爱", "1 / 1次")[1])
        self.assertTrue(notify.format_task_progress("签到", "已完成")[1])

    def test_sign_and_share_are_not_posted_if_day_status_is_missing_or_invalid(self) -> None:
        with mock.patch.dict(os.environ, self.base_env, clear=True):
            for data in ({}, {"signStatus": True}, {"signStatus": "unknown"}, "invalid"):
                with self.subTest(data=data):
                    session = mock.MagicMock()
                    session.request.side_effect = lambda method, url, **kw: _mock_json_response(
                        {"code": 200, "data": data if url.endswith("/sign/day/info") else {}}
                    )
                    result = daily_tasks.run_daily_tasks("bearerTEST-AT", session=session, energy_delay=0)
                    self.assertFalse(result["sign_result"]["success"])
                    self.assertFalse(result["share_result"]["ok"])
                    self.assertFalse(result["share_result"]["retryable"])
                    self.assertTrue(all(c.args[0] == "GET" for c in session.request.call_args_list))
                    self.assertIn("签到状态待核对", notify.build_markdown_report(result))

    def test_sign_receipt_for_energy_only_does_not_promise_co_points(self) -> None:
        report = notify.build_markdown_report({
            "sign_result": {"code": "success", "data": {"rewardEnergyNumber": 1}},
            "share_result": {"ok": False, "state": "verification_required", "detail": {"message": "分享待验证"}},
            "energy_before": {"data": {"point": 5}}, "energy_after": {"data": {"point": 5}},
            "growth_before": {"data": {"growth": 1602}}, "growth_after": {"data": {"growth": 1603}},
        })
        self.assertIn("签到成功", report)
        self.assertIn("能量体 +1", report)
        self.assertIn("当日被浏览", report)
        self.assertNotIn("Co客积分 +", report)
        self.assertNotIn("签到失败", report)

    def test_completed_share_in_read_only_check_skips_additional_posts(self) -> None:
        calls = []

        def fake_request(method, url, **kwargs):
            calls.append((method, url))
            if url.endswith("/sign/day/info"):
                return _mock_json_response({"success": True, "data": {"signStatus": "1"}})
            if url.endswith("/getTaskList"):
                return _mock_json_response({"code": 200, "data": [{"taskName": "分享热爱", "taskProcess": "已完成"}]})
            return _mock_json_response({"code": 200, "data": {"point": 5}})

        with mock.patch.dict(os.environ, self.base_env, clear=True):
            session = mock.MagicMock()
            session.request.side_effect = fake_request
            status = daily_tasks.run_status_only("bearerTEST-AT", session=session)
            self.assertTrue(status["share_task_completed"])
            result = daily_tasks.run_daily_tasks("bearerTEST-AT", session=session)
            self.assertTrue(result["share_result"]["task_completed"])
            self.assertEqual("completed", result["share_result"]["state"])
            self.assertFalse(any(method != "GET" or "/task/" in url for method, url in calls))

    def test_share_client_falls_back_to_full_three_step(self) -> None:
        def fake_request(method, url, headers=None, timeout=None, **kwargs):
            path = url.replace(common.BASE_URL, "")
            if path == "/app/v1/task/getShareCode":
                return _mock_json_response({"code": "success", "data": "SC_FALLBACK"})
            if path == "/app/v1/task/shareReporting":
                raise RuntimeError("simple endpoint unavailable")
            if path == "/app/v1/task/shareCodeToUserId":
                return _mock_json_response({"code": "success", "data": {"userId": "111"}})
            if path == "/app/v1/task/shareContentContectCheck":
                return _mock_json_response({"code": "success"})
            if path == "/app/v1/task/shareContentContectReporting":
                return _mock_json_response({"code": "500", "message": "今日已分享"})
            raise AssertionError(f"Unexpected path: {path}")

        sess = mock.MagicMock()
        sess.request.side_effect = fake_request

        with tempfile.TemporaryDirectory() as tmp:
            env = {**self.base_env, "LYNKCO_STATE_FILE": str(Path(tmp) / "state.json")}
            with mock.patch.dict(os.environ, env, clear=True):
                client = share.LynkCoShareClient("bearerTEST-AT", session=sess)
                res = client.do_share(article_id="art-1", content_id="art-1", use_simple=True)

        self.assertTrue(res["ok"])
        self.assertEqual(res["via"], "full")

    def test_notifications_isolate_channel_failure_and_disable_proxy_env(self) -> None:
        sess = mock.MagicMock()
        sess.get.side_effect = requests.exceptions.ConnectionError(
            "bark network error for bark_key_123456"
        )
        sess.post.return_value = _mock_json_response({"errcode": 0})
        with mock.patch.dict(
            os.environ,
            {
                "LYNKCO_BARK_KEY": "bark_key_123456",
                "LYNKCO_WECOM_WEBHOOK": "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=test123",
            },
            clear=True,
        ):
            res = notify.send_notifications("标题", "正文", session=sess)

        self.assertFalse(sess.trust_env)
        self.assertTrue(res["bark"]["skipped"])
        self.assertIn("error", res["bark"])
        self.assertNotIn("bark_key_123456", res["bark"]["error"])
        self.assertEqual(res["wecom"]["errcode"], 0)
        self.assertTrue(res["feishu"]["skipped"])
        self.assertTrue(res["dingtalk"]["skipped"])

    def test_bark_default_get_quotes_path_and_passes_group_ttl(self) -> None:
        sess = mock.MagicMock()
        sess.get.return_value = _mock_json_response({"code": 200, "message": "success"})
        title = "领克/签到 通知"
        body = "第一行/含斜杠\n第二行 含空格"
        with mock.patch.dict(
            os.environ,
            {
                "LYNKCO_BARK_KEY": "secret_bark_key_01",
                "LYNKCO_BARK_GROUP": "lynkco_grp",
                "LYNKCO_BARK_TTL": "900",
            },
            clear=True,
        ):
            res = notify.send_bark_notification(title, body, session=sess)

        self.assertEqual(res["code"], 200)
        self.assertFalse(sess.trust_env)
        sess.post.assert_not_called()
        sess.get.assert_called_once()
        called_url = sess.get.call_args.args[0]
        called_params = sess.get.call_args.kwargs["params"]
        self.assertEqual(
            called_url,
            f"https://api.day.app/secret_bark_key_01/{quote(title, safe='')}/{quote(body, safe='')}",
        )
        self.assertNotIn("领克/签到", called_url)
        self.assertEqual(called_params, {"group": "lynkco_grp", "ttl": "900"})

        # 未配置 group/ttl 时回退默认 example & 600；配置 ttl=0 时省略 ttl
        sess2 = mock.MagicMock()
        sess2.get.return_value = _mock_json_response({"code": 200})
        with mock.patch.dict(os.environ, {"LYNKCO_BARK_KEY": "secret_bark_key_02"}, clear=True):
            notify.send_bark_notification("T", "B", session=sess2)
        self.assertEqual(sess2.get.call_args.kwargs["params"], {"group": "example", "ttl": "600"})

        sess3 = mock.MagicMock()
        sess3.get.return_value = _mock_json_response({"code": 200})
        with mock.patch.dict(
            os.environ,
            {"LYNKCO_BARK_KEY": "secret_bark_key_03", "LYNKCO_BARK_TTL": "0"},
            clear=True,
        ):
            notify.send_bark_notification("T", "B", session=sess3)
        self.assertEqual(sess3.get.call_args.kwargs["params"], {"group": "example"})

    def test_bark_post_method_toggle_sends_json_with_group_and_ttl(self) -> None:
        sess = mock.MagicMock()
        sess.post.return_value = _mock_json_response({"code": 200, "message": "success"})
        with mock.patch.dict(
            os.environ,
            {
                "LYNKCO_BARK_KEY": "secret_bark_post_key",
                "LYNKCO_BARK_METHOD": "post",
                "LYNKCO_BARK_GROUP": "example",
                "LYNKCO_BARK_TTL": "600",
            },
            clear=True,
        ):
            res = notify.send_bark_notification("标题", "正文内容", session=sess)

        self.assertEqual(res["code"], 200)
        sess.get.assert_not_called()
        sess.post.assert_called_once()
        self.assertEqual(sess.post.call_args.args[0], "https://api.day.app/secret_bark_post_key")
        payload = sess.post.call_args.kwargs["json"]
        self.assertEqual(payload["title"], "标题")
        self.assertEqual(payload["markdown"], "正文内容")
        self.assertEqual(payload["group"], "example")
        self.assertEqual(payload["ttl"], 600)

    def test_status_only_never_invokes_write_endpoints(self) -> None:
        called: list[tuple[str, str]] = []

        def fake_request(method, url, headers=None, timeout=None, **kwargs):
            path = url.replace(common.BASE_URL, "")
            called.append((method, path))
            if path == "/up/api/v1/user/sign/day/info":
                return _mock_json_response({"success": True, "data": {"signStatus": 0}})
            return _mock_json_response({"code": "success", "data": {"point": 888}})

        sess = mock.MagicMock()
        sess.request.side_effect = fake_request

        with tempfile.TemporaryDirectory() as tmp:
            env = {**self.base_env, "LYNKCO_STATE_FILE": str(Path(tmp) / "state.json")}
            with mock.patch.dict(os.environ, env, clear=True):
                res = daily_tasks.run_status_only(token="bearerTEST-AT", session=sess)

        self.assertEqual(res["mode"], "status_only")
        self.assertFalse(res["already_signed"])
        # 严格校验全部为 GET 只读请求，未触发签到与分享写操作
        self.assertTrue(all(m == "GET" for m, _ in called))
        paths = [p for _, p in called]
        self.assertNotIn("/up/api/v1/user/sign/upgrade", paths)
        self.assertNotIn("/app/v1/task/shareReporting", paths)

    def test_build_markdown_report_terminology_and_task_progress(self) -> None:
        result = {
            "already_signed": False,
            "sign_result": {
                "success": True,
                "data": {
                    "rewardEnergyNumber": 2,
                    "rewardPointNumber": 10,
                    "rewardSignCardNumber": 1,
                },
            },
            "continue_info": {"data": {"continueDays": 47, "signCardNumber": 1}},
            "share_result": {"ok": True, "articleTitle": "领克 08 春日出行"},
            "energy_before": {"data": {"point": 606}},
            "energy_after": {"data": {"point": 616}},
            "growth_before": {"data": {"accountLevelVo": {"name": "二级", "growth": 1568}}},
            "growth_after": {"data": {"accountLevelVo": {"name": "二级", "growth": 1570}}},
            "tasks_after": {
                "data": [
                    {"taskName": "连续签到7天", "taskProcess": 2, "rewardContent": ["1能量体"]},
                    {"taskName": "本月度签到25天", "taskProcess": 0, "rewardContent": ["1补签卡"]},
                    {
                        "taskName": "连续签到365天",
                        "taskProcess": "318",
                        "rewardContent": ["20能量体", "365Co积分"],
                    },
                ]
            },
        }
        md = notify.build_markdown_report(result)
        self.assertIn("本次签到奖励：**能量体 +2、Co客积分 +10、补签卡 +1 张**", md)
        self.assertIn("补签卡剩余：**1 张**", md)
        self.assertNotIn("签到卡剩余", md)
        self.assertIn("### Co客积分变化", md)
        self.assertIn("606 -> **616** （+10）", md)
        self.assertIn("### 能量体与等级", md)
        self.assertIn("能量体：1568 -> **1570** （+2）", md)
        self.assertIn("能量体等级：**二级**", md)
        self.assertNotIn("成长等级", md)
        self.assertNotIn("能量体积分", md)
        self.assertIn("### 签到任务进度", md)
        self.assertIn("连续签到7天：`5/7 天（还差 2 天）`", md)
        self.assertIn("本月度签到25天：`已完成`", md)
        self.assertIn("连续签到365天：`47/365 天（还差 318 天）`", md)


class TestDryRunZeroNetwork(unittest.TestCase):
    def tearDown(self) -> None:
        logger.remove()
        common._LOGGING_CONFIGURED = False
        common.clear_registered_secrets()

    def test_dry_run_makes_zero_network_calls_and_strict_exit_codes(self) -> None:
        def forbid_network(*args, **kwargs):
            raise AssertionError("Dry-run 严禁发起任何网络请求")

        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            state_file = tmp_dir / "state.json"
            with (
                mock.patch.object(requests.Session, "request", side_effect=forbid_network),
                mock.patch.object(requests, "request", side_effect=forbid_network),
                mock.patch.object(socket, "create_connection", side_effect=forbid_network),
                mock.patch.dict(
                    os.environ,
                    {
                        "WORKSPACE_DIR": str(tmp_dir),
                        "LYNKCO_STATE_FILE": str(state_file),
                    },
                    clear=True,
                ),
                mock.patch("src.lynkco.daily_tasks.load_project_env", return_value=tmp_dir / ".env"),
            ):
                report = daily_tasks.run_dry_run(
                    env_file=tmp_dir / ".env", state_path=state_file
                )
                self.assertEqual(report["networkCalls"], 0)
                self.assertFalse(report["readyForLiveRun"])
                self.assertEqual(report["signaturePreviewMode"], "placeholder_secrets")
                self.assertEqual(report["securityInfoPreview"]["isUsingVpn"], "false")
                self.assertEqual(report["securityInfoPreview"]["isSetProxy"], "false")

                upgrade_preview = next(
                    p for p in report["requestPreviews"] if p["url"].endswith("/sign/upgrade")
                )
                self.assertTrue(upgrade_preview["hasContentMd5"])
                self.assertTrue(upgrade_preview["signatureGenerated"])
                self.assertEqual(upgrade_preview["headers"]["x-ca-signature"], "***")
                self.assertEqual(upgrade_preview["headers"]["token"], "***")

                # 默认 --dry-run 返回 0，--strict 在缺必填项时返回 2
                self.assertEqual(daily_tasks.main(["--dry-run", "--no-file-log"]), 0)
                self.assertEqual(daily_tasks.main(["--dry-run", "--strict", "--no-file-log"]), 2)
                # dry-run 不应意外生成 state.json
                self.assertFalse(state_file.exists())


class TestVehicleDrivingInference(unittest.TestCase):
    def test_parse_gric_vehicle_status_driving_inference(self) -> None:
        # 用例 A（驻车远程启动）：engineEnableRunning="1"、electricParkBrakeStatus="1"、无车速/挡位
        parked_remote_start = {
            "code": "0",
            "data": {
                "runningStatus": {"engineEnableRunning": "1"},
                "drivingSafetyStatus": {"electricParkBrakeStatus": "1"},
            },
        }
        res_a = vehicle.parse_gric_vehicle_status(parked_remote_start)
        self.assertIsNone(res_a["security"]["speed_kmh"])
        self.assertIsNone(res_a["security"]["gear_label"])
        self.assertIs(res_a["security"]["is_driving"], False)

        # 用例 B（安全回退行驶推断）：engineEnableRunning="1"、electricParkBrakeStatus="0"、无车速/挡位
        fallback_driving = {
            "code": "0",
            "data": {
                "runningStatus": {"engineEnableRunning": "1"},
                "drivingSafetyStatus": {"electricParkBrakeStatus": "0"},
            },
        }
        res_b = vehicle.parse_gric_vehicle_status(fallback_driving)
        self.assertIsNone(res_b["security"]["speed_kmh"])
        self.assertIsNone(res_b["security"]["gear_label"])
        self.assertIs(res_b["security"]["is_driving"], True)

        # 用例 C（显式速度与挡位优先）
        explicit_driving = {
            "code": "0",
            "data": {
                "runningStatus": {"vehicleSpeed": "42.5", "gearPosition": "d"},
                "drivingSafetyStatus": {"electricParkBrakeStatus": "0"},
            },
        }
        res_c1 = vehicle.parse_gric_vehicle_status(explicit_driving)
        self.assertEqual(res_c1["security"]["speed_kmh"], 42.5)
        self.assertEqual(res_c1["security"]["gear_label"], "D")
        self.assertIs(res_c1["security"]["is_driving"], True)

        explicit_parked = {
            "code": "0",
            "data": {
                "runningStatus": {"vehicleSpeed": "0", "gearPosition": "p", "engineEnableRunning": "1"},
                "drivingSafetyStatus": {"electricParkBrakeStatus": "0"},
            },
        }
        res_c2 = vehicle.parse_gric_vehicle_status(explicit_parked)
        self.assertEqual(res_c2["security"]["speed_kmh"], 0.0)
        self.assertEqual(res_c2["security"]["gear_label"], "P")
        self.assertIs(res_c2["security"]["is_driving"], False)

        # 补充边界：越界车速丢弃、非 running 节 avgSpeedKmh 忽略、N 挡不判行驶、空报文为 None
        edge_invalid_speed = {
            "code": "0",
            "data": {
                "runningStatus": {"vehicleSpeed": "999", "gearPosition": "n", "engineEnableRunning": "1"},
                "drivingSafetyStatus": {"electricParkBrakeStatus": "0"},
                "additionalMaintenanceStatus": {"avgSpeedKmh": "65"},
            },
        }
        res_edge = vehicle.parse_gric_vehicle_status(edge_invalid_speed)
        self.assertIsNone(res_edge["security"]["speed_kmh"])
        self.assertEqual(res_edge["security"]["gear_label"], "N")
        self.assertIs(res_edge["security"]["is_driving"], False)

        res_empty = vehicle.parse_gric_vehicle_status({})
        self.assertIsNone(res_empty["security"]["speed_kmh"])
        self.assertIsNone(res_empty["security"]["gear_label"])
        self.assertIsNone(res_empty["security"]["is_driving"])


if __name__ == "__main__":
    unittest.main()
