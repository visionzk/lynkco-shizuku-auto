# -*- coding: utf-8 -*-
"""端云零顶号联动后端基座离线测试（cclink://v1 + mobile_devices + 双鉴权 + CSRF + 改密恢复 + 远控补刷）。"""
from __future__ import annotations

import asyncio
import base64
from datetime import datetime, timedelta
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import AsyncMock, MagicMock, patch
from urllib.parse import parse_qs, urlparse

from fastapi.testclient import TestClient

from server.config import SHANGHAI_TZ, ServerConfig, load_server_config
from server.crypto import (
    CryptoBox,
    generate_user_vault_keypair,
    seal_user_vault_data,
    unseal_user_vault_data,
    wrap_user_vault_private_key,
)
from server.db import Database
from server.legal import LEGAL_VERSION, REMOTE_CONTROL_DISCLAIMER_VERSION
from server.main import create_app
from server.routers import (
    ADMIN_COOKIE_NAME,
    CSRF_COOKIE_NAME,
    USER_COOKIE_NAME,
    USER_VAULT_COOKIE_NAME,
)
from server.services.app_secrets import AppSecretsService
from server.services.errors import encrypt_account_credentials
from server.services.mobile_link import (
    LINK_MAX_ATTEMPTS,
    LINK_TTL_SEC,
    MAX_ACTIVE_DEVICES_PER_ACCOUNT,
    MAX_REVOKED_DEVICES_RETENTION,
    compute_link_proof,
)
from server.services.task_executor import TaskExecutor
from src.lynkco import common
from src.lynkco.gric_seal import generate_ephemeral_keypair, unseal_gric_payload


class _FakeClock:
    def __init__(self, dt: datetime) -> None:
        self._dt = dt.astimezone(SHANGHAI_TZ)

    def __call__(self) -> datetime:
        return self._dt

    def advance(self, seconds: float) -> None:
        self._dt = self._dt + timedelta(seconds=float(seconds))


def _make_config(tmp_path: Path, **overrides: str) -> ServerConfig:
    env = {
        "RUN_MODE": "self_hosted",
        "SERVER_MASTER_KEY": (bytes([0x6B]) * 32).hex(),
        "SERVER_ADMIN_TOKEN": "AdminToken_MobileLink_Test_Entropy_1234",
        "SERVER_DATA_DIR": str(tmp_path / "data"),
        "MAX_ACCOUNTS": "10",
        "COOKIE_SECURE": "false",
        "MANUAL_COOLDOWN_SEC": "180",
        "MANUAL_DAILY_LIMIT": "50",
        "REQUIRE_INVITE_CODE": "false",
        "PUBLIC_BASE_URL": "https://cc.example.test",
    }
    env.update(overrides)
    return load_server_config(env)


def _seed_account(
    app,
    *,
    account_id: str = "acc-ml-001",
    username: str = "pilot_ml",
    password: str = "OldPass_12345",
    secret_vin: str = "L6T79H2S9PN000042",
    with_disclaimer: bool = False,
) -> tuple[bytes, str]:
    crypto: CryptoBox = app.state.crypto
    db: Database = app.state.db
    clock = app.state.clock
    now_iso = clock().isoformat()

    priv_raw, pub_key = generate_user_vault_keypair()
    priv_enc = wrap_user_vault_private_key(priv_raw, password, account_id=account_id)
    snap_json = json.dumps(
        {
            "vehicles": [{"vin": secret_vin, "plate": "浙A88888"}],
            "gric": {"status": "ok"},
        },
        ensure_ascii=False,
    )
    snap_enc = seal_user_vault_data(
        pub_key,
        snap_json,
        account_id=account_id,
        column="vehicle_snapshot_enc",
    )
    tok_enc, rt_enc, dev_enc = encrypt_account_credentials(
        crypto,
        account_id,
        token="MOCK_LYNKCO_TOKEN_ML_001",
        refresh_token="MOCK_LYNKCO_RT_ML_001",
        device_id="deadbeef12345678",
    )
    login_hash = crypto.blind_index("user", username.lower())
    uid_hash = crypto.blind_index("lynkco_uid", f"uid-{account_id}")
    pw_hash = crypto.hash_password(password)
    disc_ver = REMOTE_CONTROL_DISCLAIMER_VERSION if with_disclaimer else ""
    disc_acc = now_iso if with_disclaimer else None

    with db.transaction() as conn:
        conn.execute(
            """
            INSERT INTO accounts (
                id, login_type, login_id_hash, lynkco_user_id_hash,
                mobile_verified, display_label, password_hash, token_version,
                token_enc, refresh_token_enc, device_id_enc,
                token_expire_at, refresh_expire_at, notify_config_enc,
                user_vault_pub_key, user_vault_priv_enc,
                vehicle_snapshot_enc, vehicle_snapshot_json,
                remote_control_disclaimer_version, remote_control_disclaimer_accepted_at,
                remote_control_enabled_by_user,
                do_share, energy_delay_sec, schedule_window, assigned_minute_of_day,
                status, auth_invalid_reason, auth_invalid_notified,
                legal_accepted_version, legal_accepted_at,
                created_at, updated_at
            ) VALUES (
                ?, 'username', ?, ?,
                0, ?, ?, 1,
                ?, ?, ?,
                ?, ?, '',
                ?, ?,
                ?, '',
                ?, ?, ?,
                1, 5, 'early_morning', 30,
                'active', '', 0,
                ?, ?,
                ?, ?
            )
            """,
            (
                account_id,
                login_hash,
                uid_hash,
                "PilotML",
                pw_hash,
                tok_enc,
                rt_enc,
                dev_enc,
                int(clock().timestamp()) + 7200,
                int(clock().timestamp()) + 86400 * 30,
                pub_key,
                priv_enc,
                snap_enc,
                disc_ver,
                disc_acc,
                1 if with_disclaimer else 0,
                LEGAL_VERSION,
                now_iso,
                now_iso,
                now_iso,
            ),
        )
    return priv_raw, pub_key


def _make_user_cookies_and_csrf(
    app,
    account_id: str,
    priv_raw: bytes,
    *,
    token_version: int = 1,
    include_vault: bool = True,
) -> tuple[dict[str, str], dict[str, str]]:
    crypto: CryptoBox = app.state.crypto
    now_ts = int(app.state.clock().timestamp())
    sess_tok = crypto.sign_session(
        {"role": "user", "sub": account_id, "tv": token_version, "exp": now_ts + 3600}
    )
    csrf_tok = crypto.issue_csrf_token()
    cookies = {USER_COOKIE_NAME: sess_tok, CSRF_COOKIE_NAME: csrf_tok}
    if include_vault:
        cookies[USER_VAULT_COOKIE_NAME] = crypto.wrap_session_vault_key(
            priv_raw, account_id=account_id, token_version=token_version
        )
    return cookies, {"X-CSRF-Token": csrf_tok}


def _create_and_claim_device(
    app,
    cookies: dict[str, str],
    csrf_hdr: dict[str, str],
    *,
    device_name: str = "Pixel 9 Test",
) -> dict[str, object]:
    with TestClient(app, base_url="https://cc.example.test") as web:
        r_create = web.post(
            "/api/account/mobile-link/create",
            json={"device_name": device_name},
            cookies=cookies,
            headers=csrf_hdr,
        )
        assert r_create.status_code == 200, r_create.text
        created = r_create.json()
    qs = parse_qs(urlparse(created["link_uri"]).query)
    sid = qs["id"][0]
    secret_b64 = qs["k"][0]
    cli_priv, cli_pub = generate_ephemeral_keypair()
    proof = compute_link_proof(secret_b64, sid, cli_pub)
    with TestClient(app, base_url="https://cc.example.test") as mobile:
        r_claim = mobile.post(
            "/api/public/mobile-link/claim",
            json={
                "session_id": sid,
                "proof": proof,
                "client_pub_x25519": cli_pub,
                "device_name": device_name,
            },
        )
        assert r_claim.status_code == 200, r_claim.text
        claimed = r_claim.json()
    payload = unseal_gric_payload(cli_priv, claimed["sealed_envelope"], expected_nonce=sid)
    payload["_device_id"] = claimed["device_id"]
    payload["_created"] = created
    payload["_sid"] = sid
    return payload


class MobileLinkTests(unittest.TestCase):
    def setUp(self) -> None:
        common.clear_registered_secrets()

    def tearDown(self) -> None:
        common.clear_registered_secrets()

    def test_create_and_claim_mobile_link_e2ee_and_single_use(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 20, 0, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td))
            app = create_app(cfg, start_scheduler=False, clock=clock)
            priv_raw, _ = _seed_account(app)
            cookies, csrf_hdr = _make_user_cookies_and_csrf(app, "acc-ml-001", priv_raw)

            # 1. Vault locked -> 403 vault_locked
            locked_cookies, locked_csrf = _make_user_cookies_and_csrf(
                app, "acc-ml-001", priv_raw, include_vault=False
            )
            with TestClient(app, base_url="https://cc.example.test") as web:
                r_locked = web.post(
                    "/api/account/mobile-link/create",
                    json={"device_name": "Phone"},
                    cookies=locked_cookies,
                    headers=locked_csrf,
                )
                self.assertEqual(r_locked.status_code, 403)
                self.assertEqual(r_locked.json()["code"], "vault_locked")

                # 2. Valid create returns cclink://v1 + SVG QR
                r_create = web.post(
                    "/api/account/mobile-link/create",
                    json={"device_name": "Pixel 9"},
                    cookies=cookies,
                    headers=csrf_hdr,
                )
                self.assertEqual(r_create.status_code, 200, r_create.text)
                data = r_create.json()
                self.assertTrue(data["link_uri"].startswith("cclink://v1?"))
                self.assertTrue(data["qr_svg_data_uri"].startswith("data:image/svg+xml;base64,"))
                self.assertTrue(data["expires_at"])

            # Verify SQLite never stores Vault private key
            raw_db_bytes = cfg.db_path.read_bytes()
            self.assertNotIn(priv_raw, raw_db_bytes)
            priv_b64 = base64.urlsafe_b64encode(priv_raw).decode("ascii").rstrip("=").encode("ascii")
            self.assertNotIn(priv_b64, raw_db_bytes)

            qs = parse_qs(urlparse(data["link_uri"]).query)
            sid = qs["id"][0]
            secret_b64 = qs["k"][0]
            cli_priv, cli_pub = generate_ephemeral_keypair()
            good_proof = compute_link_proof(secret_b64, sid, cli_pub)
            bad_proof = base64.urlsafe_b64encode(bytes([0xEE]) * 32).decode("ascii").rstrip("=")

            # 3. Three wrong proofs destroy session
            with TestClient(app, base_url="https://cc.example.test") as anon:
                for _ in range(LINK_MAX_ATTEMPTS):
                    r_bad = anon.post(
                        "/api/public/mobile-link/claim",
                        json={
                            "session_id": sid,
                            "proof": bad_proof,
                            "client_pub_x25519": cli_pub,
                            "device_name": "Attacker",
                        },
                    )
                    self.assertEqual(r_bad.status_code, 403)
                r_after = anon.post(
                    "/api/public/mobile-link/claim",
                    json={
                        "session_id": sid,
                        "proof": good_proof,
                        "client_pub_x25519": cli_pub,
                        "device_name": "Pixel 9",
                    },
                )
                self.assertEqual(r_after.status_code, 404)

            # 4. Normal claim unseals ccm_ + vault_token, SQLite stores only hash, replay is 404
            payload = _create_and_claim_device(app, cookies, csrf_hdr, device_name="Pixel 9 Pro")
            dev_token = str(payload["device_token"])
            vault_token = str(payload["vault_token"])
            self.assertTrue(dev_token.startswith("ccm_"))
            self.assertEqual(len(dev_token), 4 + 43)
            self.assertTrue(vault_token.startswith("sv1:"))
            self.assertEqual(payload["account_id"], "acc-ml-001")
            self.assertEqual(payload["account_label"], "PilotML")
            self.assertEqual(payload["server_base_url"], "https://cc.example.test")
            self.assertEqual(payload["api_version"], 2)

            conn = sqlite3.connect(str(cfg.db_path))
            try:
                rows = conn.execute("SELECT token_hash FROM mobile_devices").fetchall()
                self.assertEqual(len(rows), 1)
                self.assertNotIn("ccm_", rows[0][0])
                self.assertEqual(len(rows[0][0]), 64)
            finally:
                conn.close()
            raw_db_after = cfg.db_path.read_bytes()
            self.assertNotIn(dev_token.encode("utf-8"), raw_db_after)
            self.assertNotIn(vault_token.encode("utf-8"), raw_db_after)

            # Replay claim returns 404
            sid2 = str(payload["_sid"])
            qs2 = parse_qs(urlparse(payload["_created"]["link_uri"]).query)
            _, cli_pub2 = generate_ephemeral_keypair()
            replay_proof = compute_link_proof(qs2["k"][0], sid2, cli_pub2)
            with TestClient(app, base_url="https://cc.example.test") as anon:
                r_replay = anon.post(
                    "/api/public/mobile-link/claim",
                    json={
                        "session_id": sid2,
                        "proof": replay_proof,
                        "client_pub_x25519": cli_pub2,
                    },
                )
                self.assertEqual(r_replay.status_code, 404)

    def test_bearer_accesses_account_me_and_revoke_blocks(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 20, 10, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td))
            app = create_app(cfg, start_scheduler=False, clock=clock)
            priv_raw, _ = _seed_account(app, secret_vin="L6T79H2S9PN999888")
            cookies, csrf_hdr = _make_user_cookies_and_csrf(app, "acc-ml-001", priv_raw)
            claimed = _create_and_claim_device(app, cookies, csrf_hdr, device_name="My Pixel")

            dev_token = str(claimed["device_token"])
            vault_token = str(claimed["vault_token"])
            device_id = str(claimed["_device_id"])

            with TestClient(app, base_url="https://cc.example.test") as mobile:
                r_me = mobile.get(
                    "/api/account/me",
                    headers={
                        "Authorization": f"Bearer {dev_token}",
                        "X-CloudCheck-Vault": vault_token,
                    },
                )
                self.assertEqual(r_me.status_code, 200, r_me.text)
                body = r_me.json()
                self.assertFalse(body.get("vault_locked"))
                self.assertIn("L6T79H2S9PN999888", json.dumps(body, ensure_ascii=False))
                path = "/api/account/vehicle/notices"
                headers = {"Authorization": f"Bearer {dev_token}"}
                with patch.object(app.state.executor, "run_vehicle_notices", return_value={"ok": True}) as query:
                    locked = mobile.post(path, headers=headers)
                    self.assertEqual(locked.status_code, 403)
                    self.assertEqual(locked.json()["code"], "vault_locked")
                    query.assert_not_awaited()
                    headers["X-CloudCheck-Vault"] = vault_token
                    response = mobile.post(path, headers=headers)
                    self.assertEqual(response.status_code, 200, response.text)
                    query.assert_awaited_once_with("acc-ml-001")

            with TestClient(app, base_url="https://cc.example.test") as web:
                r_list = web.get("/api/account/mobile-devices", cookies=cookies)
                self.assertEqual(r_list.status_code, 200, r_list.text)
                devices = r_list.json()["devices"]
                self.assertEqual(len(devices), 1)
                self.assertEqual(devices[0]["id"], device_id)
                self.assertNotIn("token_hash", devices[0])

                r_del = web.delete(
                    f"/api/account/mobile-devices/{device_id}",
                    cookies=cookies,
                    headers=csrf_hdr,
                )
                self.assertEqual(r_del.status_code, 200, r_del.text)

            with TestClient(app, base_url="https://cc.example.test") as mobile:
                r_after = mobile.get(
                    "/api/account/me",
                    headers={
                        "Authorization": f"Bearer {dev_token}",
                        "X-CloudCheck-Vault": vault_token,
                    },
                )
                self.assertEqual(r_after.status_code, 401)
                self.assertEqual(mobile.post(path, headers=headers).status_code, 401)

    def test_mixed_cookie_and_fake_bearer_never_bypasses_csrf(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 20, 20, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td))
            app = create_app(cfg, start_scheduler=False, clock=clock)
            priv_raw, _ = _seed_account(app)
            cookies, _ = _make_user_cookies_and_csrf(app, "acc-ml-001", priv_raw)

            # Valid user cookie + forged Bearer ccm_fake + NO CSRF header -> MUST return 403 csrf_invalid
            with TestClient(app, base_url="https://cc.example.test") as browser:
                r_user_mix = browser.put(
                    "/api/account/settings",
                    json={"do_share": False},
                    cookies=cookies,
                    headers={"Authorization": "Bearer ccm_fake_token_should_not_bypass_csrf"},
                )
                self.assertEqual(r_user_mix.status_code, 403, r_user_mix.text)
                self.assertEqual(r_user_mix.json()["code"], "csrf_invalid")

            # Also verify admin cookie + forged Bearer ccm_fake + NO CSRF header -> 403 csrf_invalid
            admin_sess = app.state.crypto.sign_session(
                {"role": "admin", "sub": "admin", "tv": 1, "exp": int(clock().timestamp()) + 3600}
            )
            with TestClient(app, base_url="https://cc.example.test") as admin_browser:
                r_admin_mix = admin_browser.put(
                    "/api/account/settings",
                    json={"do_share": False},
                    cookies={ADMIN_COOKIE_NAME: admin_sess},
                    headers={"Authorization": "Bearer ccm_fake_token_should_not_bypass_csrf"},
                )
                self.assertEqual(r_admin_mix.status_code, 403, r_admin_mix.text)
                self.assertEqual(r_admin_mix.json()["code"], "csrf_invalid")

    def test_vault_unlock_returns_token_only_for_pure_bearer(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 20, 30, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td))
            app = create_app(cfg, start_scheduler=False, clock=clock)
            priv_raw, _ = _seed_account(app, password="UnlockPass_999")
            cookies, csrf_hdr = _make_user_cookies_and_csrf(
                app, "acc-ml-001", priv_raw, include_vault=True
            )
            claimed = _create_and_claim_device(app, cookies, csrf_hdr)
            dev_token = str(claimed["device_token"])

            # 1. Web Cookie auth -> MUST NOT contain vault_token
            with TestClient(app, base_url="https://cc.example.test") as web:
                r_web = web.post(
                    "/api/account/vault/unlock",
                    json={"password": "UnlockPass_999"},
                    cookies=cookies,
                    headers=csrf_hdr,
                )
                self.assertEqual(r_web.status_code, 200, r_web.text)
                web_json = r_web.json()
                self.assertNotIn("vault_token", web_json)
                self.assertNotIn("vault_token", web_json.get("account") or {})

            # 2. Pure Bearer auth (no browser cookies) -> returns usable vault_token
            with TestClient(app, base_url="https://cc.example.test") as mobile:
                r_mob = mobile.post(
                    "/api/account/vault/unlock",
                    json={"password": "UnlockPass_999"},
                    headers={"Authorization": f"Bearer {dev_token}"},
                )
                self.assertEqual(r_mob.status_code, 200, r_mob.text)
                mob_json = r_mob.json()
                self.assertIn("vault_token", mob_json)
                new_vault_tok = str(mob_json["vault_token"])
                self.assertTrue(new_vault_tok.startswith("sv1:"))
                # Verify returned vault_token works immediately on GET /api/account/me
                r_me = mobile.get(
                    "/api/account/me",
                    headers={
                        "Authorization": f"Bearer {dev_token}",
                        "X-CloudCheck-Vault": new_vault_tok,
                    },
                )
                self.assertEqual(r_me.status_code, 200, r_me.text)
                self.assertFalse(r_me.json().get("vault_locked"))

    def test_password_change_revokes_ccm_and_reauth_recovers(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 20, 40, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td))
            app = create_app(cfg, start_scheduler=False, clock=clock)
            priv_raw, _ = _seed_account(
                app,
                username="reauth_user",
                password="OldPassword_111",
                secret_vin="L6T79H2S9PN777666",
            )
            cookies, csrf_hdr = _make_user_cookies_and_csrf(app, "acc-ml-001", priv_raw)
            claimed = _create_and_claim_device(app, cookies, csrf_hdr)
            old_ccm = str(claimed["device_token"])
            old_vt = str(claimed["vault_token"])

            # 1. Change password on Web
            with TestClient(app, base_url="https://cc.example.test") as web:
                r_pw = web.put(
                    "/api/account/password",
                    json={"old_password": "OldPassword_111", "new_password": "NewPassword_222"},
                    cookies=cookies,
                    headers=csrf_hdr,
                )
                self.assertEqual(r_pw.status_code, 200, r_pw.text)

            # 2. Old ccm_ token immediately returns 401 session_revoked
            with TestClient(app, base_url="https://cc.example.test") as mobile:
                r_old = mobile.get(
                    "/api/account/me",
                    headers={
                        "Authorization": f"Bearer {old_ccm}",
                        "X-CloudCheck-Vault": old_vt,
                    },
                )
                self.assertEqual(r_old.status_code, 401, r_old.text)
                self.assertEqual(r_old.json()["code"], "session_revoked")

                # 3. Reauth with OLD password fails 401
                cli_priv, cli_pub = generate_ephemeral_keypair()
                r_bad = mobile.post(
                    "/api/public/mobile-link/reauth",
                    json={
                        "identifier": "reauth_user",
                        "password": "OldPassword_111",
                        "device_name": "Pixel 9 Reauth",
                        "client_pub_x25519": cli_pub,
                    },
                )
                self.assertEqual(r_bad.status_code, 401)

                # 4. Reauth with NEW password succeeds and returns CCSEAL1. envelope
                r_ok = mobile.post(
                    "/api/public/mobile-link/reauth",
                    json={
                        "identifier": "reauth_user",
                        "password": "NewPassword_222",
                        "device_name": "Pixel 9 Reauth",
                        "client_pub_x25519": cli_pub,
                    },
                )
                self.assertEqual(r_ok.status_code, 200, r_ok.text)
                ok_data = r_ok.json()
                unsealed = unseal_gric_payload(
                    cli_priv,
                    ok_data["sealed_envelope"],
                    expected_nonce=ok_data["nonce"],
                )
                new_ccm = str(unsealed["device_token"])
                new_vt = str(unsealed["vault_token"])
                self.assertTrue(new_ccm.startswith("ccm_"))
                self.assertNotEqual(new_ccm, old_ccm)
                self.assertEqual(unsealed["api_version"], 2)

                # 5. New ccm_ + vault_token unlocks vault data cleanly
                r_me = mobile.get(
                    "/api/account/me",
                    headers={
                        "Authorization": f"Bearer {new_ccm}",
                        "X-CloudCheck-Vault": new_vt,
                    },
                )
                self.assertEqual(r_me.status_code, 200, r_me.text)
                self.assertIn("L6T79H2S9PN777666", json.dumps(r_me.json(), ensure_ascii=False))

    def test_remote_control_poll_success_refreshes_snapshot_bypassing_cooldown(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 20, 50, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td), MANUAL_COOLDOWN_SEC="180")
            app = create_app(cfg, start_scheduler=False, clock=clock)
            priv_raw, _ = _seed_account(app, with_disclaimer=True)
            app.state.db.set_setting("remote_control_enabled", "1")
            app.state.secrets_svc.save_manual(
                {
                    "nativeAppKey": "203900001",
                    "nativeAppSecret": "MOCK_SECRET_1234",
                    "gricSecret": "MOCK_GRIC_SECRET_5678",
                }
            )
            executor: TaskExecutor = app.state.executor

            # Simulate user being inside 180s manual cooldown for vehicle_check
            app.state.limiter.check_and_hit(
                "manual_cd:vehicle_check:acc-ml-001",
                limit=1,
                window_sec=180,
                now_ts=clock().timestamp(),
            )
            self.assertGreater(
                app.state.limiter.get_retry_after(
                    "manual_cd:vehicle_check:acc-ml-001",
                    limit=1,
                    window_sec=180,
                    now_ts=clock().timestamp(),
                ),
                0,
            )

            refresh_calls = 0

            async def _fake_refresh(account_id: str, *, trigger_source: str = "manual"):
                nonlocal refresh_calls
                refresh_calls += 1
                new_snap = json.dumps(
                    {
                        "vehicles": [{"vin": "L6T79H2S9PN000042", "plate": "浙A88888"}],
                        "gric": {"status": "ok", "locked": True, "refresh_seq": refresh_calls},
                    },
                    ensure_ascii=False,
                )
                row = app.state.account_svc.get_account_row(account_id)
                sealed = seal_user_vault_data(
                    row["user_vault_pub_key"],
                    new_snap,
                    account_id=account_id,
                    column="vehicle_snapshot_enc",
                )
                with app.state.db.transaction() as conn:
                    conn.execute(
                        "UPDATE accounts SET vehicle_snapshot_enc = ? WHERE id = ?",
                        (sealed, account_id),
                    )
                return {"outcome_kind": "success"}

            poll_result = {
                "ok": True,
                "command_status": "success",
                "session_id": "RC-TEST-100",
                "message": "锁车成功",
            }

            with patch.object(
                executor,
                "_run_gric_account_operation",
                new=AsyncMock(return_value=({}, dict(poll_result), ())),
            ), patch.object(executor, "run_vehicle_snapshot", side_effect=_fake_refresh):
                res1 = asyncio.run(
                    executor.poll_vehicle_remote_control("acc-ml-001", session_id="RC-TEST-100")
                )
                self.assertTrue(res1["ok"])
                self.assertEqual(refresh_calls, 1)

                # Second poll within 5s -> deduplicated (still 1)
                clock.advance(3)
                res2 = asyncio.run(
                    executor.poll_vehicle_remote_control("acc-ml-001", session_id="RC-TEST-100")
                )
                self.assertTrue(res2["ok"])
                self.assertEqual(refresh_calls, 1)

                # Verify updated snapshot was written to vehicle_snapshot_enc
                row = app.state.account_svc.get_account_row("acc-ml-001")
                unsealed_snap = json.loads(
                    unseal_user_vault_data(
                        priv_raw,
                        row["vehicle_snapshot_enc"],
                        account_id="acc-ml-001",
                        column="vehicle_snapshot_enc",
                    )
                )
                self.assertTrue(unsealed_snap["gric"]["locked"])
                self.assertEqual(unsealed_snap["gric"]["refresh_seq"], 1)

                # After >= 5s, next success triggers refresh again
                clock.advance(3)
                asyncio.run(
                    executor.poll_vehicle_remote_control("acc-ml-001", session_id="RC-TEST-100")
                )
                self.assertEqual(refresh_calls, 2)

    def test_hard_delete_account_with_multiple_mobile_devices(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 21, 0, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td))
            app = create_app(cfg, start_scheduler=False, clock=clock)
            priv_raw, _ = _seed_account(app)
            cookies, csrf_hdr = _make_user_cookies_and_csrf(app, "acc-ml-001", priv_raw)

            dev1 = _create_and_claim_device(app, cookies, csrf_hdr, device_name="Old Phone")
            dev2 = _create_and_claim_device(app, cookies, csrf_hdr, device_name="New Phone")
            with TestClient(app, base_url="https://cc.example.test") as web:
                r_del = web.delete(
                    f"/api/account/mobile-devices/{dev1['_device_id']}",
                    cookies=cookies,
                    headers=csrf_hdr,
                )
                self.assertEqual(r_del.status_code, 200, r_del.text)

            # Account has 1 revoked + 1 active row; hard_delete_account must not hit UNIQUE constraint
            self.assertTrue(app.state.db.hard_delete_account("acc-ml-001"))
            with app.state.db.connect() as conn:
                rem_devs = conn.execute(
                    "SELECT COUNT(*) FROM mobile_devices WHERE account_id = ?",
                    ("acc-ml-001",),
                ).fetchone()[0]
                rem_accts = conn.execute(
                    "SELECT COUNT(*) FROM accounts WHERE id = ?",
                    ("acc-ml-001",),
                ).fetchone()[0]
            self.assertEqual(rem_devs, 0)
            self.assertEqual(rem_accts, 0)
            self.assertIsNotNone(dev2["_device_id"])

    def test_claim_after_password_change_returns_session_revoked(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 21, 5, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td))
            app = create_app(cfg, start_scheduler=False, clock=clock)
            priv_raw, _ = _seed_account(app, password="InitialPass_123")
            cookies, csrf_hdr = _make_user_cookies_and_csrf(app, "acc-ml-001", priv_raw)

            with TestClient(app, base_url="https://cc.example.test") as web:
                r_create = web.post(
                    "/api/account/mobile-link/create",
                    json={"device_name": "Race Phone"},
                    cookies=cookies,
                    headers=csrf_hdr,
                )
                self.assertEqual(r_create.status_code, 200, r_create.text)
                qs = parse_qs(urlparse(r_create.json()["link_uri"]).query)
                sid, secret_b64 = qs["id"][0], qs["k"][0]

                r_pw = web.put(
                    "/api/account/password",
                    json={"old_password": "InitialPass_123", "new_password": "RotatedPass_456"},
                    cookies=cookies,
                    headers=csrf_hdr,
                )
                self.assertEqual(r_pw.status_code, 200, r_pw.text)

            _, cli_pub = generate_ephemeral_keypair()
            proof = compute_link_proof(secret_b64, sid, cli_pub)
            with TestClient(app, base_url="https://cc.example.test") as mobile:
                r_claim = mobile.post(
                    "/api/public/mobile-link/claim",
                    json={
                        "session_id": sid,
                        "proof": proof,
                        "client_pub_x25519": cli_pub,
                        "device_name": "Race Phone",
                    },
                )
                self.assertEqual(r_claim.status_code, 401, r_claim.text)
                self.assertEqual(r_claim.json()["code"], "session_revoked")

    def test_link_session_ttl_expiry_returns_404(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 21, 10, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td))
            app = create_app(cfg, start_scheduler=False, clock=clock)
            priv_raw, _ = _seed_account(app)
            cookies, csrf_hdr = _make_user_cookies_and_csrf(app, "acc-ml-001", priv_raw)

            with TestClient(app, base_url="https://cc.example.test") as web:
                r_create = web.post(
                    "/api/account/mobile-link/create",
                    json={"device_name": "Slow Phone"},
                    cookies=cookies,
                    headers=csrf_hdr,
                )
                self.assertEqual(r_create.status_code, 200, r_create.text)
                qs = parse_qs(urlparse(r_create.json()["link_uri"]).query)
                sid, secret_b64 = qs["id"][0], qs["k"][0]

            clock.advance(LINK_TTL_SEC)
            _, cli_pub = generate_ephemeral_keypair()
            proof = compute_link_proof(secret_b64, sid, cli_pub)
            with TestClient(app, base_url="https://cc.example.test") as mobile:
                r_claim = mobile.post(
                    "/api/public/mobile-link/claim",
                    json={
                        "session_id": sid,
                        "proof": proof,
                        "client_pub_x25519": cli_pub,
                    },
                )
                self.assertEqual(r_claim.status_code, 404, r_claim.text)

    def test_reauth_locks_account_after_five_wrong_passwords(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 21, 15, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td))
            app = create_app(cfg, start_scheduler=False, clock=clock)
            _seed_account(app, username="lock_user", password="TruePassword_999")
            _, cli_pub = generate_ephemeral_keypair()

            with TestClient(app, base_url="https://cc.example.test") as mobile:
                for attempt in range(5):
                    r = mobile.post(
                        "/api/public/mobile-link/reauth",
                        json={
                            "identifier": "lock_user",
                            "password": f"WrongPass_{attempt}",
                            "device_name": "Probe",
                            "client_pub_x25519": cli_pub,
                        },
                    )
                    if attempt < 4:
                        self.assertEqual(r.status_code, 401, r.text)
                    else:
                        self.assertEqual(r.status_code, 429, r.text)
                        self.assertEqual(r.json()["code"], "account_locked")

                r_correct_while_locked = mobile.post(
                    "/api/public/mobile-link/reauth",
                    json={
                        "identifier": "lock_user",
                        "password": "TruePassword_999",
                        "device_name": "Legit",
                        "client_pub_x25519": cli_pub,
                    },
                )
                self.assertEqual(r_correct_while_locked.status_code, 429)
                self.assertEqual(r_correct_while_locked.json()["code"], "account_locked")

    def test_remote_control_poll_swallows_refresh_error_and_passes_trigger_source(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 21, 20, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td))
            app = create_app(cfg, start_scheduler=False, clock=clock)
            _seed_account(app, with_disclaimer=True)
            executor: TaskExecutor = app.state.executor

            seen_sources: list[str] = []

            async def _boom_refresh(account_id: str, *, trigger_source: str = "manual"):
                seen_sources.append(trigger_source)
                raise RuntimeError("mock upstream snapshot timeout")

            poll_result = {
                "ok": True,
                "command_status": "success",
                "session_id": "RC-TEST-200",
                "message": "解锁成功",
            }
            with patch.object(
                executor,
                "_run_gric_account_operation",
                new=AsyncMock(return_value=({}, dict(poll_result), ())),
            ), patch.object(executor, "run_vehicle_snapshot", side_effect=_boom_refresh):
                res = asyncio.run(
                    executor.poll_vehicle_remote_control("acc-ml-001", session_id="RC-TEST-200")
                )

            self.assertEqual(res["ok"], True)
            self.assertEqual(res["command_status"], "success")
            self.assertEqual(seen_sources, ["remote_control_post_poll"])

    def test_mobile_devices_active_and_revoked_retention_cap(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 21, 25, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td))
            app = create_app(cfg, start_scheduler=False, clock=clock)
            priv_raw, _ = _seed_account(app)
            total_to_issue = MAX_ACTIVE_DEVICES_PER_ACCOUNT + MAX_REVOKED_DEVICES_RETENTION + 5

            first_token = ""
            last_token = ""
            for i in range(total_to_issue):
                clock.advance(1)
                _, raw_tok, _, _ = app.state.mobile_link_svc._issue_device_credentials(
                    account_id="acc-ml-001",
                    token_version=1,
                    vault_priv_raw=priv_raw,
                    device_name=f"Dev-{i}",
                    client_ip="127.0.0.1",
                )
                if i == 0:
                    first_token = raw_tok
                last_token = raw_tok

            with app.state.db.connect() as conn:
                active_cnt = conn.execute(
                    "SELECT COUNT(*) FROM mobile_devices WHERE account_id = ? AND revoked_at IS NULL",
                    ("acc-ml-001",),
                ).fetchone()[0]
                revoked_cnt = conn.execute(
                    "SELECT COUNT(*) FROM mobile_devices WHERE account_id = ? AND revoked_at IS NOT NULL",
                    ("acc-ml-001",),
                ).fetchone()[0]

            self.assertEqual(active_cnt, MAX_ACTIVE_DEVICES_PER_ACCOUNT)
            self.assertEqual(revoked_cnt, MAX_REVOKED_DEVICES_RETENTION)
            # Oldest device was evicted; newest device authenticates fine
            self.assertIsNone(app.state.mobile_link_svc.authenticate_bearer_token(first_token))
            self.assertIsNotNone(app.state.mobile_link_svc.authenticate_bearer_token(last_token))

    def test_mobile_link_create_and_reauth_priority_external_over_lan_over_public(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 21, 30, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            # 1) DESKTOP_LAN_ACCESS=false, no DESKTOP_EXTERNAL_URL -> falls back to PUBLIC_BASE_URL without calling detect_active_lan_ipv4
            cfg_pub = _make_config(
                Path(td) / "case_pub",
                PUBLIC_BASE_URL="http://localhost:8100",
                DESKTOP_LAN_ACCESS="false",
                DESKTOP_EXTERNAL_URL="",
            )
            app_pub = create_app(cfg_pub, start_scheduler=False, clock=clock)
            priv_pub, _ = _seed_account(app_pub)
            cookies_pub, csrf_pub = _make_user_cookies_and_csrf(app_pub, "acc-ml-001", priv_pub)
            with patch("server.desktop_win.detect_active_lan_ipv4") as mock_detect:
                with TestClient(app_pub, base_url="http://localhost:8100") as web:
                    r = web.post(
                        "/api/account/mobile-link/create",
                        json={"device_name": "Phone"},
                        cookies=cookies_pub,
                        headers=csrf_pub,
                    )
                    self.assertEqual(r.status_code, 200, r.text)
                    u_val = parse_qs(urlparse(r.json()["link_uri"]).query)["u"][0]
                    self.assertEqual(u_val, "http://localhost:8100")
                mock_detect.assert_not_called()

            # 2) DESKTOP_LAN_ACCESS=true, no DESKTOP_EXTERNAL_URL -> u= uses detected lan_url over PUBLIC_BASE_URL
            cfg_lan = _make_config(
                Path(td) / "case_lan",
                PUBLIC_BASE_URL="http://localhost:8100",
                DESKTOP_LAN_ACCESS="true",
                DESKTOP_EXTERNAL_URL="",
            )
            app_lan = create_app(cfg_lan, start_scheduler=False, clock=clock)
            priv_lan, _ = _seed_account(app_lan, username="pilot_lan", password="LanPassword_123")
            cookies_lan, csrf_lan = _make_user_cookies_and_csrf(app_lan, "acc-ml-001", priv_lan)
            cli_priv_lan, cli_pub_lan = generate_ephemeral_keypair()
            with patch("server.desktop_win.detect_active_lan_ipv4", return_value="192.168.50.10"):
                with TestClient(app_lan, base_url="http://localhost:8100") as web:
                    r_lan = web.post(
                        "/api/account/mobile-link/create",
                        json={"device_name": "Phone LAN"},
                        cookies=cookies_lan,
                        headers=csrf_lan,
                    )
                    self.assertEqual(r_lan.status_code, 200, r_lan.text)
                    u_lan = parse_qs(urlparse(r_lan.json()["link_uri"]).query)["u"][0]
                    self.assertEqual(u_lan, "http://192.168.50.10:8100")

                    r_reauth = web.post(
                        "/api/public/mobile-link/reauth",
                        json={
                            "identifier": "pilot_lan",
                            "password": "LanPassword_123",
                            "device_name": "Phone LAN",
                            "client_pub_x25519": cli_pub_lan,
                        },
                    )
                    self.assertEqual(r_reauth.status_code, 200, r_reauth.text)
                    reauth_lan = r_reauth.json()
                    unsealed_lan = unseal_gric_payload(
                        cli_priv_lan,
                        reauth_lan["sealed_envelope"],
                        expected_nonce=reauth_lan["nonce"],
                    )
                    self.assertEqual(unsealed_lan["server_base_url"], "http://192.168.50.10:8100")

            # 3) DESKTOP_EXTERNAL_URL + DESKTOP_LAN_ACCESS=true + PUBLIC_BASE_URL -> external_url wins
            cfg_ext = _make_config(
                Path(td) / "case_ext",
                PUBLIC_BASE_URL="http://localhost:8100",
                DESKTOP_LAN_ACCESS="true",
                DESKTOP_EXTERNAL_URL="https://home.example.ts.net/",
            )
            app_ext = create_app(cfg_ext, start_scheduler=False, clock=clock)
            priv_ext, _ = _seed_account(app_ext, username="pilot_ext", password="ExtPassword_123")
            cookies_ext, csrf_ext = _make_user_cookies_and_csrf(app_ext, "acc-ml-001", priv_ext)
            cli_priv_ext, cli_pub_ext = generate_ephemeral_keypair()
            with patch("server.desktop_win.detect_active_lan_ipv4", return_value="192.168.50.10") as mock_detect_ext:
                with TestClient(app_ext, base_url="http://localhost:8100") as web:
                    r_ext = web.post(
                        "/api/account/mobile-link/create",
                        json={"device_name": "Phone Ext"},
                        cookies=cookies_ext,
                        headers=csrf_ext,
                    )
                    self.assertEqual(r_ext.status_code, 200, r_ext.text)
                    u_ext = parse_qs(urlparse(r_ext.json()["link_uri"]).query)["u"][0]
                    self.assertEqual(u_ext, "https://home.example.ts.net")

                    r_reauth_ext = web.post(
                        "/api/public/mobile-link/reauth",
                        json={
                            "identifier": "pilot_ext",
                            "password": "ExtPassword_123",
                            "device_name": "Phone Ext",
                            "client_pub_x25519": cli_pub_ext,
                        },
                    )
                    self.assertEqual(r_reauth_ext.status_code, 200, r_reauth_ext.text)
                    reauth_ext = r_reauth_ext.json()
                    unsealed_ext = unseal_gric_payload(
                        cli_priv_ext,
                        reauth_ext["sealed_envelope"],
                        expected_nonce=reauth_ext["nonce"],
                    )
                    self.assertEqual(unsealed_ext["server_base_url"], "https://home.example.ts.net")
                mock_detect_ext.assert_not_called()


if __name__ == "__main__":
    unittest.main()
