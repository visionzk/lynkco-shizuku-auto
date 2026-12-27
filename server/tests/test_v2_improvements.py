# -*- coding: utf-8 -*-
"""v2.0 改进项服务端离线集成测试：连刷限流、分级车控冷却、快刷、峰谷/预约充电、前端密钥配对隔离。"""
from __future__ import annotations

import base64
from datetime import datetime, timedelta
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import MagicMock, patch

from fastapi.testclient import TestClient

from server.config import SHANGHAI_TZ, load_server_config
from server.crypto import (
    CryptoBox,
    generate_user_vault_keypair,
    wrap_user_vault_private_key,
)
from server.db import Database
from server.legal import LEGAL_VERSION, REMOTE_CONTROL_DISCLAIMER_VERSION
from server.main import create_app
from server.rate_limit import SlidingWindowLimiter
from server.routers import CSRF_COOKIE_NAME, USER_COOKIE_NAME, USER_VAULT_COOKIE_NAME
from server.services.app_secrets import AppSecretsService
from server.services.errors import encrypt_account_credentials
from server.services.mobile_pair import unseal_offline_pair_envelope
from src.lynkco import common


class _FakeClock:
    def __init__(self, dt: datetime) -> None:
        self._dt = dt.astimezone(SHANGHAI_TZ)

    def __call__(self) -> datetime:
        return self._dt

    def advance(self, seconds: float) -> None:
        self._dt = self._dt + timedelta(seconds=float(seconds))


def _make_fake_jwt(exp: int) -> str:
    hdr = base64.urlsafe_b64encode(b'{"alg":"HS256","typ":"JWT"}').decode().rstrip("=")
    pld = base64.urlsafe_b64encode(json.dumps({"exp": exp, "sub": "v2"}).encode()).decode().rstrip("=")
    return f"{hdr}.{pld}.sig"


def _seed_ready_account(app, clock: _FakeClock, account_id: str = "v2-acc-1") -> tuple[dict[str, str], dict[str, str]]:
    db: Database = app.state.db
    crypto: CryptoBox = app.state.crypto
    now_iso = clock().isoformat()
    exp_ms = int((clock().timestamp() + 3600) * 1000)
    rexp_ms = int((clock().timestamp() + 86400 * 20) * 1000)
    tok_enc, rtok_enc, dev_enc = encrypt_account_credentials(
        crypto,
        account_id,
        token="bearerV2_TEST_ACCESS_TOKEN_111",
        refresh_token="bearerV2_TEST_REFRESH_TOKEN_222",
        device_id="V2_DEV_ID_01",
    )
    priv_raw, pub_key = generate_user_vault_keypair()
    priv_enc = wrap_user_vault_private_key(priv_raw, "Passw0rd123!", account_id=account_id)
    with db.transaction() as conn:
        conn.execute(
            """
            INSERT INTO accounts (
                id, login_type, login_id_hash, lynkco_user_id_hash, mobile_verified,
                display_label, password_hash, token_version,
                token_enc, refresh_token_enc, device_id_enc,
                token_expire_at, refresh_expire_at, notify_config_enc,
                user_vault_pub_key, user_vault_priv_enc,
                do_share, energy_delay_sec, schedule_window, assigned_minute_of_day,
                status, auth_invalid_reason, auth_invalid_notified,
                legal_accepted_version, legal_accepted_at,
                remote_control_disclaimer_version, remote_control_enabled_by_user,
                created_at, updated_at
            ) VALUES (?, 'mobile', ?, ?, 1, '138****0002', ?, 1, ?, ?, ?, ?, ?, '', ?, ?, 1, 5, 'early_morning', 420, 'active', '', 0, ?, ?, ?, 1, ?, ?)
            """,
            (
                account_id,
                crypto.blind_index("login", f"mobile:{account_id}"),
                crypto.blind_index("uid", f"uid:{account_id}"),
                crypto.hash_password("Passw0rd123!"),
                tok_enc,
                rtok_enc,
                dev_enc,
                exp_ms,
                rexp_ms,
                pub_key,
                priv_enc,
                LEGAL_VERSION,
                now_iso,
                REMOTE_CONTROL_DISCLAIMER_VERSION,
                now_iso,
                now_iso,
            ),
        )
    db.set_setting("remote_control_enabled", "1")
    sess_tok = crypto.sign_session(
        {"role": "user", "sub": account_id, "tv": 1, "exp": int(clock().timestamp()) + 3600}
    )
    csrf_tok = crypto.issue_csrf_token()
    cookies = {
        USER_COOKIE_NAME: sess_tok,
        CSRF_COOKIE_NAME: csrf_tok,
        USER_VAULT_COOKIE_NAME: crypto.wrap_session_vault_key(
            priv_raw,
            account_id=account_id,
            token_version=1,
        ),
    }
    return cookies, {"X-CSRF-Token": csrf_tok}


def _mock_resp(payload: dict, status_code: int = 200) -> MagicMock:
    r = MagicMock()
    r.status_code = status_code
    r.headers = {}
    r.json.return_value = payload
    r.text = json.dumps(payload, ensure_ascii=False)
    r.raise_for_status.return_value = None
    return r


class TestV2ServerImprovements(unittest.TestCase):
    def setUp(self) -> None:
        common.clear_registered_secrets()
        self.tmp = tempfile.TemporaryDirectory()
        self.tmp_path = Path(self.tmp.name)
        self.clock = _FakeClock(datetime(2026, 12, 27, 10, 0, 0, tzinfo=SHANGHAI_TZ))

    def tearDown(self) -> None:
        common.clear_registered_secrets()
        self.tmp.cleanup()

    def _build_app(self, run_mode: str = "self_hosted", session_factory=None):
        env = {
            "RUN_MODE": run_mode,
            "SERVER_MASTER_KEY": (bytes([0x55]) * 32).hex(),
            "SERVER_ADMIN_TOKEN": "AdminToken_V2_Test_Entropy_123456",
            "SERVER_DATA_DIR": str(self.tmp_path / f"data_{run_mode}"),
            "MAX_ACCOUNTS": "10",
            "COOKIE_SECURE": "true",
            "MANUAL_COOLDOWN_SEC": "60",
            "MANUAL_DAILY_LIMIT": "10",
            "REQUIRE_INVITE_CODE": "false",
        }
        cfg = load_server_config(env)
        app = create_app(cfg, clock=self.clock, session_factory=session_factory, start_scheduler=False)
        app.state.secrets_svc.save_manual(
            {
                "nativeAppKey": "SERVER_KEY_001",
                "nativeAppSecret": "SERVER_SECRET_001",
                "gricSecret": "SERVER_GRIC_SECRET_001_ABCDEF1234",
            }
        )
        return app

    def test_burst_cooldown_limiter(self) -> None:
        lim = SlidingWindowLimiter()
        t = 1000.0
        self.assertEqual(lim.check_burst_cooldown("k", burst_limit=3, burst_window_sec=15, cooldown_sec=5, now_ts=t), (True, 0, 1))
        self.assertEqual(lim.check_burst_cooldown("k", burst_limit=3, burst_window_sec=15, cooldown_sec=5, now_ts=t + 1), (True, 0, 2))
        self.assertEqual(lim.check_burst_cooldown("k", burst_limit=3, burst_window_sec=15, cooldown_sec=5, now_ts=t + 2), (True, 5, 3))
        allowed4, rem4, used4 = lim.check_burst_cooldown("k", burst_limit=3, burst_window_sec=15, cooldown_sec=5, now_ts=t + 3)
        self.assertFalse(allowed4)
        self.assertTrue(1 <= rem4 <= 5)
        self.assertEqual(used4, 3)
        # Resets after 5s cooldown expires
        self.assertEqual(lim.check_burst_cooldown("k", burst_limit=3, burst_window_sec=15, cooldown_sec=5, now_ts=t + 8), (True, 0, 1))

    def test_snapshot_fast_burst_limit_rc_tiered_cooldown_and_charge_endpoints(self) -> None:
        raw_vin = "L6T79999X9P111222"
        future_exp = int(self.clock().timestamp()) + 86400 * 3
        fake_jwt = _make_fake_jwt(future_exp)
        http_sess = MagicMock()

        def _req(method, url, **kwargs):
            if "/auth/oauth2/access-code" in url:
                return _mock_resp({"code": "success", "data": {"accessCode": "AC1"}})
            if "/user/auth/get/token" in url:
                return _mock_resp({"code": "0", "data": {"accessToken": fake_jwt, "token": fake_jwt}})
            if "/vehicle/favorite-vehicles" in url:
                return _mock_resp({"code": "0", "data": [{"vin": raw_vin, "tspPlatform": "2", "defaultCarFlag": True}]})
            if "/vehicle/status/latest" in url:
                return _mock_resp(
                    {
                        "code": "0",
                        "data": {
                            "vehicleStatus": {
                                "basicVehicleStatus": {"centralLockingStatus": "0"},
                                "electricVehicleStatus": {"chargerState": "31", "chargePower": 66.0},
                                "position": {"latitude": 30250000, "longitude": 120150000, "marsCoordinates": True},
                            }
                        },
                    }
                )
            if "/vehicle/status/qrvs" in url:
                return _mock_resp({"code": "0", "data": {"chargerState": "31", "chargePower": 66.0}})
            if "/remoteControl/control" in url or "/charge/control" in url or "/setBookingCharge" in url:
                return _mock_resp({"code": "0", "data": {"sessionId": "SID_V2"}})
            if "/queryProcessResult" in url:
                return _mock_resp({"code": "0", "data": {"serviceStatus": "serviceProcessingFinished", "serviceResult": "SUCCESS"}})
            if "/trough/charge" in url:
                return _mock_resp({"code": "0", "data": {"province": "浙江省", "city": "杭州市", "adcode": "330100", "month": "12", "optimalTime": "22:00-08:00"}})
            return _mock_resp({"code": "0", "data": {}})

        http_sess.request.side_effect = _req
        http_sess.get.side_effect = lambda url, **kw: _req("GET", url, **kw)
        http_sess.post.side_effect = lambda url, **kw: _req("POST", url, **kw)

        app = self._build_app("self_hosted", session_factory=lambda: http_sess)
        cookies, csrf_hdr = _seed_ready_account(app, self.clock)
        client = TestClient(app, base_url="https://testserver")

        # 3 consecutive fast/full refreshes pass; 4th returns 429
        for i in range(3):
            r = client.post(
                "/api/account/vehicle/snapshot",
                cookies=cookies,
                headers=csrf_hdr,
                json={"mode": "full" if i == 0 else "fast"},
            )
            self.assertEqual(r.status_code, 200, r.text)
        r_blk = client.post("/api/account/vehicle/snapshot", cookies=cookies, headers=csrf_hdr, json={"mode": "fast"})
        self.assertEqual(r_blk.status_code, 429)
        self.clock.advance(6)

        # Normal RC (1s cooldown) vs Risky RC (3s cooldown) + returns refreshed snapshot
        r_norm = client.post(
            "/api/account/vehicle/control/execute",
            cookies=cookies,
            headers=csrf_hdr,
            json={"action": "lock_doors", "params": {}, "confirm_ack": True},
        )
        self.assertEqual(r_norm.status_code, 200, r_norm.text)
        self.assertIn("snapshot", r_norm.json())
        r_norm_blk = client.post(
            "/api/account/vehicle/control/execute",
            cookies=cookies,
            headers=csrf_hdr,
            json={"action": "lock_doors", "params": {}, "confirm_ack": True},
        )
        self.assertEqual(r_norm_blk.status_code, 429)

        # Risky bucket is independent -> allowed immediately
        r_risk = client.post(
            "/api/account/vehicle/control/execute",
            cookies=cookies,
            headers=csrf_hdr,
            json={"action": "unlock_doors", "params": {}, "confirm_ack": True},
        )
        self.assertEqual(r_risk.status_code, 200, r_risk.text)
        self.clock.advance(1.5)
        # Normal allowed after 1.5s; risky still blocked at 1.5s (< 3s)
        r_risk_blk = client.post(
            "/api/account/vehicle/control/execute",
            cookies=cookies,
            headers=csrf_hdr,
            json={"action": "unlock_doors", "params": {}, "confirm_ack": True},
        )
        self.assertEqual(r_risk_blk.status_code, 429)
        r_norm_ok = client.post(
            "/api/account/vehicle/control/execute",
            cookies=cookies,
            headers=csrf_hdr,
            json={"action": "lock_doors", "params": {}, "confirm_ack": True},
        )
        self.assertEqual(r_norm_ok.status_code, 200, r_norm_ok.text)
        self.clock.advance(2.0)

        # Valley charge & booking charge endpoints
        r_val = client.post(
            "/api/account/vehicle/charge/valley",
            cookies=cookies,
            headers=csrf_hdr,
            json={"latitude": 30.25, "longitude": 120.15, "month": 12, "coord_type": 1},
        )
        self.assertEqual(r_val.status_code, 200, r_val.text)
        self.assertEqual(r_val.json()["start_time"], "22:00")
        self.assertEqual(r_val.json()["end_time"], "08:00")

        r_bk = client.post(
            "/api/account/vehicle/charge/booking",
            cookies=cookies,
            headers=csrf_hdr,
            json={"enabled": True, "start_time": "22:00", "end_time": "08:00", "confirm_ack": True},
        )
        self.assertEqual(r_bk.status_code, 200, r_bk.text)
        self.assertTrue(r_bk.json()["ok"])
        self.assertIn("snapshot", r_bk.json())

    def test_user_mobile_pair_isolates_server_secrets_in_public_mode(self) -> None:
        # PUBLIC mode: NEVER leak system_secrets & reject use_server_secrets=True with 403
        pub_app = self._build_app("public")
        pub_cookies, pub_csrf = _seed_ready_account(pub_app, self.clock, account_id="pub-acc-1")
        pub_client = TestClient(pub_app, base_url="https://public.example.com")

        info_pub = pub_client.get("/api/public/info").json()
        self.assertFalse(info_pub.get("allow_user_server_pair_secrets"))

        with patch.object(pub_app.state.secrets_svc, "get_secrets", wraps=pub_app.state.secrets_svc.get_secrets) as spy:
            r_forbid = pub_client.post(
                "/api/account/mobile-pair/create",
                cookies=pub_cookies,
                headers=pub_csrf,
                json={"mode": "offline", "use_server_secrets": True},
            )
            self.assertEqual(r_forbid.status_code, 403, r_forbid.text)
            self.assertEqual(spy.call_count, 0)

        # User custom JSON works in public mode and unseals with PIN
        r_custom = pub_client.post(
            "/api/account/mobile-pair/create",
            cookies=pub_cookies,
            headers=pub_csrf,
            json={
                "mode": "offline",
                "use_server_secrets": False,
                "raw_json": json.dumps({"gricSecret": "USER_OWN_GRIC_SECRET_12345678"}),
            },
        )
        self.assertEqual(r_custom.status_code, 200, r_custom.text)
        body = r_custom.json()
        self.assertTrue(body["pair_token"].startswith("CCPAIR1."))
        unsealed = unseal_offline_pair_envelope(body["pair_token"], body["pin"])
        self.assertEqual(unsealed["gricSecret"], "USER_OWN_GRIC_SECRET_12345678")
        self.assertNotIn("SERVER_GRIC_SECRET_001_ABCDEF1234", json.dumps(unsealed))

        # SELF_HOSTED mode: allow_user_server_pair_secrets=True & user overrides server fields
        sh_app = self._build_app("self_hosted")
        sh_cookies, sh_csrf = _seed_ready_account(sh_app, self.clock, account_id="sh-acc-1")
        sh_client = TestClient(sh_app, base_url="https://home.example.com")

        info_sh = sh_client.get("/api/public/info").json()
        self.assertTrue(info_sh.get("allow_user_server_pair_secrets"))

        r_sh = sh_client.post(
            "/api/account/mobile-pair/create",
            cookies=sh_cookies,
            headers=sh_csrf,
            json={
                "mode": "offline",
                "use_server_secrets": True,
                "include_gric_secret": True,
                "include_app_secrets": True,
                "secrets": {"nativeAppKey": "USER_OVERRIDE_KEY"},
            },
        )
        self.assertEqual(r_sh.status_code, 200, r_sh.text)
        sh_body = r_sh.json()
        sh_unsealed = unseal_offline_pair_envelope(sh_body["pair_token"], sh_body["pin"])
        self.assertEqual(sh_unsealed["nativeAppKey"], "USER_OVERRIDE_KEY")
        self.assertEqual(sh_unsealed["nativeAppSecret"], "SERVER_SECRET_001")
        self.assertEqual(sh_unsealed["gricSecret"], "SERVER_GRIC_SECRET_001_ABCDEF1234")

    def test_mist_studio_win_web_ui_parity_and_csp(self) -> None:
        idx_html = Path("server/static/index.html").read_text(encoding="utf-8")
        app_js = Path("server/static/app.js").read_text(encoding="utf-8")
        styles_css = Path("server/static/styles.css").read_text(encoding="utf-8")

        for dom_id in (
            'id="rc-cabin-vector-stage"',
            'id="chg-battery-vector-stage"',
            'id="chg-valley-ruler"',
            'id="chg-health-switch"',
            'id="veh-hero-cover-stage"',
            'id="veh-cover-file-input"',
            'id="rc-confirm-pin"',
            'id="rc-confirm-ring-wrap"',
            'id="chg-records-hidden-section"',
            'id="rc-user-enabled-toggle"',
            'id="rc-actions-grid"',
            'id="rc-climate-deck"',
            'id="rc-departure-card"',
            'id="rc-confirm-dialog"',
            'id="btn-rc-confirm-submit"',
            'id="rc-disclaimer-dialog"',
            'id="rc-pin-code"',
            'id="chg-mgr-status-pill"',
            'id="btn-chg-start"',
            'id="btn-chg-stop"',
            'id="chg-target-soc-range"',
            'id="btn-chg-set-soc"',
            'id="btn-chg-query-valley"',
            'id="btn-chg-book-save"',
            'id="tab-rc-quick"',
            'id="tab-rc-climate"',
            'id="tab-rc-departure"',
            'id="btn-vehicle-refresh"',
            'id="set-auto-vehicle"',
        ):
            self.assertIn(dom_id, idx_html, f"Missing DOM ID {dom_id} in index.html")
        self.assertNotIn("onclick=", idx_html.lower())

        for sym in (
            "renderRcCabinVectorStage",
            "renderChargeBatteryVectorStage",
            "renderValleyTimelineRuler",
            "applyOptimisticRcAction",
            "importCustomCarCoverFile",
        ):
            self.assertIn(sym, app_js, f"Missing JS symbol {sym} in app.js")
        self.assertNotIn("innerHTML", app_js)

        for css_tok in (
            ".hair-switch-input",
            ".mist-slider",
            ".mist-glass-panel",
            ".rc-vector-stage",
            ".chg-valley-ruler",
            ".veh-hero-cover-stage",
            "@media (prefers-reduced-motion: reduce)",
        ):
            self.assertIn(css_tok, styles_css, f"Missing CSS selector {css_tok} in styles.css")
        self.assertNotIn("innerHTML", styles_css)


if __name__ == "__main__":
    unittest.main()
