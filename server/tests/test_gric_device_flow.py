# -*- coding: utf-8 -*-
"""GitHub OAuth Device Flow（Server / Windows 零 PAT 自动提取 GRIC 密钥）离线单元测试。"""
from __future__ import annotations

from datetime import datetime, timedelta
import io
import json
import os
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import MagicMock, patch
import zipfile

from fastapi.testclient import TestClient
import requests

from server.config import SHANGHAI_TZ, ServerConfig, load_server_config
from server.crypto import CryptoBox
from server.main import create_app
from server.routers import ADMIN_COOKIE_NAME, CSRF_COOKIE_NAME
from src.lynkco import common
from src.lynkco.gric_seal import (
    DEFAULT_GITHUB_OAUTH_CLIENT_ID,
    resolve_github_oauth_client_id,
    seal_gric_payload,
)


class _FakeClock:
    def __init__(self, dt: datetime) -> None:
        self._dt = dt.astimezone(SHANGHAI_TZ)

    def __call__(self) -> datetime:
        return self._dt

    def advance(self, seconds: float) -> None:
        self._dt = self._dt + timedelta(seconds=float(seconds))


def _mock_resp(payload: dict, status_code: int = 200) -> MagicMock:
    r = MagicMock()
    r.status_code = status_code
    r.headers = {}
    r.json.return_value = payload
    r.text = json.dumps(payload, ensure_ascii=False)
    r.raise_for_status.return_value = None
    return r


def _make_config(tmp_path: Path, **overrides: str) -> ServerConfig:
    env = {
        "RUN_MODE": "self_hosted",
        "SERVER_MASTER_KEY": (bytes([0x66]) * 32).hex(),
        "SERVER_ADMIN_TOKEN": "AdminToken_DeviceFlow_Test_Entropy_123",
        "SERVER_DATA_DIR": str(tmp_path / "data"),
        "MAX_ACCOUNTS": "10",
        "COOKIE_SECURE": "true",
        "REQUIRE_INVITE_CODE": "false",
    }
    env.update(overrides)
    return load_server_config(env)


def _admin_cookies(crypto: CryptoBox, clock: _FakeClock) -> tuple[dict[str, str], dict[str, str]]:
    now_ts = int(clock().timestamp())
    adm_tok = crypto.sign_session({"role": "admin", "sub": "admin", "tv": 1, "exp": now_ts + 3600})
    csrf_tok = crypto.issue_csrf_token()
    return (
        {ADMIN_COOKIE_NAME: adm_tok, CSRF_COOKIE_NAME: csrf_tok},
        {"X-CSRF-Token": csrf_tok},
    )


def _assert_sqlite_has_no_secret(db_path: Path, *secrets_to_check: str) -> None:
    conn = sqlite3.connect(str(db_path))
    try:
        tables = [
            row[0]
            for row in conn.execute(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"
            ).fetchall()
        ]
        for table in tables:
            rows = conn.execute(f'SELECT * FROM "{table}"').fetchall()
            dump = json.dumps(rows, ensure_ascii=False, default=str)
            for secret in secrets_to_check:
                if secret and secret in dump:
                    raise AssertionError(f"SQLite 表 {table} 泄露了敏感令牌")
    finally:
        conn.close()


class TestGricDeviceFlow(unittest.TestCase):
    def setUp(self) -> None:
        common.clear_registered_secrets()
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp_path = Path(self._tmp.name)
        self.cfg = _make_config(self.tmp_path)
        self.crypto = CryptoBox(self.cfg.master_key_bytes)
        self.clock = _FakeClock(datetime(2026, 12, 26, 16, 0, 0, tzinfo=SHANGHAI_TZ))

    def tearDown(self) -> None:
        common.clear_registered_secrets()
        self._tmp.cleanup()

    def test_resolve_github_oauth_client_id_priority(self) -> None:
        self.assertEqual(DEFAULT_GITHUB_OAUTH_CLIENT_ID, "")
        with patch.dict(os.environ, {}, clear=True):
            self.assertEqual(resolve_github_oauth_client_id(), "")
            self.assertEqual(resolve_github_oauth_client_id("  "), "")
            self.assertEqual(resolve_github_oauth_client_id("Iv23liOverride111"), "Iv23liOverride111")

        with patch.dict(os.environ, {"GRIC_GITHUB_OAUTH_CLIENT_ID": "Ov23liEnvClient222"}, clear=True):
            self.assertEqual(resolve_github_oauth_client_id(), "Ov23liEnvClient222")
            self.assertEqual(resolve_github_oauth_client_id("Iv23liOverride111"), "Iv23liOverride111")

    def test_missing_client_id_returns_graceful_fallback_hint(self) -> None:
        http_sess = MagicMock()
        app = create_app(
            self.cfg,
            clock=self.clock,
            session_factory=lambda: http_sess,
            start_scheduler=False,
        )
        app.state.secrets_svc.save_manual(
            {
                "nativeAppKey": "123456789",
                "nativeAppSecret": "TestNativeSecret_DeviceFlow_001",
            }
        )
        svc = app.state.gric_extract_svc
        client = TestClient(app, base_url="https://testserver")
        cookies, csrf_hdr = _admin_cookies(self.crypto, self.clock)

        with patch.dict(os.environ, {}, clear=True):
            res = svc.start_device_flow()
            self.assertFalse(res["ok"])
            self.assertEqual(res["code"], "missing_client_id")
            self.assertTrue(res["needs_client_id"])
            self.assertIsNone(res["session"])
            msg = str(res.get("message") or "")
            self.assertIn("Client ID", msg)
            self.assertTrue("L1" in msg or "免" in msg)

            r_http = client.post(
                "/api/admin/gric-extract/device/start",
                cookies=cookies,
                headers=csrf_hdr,
                json={"sysimg_api": "31"},
            )
            self.assertEqual(r_http.status_code, 200, r_http.text)
            body = r_http.json()
            self.assertFalse(body["ok"])
            self.assertEqual(body["code"], "missing_client_id")
            self.assertTrue(body["needs_client_id"])
            self.assertEqual(http_sess.post.call_count, 0)
            self.assertEqual(http_sess.get.call_count, 0)

    def test_device_flow_auto_fork_dispatch_unseal_and_wipes_token(self) -> None:
        ephemeral_token = "ghu_EPHEMERAL_SERVER_TEST_TOKEN_987654321"
        device_code = "dev_code_server_secret_001"
        extracted_secret = "abcdef0123456789fedcba9876543210"
        client_id = "Iv23liServerDeviceTest99"

        http_sess = MagicMock()
        app = create_app(
            self.cfg,
            clock=self.clock,
            session_factory=lambda: http_sess,
            start_scheduler=False,
        )
        app.state.secrets_svc.save_manual(
            {
                "nativeAppKey": "123456789",
                "nativeAppSecret": "TestNativeSecret_DeviceFlow_001",
            }
        )
        svc = app.state.gric_extract_svc
        svc._bg_poll_interval_sec = 30.0
        client = TestClient(app, base_url="https://testserver")
        cookies, csrf_hdr = _admin_cookies(self.crypto, self.clock)

        # 未登录与缺失 CSRF 必须拦截
        r_unauth = client.get("/api/admin/gric-extract/device/status")
        self.assertEqual(r_unauth.status_code, 401)
        r_no_csrf = client.post(
            "/api/admin/gric-extract/device/start",
            cookies=cookies,
            json={"client_id": client_id},
        )
        self.assertEqual(r_no_csrf.status_code, 403)
        self.assertEqual(r_no_csrf.json()["code"], "csrf_invalid")

        state_tracker: dict[str, object] = {
            "oauth_polls": 0,
            "forked": False,
            "dispatched_pub": "",
            "dispatched_nonce": "",
            "zip_bytes": b"",
            "artifact_deleted": 0,
        }
        created_iso = self.clock().isoformat()

        def _fake_post(url: str, **kwargs):
            if url == "https://github.com/login/device/code":
                return _mock_resp(
                    {
                        "device_code": device_code,
                        "user_code": "WXYZ-1234",
                        "verification_uri": "https://github.com/login/device",
                        "expires_in": 900,
                        "interval": 5,
                    }
                )
            if url == "https://github.com/login/oauth/access_token":
                state_tracker["oauth_polls"] = int(state_tracker["oauth_polls"]) + 1
                cnt = int(state_tracker["oauth_polls"])
                if cnt == 1:
                    return _mock_resp({"error": "authorization_pending"})
                if cnt == 2:
                    return _mock_resp({"error": "slow_down", "interval": 10})
                return _mock_resp({"access_token": ephemeral_token, "token_type": "bearer"})
            if url == "https://api.github.com/repos/zimiaonei/lynkco-shizuku-auto/forks":
                state_tracker["forked"] = True
                return _mock_resp({"full_name": "forkowner/lynkco-shizuku-auto"}, 202)
            if url == "https://api.github.com/repos/forkowner/lynkco-shizuku-auto/actions/workflows/extract-gric-secret.yml/dispatches":
                body = kwargs.get("json") or {}
                inputs = body.get("inputs") or {}
                pub = str(inputs.get("sealed_pub_key") or "")
                nonce = str(inputs.get("job_nonce") or "")
                state_tracker["dispatched_pub"] = pub
                state_tracker["dispatched_nonce"] = nonce
                sealed = seal_gric_payload(
                    pub,
                    {
                        "gricSecret": extracted_secret,
                        "apkVersion": "4.3.3",
                        "verifiedBy": "online_dual_probe_no_har",
                    },
                    job_nonce=nonce,
                )
                zbuf = io.BytesIO()
                with zipfile.ZipFile(zbuf, "w") as zf:
                    zf.writestr(f"gric-sealed-{nonce}.json", json.dumps({"sealed_envelope": sealed}))
                state_tracker["zip_bytes"] = zbuf.getvalue()
                return _mock_resp({}, 204)
            raise AssertionError(f"Unexpected POST: {url}")

        def _fake_get(url: str, **kwargs):
            if url == "https://api.github.com/repos/zimiaonei/lynkco-shizuku-auto":
                return _mock_resp(
                    {
                        "full_name": "zimiaonei/lynkco-shizuku-auto",
                        "permissions": {"push": False, "admin": False},
                    }
                )
            if url == "https://api.github.com/user":
                return _mock_resp({"login": "forkowner"})
            if url == "https://api.github.com/repos/forkowner/lynkco-shizuku-auto":
                if state_tracker["forked"]:
                    return _mock_resp({"full_name": "forkowner/lynkco-shizuku-auto"})
                return _mock_resp({"message": "Not Found"}, 404)
            if url == "https://api.github.com/repos/forkowner/lynkco-shizuku-auto/actions/workflows/extract-gric-secret.yml/runs":
                return _mock_resp(
                    {
                        "workflow_runs": [
                            {
                                "id": 88001,
                                "created_at": created_iso,
                                "status": "completed",
                                "conclusion": "success",
                                "html_url": "https://github.com/forkowner/lynkco-shizuku-auto/actions/runs/88001",
                            }
                        ]
                    }
                )
            if url == "https://api.github.com/repos/forkowner/lynkco-shizuku-auto/actions/runs/88001/artifacts":
                nonce = str(state_tracker["dispatched_nonce"])
                zb = bytes(state_tracker["zip_bytes"])  # type: ignore[arg-type]
                return _mock_resp(
                    {"artifacts": [{"id": 501, "name": f"gric-sealed-{nonce}", "size_in_bytes": len(zb)}]}
                )
            if url == "https://api.github.com/repos/forkowner/lynkco-shizuku-auto/actions/artifacts/501/zip":
                zr = MagicMock()
                zr.status_code = 200
                zr.content = state_tracker["zip_bytes"]
                return zr
            raise AssertionError(f"Unexpected GET: {url}")

        def _fake_put(url: str, **kwargs):
            if url == "https://api.github.com/repos/forkowner/lynkco-shizuku-auto/actions/permissions":
                return _mock_resp({}, 204)
            raise AssertionError(f"Unexpected PUT: {url}")

        def _fake_delete(url: str, **kwargs):
            if url == "https://api.github.com/repos/forkowner/lynkco-shizuku-auto/actions/artifacts/501":
                state_tracker["artifact_deleted"] = int(state_tracker["artifact_deleted"]) + 1
                return _mock_resp({}, 204)
            raise AssertionError(f"Unexpected DELETE: {url}")

        http_sess.post.side_effect = _fake_post
        http_sess.get.side_effect = _fake_get
        http_sess.put.side_effect = _fake_put
        http_sess.delete.side_effect = _fake_delete

        try:
            # 1. 启动 Device Flow
            r_start = client.post(
                "/api/admin/gric-extract/device/start",
                cookies=cookies,
                headers=csrf_hdr,
                json={"client_id": client_id, "sysimg_api": "31"},
            )
            self.assertEqual(r_start.status_code, 200, r_start.text)
            start_body = r_start.json()
            self.assertTrue(start_body["ok"])
            self.assertEqual(start_body["session"]["state"], "awaiting_device_auth")
            self.assertEqual(start_body["session"]["user_code"], "WXYZ-1234")
            self.assertEqual(start_body["session"]["verification_uri"], "https://github.com/login/device")
            self.assertNotIn(device_code, r_start.text)

            # 2. 第 1 次轮询: authorization_pending
            r_p1 = client.get("/api/admin/gric-extract/device/status", cookies=cookies)
            self.assertEqual(r_p1.status_code, 200, r_p1.text)
            self.assertEqual(r_p1.json()["session"]["state"], "awaiting_device_auth")

            # 3. 第 2 次轮询: slow_down -> interval 更新为 10
            r_p2 = client.get("/api/admin/gric-extract/device/status", cookies=cookies)
            self.assertEqual(r_p2.status_code, 200, r_p2.text)
            self.assertEqual(r_p2.json()["session"]["state"], "awaiting_device_auth")
            self.assertEqual(r_p2.json()["session"]["poll_interval_sec"], 10)

            # 4. 第 3 次轮询: 返回 access_token -> 自动 Fork -> 派发 workflow -> queued
            r_p3 = client.get("/api/admin/gric-extract/device/status", cookies=cookies)
            self.assertEqual(r_p3.status_code, 200, r_p3.text)
            p3_sess = r_p3.json()["session"]
            self.assertEqual(p3_sess["state"], "queued")
            self.assertEqual(p3_sess["target_repo"], "forkowner/lynkco-shizuku-auto")
            self.assertTrue(state_tracker["forked"])
            self.assertNotIn(ephemeral_token, r_p3.text)
            # 确认已注册脱敏
            self.assertNotIn(ephemeral_token, common.redact_text(f"Bearer {ephemeral_token}"))

            # 5. 第 4 次轮询: 下载 Artifact ZIP -> 解密 CCSEAL1. -> 写入 system_secrets -> 擦除临时 Token
            r_p4 = client.get("/api/admin/gric-extract/device/status", cookies=cookies)
            self.assertEqual(r_p4.status_code, 200, r_p4.text)
            p4_sess = r_p4.json()["session"]
            self.assertEqual(p4_sess["state"], "completed", p4_sess)
            self.assertEqual(p4_sess["apk_version"], "4.3.3")
            self.assertEqual(p4_sess["verified_by"], "online_dual_probe_no_har")
            self.assertNotIn(ephemeral_token, r_p4.text)
            self.assertNotIn(extracted_secret, r_p4.text)

            self.assertEqual(app.state.secrets_svc.get_secrets()["gricSecret"], extracted_secret)
            self.assertEqual(state_tracker["artifact_deleted"], 1)

            # 内存临时 Token 与一次性私钥必须已清零
            self.assertEqual(svc._ephemeral_gh_token, "")
            self.assertEqual((svc._session or {}).get("ephemeral_gh_token", ""), "")
            self.assertEqual((svc._session or {}).get("priv_raw", b""), b"")
            self.assertEqual((svc._session or {}).get("device_code", ""), "")

            # SQLite 任意表绝不能含 ephemeral_gh_token 或 device_code
            _assert_sqlite_has_no_secret(self.cfg.db_path, ephemeral_token, device_code)
        finally:
            svc.stop_background_poller()

    def test_device_flow_cancel_and_error_wipe_ephemeral_token(self) -> None:
        ephemeral_token = "ghu_EPHEMERAL_CANCEL_AND_ERR_TOKEN_555"
        device_code = "dev_code_cancel_002"
        client_id = "Iv23liServerCancelTest88"

        http_sess = MagicMock()
        app = create_app(
            self.cfg,
            clock=self.clock,
            session_factory=lambda: http_sess,
            start_scheduler=False,
        )
        app.state.secrets_svc.save_manual(
            {
                "nativeAppKey": "123456789",
                "nativeAppSecret": "TestNativeSecret_DeviceFlow_001",
            }
        )
        svc = app.state.gric_extract_svc
        svc._bg_poll_interval_sec = 30.0
        client = TestClient(app, base_url="https://testserver")
        cookies, csrf_hdr = _admin_cookies(self.crypto, self.clock)

        # Case A: Fork 失败时在 finally 擦除内存 ephemeral_gh_token
        def _err_post(url: str, **kwargs):
            if url == "https://github.com/login/device/code":
                return _mock_resp(
                    {
                        "device_code": device_code,
                        "user_code": "ERRR-0001",
                        "verification_uri": "https://github.com/login/device",
                        "expires_in": 900,
                        "interval": 5,
                    }
                )
            if url == "https://github.com/login/oauth/access_token":
                return _mock_resp({"access_token": ephemeral_token, "token_type": "bearer"})
            if url == "https://api.github.com/repos/zimiaonei/lynkco-shizuku-auto/forks":
                return _mock_resp({"message": f"fork forbidden {ephemeral_token}"}, 403)
            raise AssertionError(f"Unexpected POST: {url}")

        def _err_get(url: str, **kwargs):
            if url == "https://api.github.com/repos/zimiaonei/lynkco-shizuku-auto":
                return _mock_resp({"permissions": {"push": False}})
            if url == "https://api.github.com/user":
                return _mock_resp({"login": "someone"})
            if url == "https://api.github.com/repos/someone/lynkco-shizuku-auto":
                return _mock_resp({"message": "Not Found"}, 404)
            raise AssertionError(f"Unexpected GET: {url}")

        http_sess.post.side_effect = _err_post
        http_sess.get.side_effect = _err_get

        try:
            r_start = client.post(
                "/api/admin/gric-extract/device/start",
                cookies=cookies,
                headers=csrf_hdr,
                json={"client_id": client_id},
            )
            self.assertEqual(r_start.status_code, 200)
            r_fail = client.get("/api/admin/gric-extract/device/status", cookies=cookies)
            self.assertEqual(r_fail.status_code, 200)
            self.assertEqual(r_fail.json()["session"]["state"], "failed")
            self.assertNotIn(ephemeral_token, r_fail.text)
            self.assertEqual(svc._ephemeral_gh_token, "")
            self.assertEqual((svc._session or {}).get("ephemeral_gh_token", ""), "")
            _assert_sqlite_has_no_secret(self.cfg.db_path, ephemeral_token, device_code)

            # Case B: 取消接口必须校验 CSRF 且彻底清空会话与内存令牌
            r_start2 = client.post(
                "/api/admin/gric-extract/device/start",
                cookies=cookies,
                headers=csrf_hdr,
                json={"client_id": client_id},
            )
            self.assertEqual(r_start2.status_code, 200)
            r_cancel_no_csrf = client.post("/api/admin/gric-extract/device/cancel", cookies=cookies)
            self.assertEqual(r_cancel_no_csrf.status_code, 403)
            self.assertEqual(r_cancel_no_csrf.json()["code"], "csrf_invalid")

            r_cancel = client.post(
                "/api/admin/gric-extract/device/cancel",
                cookies=cookies,
                headers=csrf_hdr,
            )
            self.assertEqual(r_cancel.status_code, 200, r_cancel.text)
            self.assertIsNone(r_cancel.json()["session"])
            self.assertEqual(svc._ephemeral_gh_token, "")
            self.assertIsNone(svc._session)
        finally:
            svc.stop_background_poller()

    def test_start_device_flow_network_error_returns_400(self) -> None:
        http_sess = MagicMock()
        http_sess.post.side_effect = requests.ConnectionError("dns lookup failed for github.com")
        app = create_app(
            self.cfg,
            clock=self.clock,
            session_factory=lambda: http_sess,
            start_scheduler=False,
        )
        svc = app.state.gric_extract_svc
        client = TestClient(app, base_url="https://testserver")
        cookies, csrf_hdr = _admin_cookies(self.crypto, self.clock)

        with self.assertRaises(RuntimeError):
            svc.start_device_flow(client_id="Iv23liNetFailClient11")

        r = client.post(
            "/api/admin/gric-extract/device/start",
            cookies=cookies,
            headers=csrf_hdr,
            json={"client_id": "Iv23liNetFailClient11"},
        )
        self.assertEqual(r.status_code, 400, r.text)
        self.assertEqual(r.json()["code"], "gric_device_flow_start_failed")
        self.assertIsNone(svc._session)

    def test_superseded_session_during_preparing_fork_does_not_overwrite_newer_session(self) -> None:
        old_token = "ghu_ORPHANED_OLD_SESSION_TOKEN_111"
        new_device_code = "dev_code_newer_session_222"
        http_sess = MagicMock()
        app = create_app(
            self.cfg,
            clock=self.clock,
            session_factory=lambda: http_sess,
            start_scheduler=False,
        )
        svc = app.state.gric_extract_svc
        svc._bg_poll_interval_sec = 30.0
        post_calls: dict[str, int] = {"device_code": 0}

        def _fake_post(url: str, **kwargs):
            if url == "https://github.com/login/device/code":
                post_calls["device_code"] += 1
                if post_calls["device_code"] == 1:
                    return _mock_resp(
                        {
                            "device_code": "dev_code_old_111",
                            "user_code": "OLD-1111",
                            "verification_uri": "https://github.com/login/device",
                            "expires_in": 900,
                            "interval": 5,
                        }
                    )
                return _mock_resp(
                    {
                        "device_code": new_device_code,
                        "user_code": "NEW-2222",
                        "verification_uri": "https://github.com/login/device",
                        "expires_in": 900,
                        "interval": 5,
                    }
                )
            if url == "https://github.com/login/oauth/access_token":
                return _mock_resp({"access_token": old_token, "token_type": "bearer"})
            if url.endswith("/dispatches"):
                return _mock_resp({}, 204)
            raise AssertionError(f"Unexpected POST: {url}")

        def _fake_get(url: str, **kwargs):
            if url == "https://api.github.com/repos/zimiaonei/lynkco-shizuku-auto":
                # 模拟在 preparing_fork 期间并发启动新会话，抢占旧会话
                svc.start_device_flow(client_id="Iv23liNewerClient02")
                return _mock_resp({"permissions": {"push": True}})
            raise AssertionError(f"Unexpected GET: {url}")

        http_sess.post.side_effect = _fake_post
        http_sess.get.side_effect = _fake_get

        try:
            svc.start_device_flow(client_id="Iv23liOlderClient01")
            old_session = svc._session
            assert old_session is not None

            res = svc.poll_device_flow()
            self.assertTrue(res["ok"])
            # 必须保留新会话状态，绝不被旧会话的 queued 状态覆盖
            self.assertIsNot(svc._session, old_session)
            assert svc._session is not None
            self.assertEqual(svc._session["user_code"], "NEW-2222")
            self.assertEqual(svc._session["state"], "awaiting_device_auth")
            self.assertEqual(svc._session["device_code"], new_device_code)
            self.assertEqual(svc._session["job_nonce"], "")
            self.assertIsNone(svc._bg_thread)

            # 被取代的旧会话临时令牌与私钥必须已擦除
            self.assertEqual(old_session["ephemeral_gh_token"], "")
            self.assertEqual(old_session["priv_raw"], b"")
            self.assertEqual(svc._ephemeral_gh_token, "")
        finally:
            svc.stop_background_poller()


if __name__ == "__main__":
    unittest.main()
