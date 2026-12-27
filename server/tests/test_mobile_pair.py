# -*- coding: utf-8 -*-
"""手机端安全配对（QR SVG / 离线 CCPAIR1. / 在线 ccpair://v1）与智能 CCSEAL1. 提取离线测试。"""
from __future__ import annotations

import base64
from datetime import datetime, timedelta
import json
from pathlib import Path
import tempfile
import unittest
from urllib.parse import parse_qs, urlparse

from fastapi.testclient import TestClient

from server.config import SHANGHAI_TZ, ServerConfig, load_server_config
from server.main import create_app
from server.qr_svg import encode_qr_matrix, render_qr_data_uri, render_qr_svg
from server.routers import CSRF_COOKIE_NAME
from server.services.mobile_pair import (
    PAIR_OFFLINE_PREFIX,
    PAIR_ONLINE_TTL_SEC,
    MobilePairService,
    compute_online_proof,
    create_offline_pair_envelope,
    extract_offline_pair_token,
    unseal_offline_pair_envelope,
)
from src.lynkco import common
from src.lynkco.gric_seal import (
    extract_sealed_token,
    generate_ephemeral_keypair,
    seal_gric_payload,
    unseal_gric_payload,
)


class _FakeClock:
    def __init__(self, dt: datetime) -> None:
        self._dt = dt.astimezone(SHANGHAI_TZ)

    def __call__(self) -> datetime:
        return self._dt

    def advance(self, seconds: float) -> None:
        self._dt = self._dt + timedelta(seconds=float(seconds))


def _make_config(tmp_path: Path, **overrides: str) -> ServerConfig:
    env = {
        "RUN_MODE": "public",
        "SERVER_MASTER_KEY": (bytes([0x42]) * 32).hex(),
        "SERVER_ADMIN_TOKEN": "AdminToken_MobilePair_Test_Entropy_999",
        "SERVER_DATA_DIR": str(tmp_path / "data"),
        "MAX_ACCOUNTS": "5",
        "COOKIE_SECURE": "false",
        "PUBLIC_BASE_URL": "https://cc.example.test",
    }
    env.update(overrides)
    return load_server_config(env)


def _csrf_headers(client: TestClient) -> dict[str, str]:
    resp = client.get("/api/public/info")
    assert resp.status_code == 200
    token = client.cookies.get(CSRF_COOKIE_NAME, "")
    return {"X-CSRF-Token": token}


def _login_admin(client: TestClient, admin_token: str) -> dict[str, str]:
    headers = _csrf_headers(client)
    resp = client.post(
        "/api/admin/login",
        json={"token": admin_token},
        headers=headers,
    )
    assert resp.status_code == 200, resp.text
    return {"X-CSRF-Token": client.cookies.get(CSRF_COOKIE_NAME, headers["X-CSRF-Token"])}


class MobilePairAndQrTests(unittest.TestCase):
    def setUp(self) -> None:
        common.clear_registered_secrets()

    def tearDown(self) -> None:
        common.clear_registered_secrets()

    def test_qr_svg_versions_and_structure(self) -> None:
        for sample in (
            "hello",
            "ccpair://v1?u=https%3A%2F%2Fcc.example.test&id=0123456789abcdef&k=" + ("A" * 43),
            "CCPAIR1." + ("B" * 380),
        ):
            matrix = encode_qr_matrix(sample)
            size = len(matrix)
            self.assertEqual(size, len(matrix[0]))
            self.assertTrue(size >= 21 and (size - 17) % 4 == 0)
            # Check top-left finder outer border is dark
            for i in range(7):
                self.assertTrue(matrix[0][i])
                self.assertTrue(matrix[6][i])
            svg = render_qr_svg(sample)
            self.assertIn("<svg", svg)
            self.assertIn("<path ", svg)
            self.assertIn('fill="#000000"', svg)
            uri = render_qr_data_uri(sample)
            self.assertTrue(uri.startswith("data:image/svg+xml;base64,"))
            decoded = base64.b64decode(uri.split(",", 1)[1]).decode("utf-8")
            self.assertEqual(decoded, svg)

        with self.assertRaises(ValueError):
            encode_qr_matrix("")
        with self.assertRaises(ValueError):
            encode_qr_matrix("X" * 700)

    def test_extract_sealed_token_smart_parsing(self) -> None:
        priv, pub = generate_ephemeral_keypair()
        sealed = seal_gric_payload(
            pub,
            {"gricSecret": "MySmartGricSecret12345", "apkVersion": "4.3.3"},
            job_nonce="abcd1234ef56",
        )
        # Raw log line
        self.assertEqual(extract_sealed_token(f"INFO ok\nSEALED_ENVELOPE={sealed}\nDONE"), sealed)
        # JSON artifact
        json_text = json.dumps({"sealed_envelope": sealed, "job_nonce": "abcd1234ef56"})
        self.assertEqual(extract_sealed_token(json_text), sealed)
        # Unseal directly from messy log text
        data = unseal_gric_payload(priv, f"前缀噪声 SEALED_ENVELOPE={sealed} 后缀", expected_nonce="abcd1234ef56")
        self.assertEqual(data["gricSecret"], "MySmartGricSecret12345")

        with self.assertRaises(ValueError):
            extract_sealed_token("no envelope here")

    def test_offline_pair_envelope_roundtrip_and_tamper_guards(self) -> None:
        payload = {
            "gricSecret": "TEST_GRIC_SECRET_OFFLINE_1234",
            "lynkcoAppsecret": "TEST_LYNKCO_APPSECRET_5678",
            "nativeAppKey": "203900001",
            "nativeAppSecret": "TEST_NATIVE_SECRET_9999",
        }
        token, pin = create_offline_pair_envelope(payload, pin="135790", created_at_iso="2026-12-26T12:00:00+08:00")
        self.assertTrue(token.startswith(PAIR_OFFLINE_PREFIX))
        self.assertEqual(pin, "135790")
        self.assertNotIn("TEST_GRIC_SECRET_OFFLINE_1234", token)
        self.assertNotIn(pin, token)

        # Extract from noisy text
        self.assertEqual(extract_offline_pair_token(f"pair: {token}!"), token)

        unsealed = unseal_offline_pair_envelope(token, "135790")
        self.assertEqual(unsealed["gricSecret"], payload["gricSecret"])
        self.assertEqual(unsealed["nativeAppKey"], payload["nativeAppKey"])
        self.assertEqual(unsealed["nativeAppSecret"], payload["nativeAppSecret"])

        # Wrong PIN
        with self.assertRaises(ValueError):
            unseal_offline_pair_envelope(token, "000000")

        # Invalid PIN format
        with self.assertRaises(ValueError):
            unseal_offline_pair_envelope(token, "12345")

        # Tamper envelope JSON (alter ciphertext)
        raw_json = json.loads(base64.urlsafe_b64decode(token[len(PAIR_OFFLINE_PREFIX):] + "==").decode("utf-8"))
        ct_bytes = bytearray(base64.urlsafe_b64decode(raw_json["ct"] + "=="))
        ct_bytes[0] ^= 0xFF
        raw_json["ct"] = base64.urlsafe_b64encode(bytes(ct_bytes)).decode("ascii").rstrip("=")
        tampered = PAIR_OFFLINE_PREFIX + base64.urlsafe_b64encode(
            json.dumps(raw_json, separators=(",", ":")).encode("utf-8")
        ).decode("ascii").rstrip("=")
        with self.assertRaises(ValueError):
            unseal_offline_pair_envelope(tampered, "135790")

        # Invalid iteration count
        raw_json["iter"] = 1000
        bad_iter = PAIR_OFFLINE_PREFIX + base64.urlsafe_b64encode(
            json.dumps(raw_json, separators=(",", ":")).encode("utf-8")
        ).decode("ascii").rstrip("=")
        with self.assertRaises(ValueError):
            unseal_offline_pair_envelope(bad_iter, "135790")

    def test_online_and_offline_endpoints_end_to_end(self) -> None:
        clock = _FakeClock(datetime(2026, 12, 26, 19, 30, 0, tzinfo=SHANGHAI_TZ))
        with tempfile.TemporaryDirectory() as td:
            cfg = _make_config(Path(td))
            app = create_app(cfg, start_scheduler=False, clock=clock)
            with TestClient(app, base_url="https://cc.example.test") as client:
                # 1. Admin endpoint requires login
                csrf_hdr = _csrf_headers(client)
                unauth = client.post(
                    "/api/admin/mobile-pair/create",
                    json={"mode": "offline"},
                    headers=csrf_hdr,
                )
                self.assertEqual(unauth.status_code, 401)

                # 2. Save sample secrets via admin API
                admin_hdr = _login_admin(client, cfg.admin_token)
                save_resp = client.put(
                    "/api/admin/secrets/manual",
                    json={
                        "nativeAppKey": "203900008",
                        "nativeAppSecret": "MOCK_NATIVE_APP_SECRET_0008",
                        "gricSecret": "MOCK_GRIC_SECRET_FOR_PAIRING_88",
                    },
                    headers=admin_hdr,
                )
                self.assertEqual(save_resp.status_code, 200, save_resp.text)

                # 3. Offline create & roundtrip
                off_resp = client.post(
                    "/api/admin/mobile-pair/create",
                    json={"mode": "offline", "include_gric_secret": True, "include_app_secrets": True},
                    headers=admin_hdr,
                )
                self.assertEqual(off_resp.status_code, 200, off_resp.text)
                off_data = off_resp.json()
                self.assertTrue(off_data["ok"])
                self.assertEqual(off_data["mode"], "offline")
                self.assertRegex(off_data["pin"], r"^\d{6}$")
                self.assertTrue(off_data["qr_data_uri"].startswith("data:image/svg+xml;base64,"))
                self.assertNotIn("MOCK_GRIC_SECRET_FOR_PAIRING_88", json.dumps(off_data))
                self.assertNotIn(off_data["pin"], off_data["pair_token"])
                off_unsealed = unseal_offline_pair_envelope(off_data["pair_token"], off_data["pin"])
                self.assertEqual(off_unsealed["gricSecret"], "MOCK_GRIC_SECRET_FOR_PAIRING_88")
                self.assertEqual(off_unsealed["nativeAppKey"], "203900008")

                # 4. Online rejects http:// explicitly
                http_resp = client.post(
                    "/api/admin/mobile-pair/create",
                    json={"mode": "online", "server_base_url": "http://127.0.0.1:8100"},
                    headers=admin_hdr,
                )
                self.assertEqual(http_resp.status_code, 400)

                # 5. Online create (HTTPS) + CSRF-exempt native claim (no cookies/CSRF header)
                on_resp = client.post(
                    "/api/admin/mobile-pair/create",
                    json={"mode": "online", "include_gric_secret": True, "include_app_secrets": False},
                    headers=admin_hdr,
                )
                self.assertEqual(on_resp.status_code, 200, on_resp.text)
                on_data = on_resp.json()
                self.assertEqual(on_data["mode"], "online")
                self.assertEqual(on_data["expires_in_sec"], PAIR_ONLINE_TTL_SEC)
                parsed = urlparse(on_data["pair_uri"])
                self.assertEqual(parsed.scheme, "ccpair")
                self.assertEqual(parsed.netloc, "v1")
                qs = parse_qs(parsed.query)
                self.assertEqual(qs["u"][0], "https://cc.example.test")
                pid = qs["id"][0]
                psec = qs["k"][0]

                # Separate anonymous client without cookies/CSRF
                with TestClient(app, base_url="https://cc.example.test") as anon:
                    priv, pub = generate_ephemeral_keypair()
                    proof = compute_online_proof(psec, pid, pub)
                    claim = anon.post(
                        "/api/public/mobile-pair/claim",
                        json={"pair_id": pid, "client_pub_key": pub, "proof": proof},
                    )
                    self.assertEqual(claim.status_code, 200, claim.text)
                    claim_data = claim.json()
                    self.assertTrue(claim_data["ok"])
                    self.assertEqual(claim_data["included_keys"], ["gricSecret"])
                    unsealed = unseal_gric_payload(priv, claim_data["sealed_envelope"], expected_nonce=pid)
                    self.assertEqual(unsealed["gricSecret"], "MOCK_GRIC_SECRET_FOR_PAIRING_88")

                    # Single-use replay rejected with 404
                    replay = anon.post(
                        "/api/public/mobile-pair/claim",
                        json={"pair_id": pid, "client_pub_key": pub, "proof": proof},
                    )
                    self.assertEqual(replay.status_code, 404)

                # 6. Three wrong proofs destroy session
                on2 = client.post(
                    "/api/admin/mobile-pair/create",
                    json={"mode": "online", "include_gric_secret": True, "include_app_secrets": False},
                    headers=admin_hdr,
                ).json()
                qs2 = parse_qs(urlparse(on2["pair_uri"]).query)
                pid2, psec2 = qs2["id"][0], qs2["k"][0]
                priv2, pub2 = generate_ephemeral_keypair()
                good_proof2 = compute_online_proof(psec2, pid2, pub2)
                bad_proof = base64.urlsafe_b64encode(bytes([0x11]) * 32).decode("ascii").rstrip("=")
                with TestClient(app, base_url="https://cc.example.test") as anon:
                    for _ in range(3):
                        r = anon.post(
                            "/api/public/mobile-pair/claim",
                            json={"pair_id": pid2, "client_pub_key": pub2, "proof": bad_proof},
                        )
                        self.assertEqual(r.status_code, 403)
                    # Now even the valid proof fails because session was destroyed
                    r_after = anon.post(
                        "/api/public/mobile-pair/claim",
                        json={"pair_id": pid2, "client_pub_key": pub2, "proof": good_proof2},
                    )
                    self.assertEqual(r_after.status_code, 404)

                # 7. TTL expiration
                on3 = client.post(
                    "/api/admin/mobile-pair/create",
                    json={"mode": "online", "include_gric_secret": True, "include_app_secrets": False},
                    headers=admin_hdr,
                ).json()
                qs3 = parse_qs(urlparse(on3["pair_uri"]).query)
                pid3, psec3 = qs3["id"][0], qs3["k"][0]
                _, pub3 = generate_ephemeral_keypair()
                proof3 = compute_online_proof(psec3, pid3, pub3)
                clock.advance(PAIR_ONLINE_TTL_SEC + 1)
                with TestClient(app, base_url="https://cc.example.test") as anon:
                    r_exp = anon.post(
                        "/api/public/mobile-pair/claim",
                        json={"pair_id": pid3, "client_pub_key": pub3, "proof": proof3},
                    )
                    self.assertEqual(r_exp.status_code, 404)

                # 8. Admin HTML contains mobile-pair section
                admin_html = client.get("/admin").text
                self.assertIn("mobile-pair-section", admin_html)
                self.assertIn("btn-mobile-pair-offline", admin_html)
                self.assertIn("btn-mobile-pair-online", admin_html)


if __name__ == "__main__":
    unittest.main()
