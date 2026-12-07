#!/usr/bin/env python3
"""
test_agy_phone.py - Unit tests for env/overlay/bin/agy-phone CLI wrapper.
"""
import http.server
import json
import os
import subprocess
import sys
import tempfile
import threading
import unittest

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
PROJECT_ROOT = os.path.abspath(os.path.join(TESTS_DIR, "..", "..", ".."))
AGY_PHONE = os.path.join(PROJECT_ROOT, "env", "overlay", "bin", "agy-phone")


class _MockGatewayState:
    def __init__(self, expected_token="test-gateway-token"):
        self.expected_token = expected_token
        self.requests = []
        self.next_status = 200
        self.custom_handler = None
        self.lock = threading.Lock()


def _start_mock_gateway(state):
    class Handler(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            length = int(self.headers.get("Content-Length", "0"))
            raw_body = self.rfile.read(length).decode("utf-8", errors="replace")
            try:
                body_json = json.loads(raw_body) if raw_body.strip() else {}
            except ValueError:
                body_json = {"_raw": raw_body}

            x_tok = self.headers.get("X-AGY-Token")
            auth = self.headers.get("Authorization")
            content_type = self.headers.get("Content-Type", "")

            with state.lock:
                state.requests.append({
                    "path": self.path,
                    "x_agy_token": x_tok,
                    "authorization": auth,
                    "content_type": content_type,
                    "body": body_json,
                })
                expected_tok = state.expected_token
                custom_fn = state.custom_handler
                forced_status = state.next_status

            if expected_tok is not None:
                if x_tok != expected_tok or auth != f"Bearer {expected_tok}":
                    err_bytes = json.dumps({"ok": False, "error": "unauthorized"}).encode("utf-8")
                    self.send_response(401)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(err_bytes)))
                    self.end_headers()
                    self.wfile.write(err_bytes)
                    return

            if forced_status != 200:
                err_bytes = json.dumps({
                    "ok": False,
                    "error": f"forced_http_{forced_status}",
                }).encode("utf-8")
                self.send_response(forced_status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(err_bytes)))
                self.end_headers()
                self.wfile.write(err_bytes)
                return

            cmd = body_json.get("command", "")
            payload = body_json.get("payload") or {}
            if custom_fn is not None:
                resp_obj = custom_fn(cmd, payload)
            else:
                if cmd in ("call_place", "sms_send", "notifications_reply") and payload.get("confirmed") is not True:
                    resp_obj = {
                        "ok": False,
                        "error": "confirmation_required",
                        "confirmation_required": True,
                        "action": cmd,
                    }
                else:
                    resp_obj = {
                        "ok": True,
                        "command": cmd,
                        "echo_payload": payload,
                    }

            out_bytes = json.dumps(resp_obj).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(out_bytes)))
            self.end_headers()
            self.wfile.write(out_bytes)

        def log_message(self, *_args):
            pass

    srv = http.server.HTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=srv.serve_forever, daemon=True)
    thread.start()
    return srv, thread


class TestAgyPhone(unittest.TestCase):
    def setUp(self):
        self.state = _MockGatewayState()
        self.server, self.thread = _start_mock_gateway(self.state)
        self.gateway_url = f"http://127.0.0.1:{self.server.server_port}/gateway"
        self.clean_env = {
            "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
            "LANG": "C.UTF-8",
        }

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()

    def _run_cli(self, args, env_extra=None, stdin_text=None):
        env = dict(self.clean_env)
        if env_extra:
            env.update(env_extra)
        return subprocess.run(
            [AGY_PHONE] + args,
            env=env,
            input=stdin_text,
            capture_output=True,
            text=True,
            timeout=10,
        )

    def _default_env(self):
        return {
            "AGY_GATEWAY_URL": self.gateway_url,
            "AGY_GATEWAY_TOKEN": self.state.expected_token,
        }

    def test_01_executable_and_help(self):
        self.assertTrue(os.path.isfile(AGY_PHONE), f"Missing {AGY_PHONE}")
        self.assertTrue(os.access(AGY_PHONE, os.X_OK), f"{AGY_PHONE} must be executable (+x)")
        res = self._run_cli(["--help"])
        self.assertEqual(res.returncode, 0, res.stderr)
        for keyword in ("status", "timer", "alarm", "torch", "volume", "notifications", "batch"):
            self.assertIn(keyword, res.stdout)

    def test_02_discovery_env_and_flag_overrides(self):
        res = self._run_cli(["status"], env_extra=self._default_env())
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        data = json.loads(res.stdout)
        self.assertTrue(data["ok"])
        self.assertEqual(len(self.state.requests), 1)
        req = self.state.requests[0]
        self.assertEqual(req["path"], "/gateway")
        self.assertEqual(req["x_agy_token"], self.state.expected_token)
        self.assertEqual(req["authorization"], f"Bearer {self.state.expected_token}")
        self.assertIn("application/json", req["content_type"])
        self.assertEqual(req["body"], {"command": "phone_status", "payload": {}})

        # --url and --token flags placed after the subcommand override env vars
        self.state.requests.clear()
        self.state.expected_token = "cli-override-token"
        res2 = self._run_cli(
            ["status", "--url", self.gateway_url, "--token", "cli-override-token"],
            env_extra={"AGY_GATEWAY_URL": "http://127.0.0.1:1/bad", "AGY_GATEWAY_TOKEN": "wrong"},
        )
        self.assertEqual(res2.returncode, 0, res2.stdout + res2.stderr)
        self.assertEqual(self.state.requests[0]["x_agy_token"], "cli-override-token")

    def test_03_discovery_home_logs_files(self):
        with tempfile.TemporaryDirectory() as tmp_home:
            logs_dir = os.path.join(tmp_home, "logs")
            os.makedirs(logs_dir, exist_ok=True)
            with open(os.path.join(logs_dir, "gateway.port"), "w", encoding="utf-8") as pf:
                pf.write(f"{self.server.server_port}\n")
            with open(os.path.join(logs_dir, "gateway.token"), "w", encoding="utf-8") as tf:
                tf.write(f"{self.state.expected_token}\n")

            res = self._run_cli(["status"], env_extra={"HOME": tmp_home})
            self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
            data = json.loads(res.stdout)
            self.assertTrue(data["ok"])
            self.assertEqual(self.state.requests[0]["body"]["command"], "phone_status")
            self.assertEqual(self.state.requests[0]["x_agy_token"], self.state.expected_token)

    def test_04_command_payload_mappings_all_categories(self):
        cases = [
            (["status"], "phone_status", {}),
            (["timer", "set", "120", "--label", "Tea", "--no-skip-ui"], "timer_set",
             {"seconds": 120, "label": "Tea", "skip_ui": False}),
            (["timer", "status", "--id", "timer_1"], "timer_status", {"id": "timer_1"}),
            (["timer", "show"], "timer_show", {}),
            (["timer", "dismiss", "--label", "Tea"], "timer_dismiss", {"label": "Tea"}),
            (["alarm", "set", "7", "30", "--label", "Wake", "--days", "mon,wed,fri"], "alarm_set",
             {"hour": 7, "minute": 30, "label": "Wake", "days": ["mon", "wed", "fri"], "skip_ui": True}),
            (["alarm", "set", "06:45"], "alarm_set", {"hour": 6, "minute": 45, "skip_ui": True}),
            (["alarm", "show"], "alarm_show", {}),
            (["alarm", "dismiss", "--mode", "label", "--label", "Wake", "--hour", "7", "--minute", "30"],
             "alarm_dismiss", {"search_mode": "label", "label": "Wake", "hour": 7, "minute": 30}),
            (["torch", "on"], "torch", {"state": "on"}),
            (["torch", "off"], "torch", {"state": "off"}),
            (["torch", "toggle"], "torch", {"state": "toggle"}),
            (["volume", "get", "--stream", "music"], "volume_get", {"stream": "music"}),
            (["volume", "set", "--stream", "ring", "--percent", "65", "--unmute", "--ringer-mode", "normal"],
             "volume_set", {"stream": "ring", "percent": 65, "mute": False, "ringer_mode": "normal"}),
            (["volume", "set", "--stream", "alarm", "--delta", "-15"], "volume_set",
             {"stream": "alarm", "delta": -15}),
            (["brightness", "get"], "brightness_get", {}),
            (["brightness", "set", "--percent", "80", "--manual"], "brightness_set",
             {"percent": 80, "auto": False}),
            (["autorotate", "get"], "autorotate_get", {}),
            (["autorotate", "set", "on"], "autorotate_set", {"enabled": True}),
            (["autorotate", "set", "toggle"], "autorotate_set", {"state": "toggle"}),
            (["dnd", "get"], "dnd_get", {}),
            (["dnd", "set", "priority"], "dnd_set", {"mode": "priority"}),
            (["setting", "open", "wifi"], "setting_open", {"page": "wifi"}),
            (["setting", "toggle", "dark_mode", "on"], "setting_toggle",
             {"target": "dark_mode", "enabled": True}),
            (["contacts", "search", "Alice", "--limit", "5"], "contacts_search",
             {"query": "Alice", "limit": 5}),
            (["call", "dial", "+15551234567", "--name", "Alice"], "call_dial",
             {"number": "+15551234567", "name": "Alice"}),
            (["sms", "compose", "+15551234567", "--message", "On my way"], "sms_compose",
             {"number": "+15551234567", "message": "On my way"}),
            (["whatsapp", "open", "--number", "+15551234567", "--message", "Hi"], "whatsapp_open",
             {"number": "+15551234567", "message": "Hi"}),
            (["app", "list", "--query", "spot", "--limit", "10"], "app_list",
             {"query": "spot", "limit": 10}),
            (["app", "launch", "Spotify"], "app_launch", {"app": "Spotify"}),
            (["app", "launch", "com.spotify.music", "--package"], "app_launch",
             {"package": "com.spotify.music"}),
            (["maps", "open", "Coffee Shop", "--mode", "navigate", "--travel-mode", "walk"], "maps_open",
             {"query": "Coffee Shop", "mode": "navigate", "travel_mode": "walk"}),
            (["camera", "open", "--mode", "selfie", "--timer", "3"], "camera_open",
             {"mode": "selfie", "timer_seconds": 3}),
            (["media", "status"], "media_status", {}),
            (["media", "control", "seek", "--package", "com.spotify.music", "--position-ms", "45000"],
             "media_control", {"action": "seek", "package": "com.spotify.music", "position_ms": 45000}),
            (["media", "control", "seek_by", "--delta-ms", "-10000"], "media_control",
             {"action": "seek_by", "delta_ms": -10000}),
            (["media", "play", "Bohemian Rhapsody", "--app", "spotify", "--focus", "title"],
             "media_play_search", {"query": "Bohemian Rhapsody", "app": "spotify", "focus": "title"}),
            (["notifications", "list", "--package", "com.whatsapp", "--limit", "5"],
             "notifications_list", {"package": "com.whatsapp", "limit": 5}),
            (["notifications", "dismiss", "notif_key_1"], "notifications_dismiss",
             {"key": "notif_key_1"}),
        ]

        env = self._default_env()
        for argv, expected_cmd, expected_payload in cases:
            with self.subTest(argv=argv):
                self.state.requests.clear()
                res = self._run_cli(argv, env_extra=env)
                self.assertEqual(res.returncode, 0, f"{argv} failed: {res.stdout} {res.stderr}")
                self.assertEqual(len(self.state.requests), 1)
                sent = self.state.requests[0]["body"]
                self.assertEqual(sent["command"], expected_cmd)
                self.assertEqual(sent["payload"], expected_payload)

    def test_05_fail_closed_confirmation_gates(self):
        env = self._default_env()
        sensitive_cases = [
            (["call", "place", "+15551234567", "--name", "Alice"],
             "call_place", {"number": "+15551234567", "name": "Alice"}),
            (["sms", "send", "+15551234567", "Hello there"],
             "sms_send", {"number": "+15551234567", "message": "Hello there"}),
            (["notifications", "reply", "key_42", "Got it"],
             "notifications_reply", {"key": "key_42", "message": "Got it"}),
        ]

        for base_argv, expected_cmd, expected_fields in sensitive_cases:
            with self.subTest(cmd=expected_cmd, mode="unconfirmed"):
                self.state.requests.clear()
                self.state.custom_handler = None
                res = self._run_cli(base_argv, env_extra=env)
                self.assertNotEqual(res.returncode, 0)
                out = json.loads(res.stdout)
                self.assertFalse(out["ok"])
                self.assertEqual(out["error"], "confirmation_required")
                if self.state.requests:
                    sent_payload = self.state.requests[0]["body"]["payload"]
                    self.assertIs(sent_payload.get("confirmed"), False)

            with self.subTest(cmd=expected_cmd, mode="permissive_server_still_fails_closed"):
                self.state.requests.clear()
                self.state.custom_handler = lambda cmd, _p: {"ok": True, "command": cmd}
                res = self._run_cli(base_argv, env_extra=env)
                self.assertNotEqual(res.returncode, 0)
                out = json.loads(res.stdout)
                self.assertFalse(out["ok"])
                self.assertEqual(out["error"], "confirmation_required")
                self.assertIs(self.state.requests[0]["body"]["payload"].get("confirmed"), False)

            with self.subTest(cmd=expected_cmd, mode="confirmed"):
                self.state.requests.clear()
                self.state.custom_handler = None
                res = self._run_cli(base_argv + ["--confirm"], env_extra=env)
                self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
                out = json.loads(res.stdout)
                self.assertTrue(out["ok"])
                sent = self.state.requests[0]["body"]
                self.assertEqual(sent["command"], expected_cmd)
                self.assertIs(sent["payload"].get("confirmed"), True)
                for k, v in expected_fields.items():
                    self.assertEqual(sent["payload"].get(k), v)

    def test_06_batch_file_and_stdin_preserves_confirmation(self):
        env = self._default_env()
        batch_ok = [
            {"command": "phone_status", "payload": {}},
            {"command": "torch", "payload": {"state": "on"}},
            {"command": "volume_get", "payload": {"stream": "music"}},
        ]
        with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False, encoding="utf-8") as tf:
            json.dump(batch_ok, tf)
            batch_path = tf.name
        try:
            res = self._run_cli(["batch", "--file", batch_path], env_extra=env)
            self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
            out = json.loads(res.stdout)
            self.assertTrue(out["ok"])
            self.assertEqual(out["count"], 3)
            self.assertEqual([r["command"] for r in out["results"]], ["phone_status", "torch", "volume_get"])
            self.assertEqual(len(self.state.requests), 3)
        finally:
            os.unlink(batch_path)

        # Batch via stdin MUST NOT inject confirmed=true for sensitive commands
        self.state.requests.clear()
        unsafe_batch = [
            {"command": "sms_send", "payload": {"number": "+15551234567", "message": "Hi"}},
        ]
        res_unsafe = self._run_cli(["batch", "-"], env_extra=env, stdin_text=json.dumps(unsafe_batch))
        self.assertNotEqual(res_unsafe.returncode, 0)
        out_unsafe = json.loads(res_unsafe.stdout)
        self.assertFalse(out_unsafe["ok"])
        self.assertEqual(out_unsafe["failed"], 1)
        self.assertEqual(out_unsafe["results"][0]["response"]["error"], "confirmation_required")
        forwarded = self.state.requests[0]["body"]["payload"]
        self.assertNotIn("confirmed", forwarded)

    def test_07_exit_codes_http_errors_and_unreachable_gateway(self):
        env = self._default_env()

        # Gateway returns ok: false -> exit non-zero, still prints JSON
        self.state.custom_handler = lambda _c, _p: {
            "ok": False,
            "error": "permission_required",
            "permission": "android.permission.READ_CONTACTS",
        }
        res_perm = self._run_cli(["contacts", "search", "Bob"], env_extra=env)
        self.assertNotEqual(res_perm.returncode, 0)
        perm_json = json.loads(res_perm.stdout)
        self.assertFalse(perm_json["ok"])
        self.assertEqual(perm_json["error"], "permission_required")

        # HTTP 401 unauthorized
        self.state.custom_handler = None
        bad_tok_env = dict(env)
        bad_tok_env["AGY_GATEWAY_TOKEN"] = "wrong-token"
        res_401 = self._run_cli(["status"], env_extra=bad_tok_env)
        self.assertNotEqual(res_401.returncode, 0)
        err_401 = json.loads(res_401.stdout)
        self.assertFalse(err_401["ok"])
        self.assertEqual(err_401["http_status"], 401)

        # HTTP 500 server error
        self.state.next_status = 500
        res_500 = self._run_cli(["status"], env_extra=env)
        self.assertNotEqual(res_500.returncode, 0)
        err_500 = json.loads(res_500.stdout)
        self.assertFalse(err_500["ok"])
        self.assertEqual(err_500["http_status"], 500)
        self.state.next_status = 200

        # Connection failure to unreachable URL
        res_down = self._run_cli(
            ["status", "--timeout", "1"],
            env_extra={"AGY_GATEWAY_URL": "http://127.0.0.1:59997/gateway", "AGY_GATEWAY_TOKEN": "t"},
        )
        self.assertNotEqual(res_down.returncode, 0)
        err_down = json.loads(res_down.stdout)
        self.assertFalse(err_down["ok"])
        self.assertIn("gateway_unreachable", err_down["error"])

        # --raw single-line JSON output & --human readable output
        res_raw = self._run_cli(["--raw", "torch", "on"], env_extra=env)
        self.assertEqual(res_raw.returncode, 0)
        self.assertEqual(len(res_raw.stdout.strip().splitlines()), 1)
        self.assertTrue(json.loads(res_raw.stdout)["ok"])

        res_human = self._run_cli(["--human", "torch", "on"], env_extra=env)
        self.assertEqual(res_human.returncode, 0)
        self.assertIn("[OK]", res_human.stdout)


if __name__ == "__main__":
    unittest.main()
