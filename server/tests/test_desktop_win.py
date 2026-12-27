# -*- coding: utf-8 -*-
"""Windows 桌面版封装模块（server/desktop_win.py）、图标生成与 PyInstaller 路径兼容性离线单测。"""
from __future__ import annotations

import base64
import os
from pathlib import Path
import socket
import sys
import tempfile
import threading
import unittest
from unittest.mock import MagicMock, patch

from fastapi.testclient import TestClient

from server import desktop_win, main as server_main
from server.config import load_server_config
from src.lynkco import common


class _FakeRegKey:
    def __init__(self, store: dict[str, str]) -> None:
        self._store = store

    def __enter__(self) -> "_FakeRegKey":
        return self

    def __exit__(self, *_: object) -> None:
        return None


class _FakeWinReg:
    HKEY_CURRENT_USER = object()
    KEY_READ = 1
    REG_SZ = 1

    def __init__(self) -> None:
        self.values: dict[str, str] = {}

    def OpenKey(self, _hive, _path, _reserved, _access):
        return _FakeRegKey(self.values)

    def CreateKey(self, _hive, _path):
        return _FakeRegKey(self.values)

    def QueryValueEx(self, _key, name: str):
        if name not in self.values:
            raise FileNotFoundError(name)
        return self.values[name], self.REG_SZ

    def SetValueEx(self, _key, name: str, _reserved, _type, value: str):
        self.values[name] = value

    def DeleteValue(self, _key, name: str):
        if name not in self.values:
            raise FileNotFoundError(name)
        del self.values[name]


class TestDesktopWin(unittest.TestCase):
    def setUp(self) -> None:
        common.clear_registered_secrets()
        self._tmpdir = tempfile.TemporaryDirectory()
        self.tmp_path = Path(self._tmpdir.name)

    def tearDown(self) -> None:
        common.clear_registered_secrets()
        self._tmpdir.cleanup()

    def test_resolve_base_dir_priority_and_fallback(self) -> None:
        cli_dir = self.tmp_path / "custom_data"
        self.assertEqual(desktop_win.resolve_base_dir(cli_dir), cli_dir.resolve())

        frozen_dir = self.tmp_path / "portable"
        frozen_dir.mkdir(parents=True, exist_ok=True)
        resolved = desktop_win.resolve_base_dir(
            is_frozen=True,
            executable_path=frozen_dir / "CloudCheck.exe",
            local_app_data=str(self.tmp_path / "localappdata"),
        )
        self.assertEqual(resolved, frozen_dir.resolve())

        with patch.object(desktop_win, "_is_dir_writable", return_value=False):
            local_root = self.tmp_path / "localappdata"
            fallback = desktop_win.resolve_base_dir(
                is_frozen=True,
                executable_path=r"C:\Program Files\CloudCheck\CloudCheck.exe",
                local_app_data=str(local_root),
            )
            self.assertEqual(fallback, local_root / "CloudCheck")

    def test_ensure_env_file_generates_strong_keys_and_never_overwrites(self) -> None:
        base_dir = self.tmp_path / "inst"
        env1 = desktop_win.ensure_env_file(base_dir, port=8123, lan_access=False)
        env_path = base_dir / ".env.server"
        self.assertTrue(env_path.is_file())
        self.assertEqual(env1["RUN_MODE"], "self_hosted")
        self.assertEqual(env1["COOKIE_SECURE"], "false")
        self.assertEqual(env1["REQUIRE_INVITE_CODE"], "false")
        self.assertEqual(env1["DESKTOP_PORT"], "8123")
        self.assertEqual(env1["DESKTOP_LAN_ACCESS"], "false")
        self.assertEqual(env1["DESKTOP_START_SILENT"], "false")
        self.assertEqual(env1["DESKTOP_MINIMIZE_TO_TRAY"], "true")
        self.assertEqual(env1["DESKTOP_AUTO_CHECK_UPDATE"], "true")
        self.assertEqual(len(base64.b64decode(env1["SERVER_MASTER_KEY"])), 32)
        self.assertGreaterEqual(len(env1["SERVER_ADMIN_TOKEN"]), 48)

        # 第二次调用绝不覆盖既有密钥
        env2 = desktop_win.ensure_env_file(base_dir, port=9999, lan_access=True)
        self.assertEqual(env2["SERVER_MASTER_KEY"], env1["SERVER_MASTER_KEY"])
        self.assertEqual(env2["SERVER_ADMIN_TOKEN"], env1["SERVER_ADMIN_TOKEN"])
        self.assertEqual(env2["DESKTOP_PORT"], "8123")

        # update_env_keys 仅更新目标字段并保留密钥与注释
        updated = desktop_win.update_env_keys(env_path, {"DESKTOP_LAN_ACCESS": "true"})
        self.assertEqual(updated["DESKTOP_LAN_ACCESS"], "true")
        self.assertEqual(updated["SERVER_MASTER_KEY"], env1["SERVER_MASTER_KEY"])
        self.assertIn("自动生成", env_path.read_text(encoding="utf-8"))

    def test_find_available_port_fallback(self) -> None:
        busy = {8100, 8101, 8102}
        chosen = desktop_win.find_available_port(
            8100,
            checker=lambda port, _host: port not in busy,
        )
        self.assertEqual(chosen, 8103)
        with self.assertRaises(RuntimeError):
            desktop_win.find_available_port(8100, max_span=1, checker=lambda _p, _h: False)

    def test_autostart_registry_helpers(self) -> None:
        fake_reg = _FakeWinReg()
        self.assertFalse(desktop_win.get_autostart_enabled(winreg_mod=fake_reg))
        self.assertTrue(
            desktop_win.set_autostart_enabled(
                True,
                exe_path=self.tmp_path / "CloudCheck.exe",
                winreg_mod=fake_reg,
            )
        )
        self.assertTrue(desktop_win.get_autostart_enabled(winreg_mod=fake_reg))
        stored = fake_reg.values[desktop_win.AUTOSTART_VALUE_NAME]
        self.assertIn("--silent", stored)
        self.assertIn("CloudCheck.exe", stored)

        self.assertFalse(desktop_win.set_autostart_enabled(False, winreg_mod=fake_reg))
        self.assertFalse(desktop_win.get_autostart_enabled(winreg_mod=fake_reg))

    def test_mutex_name_isolated_per_directory_and_running_url(self) -> None:
        m1 = desktop_win.compute_mutex_name(self.tmp_path / "dir_a")
        m2 = desktop_win.compute_mutex_name(self.tmp_path / "dir_b")
        self.assertTrue(m1.startswith("Local\\CloudCheckDesktop_"))
        self.assertNotEqual(m1, m2)

        marker = self.tmp_path / "dir_a" / "data" / desktop_win.URL_MARKER_NAME
        marker.parent.mkdir(parents=True, exist_ok=True)
        marker.write_text("http://127.0.0.1:8123/", encoding="utf-8")
        self.assertEqual(desktop_win.read_running_url(self.tmp_path / "dir_a"), "http://127.0.0.1:8123/")

    def test_resolve_static_dir_meipass_support(self) -> None:
        bundle_root = self.tmp_path / "meipass"
        bundled_static = bundle_root / "server" / "static"
        bundled_static.mkdir(parents=True, exist_ok=True)
        with patch.object(sys, "_MEIPASS", str(bundle_root), create=True):
            self.assertEqual(server_main._resolve_static_dir(), bundled_static)
        # 无 _MEIPASS 时回退源码静态目录
        self.assertTrue(server_main._resolve_static_dir().is_dir())

    def test_version_flag_and_icon_generator(self) -> None:
        from server.version import DESKTOP_VERSION as VER_DESKTOP

        self.assertEqual(desktop_win.DESKTOP_VERSION, VER_DESKTOP)
        with patch("builtins.print") as mock_print:
            rc = desktop_win.main(["--version"])
        self.assertEqual(rc, 0)
        mock_print.assert_called_once_with(f"CloudCheck Desktop {desktop_win.DESKTOP_VERSION}")

        try:
            import PIL  # noqa: F401
        except ImportError:
            self.skipTest("Pillow 未安装在纯服务端虚拟环境中（桌面打包环境与 CI 会完整覆盖）")

        from scripts.windows.generate_icon import generate_icons

        out_dir = self.tmp_path / "icons"
        ico_path, png_path = generate_icons(out_dir)
        self.assertTrue(ico_path.is_file())
        self.assertGreater(ico_path.stat().st_size, 5000)
        self.assertTrue(png_path.is_file())
        self.assertGreater(png_path.stat().st_size, 5000)

    def test_copy_to_clipboard_non_windows_safe(self) -> None:
        with patch.object(desktop_win.os, "name", "posix"):
            self.assertFalse(desktop_win.copy_to_clipboard("abc"))

    def test_embedded_controller_lan_toggle_persists_env(self) -> None:
        base_dir = self.tmp_path / "ctrl"
        env_map = desktop_win.ensure_env_file(base_dir, port=8100, lan_access=False)
        ctrl = desktop_win.EmbeddedServerController(base_dir, env_map, port=8100, lan_enabled=False)
        with patch.object(ctrl, "stop") as mock_stop, patch.object(ctrl, "start") as mock_start:
            enabled = ctrl.toggle_lan_access()
        self.assertTrue(enabled)
        self.assertEqual(ctrl.bind_host, "0.0.0.0")
        self.assertEqual(ctrl.env_map["DESKTOP_LAN_ACCESS"], "true")
        mock_stop.assert_called_once()
        mock_start.assert_called_once()

        self.assertTrue(ctrl.toggle_start_silent())
        self.assertEqual(ctrl.env_map["DESKTOP_START_SILENT"], "true")
        self.assertFalse(ctrl.toggle_minimize_to_tray())
        self.assertEqual(ctrl.env_map["DESKTOP_MINIMIZE_TO_TRAY"], "false")

    def test_cli_flags_silent_alias_and_browser(self) -> None:
        parser = desktop_win.build_arg_parser()
        a1 = parser.parse_args(["--silent"])
        a2 = parser.parse_args(["--minimized"])
        a3 = parser.parse_args(["--browser", "--check-runtime"])
        self.assertTrue(a1.silent)
        self.assertTrue(a2.silent)
        self.assertTrue(a3.browser)
        self.assertTrue(a3.check_runtime)

    def test_wake_event_isolation_and_roundtrip(self) -> None:
        e1 = desktop_win.compute_wake_event_name(self.tmp_path / "dir_a")
        e2 = desktop_win.compute_wake_event_name(self.tmp_path / "dir_b")
        self.assertTrue(e1.startswith("Local\\CloudCheckDesktopWake_"))
        self.assertNotEqual(e1, e2)
        if os.name != "nt":
            self.skipTest("Win32 WakeEventListener requires Windows")

        woke = threading.Event()
        listener = desktop_win.WakeEventListener(self.tmp_path / "dir_a", on_wake=woke.set)
        listener.start()
        try:
            self.assertTrue(desktop_win.signal_existing_instance(self.tmp_path / "dir_a"))
            self.assertTrue(woke.wait(timeout=3.0))
        finally:
            listener.stop()

    def test_window_closing_handler_minimizes_or_exits(self) -> None:
        fake_win = MagicMock()
        notified: list[str] = []
        state = {"exiting": False, "minimize_to_tray": True, "notified_minimized": False}
        handler = desktop_win.create_window_closing_handler(
            fake_win,
            state,
            notify_fn=notified.append,
            hide_async=False,
        )
        # 第一次点击 X：拦截关闭、隐藏窗口、弹出一次提示
        self.assertFalse(handler())
        fake_win.hide.assert_called_once()
        self.assertEqual(len(notified), 1)
        # 第二次点击 X：仍拦截但不重复打扰通知
        self.assertFalse(handler())
        self.assertEqual(len(notified), 1)
        # 关闭 minimize_to_tray 或正在退出时放行销毁
        state["minimize_to_tray"] = False
        self.assertTrue(handler())
        state["minimize_to_tray"] = True
        state["exiting"] = True
        self.assertTrue(handler())

    def test_run_desktop_window_falls_back_when_webview_missing(self) -> None:
        base_dir = self.tmp_path / "fb"
        env_map = desktop_win.ensure_env_file(base_dir, port=8100, lan_access=False)
        ctrl = desktop_win.EmbeddedServerController(base_dir, env_map, port=8100, lan_enabled=False)
        with patch.dict(sys.modules, {"webview": None}), patch.object(
            desktop_win, "run_tray", return_value=0
        ) as mock_tray:
            rc = desktop_win.run_desktop_window(ctrl, start_silent=True)
        self.assertEqual(rc, 0)
        mock_tray.assert_called_once_with(ctrl, open_browser=False)

    def test_check_runtime_flag_when_full_deps_installed(self) -> None:
        try:
            import PIL  # noqa: F401
            import pystray  # noqa: F401
            import webview  # noqa: F401
        except ImportError:
            self.skipTest("桌面完整依赖未安装在当前纯服务端虚拟环境中（.venv-winbuild 与 CI 会完整覆盖）")
        with patch("builtins.print") as mock_print:
            rc = desktop_win.main(["--check-runtime"])
        self.assertEqual(rc, 0)
        mock_print.assert_called_once_with("RUNTIME_OK")

    def test_ensure_env_file_defaults_to_localhost_and_preserves_existing_127_0_0_1(self) -> None:
        fresh_dir = self.tmp_path / "fresh_localhost"
        env_fresh = desktop_win.ensure_env_file(fresh_dir, port=8100, lan_access=False)
        self.assertEqual(env_fresh["PUBLIC_BASE_URL"], "http://localhost:8100")
        self.assertIn(
            "PUBLIC_BASE_URL=http://localhost:8100",
            (fresh_dir / ".env.server").read_text(encoding="utf-8"),
        )

        legacy_dir = self.tmp_path / "legacy_127"
        legacy_dir.mkdir(parents=True, exist_ok=True)
        legacy_env_path = legacy_dir / ".env.server"
        legacy_env_path.write_text(
            "\n".join(
                [
                    "RUN_MODE=self_hosted",
                    f"SERVER_MASTER_KEY={env_fresh['SERVER_MASTER_KEY']}",
                    f"SERVER_ADMIN_TOKEN={env_fresh['SERVER_ADMIN_TOKEN']}",
                    "PUBLIC_BASE_URL=http://127.0.0.1:8100",
                    "DESKTOP_PORT=8100",
                    "DESKTOP_LAN_ACCESS=false",
                    "",
                ]
            ),
            encoding="utf-8",
        )
        env_legacy = desktop_win.ensure_env_file(legacy_dir, port=8100, lan_access=False)
        self.assertEqual(env_legacy["PUBLIC_BASE_URL"], "http://127.0.0.1:8100")

    def test_detect_active_lan_ipv4_filters_loopback_and_link_local(self) -> None:
        fake_sock = MagicMock()
        fake_sock.getsockname.return_value = ("169.254.12.34", 0)
        fake_addrinfo = [
            (socket.AF_INET, socket.SOCK_DGRAM, 0, "", ("127.0.0.1", 0)),
            (socket.AF_INET, socket.SOCK_DGRAM, 0, "", ("169.254.12.34", 0)),
            (socket.AF_INET, socket.SOCK_DGRAM, 0, "", ("100.88.1.2", 0)),
            (socket.AF_INET, socket.SOCK_DGRAM, 0, "", ("192.168.31.66", 0)),
        ]
        with patch.object(desktop_win.socket, "socket", return_value=fake_sock), patch.object(
            desktop_win.socket, "getaddrinfo", return_value=fake_addrinfo
        ), patch.object(desktop_win.socket, "gethostbyname", return_value="169.254.12.34"):
            self.assertEqual(desktop_win.detect_active_lan_ipv4(), "192.168.31.66")

        # 仅回环和链路本地时必须返回空串
        fake_sock.getsockname.return_value = ("127.0.0.1", 0)
        only_bad_addrinfo = [
            (socket.AF_INET, socket.SOCK_DGRAM, 0, "", ("127.0.0.1", 0)),
            (socket.AF_INET, socket.SOCK_DGRAM, 0, "", ("169.254.88.99", 0)),
            (socket.AF_INET, socket.SOCK_DGRAM, 0, "", ("172.32.0.5", 0)),
        ]
        with patch.object(desktop_win.socket, "socket", return_value=fake_sock), patch.object(
            desktop_win.socket, "getaddrinfo", return_value=only_bad_addrinfo
        ), patch.object(desktop_win.socket, "gethostbyname", return_value="169.254.88.99"):
            self.assertEqual(desktop_win.detect_active_lan_ipv4(), "")

    def test_tray_lan_menu_items_display_and_toggle(self) -> None:
        class _FakeMenuItem:
            def __init__(self, text, action=None, checked=None, enabled=None, default=False):
                self.text = text
                self.action = action
                self.checked = checked
                self.enabled = enabled
                self.default = default

        fake_pystray = MagicMock()
        fake_pystray.MenuItem = _FakeMenuItem

        base_dir = self.tmp_path / "tray_lan"
        env_map = desktop_win.ensure_env_file(base_dir, port=8100, lan_access=False)
        ctrl = desktop_win.EmbeddedServerController(base_dir, env_map, port=8100, lan_enabled=False)
        actions = desktop_win._build_common_tray_items(ctrl, fake_pystray, is_window_mode=False)

        with patch.object(desktop_win, "detect_active_lan_ipv4", return_value="192.168.50.8"):
            items = desktop_win._build_lan_menu_items(ctrl, actions, fake_pystray)
            toggle_item, url_item = items[0], items[1]
            self.assertIn("局域网访问（家内 Wi-Fi 扫码）", toggle_item.text)
            self.assertFalse(toggle_item.checked(toggle_item))
            self.assertFalse(url_item.enabled(url_item))

            with patch.object(ctrl, "stop"), patch.object(ctrl, "start"):
                fake_icon = MagicMock()
                toggle_item.action(fake_icon, toggle_item)
            self.assertTrue(ctrl.lan_enabled)
            self.assertTrue(toggle_item.checked(toggle_item))
            self.assertTrue(url_item.enabled(url_item))
            label = url_item.text(url_item) if callable(url_item.text) else str(url_item.text)
            self.assertIn("http://192.168.50.8:8100/", label)

    def test_desktop_network_api_ssrf_priority_and_localhost_switch(self) -> None:
        base_dir = self.tmp_path / "net_api"
        seed_env = desktop_win.ensure_env_file(base_dir, port=8100, lan_access=False)
        env_path = base_dir / ".env.server"
        desktop_win.update_env_keys(env_path, {"PUBLIC_BASE_URL": "http://127.0.0.1:8100"})
        env_map = desktop_win._read_env_map(env_path)
        env_map["SERVER_DATA_DIR"] = str(base_dir / "data")

        # config 层同样必须阻断 DESKTOP_EXTERNAL_URL 云元数据主机
        with self.assertRaises(ValueError):
            load_server_config({**env_map, "DESKTOP_EXTERNAL_URL": "http://169.254.169.254/"})

        cfg = load_server_config(env_map)
        self.assertFalse(cfg.desktop_lan_access)
        self.assertEqual(cfg.desktop_external_url, "")

        app = server_main.create_app(cfg, start_scheduler=False)
        with patch.object(desktop_win, "detect_active_lan_ipv4", return_value="192.168.50.10"):
            with TestClient(app) as client:
                # 未登录拒绝
                r_unauth = client.get("/api/admin/desktop/network")
                self.assertEqual(r_unauth.status_code, 401)

                client.get("/api/public/info")
                csrf_tok = client.cookies.get("lky_csrf")
                self.assertTrue(csrf_tok)
                csrf_headers = {"X-CSRF-Token": csrf_tok}

                r_login = client.post(
                    "/api/admin/login",
                    json={"token": seed_env["SERVER_ADMIN_TOKEN"]},
                    headers=csrf_headers,
                )
                self.assertEqual(r_login.status_code, 200, r_login.text)

                # 1. 既有 127.0.0.1 配置：返回 suggest_localhost_switch=True，不静默覆写
                r_get = client.get("/api/admin/desktop/network")
                self.assertEqual(r_get.status_code, 200, r_get.text)
                d0 = r_get.json()
                self.assertTrue(d0["suggest_localhost_switch"])
                self.assertEqual(d0["public_base_url"], "http://127.0.0.1:8100")
                self.assertFalse(d0["lan_access"])
                self.assertEqual(d0["lan_url"], "http://192.168.50.10:8100")
                self.assertEqual(d0["external_url"], "")
                self.assertEqual(d0["suggested_link_base_url"], "http://127.0.0.1:8100")

                # 2. 缺 CSRF 头必须返回 403
                r_no_csrf = client.patch("/api/admin/desktop/network", json={"lan_access": True})
                self.assertEqual(r_no_csrf.status_code, 403)

                # 3. 拒绝云元数据 SSRF 地址
                for bad_url in (
                    "http://169.254.169.254/",
                    "http://metadata.google.internal/",
                    "http://100.100.100.200/",
                ):
                    r_bad = client.patch(
                        "/api/admin/desktop/network",
                        json={"external_url": bad_url},
                        headers=csrf_headers,
                    )
                    self.assertEqual(r_bad.status_code, 422, f"{bad_url}: {r_bad.text}")

                # 4. 一键切换 localhost（仅在显式请求时更新 .env.server）
                r_sw = client.patch(
                    "/api/admin/desktop/network",
                    json={"switch_to_localhost": True},
                    headers=csrf_headers,
                )
                self.assertEqual(r_sw.status_code, 200, r_sw.text)
                d_sw = r_sw.json()
                self.assertFalse(d_sw["suggest_localhost_switch"])
                self.assertEqual(d_sw["public_base_url"], "http://localhost:8100")
                self.assertEqual(d_sw["suggested_link_base_url"], "http://localhost:8100")
                self.assertEqual(
                    desktop_win._read_env_map(env_path)["PUBLIC_BASE_URL"],
                    "http://localhost:8100",
                )

                # 5. 开启局域网访问：suggested_link_base_url 优先取 lan_url
                r_lan = client.patch(
                    "/api/admin/desktop/network",
                    json={"lan_access": True},
                    headers=csrf_headers,
                )
                self.assertEqual(r_lan.status_code, 200, r_lan.text)
                d_lan = r_lan.json()
                self.assertTrue(d_lan["lan_access"])
                self.assertEqual(d_lan["suggested_link_base_url"], "http://192.168.50.10:8100")

                # 6. 配置 Tailscale 域名 / CGNAT IP：suggested_link_base_url 优先取 external_url
                r_ext1 = client.patch(
                    "/api/admin/desktop/network",
                    json={"external_url": "https://home.example.ts.net/"},
                    headers=csrf_headers,
                )
                self.assertEqual(r_ext1.status_code, 200, r_ext1.text)
                d_ext1 = r_ext1.json()
                self.assertEqual(d_ext1["external_url"], "https://home.example.ts.net")
                self.assertEqual(d_ext1["suggested_link_base_url"], "https://home.example.ts.net")

                r_ext2 = client.patch(
                    "/api/admin/desktop/network",
                    json={"external_url": "http://100.88.1.2:8100/"},
                    headers=csrf_headers,
                )
                self.assertEqual(r_ext2.status_code, 200, r_ext2.text)
                d_ext2 = r_ext2.json()
                self.assertEqual(d_ext2["external_url"], "http://100.88.1.2:8100")
                self.assertEqual(d_ext2["suggested_link_base_url"], "http://100.88.1.2:8100")

                # 7. 清空 external_url 并关闭局域网：回落到 public_base_url
                r_clr = client.patch(
                    "/api/admin/desktop/network",
                    json={"external_url": "", "lan_access": False},
                    headers=csrf_headers,
                )
                self.assertEqual(r_clr.status_code, 200, r_clr.text)
                d_clr = r_clr.json()
                self.assertEqual(d_clr["external_url"], "")
                self.assertFalse(d_clr["lan_access"])
                self.assertEqual(d_clr["suggested_link_base_url"], "http://localhost:8100")

    def test_live_desktop_controller_patch_response_and_serialized_restart(self) -> None:
        base_dir = self.tmp_path / "live_ctrl"
        env_map = desktop_win.ensure_env_file(base_dir, port=8100, lan_access=False)
        env_map["SERVER_DATA_DIR"] = str(base_dir / "data")
        cfg = load_server_config(env_map)
        app = server_main.create_app(cfg, start_scheduler=False)

        ctrl = desktop_win.EmbeddedServerController(base_dir, env_map, port=8100, lan_enabled=False)
        app.state.desktop_controller = ctrl

        with patch.object(desktop_win, "detect_active_lan_ipv4", return_value="192.168.50.10"), patch.object(
            ctrl, "schedule_lan_restart", return_value=True
        ) as mock_sched:
            with TestClient(app) as client:
                client.get("/api/public/info")
                csrf_headers = {"X-CSRF-Token": client.cookies.get("lky_csrf")}
                r_login = client.post(
                    "/api/admin/login",
                    json={"token": env_map["SERVER_ADMIN_TOKEN"]},
                    headers=csrf_headers,
                )
                self.assertEqual(r_login.status_code, 200, r_login.text)

                r_patch = client.patch(
                    "/api/admin/desktop/network",
                    json={"lan_access": True},
                    headers=csrf_headers,
                )
                self.assertEqual(r_patch.status_code, 200, r_patch.text)
                data = r_patch.json()
                self.assertTrue(data["lan_access"])
                self.assertEqual(data["suggested_link_base_url"], "http://192.168.50.10:8100")
                self.assertTrue(data["restart_scheduled"])
                mock_sched.assert_called_once_with(True)

        # 验证 schedule_lan_restart 并发调用会合并为单次串行重启，且 desired_lan_enabled 实时同步
        fake_thread = MagicMock()
        fake_thread.is_alive.return_value = True
        ctrl._thread = fake_thread
        allow_worker = threading.Event()
        done_event = threading.Event()
        calls: list[str] = []

        def _fake_sleep(_sec: float) -> None:
            allow_worker.wait(timeout=2.0)

        def _fake_stop() -> None:
            calls.append("stop")

        def _fake_start() -> None:
            calls.append(f"start:{ctrl.lan_enabled}")
            done_event.set()

        with patch.object(desktop_win.time, "sleep", side_effect=_fake_sleep), patch.object(
            ctrl, "stop", side_effect=_fake_stop
        ), patch.object(ctrl, "start", side_effect=_fake_start):
            self.assertTrue(ctrl.schedule_lan_restart(True))
            self.assertTrue(ctrl.desired_lan_enabled)
            self.assertTrue(ctrl.schedule_lan_restart(False))
            self.assertFalse(ctrl.desired_lan_enabled)
            self.assertTrue(ctrl.schedule_lan_restart(True))
            self.assertTrue(ctrl.desired_lan_enabled)
            allow_worker.set()
            self.assertTrue(done_event.wait(timeout=2.0))

        self.assertTrue(ctrl.lan_enabled)
        self.assertEqual(calls, ["stop", "start:True"])

    def test_desktop_runtime_and_build_script_cover_v2_modules_and_assets(self) -> None:
        desktop_src = Path("server/desktop_win.py").read_text(encoding="utf-8")
        build_src = Path("scripts/windows/build_exe.ps1").read_text(encoding="utf-8")

        for mod in ("server.rate_limit", "server.services.mobile_pair"):
            self.assertIn(f'"{mod}"', desktop_src, f"desktop_win missing runtime check for {mod}")
            self.assertIn(f'"--hidden-import", "{mod}"', build_src, f"build_exe.ps1 missing hidden-import {mod}")

        for rel in ("server/static/styles.css", "server/static/app.js", "server/static/bg-lines.js"):
            self.assertIn(f'"{rel}"', desktop_src, f"desktop_win missing resource check for {rel}")


if __name__ == "__main__":
    unittest.main()
