# -*- coding: utf-8 -*-
"""Stage 1 Task 3: 30 天免登与全模式邀请码动态开关离线测试。"""
from __future__ import annotations

from datetime import datetime
from pathlib import Path
import tempfile
import unittest

from fastapi.testclient import TestClient

from server.config import SHANGHAI_TZ, ServerConfig
from server.legal import LEGAL_VERSION
from server.tests.test_server_api import _FakeClock, _make_config, _make_gateway_session
from src.lynkco import common


def _extract_cookie_header(headers: list[str], cookie_name: str) -> str:
    prefix = f"{cookie_name}="
    for header in headers:
        if header.startswith(prefix):
            return header
    raise AssertionError(f"Missing Set-Cookie header for {cookie_name}: {headers!r}")


class TestInviteToggleAndRememberMe(unittest.TestCase):
    def setUp(self) -> None:
        common.clear_registered_secrets()
        self._tmpdir = tempfile.TemporaryDirectory()
        self.tmp_path = Path(self._tmpdir.name)
        self.clock = _FakeClock(datetime(2026, 12, 17, 10, 0, 0, tzinfo=SHANGHAI_TZ))
        self.gateway_session = _make_gateway_session()

    def tearDown(self) -> None:
        common.clear_registered_secrets()
        self._tmpdir.cleanup()

    def _build_app(self, *, run_mode: str = "public", **env_overrides: str):
        from server.main import create_app

        cfg = _make_config(
            self.tmp_path,
            RUN_MODE=run_mode,
            **env_overrides,
        )
        app = create_app(
            cfg,
            session_factory=lambda: self.gateway_session,
            clock=self.clock,
            start_scheduler=False,
        )
        return cfg, app

    @staticmethod
    def _csrf_headers(client: TestClient) -> dict[str, str]:
        csrf = client.cookies.get("lky_csrf")
        if not csrf:
            client.get("/api/public/info")
            csrf = client.cookies.get("lky_csrf")
        assert csrf, "lky_csrf cookie should be seeded on GET"
        return {"X-CSRF-Token": csrf}

    def _setup_admin_and_secrets(self, client: TestClient, cfg: ServerConfig) -> dict[str, str]:
        headers = self._csrf_headers(client)
        r_login = client.post(
            "/api/admin/login",
            json={"token": cfg.admin_token, "remember_me": True},
            headers=headers,
        )
        self.assertEqual(r_login.status_code, 200, r_login.text)
        r_sec = client.put(
            "/api/admin/secrets/manual",
            json={
                "nativeAppKey": "100000001",
                "nativeAppSecret": "Task3MockAppSecret_32Chars_Keep0",
                "nativeAppCode": "Task3NativeCode_001",
                "loginAppCode": "Task3LoginCode_002",
            },
            headers=headers,
        )
        self.assertEqual(r_sec.status_code, 200, r_sec.text)
        return headers

    def _register_sms_user(
        self,
        client: TestClient,
        *,
        mobile: str,
        invite_code: str = "",
        password: str = "UserPass!2026",
    ) -> None:
        headers = self._csrf_headers(client)
        r_init = client.post(
            "/api/auth/geetest/init",
            json={
                "mobile": mobile,
                "mode": "register",
                "invite_code": invite_code,
                "legal_accepted": True,
                "legal_version": LEGAL_VERSION,
            },
            headers=headers,
        )
        self.assertEqual(r_init.status_code, 200, r_init.text)
        sid = r_init.json()["geetest_session_id"]
        r_sms = client.post(
            "/api/auth/sms/send",
            json={
                "geetest_session_id": sid,
                "mobile": mobile,
                "lot_number": "lot-task3",
                "captcha_output": "out-task3",
                "pass_token": "pass-task3",
                "gen_time": "1700000000",
            },
            headers=headers,
        )
        self.assertEqual(r_sms.status_code, 200, r_sms.text)
        r_comp = client.post(
            "/api/auth/sms/complete",
            json={
                "geetest_session_id": sid,
                "mobile": mobile,
                "verification_code": "123456",
                "password": password,
                "schedule_window": "early_morning",
                "do_share": True,
                "energy_delay_sec": 5,
            },
            headers=headers,
        )
        self.assertEqual(r_comp.status_code, 200, r_comp.text)

    def test_admin_remember_me_ttl_is_30_days(self) -> None:
        cfg, app = self._build_app(run_mode="public")
        with TestClient(app, base_url="https://lynkco.example.com") as client:
            headers = self._csrf_headers(client)

            r_rem = client.post(
                "/api/admin/login",
                json={"token": cfg.admin_token, "remember_me": True},
                headers=headers,
            )
            self.assertEqual(r_rem.status_code, 200, r_rem.text)
            self.assertEqual(r_rem.json()["session_ttl_sec"], 2592000)
            self.assertTrue(r_rem.json()["remember_me"])
            adm_cookie = _extract_cookie_header(
                r_rem.headers.get_list("set-cookie"), "lky_admin_session"
            )
            self.assertIn("Max-Age=2592000", adm_cookie)

            r_no_rem = client.post(
                "/api/admin/login",
                json={"token": cfg.admin_token, "remember_me": False},
                headers=headers,
            )
            self.assertEqual(r_no_rem.status_code, 200, r_no_rem.text)
            self.assertEqual(r_no_rem.json()["session_ttl_sec"], 43200)
            self.assertFalse(r_no_rem.json()["remember_me"])
            adm_cookie_short = _extract_cookie_header(
                r_no_rem.headers.get_list("set-cookie"), "lky_admin_session"
            )
            self.assertIn("Max-Age=43200", adm_cookie_short)

    def test_user_login_remember_me_ttl_is_30_days(self) -> None:
        cfg, app = self._build_app(run_mode="self_hosted", COOKIE_SECURE="false", REQUIRE_INVITE_CODE="false")
        with TestClient(app) as client:
            self._setup_admin_and_secrets(client, cfg)
            mobile = "13800138111"
            password = "UserPass!2026"
            self._register_sms_user(client, mobile=mobile, password=password)

            headers = self._csrf_headers(client)
            self.assertEqual(client.post("/api/auth/logout", headers=headers).status_code, 200)

            # Explicit remember_me=True -> 30 days (2,592,000 s) for both session and vault cookies
            r_login = client.post(
                "/api/auth/login",
                json={"identifier": mobile, "password": password, "remember_me": True},
                headers=headers,
            )
            self.assertEqual(r_login.status_code, 200, r_login.text)
            self.assertEqual(r_login.json()["session_ttl_sec"], 2592000)
            self.assertTrue(r_login.json()["remember_me"])
            cookies_30d = r_login.headers.get_list("set-cookie")
            self.assertIn("Max-Age=2592000", _extract_cookie_header(cookies_30d, "lky_user_session"))
            self.assertIn("Max-Age=2592000", _extract_cookie_header(cookies_30d, "lky_user_vault"))

            # Vault unlock keeps Max-Age aligned with the 30-day session
            r_unlock = client.post(
                "/api/account/vault/unlock",
                json={"password": password},
                headers=headers,
            )
            self.assertEqual(r_unlock.status_code, 200, r_unlock.text)
            self.assertIn(
                "Max-Age=2592000",
                _extract_cookie_header(r_unlock.headers.get_list("set-cookie"), "lky_user_vault"),
            )

            # Password update preserves 30-day session & vault TTL
            new_password = "UserPass!2027"
            r_pw = client.put(
                "/api/account/password",
                json={"old_password": password, "new_password": new_password},
                headers=headers,
            )
            self.assertEqual(r_pw.status_code, 200, r_pw.text)
            pw_cookies = r_pw.headers.get_list("set-cookie")
            self.assertIn("Max-Age=2592000", _extract_cookie_header(pw_cookies, "lky_user_session"))
            self.assertIn("Max-Age=2592000", _extract_cookie_header(pw_cookies, "lky_user_vault"))

            # Explicit remember_me=False -> 7 days (604,800 s)
            r_short = client.post(
                "/api/auth/login",
                json={"identifier": mobile, "password": new_password, "remember_me": False},
                headers=headers,
            )
            self.assertEqual(r_short.status_code, 200, r_short.text)
            self.assertEqual(r_short.json()["session_ttl_sec"], 604800)
            self.assertFalse(r_short.json()["remember_me"])
            cookies_7d = r_short.headers.get_list("set-cookie")
            self.assertIn("Max-Age=604800", _extract_cookie_header(cookies_7d, "lky_user_session"))
            self.assertIn("Max-Age=604800", _extract_cookie_header(cookies_7d, "lky_user_vault"))

            # Omitted remember_me defaults to True (30 days)
            r_default = client.post(
                "/api/auth/login",
                json={"identifier": mobile, "password": new_password},
                headers=headers,
            )
            self.assertEqual(r_default.status_code, 200, r_default.text)
            self.assertEqual(r_default.json()["session_ttl_sec"], 2592000)
            self.assertTrue(r_default.json()["remember_me"])

    def test_public_mode_allows_disabling_invite_code_and_enforces_slots(self) -> None:
        from server.config import load_server_config

        # load_server_config in public mode defaults to True, allows explicit false
        pub_default = load_server_config(
            {
                "RUN_MODE": "public",
                "SERVER_MASTER_KEY": (bytes([0x41]) * 32).hex(),
                "SERVER_ADMIN_TOKEN": "AdminToken_Config_Test_Entropy_123",
                "SERVER_DATA_DIR": str(self.tmp_path / "cfg_default"),
            }
        )
        self.assertTrue(pub_default.require_invite_code)
        pub_disabled = load_server_config(
            {
                "RUN_MODE": "public",
                "SERVER_MASTER_KEY": (bytes([0x41]) * 32).hex(),
                "SERVER_ADMIN_TOKEN": "AdminToken_Config_Test_Entropy_123",
                "SERVER_DATA_DIR": str(self.tmp_path / "cfg_disabled"),
                "REQUIRE_INVITE_CODE": "false",
            }
        )
        self.assertFalse(pub_disabled.require_invite_code)

        cfg, app = self._build_app(run_mode="public", MAX_ACCOUNTS="1")
        with TestClient(app, base_url="https://lynkco.example.com") as client:
            # Public mode defaults to require_invite_code=True
            self.assertTrue(client.get("/api/public/info").json()["require_invite_code"])

            admin_headers = self._setup_admin_and_secrets(client, cfg)
            r_disable = client.patch(
                "/api/admin/settings",
                json={"require_invite_code": False},
                headers=admin_headers,
            )
            self.assertEqual(r_disable.status_code, 200, r_disable.text)
            self.assertFalse(r_disable.json()["settings"]["require_invite_code"])
            self.assertFalse(client.get("/api/public/info").json()["require_invite_code"])
            self.assertFalse(
                client.get("/api/admin/overview").json()["settings"]["require_invite_code"]
            )

            # Registration succeeds without invite code while slots are available
            self._register_sms_user(client, mobile="13800138201", invite_code="")

            # Second registration is still blocked by MAX_ACCOUNTS=1 slot cap
            r_full = client.post(
                "/api/auth/geetest/init",
                json={
                    "mobile": "13800138202",
                    "mode": "register",
                    "invite_code": "",
                    "legal_accepted": True,
                    "legal_version": LEGAL_VERSION,
                },
                headers=self._csrf_headers(client),
            )
            self.assertEqual(r_full.status_code, 409, r_full.text)
            self.assertEqual(r_full.json()["code"], "quota_exceeded")

            # Re-enable require_invite_code and expand slots -> missing invite rejected with 403
            r_enable = client.patch(
                "/api/admin/settings",
                json={"require_invite_code": True, "max_accounts": 3},
                headers=admin_headers,
            )
            self.assertEqual(r_enable.status_code, 200, r_enable.text)
            self.assertTrue(r_enable.json()["settings"]["require_invite_code"])
            self.assertTrue(client.get("/api/public/info").json()["require_invite_code"])

            r_need_inv = client.post(
                "/api/auth/geetest/init",
                json={
                    "mobile": "13800138202",
                    "mode": "register",
                    "invite_code": "",
                    "legal_accepted": True,
                    "legal_version": LEGAL_VERSION,
                },
                headers=self._csrf_headers(client),
            )
            self.assertEqual(r_need_inv.status_code, 403, r_need_inv.text)
            self.assertEqual(r_need_inv.json()["code"], "invite_required")


if __name__ == "__main__":
    unittest.main()
