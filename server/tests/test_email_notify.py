# -*- coding: utf-8 -*-
"""Stage 1 Task 2: QQ / Outlook / 自定义 SMTP 邮箱推送与双模式 SSRF 防护离线单测。"""
from __future__ import annotations

from datetime import datetime
import json
import socket
import tempfile
import unittest
from unittest.mock import MagicMock, patch

from fastapi.testclient import TestClient

from server.main import create_app
from server.config import SHANGHAI_TZ, ServerConfig
from server.legal import LEGAL_VERSION
from server.tests.test_server_api import _FakeClock, _make_config, _make_gateway_session
from src.lynkco import common


def _make_migration_json(tag: str = "2001") -> str:
    return json.dumps(
        {
            "version": 1,
            "token": f"bearerEMAIL_AT_{tag}",
            "refreshToken": f"EMAIL_RT_{tag}",
            "deviceId": f"DEV-EMAIL-{tag}",
            "userId": f"8800{tag}",
            "expireAt": 1900000000000,
            "refreshExpireAt": 1902000000000,
        }
    )


def _fake_public_getaddrinfo(host: str, port: object = None, *args: object, **kwargs: object):
    return [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("1.1.1.1", int(port or 465)))]


class TestEmailNotifyAndSSRF(unittest.TestCase):
    def setUp(self) -> None:
        common.clear_registered_secrets()
        self._tmpdir = tempfile.TemporaryDirectory()
        self.tmp_path = self._tmpdir.name
        self.clock = _FakeClock(datetime(2026, 12, 26, 10, 0, 0, tzinfo=SHANGHAI_TZ))
        self.gateway_session = _make_gateway_session()

    def tearDown(self) -> None:
        common.clear_registered_secrets()
        self._tmpdir.cleanup()

    def _build_app(self, *, run_mode: str = "public", **env_overrides: str):
        from pathlib import Path

        cfg = _make_config(
            Path(self.tmp_path),
            RUN_MODE=run_mode,
            PUBLIC_BASE_URL="https://cloudcheck.example.com",
            COOKIE_SECURE="true" if run_mode == "public" else "false",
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
    def _csrf(client: TestClient) -> dict[str, str]:
        csrf = client.cookies.get("lky_csrf")
        if not csrf:
            client.get("/api/public/info")
            csrf = client.cookies.get("lky_csrf")
        assert csrf
        return {"X-CSRF-Token": csrf}

    def _admin_bootstrap(self, client: TestClient, cfg: ServerConfig) -> dict[str, str]:
        headers = self._csrf(client)
        r = client.post("/api/admin/login", json={"token": cfg.admin_token}, headers=headers)
        self.assertEqual(r.status_code, 200, r.text)
        r_sec = client.put(
            "/api/admin/secrets/manual",
            json={
                "nativeAppKey": "100000001",
                "nativeAppSecret": "EmailMockSecret_32Chars_0001",
                "nativeAppCode": "EmailNative_001",
                "loginAppCode": "EmailLogin_002",
            },
            headers=headers,
        )
        self.assertEqual(r_sec.status_code, 200, r_sec.text)
        return headers

    def test_qq_and_outlook_presets_match_spec(self) -> None:
        from src.lynkco.notify import EMAIL_SMTP_PRESETS, validate_email_smtp_config

        self.assertIn("qq", EMAIL_SMTP_PRESETS)
        self.assertIn("outlook", EMAIL_SMTP_PRESETS)
        self.assertIn("custom", EMAIL_SMTP_PRESETS)

        qq = EMAIL_SMTP_PRESETS["qq"]
        self.assertEqual(qq["host"], "smtp.qq.com")
        self.assertEqual(qq["port"], 465)
        self.assertEqual(qq["security"], "ssl")

        outlook = EMAIL_SMTP_PRESETS["outlook"]
        self.assertEqual(outlook["host"], "smtp-mail.outlook.com")
        self.assertEqual(outlook["port"], 587)
        self.assertEqual(outlook["security"], "starttls")

        norm_qq = validate_email_smtp_config(
            {
                "preset": "qq",
                "username": "12345678@qq.com",
                "password": "qq_auth_code_secret_01",
                "recipients": "12345678@qq.com",
            },
            run_mode="public",
            dns_resolver=lambda host: ["1.1.1.1"],
        )
        self.assertEqual(norm_qq["host"], "smtp.qq.com")
        self.assertEqual(norm_qq["port"], 465)
        self.assertEqual(norm_qq["security"], "ssl")
        self.assertEqual(norm_qq["recipients"], ["12345678@qq.com"])

        norm_ol = validate_email_smtp_config(
            {
                "preset": "outlook",
                "username": "driver@outlook.com",
                "password": "outlook_app_pwd_secret_01",
                "recipients": "driver@outlook.com, backup@example.com",
            },
            run_mode="public",
            dns_resolver=lambda host: ["8.8.8.8"],
        )
        self.assertEqual(norm_ol["host"], "smtp-mail.outlook.com")
        self.assertEqual(norm_ol["port"], 587)
        self.assertEqual(norm_ol["security"], "starttls")
        self.assertEqual(norm_ol["recipients"], ["driver@outlook.com", "backup@example.com"])

    def test_public_mode_blocks_private_dns_and_plaintext_smtp(self) -> None:
        from src.lynkco.notify import send_email_notification, validate_email_smtp_config

        base_cfg = {
            "preset": "custom",
            "host": "evil.example.com",
            "port": 465,
            "security": "ssl",
            "username": "user@example.com",
            "password": "smtp_secret_password_99",
            "recipients": "user@example.com",
        }

        # DNS 解析后落入私网 / 回环 / CGNAT / 元数据 / 保留地址均必须在 public 模式拒绝
        for bad_ip in (
            "10.0.0.5",
            "127.0.0.1",
            "100.64.0.9",
            "192.168.1.50",
            "172.16.0.8",
            "169.254.169.254",
            "::1",
            "::ffff:10.0.0.1",
            "0.0.0.0",
            "224.0.0.1",
            "240.0.0.1",
        ):
            with self.assertRaises(ValueError, msg=f"public mode must reject DNS -> {bad_ip}"):
                validate_email_smtp_config(
                    base_cfg,
                    run_mode="public",
                    dns_resolver=lambda host, ip=bad_ip: [ip],
                )

        # 发送阶段同样拦截 DNS 解析为私网的地址
        mock_factory = MagicMock()
        with self.assertRaises(ValueError):
            send_email_notification(
                base_cfg,
                "测试",
                "正文",
                run_mode="public",
                smtp_factory=mock_factory,
                dns_resolver=lambda host: ["10.0.0.5"],
            )
        mock_factory.assert_not_called()

        # public 模式拒绝 security="none"
        with self.assertRaises(ValueError):
            validate_email_smtp_config(
                {**base_cfg, "security": "none", "port": 25},
                run_mode="public",
                dns_resolver=lambda host: ["1.1.1.1"],
            )

        # public 模式拒绝字面私网 / CGNAT / 回环 / localhost
        for bad_host in ("10.0.0.5", "127.0.0.1", "100.64.0.9", "localhost", "169.254.169.254"):
            with self.assertRaises(ValueError, msg=f"public mode must reject host {bad_host}"):
                validate_email_smtp_config(
                    {**base_cfg, "host": bad_host},
                    run_mode="public",
                    dns_resolver=lambda host: ["1.1.1.1"],
                )

        # self_hosted 允许局域网 192.168.1.50 + security="none"
        lan_cfg = validate_email_smtp_config(
            {
                **base_cfg,
                "host": "192.168.1.50",
                "port": 25,
                "security": "none",
                "username": "",
                "password": "",
            },
            run_mode="self_hosted",
        )
        self.assertEqual(lan_cfg["host"], "192.168.1.50")
        self.assertEqual(lan_cfg["port"], 25)
        self.assertEqual(lan_cfg["security"], "none")

        # self_hosted 仍阻断云元数据地址 169.254.169.254 / metadata.google.internal / DNS 指向元数据
        for meta_host in ("169.254.169.254", "metadata.google.internal", "100.100.100.200"):
            with self.assertRaises(ValueError, msg=f"self_hosted must reject {meta_host}"):
                validate_email_smtp_config(
                    {**base_cfg, "host": meta_host, "security": "none", "port": 25},
                    run_mode="self_hosted",
                )
        with self.assertRaises(ValueError):
            validate_email_smtp_config(
                {**base_cfg, "host": "evil-meta.example.com", "security": "none", "port": 25},
                run_mode="self_hosted",
                dns_resolver=lambda host: ["169.254.169.254"],
            )

    def test_send_email_ssl_and_starttls_with_mock_smtp(self) -> None:
        from src.lynkco.notify import send_email_notification, send_notifications_for_account

        qq_secret = "QQ_AUTH_CODE_SUPER_SECRET_12345"
        outlook_secret = "OUTLOOK_APP_PWD_SUPER_SECRET_67890"

        # 1) QQ 465 SSL -> SMTP_SSL
        ssl_client = MagicMock()
        plain_client = MagicMock()
        with patch("src.lynkco.notify.smtplib.SMTP_SSL", return_value=ssl_client) as mock_ssl, patch(
            "src.lynkco.notify.smtplib.SMTP", return_value=plain_client
        ) as mock_smtp:
            res_qq = send_email_notification(
                {
                    "preset": "qq",
                    "username": "12345678@qq.com",
                    "password": qq_secret,
                    "recipients": "12345678@qq.com",
                },
                "签到日报\r\nBcc: evil@attacker.com",
                "今日签到成功",
                run_mode="public",
                dns_resolver=lambda host: ["1.1.1.1"],
            )
            self.assertTrue(res_qq["ok"])
            mock_ssl.assert_called_once()
            mock_smtp.assert_not_called()
            call_args, call_kwargs = mock_ssl.call_args
            self.assertEqual(call_args[0], "smtp.qq.com")
            self.assertEqual(call_args[1], 465)
            self.assertEqual(call_kwargs["timeout"], 15)
            self.assertIsNotNone(call_kwargs["context"])
            ssl_client.login.assert_called_once_with("12345678@qq.com", qq_secret)
            ssl_client.send_message.assert_called_once()
            sent_msg = ssl_client.send_message.call_args.args[0]
            self.assertNotIn("\r", sent_msg["Subject"])
            self.assertNotIn("\n", sent_msg["Subject"])
            self.assertIsNone(sent_msg["Bcc"])
            ssl_client.quit.assert_called_once()

        # 2) Outlook 587 STARTTLS -> SMTP + starttls() + login() + send_message()
        ssl_client_2 = MagicMock()
        plain_client_2 = MagicMock()
        with patch("src.lynkco.notify.smtplib.SMTP_SSL", return_value=ssl_client_2) as mock_ssl, patch(
            "src.lynkco.notify.smtplib.SMTP", return_value=plain_client_2
        ) as mock_smtp:
            res_ol = send_email_notification(
                {
                    "preset": "outlook",
                    "username": "owner@outlook.com",
                    "password": outlook_secret,
                    "recipients": "owner@outlook.com",
                },
                "Outlook 测试",
                "一切正常",
                run_mode="public",
                dns_resolver=lambda host: ["8.8.8.8"],
            )
            self.assertTrue(res_ol["ok"])
            mock_ssl.assert_not_called()
            mock_smtp.assert_called_once()
            call_args, call_kwargs = mock_smtp.call_args
            self.assertEqual(call_args[0], "smtp-mail.outlook.com")
            self.assertEqual(call_args[1], 587)
            self.assertEqual(call_kwargs["timeout"], 15)
            plain_client_2.starttls.assert_called_once()
            plain_client_2.login.assert_called_once_with("owner@outlook.com", outlook_secret)
            plain_client_2.send_message.assert_called_once()
            plain_client_2.quit.assert_called_once()

        # 3) 异常日志与返回错误中 SMTP 授权码必须被 redact_text 脱敏
        failing_client = MagicMock()
        failing_client.login.side_effect = RuntimeError(f"AUTH failed for password={qq_secret}")
        res_fail = send_notifications_for_account(
            "脱敏测试",
            "正文",
            {
                "email": {
                    "preset": "qq",
                    "username": "12345678@qq.com",
                    "password": qq_secret,
                    "recipients": "12345678@qq.com",
                }
            },
            run_mode="public",
            smtp_factory=lambda **kw: failing_client,
            dns_resolver=lambda host: ["1.1.1.1"],
        )
        self.assertTrue(res_fail["email"]["skipped"])
        self.assertIn("error", res_fail["email"])
        self.assertNotIn(qq_secret, res_fail["email"]["error"])
        self.assertIn("***", res_fail["email"]["error"])

    def test_email_recipients_max_five_and_incremental_secret_retention(self) -> None:
        from src.lynkco.notify import validate_email_smtp_config

        # 超过 5 个收件人必须拒绝
        six_recipients = ",".join(f"u{i}@example.com" for i in range(6))
        with self.assertRaises(ValueError):
            validate_email_smtp_config(
                {
                    "preset": "qq",
                    "username": "12345678@qq.com",
                    "password": "qq_secret_password_6",
                    "recipients": six_recipients,
                },
                run_mode="public",
                dns_resolver=lambda host: ["1.1.1.1"],
            )

        cfg, app = self._build_app(run_mode="public")
        with patch("src.lynkco.notify.socket.getaddrinfo", side_effect=_fake_public_getaddrinfo):
            with TestClient(app, base_url="https://cloudcheck.example.com") as client:
                headers = self._admin_bootstrap(client, cfg)
                r_inv = client.post(
                    "/api/admin/invites",
                    json={"plan_type": "lifetime", "max_uses": 1, "note": "email-user"},
                    headers=headers,
                )
                self.assertEqual(r_inv.status_code, 200, r_inv.text)

                r_reg = client.post(
                    "/api/auth/import-json",
                    json={
                        "username": "email_tester_01",
                        "password": "StrongPassword!123",
                        "invite_code": r_inv.json()["code"],
                        "legal_accepted": True,
                        "legal_version": LEGAL_VERSION,
                        "raw_json": _make_migration_json("3001"),
                    },
                    headers=headers,
                )
                self.assertEqual(r_reg.status_code, 200, r_reg.text)
                account_id = r_reg.json()["account_id"]

                # 6 个收件人通过 API 也应被拒绝（400）
                r_too_many = client.put(
                    "/api/account/settings",
                    json={
                        "email_preset": "qq",
                        "email_username": "12345678@qq.com",
                        "email_password": "SuperSecretQQAuthCode_99",
                        "email_recipients": six_recipients,
                    },
                    headers=headers,
                )
                self.assertEqual(r_too_many.status_code, 400, r_too_many.text)

                # 保存 QQ SMTP 配置
                secret_pwd = "SuperSecretQQAuthCode_99"
                r_save = client.put(
                    "/api/account/settings",
                    json={
                        "email_preset": "qq",
                        "email_username": "12345678@qq.com",
                        "email_password": secret_pwd,
                        "email_recipients": "12345678@qq.com, friend@example.com",
                    },
                    headers=headers,
                )
                self.assertEqual(r_save.status_code, 200, r_save.text)
                self.assertNotIn(secret_pwd, r_save.text)

                # 校验 GET /api/account/me 不含明文授权码且回传脱敏摘要
                r_me = client.get("/api/account/me")
                self.assertEqual(r_me.status_code, 200, r_me.text)
                self.assertNotIn(secret_pwd, r_me.text)
                me_data = r_me.json()
                email_summary = me_data["notify"]["email"]
                self.assertTrue(email_summary["configured"])
                self.assertEqual(email_summary["preset"], "qq")
                self.assertEqual(email_summary["host"], "smtp.qq.com")
                self.assertEqual(email_summary["port"], 465)
                self.assertEqual(email_summary["security"], "ssl")
                self.assertTrue(email_summary["has_password"])
                self.assertIn("username_masked", email_summary)
                self.assertIn("recipients_masked", email_summary)
                self.assertNotIn("12345678@qq.com", json.dumps(email_summary, ensure_ascii=False))
                self.assertNotIn("password", email_summary)

                # 留空 email_password 更新收件人时必须保留原加密授权码
                r_keep = client.put(
                    "/api/account/settings",
                    json={
                        "email_preset": "qq",
                        "email_password": "",
                        "email_recipients": "keep@example.com",
                    },
                    headers=headers,
                )
                self.assertEqual(r_keep.status_code, 200, r_keep.text)
                self.assertTrue(r_keep.json()["notify"]["email"]["has_password"])

                with app.state.db.connect() as conn:
                    row = conn.execute(
                        "SELECT notify_config_enc FROM accounts WHERE id = ?",
                        (account_id,),
                    ).fetchone()
                decrypted_raw = app.state.crypto.decrypt_field(
                    str(row["notify_config_enc"]),
                    table="accounts",
                    record_id=account_id,
                    column="notify_config_enc",
                )
                self.assertEqual(json.loads(decrypted_raw)["email"]["password"], secret_pwd)
                self.assertEqual(json.loads(decrypted_raw)["email"]["recipients"], ["keep@example.com"])

                # 触发账户测试推送 -> 走 Mock SMTP_SSL
                mock_ssl_client = MagicMock()
                with patch("src.lynkco.notify.smtplib.SMTP_SSL", return_value=mock_ssl_client) as mock_ssl:
                    r_test = client.post("/api/account/test-notify", headers=headers)
                    self.assertEqual(r_test.status_code, 200, r_test.text)
                    self.assertNotIn(secret_pwd, r_test.text)
                    self.assertTrue(r_test.json()["any_sent"])
                    self.assertTrue(r_test.json()["channels"]["email"]["ok"])
                    mock_ssl.assert_called_once()
                    mock_ssl_client.login.assert_called_once_with("12345678@qq.com", secret_pwd)
                    mock_ssl_client.send_message.assert_called_once()

                # clear_email=True 才清空
                r_clear = client.put(
                    "/api/account/settings",
                    json={"clear_email": True},
                    headers=headers,
                )
                self.assertEqual(r_clear.status_code, 200, r_clear.text)
                cleared_email = r_clear.json()["notify"]["email"]
                self.assertFalse(cleared_email["configured"])
                self.assertFalse(cleared_email["has_password"])
                self.assertFalse(r_clear.json()["notify_channels"]["email"])

    def test_admin_alert_email_roundtrip_and_test_send(self) -> None:
        cfg, app = self._build_app(run_mode="public")
        admin_pwd = "AdminOutlookSecret_2026!"
        with patch("src.lynkco.notify.socket.getaddrinfo", side_effect=_fake_public_getaddrinfo):
            with TestClient(app, base_url="https://cloudcheck.example.com") as client:
                headers = self._admin_bootstrap(client, cfg)

                # public 模式下保存明文 SMTP 必须被拒绝（400）
                r_bad = client.put(
                    "/api/admin/alert-channels",
                    json={
                        "email_preset": "custom",
                        "email_host": "smtp.example.com",
                        "email_port": 25,
                        "email_security": "none",
                        "email_username": "ops@example.com",
                        "email_password": admin_pwd,
                        "email_recipients": "ops@example.com",
                    },
                    headers=headers,
                )
                self.assertEqual(r_bad.status_code, 400, r_bad.text)
                self.assertNotIn(admin_pwd, r_bad.text)

                # 加密保存 Outlook SMTP
                r_put = client.put(
                    "/api/admin/alert-channels",
                    json={
                        "email_preset": "outlook",
                        "email_username": "admin@outlook.com",
                        "email_password": admin_pwd,
                        "email_recipients": "ops@example.com",
                    },
                    headers=headers,
                )
                self.assertEqual(r_put.status_code, 200, r_put.text)
                self.assertNotIn(admin_pwd, r_put.text)
                alert_st = r_put.json()["admin_alert"]
                self.assertTrue(alert_st["email_configured"])
                self.assertTrue(alert_st["any_configured"])
                self.assertEqual(alert_st["email"]["host"], "smtp-mail.outlook.com")
                self.assertEqual(alert_st["email"]["port"], 587)
                self.assertEqual(alert_st["email"]["security"], "starttls")
                self.assertTrue(alert_st["email"]["has_password"])
                self.assertNotIn("admin@outlook.com", json.dumps(alert_st, ensure_ascii=False))

                # 留空密码更新收件人保留原授权码
                r_upd = client.put(
                    "/api/admin/alert-channels",
                    json={"email_password": "", "email_recipients": "ops2@example.com"},
                    headers=headers,
                )
                self.assertEqual(r_upd.status_code, 200, r_upd.text)
                self.assertTrue(r_upd.json()["admin_alert"]["email"]["has_password"])

                # 确认数据库中确为加密存储（不含明文密码）
                raw_blob = app.state.db.get_setting("admin_alert_email_enc", "")
                self.assertTrue(raw_blob.startswith("v1:"))
                self.assertNotIn(admin_pwd, raw_blob)

                # 触发管理员告警测试发信
                mock_smtp_client = MagicMock()
                with patch("src.lynkco.notify.smtplib.SMTP", return_value=mock_smtp_client) as mock_smtp:
                    r_test = client.post("/api/admin/alert-channels/test", headers=headers)
                    self.assertEqual(r_test.status_code, 200, r_test.text)
                    self.assertNotIn(admin_pwd, r_test.text)
                    self.assertTrue(r_test.json()["result"]["channels"]["email"]["ok"])
                    mock_smtp.assert_called_once()
                    mock_smtp_client.starttls.assert_called_once()
                    mock_smtp_client.login.assert_called_once_with("admin@outlook.com", admin_pwd)
                    mock_smtp_client.send_message.assert_called_once()

                # 清空管理员邮件告警通道
                r_clr = client.put(
                    "/api/admin/alert-channels",
                    json={"clear_email": True},
                    headers=headers,
                )
                self.assertEqual(r_clr.status_code, 200, r_clr.text)
                self.assertFalse(r_clr.json()["admin_alert"]["email_configured"])
                self.assertFalse(r_clr.json()["admin_alert"]["any_configured"])

    def test_pinned_ip_connect_prevents_dns_rebinding_and_preserves_tls_sni(self) -> None:
        """验证真实 SMTP_SSL / SMTP STARTTLS 直连已校验 IP、仅解析一次 DNS，且保留原主机名作 TLS SNI。"""
        from src.lynkco.notify import send_email_notification

        # 1) SSL (465) 场景：模拟 TTL=0 域名，若二次解析将返回 127.0.0.1
        ssl_dns_calls: list[str] = []

        def rebind_dns(host: str) -> list[str]:
            ssl_dns_calls.append(host)
            if len(ssl_dns_calls) == 1:
                return ["1.1.1.1"]
            return ["127.0.0.1"]

        ssl_fake_sock = MagicMock()
        ssl_fake_raw = MagicMock()
        ssl_fake_sock.makefile.return_value = _FakeSmtpStream(
            [
                b"220 smtp.example.com ESMTP ready\r\n",
                b"250-smtp.example.com\r\n",
                b"250 AUTH LOGIN PLAIN\r\n",
                b"235 Authentication successful\r\n",
                b"250 OK\r\n",
                b"250 OK\r\n",
                b"354 End data\r\n",
                b"250 Queued\r\n",
                b"221 Bye\r\n",
            ]
        )
        fake_ssl_ctx = MagicMock()
        fake_ssl_ctx.wrap_socket.return_value = ssl_fake_sock

        with patch("src.lynkco.notify.ssl.create_default_context", return_value=fake_ssl_ctx), patch(
            "src.lynkco.notify.socket.create_connection", return_value=ssl_fake_raw
        ) as mock_conn:
            res_ssl = send_email_notification(
                {
                    "preset": "custom",
                    "host": "smtp.example.com",
                    "port": 465,
                    "security": "ssl",
                    "username": "u@example.com",
                    "password": "pinned_ssl_secret_pwd",
                    "recipients": "u@example.com",
                },
                "SNI 测试",
                "正文",
                run_mode="public",
                dns_resolver=rebind_dns,
            )

        self.assertTrue(res_ssl["ok"])
        self.assertEqual(ssl_dns_calls, ["smtp.example.com"])
        mock_conn.assert_called_once()
        self.assertEqual(mock_conn.call_args.args[0], ("1.1.1.1", 465))
        fake_ssl_ctx.wrap_socket.assert_called_once()
        self.assertEqual(
            fake_ssl_ctx.wrap_socket.call_args.kwargs.get("server_hostname"),
            "smtp.example.com",
        )

        # 2) STARTTLS (587) 场景：直连已校验 IP 且 starttls() 仍以原始主机名作 server_hostname
        st_dns_calls: list[str] = []

        def st_dns(host: str) -> list[str]:
            st_dns_calls.append(host)
            return ["8.8.8.8"] if len(st_dns_calls) == 1 else ["10.0.0.5"]

        plain_stream = _FakeSmtpStream(
            [
                b"220 mail.example.org ESMTP ready\r\n",
                b"250-mail.example.org\r\n",
                b"250 STARTTLS\r\n",
                b"220 Ready to start TLS\r\n",
            ]
        )
        tls_stream = _FakeSmtpStream(
            [
                b"250-mail.example.org\r\n",
                b"250 AUTH LOGIN PLAIN\r\n",
                b"235 Authentication successful\r\n",
                b"250 OK\r\n",
                b"250 OK\r\n",
                b"354 End data\r\n",
                b"250 Queued\r\n",
                b"221 Bye\r\n",
            ]
        )
        plain_sock = MagicMock()
        plain_sock.makefile.return_value = plain_stream
        tls_sock = MagicMock()
        tls_sock.makefile.return_value = tls_stream
        fake_st_ctx = MagicMock()
        fake_st_ctx.wrap_socket.return_value = tls_sock

        with patch("src.lynkco.notify.ssl.create_default_context", return_value=fake_st_ctx), patch(
            "src.lynkco.notify.socket.create_connection", return_value=plain_sock
        ) as mock_conn2:
            res_st = send_email_notification(
                {
                    "preset": "custom",
                    "host": "mail.example.org",
                    "port": 587,
                    "security": "starttls",
                    "username": "u@example.org",
                    "password": "pinned_st_secret_pwd",
                    "recipients": "u@example.org",
                },
                "STARTTLS SNI 测试",
                "正文",
                run_mode="public",
                dns_resolver=st_dns,
            )

        self.assertTrue(res_st["ok"])
        self.assertEqual(st_dns_calls, ["mail.example.org"])
        mock_conn2.assert_called_once()
        self.assertEqual(mock_conn2.call_args.args[0], ("8.8.8.8", 587))
        fake_st_ctx.wrap_socket.assert_called_once()
        self.assertEqual(
            fake_st_ctx.wrap_socket.call_args.kwargs.get("server_hostname"),
            "mail.example.org",
        )

    def test_blank_password_not_retained_across_host_username_or_plaintext_change(self) -> None:
        """验证留空 email_password 修改 host、username 或降级 security=none 时拒绝沿用旧密码。"""
        from src.lynkco.notify import merge_email_smtp_config

        stored_pwd = "StoredQQAuthSecret_DoNotLeak_99"
        existing = {
            "preset": "qq",
            "host": "smtp.qq.com",
            "port": 465,
            "security": "ssl",
            "username": "12345678@qq.com",
            "password": stored_pwd,
            "recipients": ["12345678@qq.com"],
        }

        # 1) 同 host/username/ssl 留空密码更新收件人 -> 允许并保留
        changed, ok_cfg = merge_email_smtp_config(
            existing,
            recipients="new@example.com",
            password="",
            run_mode="public",
            dns_resolver=lambda h: ["1.1.1.1"],
        )
        self.assertTrue(changed)
        assert ok_cfg is not None
        self.assertEqual(ok_cfg["password"], stored_pwd)
        self.assertEqual(ok_cfg["recipients"], ["new@example.com"])

        # 2) 修改 host（即使保持 preset="qq" 或切到 custom）且留空密码 -> 拒绝
        with self.assertRaises(ValueError) as ctx_host_qq:
            merge_email_smtp_config(
                existing,
                preset="qq",
                host="attacker.example.com",
                password="",
                run_mode="public",
                dns_resolver=lambda h: ["1.1.1.1"],
            )
        self.assertNotIn(stored_pwd, str(ctx_host_qq.exception))

        with self.assertRaises(ValueError):
            merge_email_smtp_config(
                existing,
                preset="custom",
                host="attacker.example.com",
                password="",
                run_mode="self_hosted",
            )

        # 3) 切换 preset 到 outlook（改变 host）且留空密码 -> 拒绝
        with self.assertRaises(ValueError):
            merge_email_smtp_config(
                existing,
                preset="outlook",
                password="",
                run_mode="public",
                dns_resolver=lambda h: ["8.8.8.8"],
            )

        # 4) 修改 username 且留空密码 -> 拒绝
        with self.assertRaises(ValueError):
            merge_email_smtp_config(
                existing,
                username="other@qq.com",
                password="",
                run_mode="public",
                dns_resolver=lambda h: ["1.1.1.1"],
            )

        # 5) self_hosted 下将 security 降级为 none 且留空密码 -> 拒绝
        with self.assertRaises(ValueError):
            merge_email_smtp_config(
                existing,
                security="none",
                port=25,
                password="",
                run_mode="self_hosted",
            )

        # 6) 显式提供新密码时允许修改 host / username
        changed2, new_cfg = merge_email_smtp_config(
            existing,
            preset="outlook",
            username="driver@outlook.com",
            password="NewOutlookSecret_2026!",
            run_mode="public",
            dns_resolver=lambda h: ["8.8.8.8"],
        )
        self.assertTrue(changed2)
        assert new_cfg is not None
        self.assertEqual(new_cfg["host"], "smtp-mail.outlook.com")
        self.assertEqual(new_cfg["password"], "NewOutlookSecret_2026!")

    def test_public_mode_account_settings_ssrf_and_plaintext_rejected(self) -> None:
        cfg, app = self._build_app(run_mode="public")
        with TestClient(app, base_url="https://cloudcheck.example.com") as client:
            headers = self._admin_bootstrap(client, cfg)
            r_inv = client.post(
                "/api/admin/invites",
                json={"plan_type": "lifetime", "max_uses": 1, "note": "ssrf-user"},
                headers=headers,
            )
            self.assertEqual(r_inv.status_code, 200, r_inv.text)
            r_reg = client.post(
                "/api/auth/import-json",
                json={
                    "username": "ssrf_tester_01",
                    "password": "StrongPassword!123",
                    "invite_code": r_inv.json()["code"],
                    "legal_accepted": True,
                    "legal_version": LEGAL_VERSION,
                    "raw_json": _make_migration_json("4001"),
                },
                headers=headers,
            )
            self.assertEqual(r_reg.status_code, 200, r_reg.text)

            # 1) 字面私网 IP 必须返回 400
            r_lit = client.put(
                "/api/account/settings",
                json={
                    "email_preset": "custom",
                    "email_host": "192.168.1.50",
                    "email_port": 465,
                    "email_security": "ssl",
                    "email_username": "u@example.com",
                    "email_password": "smtp_secret_password_1",
                    "email_recipients": "u@example.com",
                },
                headers=headers,
            )
            self.assertEqual(r_lit.status_code, 400, r_lit.text)

            # 2) DNS 解析为私网 IP 必须返回 400
            def _fake_private_getaddrinfo(host: str, port: object = None, *args: object, **kwargs: object):
                return [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("10.0.0.5", int(port or 465)))]

            with patch("src.lynkco.notify.socket.getaddrinfo", side_effect=_fake_private_getaddrinfo):
                r_dns = client.put(
                    "/api/account/settings",
                    json={
                        "email_preset": "custom",
                        "email_host": "rebind.example.com",
                        "email_port": 465,
                        "email_security": "ssl",
                        "email_username": "u@example.com",
                        "email_password": "smtp_secret_password_1",
                        "email_recipients": "u@example.com",
                    },
                    headers=headers,
                )
            self.assertEqual(r_dns.status_code, 400, r_dns.text)

            # 3) 明文 SMTP (security="none") 必须返回 400
            with patch("src.lynkco.notify.socket.getaddrinfo", side_effect=_fake_public_getaddrinfo):
                r_plain = client.put(
                    "/api/account/settings",
                    json={
                        "email_preset": "custom",
                        "email_host": "smtp.example.com",
                        "email_port": 25,
                        "email_security": "none",
                        "email_username": "u@example.com",
                        "email_password": "smtp_secret_password_1",
                        "email_recipients": "u@example.com",
                    },
                    headers=headers,
                )
            self.assertEqual(r_plain.status_code, 400, r_plain.text)


class _FakeSmtpStream:
    """最小内存行流，用于离线驱动真实 smtplib 状态机校验 pinned IP 与 TLS SNI。"""

    def __init__(self, lines: list[bytes]) -> None:
        self._lines = list(lines)

    def readline(self, size: int = -1) -> bytes:
        if not self._lines:
            return b""
        return self._lines.pop(0)

    def close(self) -> None:
        pass


if __name__ == "__main__":
    unittest.main()
