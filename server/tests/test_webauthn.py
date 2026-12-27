# -*- coding: utf-8 -*-
"""系统级 WebAuthn Passkeys 离线单元测试（py_webauthn 全 Mock，零网络/零硬件）。"""
from __future__ import annotations

import base64
from datetime import datetime, timedelta
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from fastapi.testclient import TestClient

from server.config import SHANGHAI_TZ, ServerConfig, load_server_config
from server.crypto import (
    CryptoBox,
    generate_user_vault_keypair,
    seal_user_vault_data,
    wrap_user_vault_private_key,
)
from server.legal import LEGAL_VERSION
from server.main import create_app
from server.routers import (
    ADMIN_COOKIE_NAME,
    ADMIN_COOKIE_REMEMBER_TTL_SEC,
    CSRF_COOKIE_NAME,
    USER_COOKIE_NAME,
    USER_COOKIE_REMEMBER_TTL_SEC,
    USER_VAULT_COOKIE_NAME,
)
from server.services.errors import encrypt_account_credentials
from src.lynkco import common
from webauthn.authentication.verify_authentication_response import VerifiedAuthentication
from webauthn.helpers.exceptions import InvalidRegistrationResponse
from webauthn.helpers.structs import AuthenticatorAttachment, CredentialDeviceType
from webauthn.registration.verify_registration_response import VerifiedRegistration


class _FakeClock:
    def __init__(self, dt: datetime) -> None:
        self._dt = dt.astimezone(SHANGHAI_TZ)

    def __call__(self) -> datetime:
        return self._dt

    def advance(self, seconds: float) -> None:
        self._dt = self._dt + timedelta(seconds=float(seconds))


def _b64u(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _make_config(tmp_path: Path, **overrides: str) -> ServerConfig:
    env = {
        "RUN_MODE": "self_hosted",
        "SERVER_MASTER_KEY": (bytes([0x5A]) * 32).hex(),
        "SERVER_ADMIN_TOKEN": "AdminToken_WebAuthn_Test_Entropy_9876",
        "SERVER_DATA_DIR": str(tmp_path / "data"),
        "MAX_ACCOUNTS": "10",
        "COOKIE_SECURE": "false",
        "MANUAL_COOLDOWN_SEC": "180",
        "MANUAL_DAILY_LIMIT": "50",
        "REQUIRE_INVITE_CODE": "false",
        "PUBLIC_BASE_URL": "",
    }
    env.update(overrides)
    return load_server_config(env)


def _seed_user(
    app,
    *,
    account_id: str = "acc-wa-001",
    username: str = "passkey_user",
    password: str = "VaultPass_12345",
) -> tuple[bytes, str]:
    crypto: CryptoBox = app.state.crypto
    now_iso = app.state.clock().isoformat()
    priv_raw, pub_key = generate_user_vault_keypair()
    priv_enc = wrap_user_vault_private_key(priv_raw, password, account_id=account_id)
    snap_enc = seal_user_vault_data(
        pub_key,
        json.dumps({"vehicles": [{"vin": "L6T79H2S9PN999001"}]}, ensure_ascii=False),
        account_id=account_id,
        column="vehicle_snapshot_enc",
    )
    tok_enc, rt_enc, dev_enc = encrypt_account_credentials(
        crypto,
        account_id,
        token="MOCK_WA_TOKEN",
        refresh_token="MOCK_WA_RT",
        device_id="wa-dev-01",
    )
    with app.state.db.transaction() as conn:
        conn.execute(
            """
            INSERT INTO accounts (
                id, login_type, login_id_hash, lynkco_user_id_hash,
                mobile_verified, display_label, password_hash, token_version,
                token_enc, refresh_token_enc, device_id_enc,
                token_expire_at, refresh_expire_at, notify_config_enc,
                user_vault_pub_key, user_vault_priv_enc,
                vehicle_snapshot_enc, vehicle_snapshot_json,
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
                1, 5, 'early_morning', 45,
                'active', '', 0,
                ?, ?,
                ?, ?
            )
            """,
            (
                account_id,
                crypto.blind_index("user", username.lower()),
                crypto.blind_index("lynkco_uid", f"uid-{account_id}"),
                "PasskeyPilot",
                crypto.hash_password(password),
                tok_enc,
                rt_enc,
                dev_enc,
                int(app.state.clock().timestamp()) + 7200,
                int(app.state.clock().timestamp()) + 86400 * 30,
                pub_key,
                priv_enc,
                snap_enc,
                LEGAL_VERSION,
                now_iso,
                now_iso,
                now_iso,
            ),
        )
    return priv_raw, pub_key


def _make_csrf(client: TestClient) -> dict[str, str]:
    r = client.get("/api/public/info")
    assert r.status_code == 200, r.text
    csrf = client.cookies.get(CSRF_COOKIE_NAME) or ""
    assert csrf
    return {"X-CSRF-Token": csrf}


def _fake_verified_reg(cred_id: bytes, pub_key: bytes, sign_count: int = 0) -> VerifiedRegistration:
    return VerifiedRegistration(
        credential_id=cred_id,
        credential_public_key=pub_key,
        sign_count=sign_count,
        aaguid="00000000-0000-0000-0000-000000000000",
        fmt="none",
        credential_type="public-key",
        user_verified=True,
        attestation_object=b"mock-att",
        credential_device_type=CredentialDeviceType.MULTI_DEVICE,
        credential_backed_up=True,
    )


def _fake_verified_auth(cred_id: bytes, new_sign_count: int) -> VerifiedAuthentication:
    return VerifiedAuthentication(
        credential_id=cred_id,
        new_sign_count=new_sign_count,
        credential_device_type=CredentialDeviceType.MULTI_DEVICE,
        credential_backed_up=True,
        user_verified=True,
    )


class WebAuthnTests(unittest.TestCase):
    def setUp(self) -> None:
        common.clear_registered_secrets()

    def tearDown(self) -> None:
        common.clear_registered_secrets()

    def test_admin_passkey_register_list_login_and_delete(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 21, 0, 0, tzinfo=SHANGHAI_TZ))
        cred_id = b"admin-cred-id-0001"
        cred_pub = b"admin-cose-pubkey-bytes-0001"
        cred_id_b64 = _b64u(cred_id)
        origin = "https://cc.example.com"
        reg_calls: list[dict] = []
        auth_calls: list[dict] = []

        def fake_verify_reg(**kwargs):
            reg_calls.append(kwargs)
            if kwargs["expected_origin"] != origin:
                raise InvalidRegistrationResponse("origin mismatch")
            return _fake_verified_reg(cred_id, cred_pub, sign_count=1)

        def fake_verify_auth(**kwargs):
            auth_calls.append(kwargs)
            assert kwargs["expected_origin"] == origin
            assert kwargs["expected_rp_id"] == "cc.example.com"
            assert kwargs["credential_public_key"] == cred_pub
            return _fake_verified_auth(cred_id, new_sign_count=int(kwargs["credential_current_sign_count"]) + 1)

        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td), PUBLIC_BASE_URL=origin)
            app = create_app(cfg, start_scheduler=False, clock=clock)
            app.state.webauthn_svc._verify_registration_fn = fake_verify_reg
            app.state.webauthn_svc._verify_authentication_fn = fake_verify_auth

            with TestClient(app, base_url=origin) as client:
                csrf_hdr = _make_csrf(client)
                # 1. Admin login with token
                r_adm = client.post(
                    "/api/admin/login",
                    json={"token": cfg.admin_token, "remember_me": False},
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_adm.status_code, 200, r_adm.text)

                # 2. Register options
                r_opt = client.post(
                    "/api/admin/webauthn/register/options",
                    json={"label": "Windows Hello"},
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_opt.status_code, 200, r_opt.text)
                opt_body = r_opt.json()
                self.assertIn("challenge_id", opt_body)
                self.assertEqual(opt_body["options"]["rp"]["id"], "cc.example.com")
                self.assertEqual(
                    opt_body["options"]["authenticatorSelection"]["userVerification"],
                    "required",
                )

                # 3. Verify registration with CSRF required (missing CSRF must fail 403)
                r_no_csrf = client.post(
                    "/api/admin/webauthn/register/verify",
                    json={
                        "challenge_id": opt_body["challenge_id"],
                        "label": "Windows Hello",
                        "credential": {
                            "id": cred_id_b64,
                            "rawId": cred_id_b64,
                            "type": "public-key",
                            "response": {"transports": ["internal"]},
                        },
                    },
                    headers={"Origin": origin},
                )
                self.assertEqual(r_no_csrf.status_code, 403, r_no_csrf.text)
                self.assertEqual(r_no_csrf.json()["code"], "csrf_invalid")

                # 4. Verify registration succeeds
                r_reg = client.post(
                    "/api/admin/webauthn/register/verify",
                    json={
                        "challenge_id": opt_body["challenge_id"],
                        "label": "Windows Hello",
                        "credential": {
                            "id": cred_id_b64,
                            "rawId": cred_id_b64,
                            "type": "public-key",
                            "response": {"transports": ["internal"]},
                        },
                    },
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_reg.status_code, 200, r_reg.text)
                cred_row_id = r_reg.json()["credential"]["id"]
                self.assertNotIn("public_key_b64", r_reg.json()["credential"])

                # 5. Challenge single-use replay rejected
                r_replay = client.post(
                    "/api/admin/webauthn/register/verify",
                    json={
                        "challenge_id": opt_body["challenge_id"],
                        "label": "Replay",
                        "credential": {"id": cred_id_b64, "rawId": cred_id_b64, "type": "public-key"},
                    },
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_replay.status_code, 400, r_replay.text)
                self.assertEqual(r_replay.json()["code"], "webauthn_challenge_invalid")

                # 6. Wrong origin rejected (CSRF blocks cross-origin with 403, service rejects mismatched origin with 400)
                r_opt2 = client.post(
                    "/api/admin/webauthn/register/options",
                    json={"label": "BadOrigin"},
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_opt2.status_code, 200, r_opt2.text)
                r_bad_origin = client.post(
                    "/api/admin/webauthn/register/verify",
                    json={
                        "challenge_id": r_opt2.json()["challenge_id"],
                        "label": "BadOrigin",
                        "credential": {"id": cred_id_b64, "rawId": cred_id_b64, "type": "public-key"},
                    },
                    headers={**csrf_hdr, "Origin": "https://evil.example.com"},
                )
                self.assertIn(r_bad_origin.status_code, (400, 403))
                # Also verify WebAuthnService directly rejects mismatched origin
                with self.assertRaises(Exception) as ctx:
                    app.state.webauthn_svc.verify_registration(
                        challenge_id=r_opt2.json()["challenge_id"],
                        role="admin",
                        account_id="admin",
                        credential={"id": cred_id_b64, "rawId": cred_id_b64, "type": "public-key"},
                        label="BadOrigin",
                        rp_id="evil.example.com",
                        origin="https://evil.example.com",
                    )
                self.assertEqual(getattr(ctx.exception, "code", None), "webauthn_origin_mismatch")

                # 7. List credentials (no public key leaked)
                r_list = client.get("/api/admin/webauthn/credentials")
                self.assertEqual(r_list.status_code, 200, r_list.text)
                creds = r_list.json()["credentials"]
                self.assertEqual(len(creds), 1)
                self.assertEqual(creds[0]["id"], cred_row_id)
                self.assertEqual(creds[0]["label"], "Windows Hello")
                self.assertNotIn("public_key_b64", creds[0])

                # 8. Logout admin, then login via Passkey (30-day session cookie)
                r_out = client.post("/api/admin/logout", headers={**csrf_hdr, "Origin": origin})
                self.assertEqual(r_out.status_code, 200)

                r_lopt = client.post(
                    "/api/admin/webauthn/login/options",
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_lopt.status_code, 200, r_lopt.text)
                login_opt = r_lopt.json()
                self.assertEqual(len(login_opt["options"]["allowCredentials"]), 1)

                r_lver = client.post(
                    "/api/admin/webauthn/login/verify",
                    json={
                        "challenge_id": login_opt["challenge_id"],
                        "remember_me": True,
                        "credential": {
                            "id": cred_id_b64,
                            "rawId": cred_id_b64,
                            "type": "public-key",
                            "response": {},
                        },
                    },
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_lver.status_code, 200, r_lver.text)
                self.assertEqual(r_lver.json()["session_ttl_sec"], ADMIN_COOKIE_REMEMBER_TTL_SEC)
                self.assertTrue(client.cookies.get(ADMIN_COOKIE_NAME))
                set_cookie_hdr = r_lver.headers.get("set-cookie", "")
                self.assertIn(f"Max-Age={ADMIN_COOKIE_REMEMBER_TTL_SEC}", set_cookie_hdr)

                # Replay login challenge rejected
                r_lreplay = client.post(
                    "/api/admin/webauthn/login/verify",
                    json={
                        "challenge_id": login_opt["challenge_id"],
                        "credential": {"id": cred_id_b64, "rawId": cred_id_b64, "type": "public-key"},
                    },
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_lreplay.status_code, 400, r_lreplay.text)

                # Sign count updated
                r_list2 = client.get("/api/admin/webauthn/credentials")
                self.assertEqual(r_list2.json()["credentials"][0]["sign_count"], 2)
                self.assertIsNotNone(r_list2.json()["credentials"][0]["last_used_at"])

                # 9. Delete credential
                r_del = client.delete(
                    f"/api/admin/webauthn/credentials/{cred_row_id}",
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_del.status_code, 200, r_del.text)
                r_list3 = client.get("/api/admin/webauthn/credentials")
                self.assertEqual(r_list3.json()["credentials"], [])

                self.assertEqual(len(reg_calls), 1)
                self.assertEqual(len(auth_calls), 1)
                self.assertTrue(reg_calls[0]["require_user_verification"])
                self.assertTrue(auth_calls[0]["require_user_verification"])
                self.assertEqual(login_opt["options"]["userVerification"], "required")

    def test_user_passkey_login_does_not_unlock_vault(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 21, 30, 0, tzinfo=SHANGHAI_TZ))
        cred_id = b"user-cred-id-0001"
        cred_pub = b"user-cose-pubkey-bytes-0001"
        cred_id_b64 = _b64u(cred_id)
        origin = "http://localhost:8100"

        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td))
            app = create_app(cfg, start_scheduler=False, clock=clock)
            _seed_user(app, account_id="acc-wa-001", username="passkey_user", password="VaultPass_12345")
            app.state.webauthn_svc._verify_registration_fn = lambda **_: _fake_verified_reg(cred_id, cred_pub, 0)
            app.state.webauthn_svc._verify_authentication_fn = lambda **kw: _fake_verified_auth(
                cred_id, int(kw["credential_current_sign_count"]) + 1
            )

            with TestClient(app, base_url=origin) as client:
                csrf_hdr = _make_csrf(client)
                # Login with password to register passkey
                r_login = client.post(
                    "/api/auth/login",
                    json={"identifier": "passkey_user", "password": "VaultPass_12345", "remember_me": True},
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_login.status_code, 200, r_login.text)
                self.assertTrue(client.cookies.get(USER_VAULT_COOKIE_NAME))

                r_ropt = client.post(
                    "/api/account/webauthn/register/options",
                    json={"label": "Mac Touch ID"},
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_ropt.status_code, 200, r_ropt.text)
                self.assertEqual(r_ropt.json()["options"]["rp"]["id"], "localhost")

                r_rver = client.post(
                    "/api/account/webauthn/register/verify",
                    json={
                        "challenge_id": r_ropt.json()["challenge_id"],
                        "label": "Mac Touch ID",
                        "credential": {
                            "id": cred_id_b64,
                            "rawId": cred_id_b64,
                            "type": "public-key",
                            "response": {"transports": ["internal", "hybrid"]},
                        },
                    },
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_rver.status_code, 200, r_rver.text)

                # Logout (clears both session and vault cookies)
                r_out = client.post("/api/auth/logout", headers={**csrf_hdr, "Origin": origin})
                self.assertEqual(r_out.status_code, 200)
                self.assertFalse(client.cookies.get(USER_COOKIE_NAME))
                self.assertFalse(client.cookies.get(USER_VAULT_COOKIE_NAME))

                # Login via Passkey (remember_me=True -> 30 days, NO vault cookie!)
                r_lopt = client.post(
                    "/api/auth/webauthn/login/options",
                    json={"identifier": "passkey_user"},
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_lopt.status_code, 200, r_lopt.text)
                self.assertEqual(r_lopt.json()["options"]["userVerification"], "required")
                # Non-enumerating: allowCredentials omitted/empty identically for existing vs missing user
                self.assertEqual(r_lopt.json()["options"].get("allowCredentials", []), [])

                r_lopt_missing = client.post(
                    "/api/auth/webauthn/login/options",
                    json={"identifier": "no_such_user_xyz"},
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_lopt_missing.status_code, 200, r_lopt_missing.text)
                self.assertEqual(
                    r_lopt_missing.json()["options"].get("allowCredentials", []),
                    r_lopt.json()["options"].get("allowCredentials", []),
                )
                # Challenge created for nonexistent identifier MUST reject another user's Passkey
                r_lver_cross = client.post(
                    "/api/auth/webauthn/login/verify",
                    json={
                        "challenge_id": r_lopt_missing.json()["challenge_id"],
                        "remember_me": True,
                        "credential": {"id": cred_id_b64, "rawId": cred_id_b64, "type": "public-key"},
                    },
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_lver_cross.status_code, 401, r_lver_cross.text)
                self.assertEqual(r_lver_cross.json()["code"], "webauthn_credential_not_found")

                r_lver = client.post(
                    "/api/auth/webauthn/login/verify",
                    json={
                        "challenge_id": r_lopt.json()["challenge_id"],
                        "remember_me": True,
                        "credential": {"id": cred_id_b64, "rawId": cred_id_b64, "type": "public-key"},
                    },
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_lver.status_code, 200, r_lver.text)
                body = r_lver.json()
                self.assertEqual(body["session_ttl_sec"], USER_COOKIE_REMEMBER_TTL_SEC)
                self.assertFalse(body["vault_unlocked"])
                self.assertTrue(body["vault_locked"])
                self.assertTrue(client.cookies.get(USER_COOKIE_NAME))
                self.assertFalse(client.cookies.get(USER_VAULT_COOKIE_NAME))
                set_cookie_all = r_lver.headers.get("set-cookie", "")
                self.assertNotIn(f"{USER_VAULT_COOKIE_NAME}=ey", set_cookie_all)

                # /api/account/me confirms vault_locked=True
                r_me = client.get("/api/account/me")
                self.assertEqual(r_me.status_code, 200, r_me.text)
                self.assertTrue(r_me.json()["vault_locked"])

                # hard_delete_account wipes webauthn_credentials rows
                self.assertTrue(app.state.db.hard_delete_account("acc-wa-001"))
                with app.state.db.connect() as conn:
                    cnt = conn.execute(
                        "SELECT COUNT(*) AS c FROM webauthn_credentials WHERE role = 'user' AND account_id = ?",
                        ("acc-wa-001",),
                    ).fetchone()["c"]
                self.assertEqual(int(cnt), 0)

    def test_insecure_ip_origin_rejected_for_passkey(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 22, 0, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td))
            app = create_app(cfg, start_scheduler=False, clock=clock)

            for bad_origin in (
                "http://192.168.1.50:8100",
                "http://127.0.0.1:8100",
                "https://192.168.1.50:8100",
                "https://[::1]:8100",
            ):
                with TestClient(app, base_url=bad_origin) as client:
                    csrf_hdr = _make_csrf(client)
                    r = client.post(
                        "/api/auth/webauthn/login/options",
                        headers={**csrf_hdr, "Origin": bad_origin},
                    )
                    self.assertEqual(r.status_code, 400, f"{bad_origin}: {r.text}")
                    self.assertEqual(r.json()["code"], "webauthn_insecure_origin")

                    r_adm = client.post(
                        "/api/admin/webauthn/login/options",
                        headers={**csrf_hdr, "Origin": bad_origin},
                    )
                    self.assertEqual(r_adm.status_code, 400, f"{bad_origin}: {r_adm.text}")
                    self.assertEqual(r_adm.json()["code"], "webauthn_insecure_origin")

            for good_origin, expected_rp in (
                ("http://localhost:8100", "localhost"),
                ("https://cc.example.com", "cc.example.com"),
            ):
                with TestClient(app, base_url=good_origin) as client:
                    csrf_hdr = _make_csrf(client)
                    r = client.post(
                        "/api/auth/webauthn/login/options",
                        headers={**csrf_hdr, "Origin": good_origin},
                    )
                    self.assertEqual(r.status_code, 200, f"{good_origin}: {r.text}")
                    self.assertEqual(r.json()["options"]["rpId"], expected_rp)

    def test_login_endpoints_rate_limited_20_per_60s(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 22, 30, 0, tzinfo=SHANGHAI_TZ))
        origin = "https://cc.example.com"
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td), PUBLIC_BASE_URL=origin)
            app = create_app(cfg, start_scheduler=False, clock=clock)
            with TestClient(app, base_url=origin) as client:
                csrf_hdr = _make_csrf(client)
                for i in range(20):
                    r = client.post(
                        "/api/auth/webauthn/login/options",
                        headers={**csrf_hdr, "Origin": origin},
                    )
                    self.assertEqual(r.status_code, 200, f"attempt {i}: {r.text}")
                r_21 = client.post(
                    "/api/auth/webauthn/login/options",
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_21.status_code, 429, r_21.text)
                self.assertEqual(r_21.json()["code"], "rate_limited")

                # Advance past 60s window -> allowed again
                clock.advance(61)
                r_after = client.post(
                    "/api/auth/webauthn/login/options",
                    headers={**csrf_hdr, "Origin": origin},
                )
                self.assertEqual(r_after.status_code, 200, r_after.text)

    def test_verify_registration_enforces_max_credentials_limit_atomically(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 22, 45, 0, tzinfo=SHANGHAI_TZ))
        origin = "https://cc.example.com"
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td), PUBLIC_BASE_URL=origin)
            app = create_app(cfg, start_scheduler=False, clock=clock)
            svc = app.state.webauthn_svc
            svc.max_credentials_per_owner = 2

            counter = {"n": 0}

            def fake_verify_reg(**kwargs):
                self.assertTrue(kwargs["require_user_verification"])
                counter["n"] += 1
                idx = counter["n"]
                return _fake_verified_reg(
                    f"toctou-cred-{idx}".encode("ascii"),
                    f"toctou-pub-{idx}".encode("ascii"),
                    0,
                )

            svc._verify_registration_fn = fake_verify_reg

            # Simulate 3 concurrent begin_registration calls while count is still 0
            c1 = svc.begin_registration(
                role="admin",
                account_id="admin",
                user_name="admin",
                user_display_name="Admin",
                rp_id="cc.example.com",
                origin=origin,
            )
            c2 = svc.begin_registration(
                role="admin",
                account_id="admin",
                user_name="admin",
                user_display_name="Admin",
                rp_id="cc.example.com",
                origin=origin,
            )
            c3 = svc.begin_registration(
                role="admin",
                account_id="admin",
                user_name="admin",
                user_display_name="Admin",
                rp_id="cc.example.com",
                origin=origin,
            )
            svc.verify_registration(
                challenge_id=c1["challenge_id"],
                role="admin",
                account_id="admin",
                credential={"id": "a", "rawId": "a", "type": "public-key"},
                label="K1",
                rp_id="cc.example.com",
                origin=origin,
            )
            svc.verify_registration(
                challenge_id=c2["challenge_id"],
                role="admin",
                account_id="admin",
                credential={"id": "b", "rawId": "b", "type": "public-key"},
                label="K2",
                rp_id="cc.example.com",
                origin=origin,
            )
            with self.assertRaises(Exception) as ctx:
                svc.verify_registration(
                    challenge_id=c3["challenge_id"],
                    role="admin",
                    account_id="admin",
                    credential={"id": "c", "rawId": "c", "type": "public-key"},
                    label="K3",
                    rp_id="cc.example.com",
                    origin=origin,
                )
            self.assertEqual(getattr(ctx.exception, "code", None), "webauthn_limit_reached")
            self.assertEqual(len(svc.list_credentials(role="admin", account_id="admin")), 2)

    def test_pure_bearer_rejected_on_account_webauthn_endpoints(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 23, 0, 0, tzinfo=SHANGHAI_TZ))
        origin = "https://cc.example.com"
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td), PUBLIC_BASE_URL=origin)
            app = create_app(cfg, start_scheduler=False, clock=clock)
            priv_raw, _ = _seed_user(app, account_id="acc-wa-bearer", username="bearer_user")
            _, dev_token, _, _ = app.state.mobile_link_svc._issue_device_credentials(
                account_id="acc-wa-bearer",
                token_version=1,
                vault_priv_raw=priv_raw,
                device_name="MobileProbe",
                client_ip="127.0.0.1",
            )
            bearer_hdr = {"Authorization": f"Bearer {dev_token}", "Origin": origin}
            with TestClient(app, base_url=origin) as mobile:
                checks = [
                    mobile.post("/api/account/webauthn/register/options", json={"label": "Nope"}, headers=bearer_hdr),
                    mobile.post(
                        "/api/account/webauthn/register/verify",
                        json={
                            "challenge_id": "ch-dummy",
                            "label": "Nope",
                            "credential": {"id": "a", "rawId": "a", "type": "public-key"},
                        },
                        headers=bearer_hdr,
                    ),
                    mobile.get("/api/account/webauthn/credentials", headers=bearer_hdr),
                    mobile.delete("/api/account/webauthn/credentials/cred-dummy-1", headers=bearer_hdr),
                ]
                for resp in checks:
                    self.assertEqual(resp.status_code, 403, resp.text)
                    self.assertEqual(resp.json()["code"], "browser_session_required")


if __name__ == "__main__":
    unittest.main()
