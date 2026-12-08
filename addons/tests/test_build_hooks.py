#!/usr/bin/env python3
"""Unit tests for addons/build_hooks.py."""
import json
import os
import shutil
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

TEST_DIR = os.path.dirname(os.path.abspath(__file__))
ADDONS_DIR = os.path.dirname(TEST_DIR)
PROJECT_ROOT = os.path.dirname(ADDONS_DIR)
if PROJECT_ROOT not in sys.path:
    sys.path.insert(0, PROJECT_ROOT)

from addons import build_hooks  # noqa: E402


class TestAddonBuildHooks(unittest.TestCase):
    def setUp(self):
        self.tmp_dir = tempfile.mkdtemp(prefix="agy_addon_hooks_test_")

    def tearDown(self):
        shutil.rmtree(self.tmp_dir, ignore_errors=True)

    def test_manifest_merge_is_valid_and_idempotent(self):
        src_manifest = os.path.join(PROJECT_ROOT, "app", "src", "main", "AndroidManifest.xml")
        out_manifest = os.path.join(self.tmp_dir, "AndroidManifest.xml")
        shutil.copyfile(src_manifest, out_manifest)

        count1 = build_hooks.merge_manifest_fragments(PROJECT_ROOT, out_manifest)
        self.assertGreaterEqual(count1, 1)
        with open(out_manifest, "r", encoding="utf-8") as f:
            first_pass = f.read()

        # Second pass must be idempotent (no duplicate permissions or services).
        build_hooks.merge_manifest_fragments(PROJECT_ROOT, out_manifest)
        with open(out_manifest, "r", encoding="utf-8") as f:
            second_pass = f.read()
        self.assertEqual(first_pass, second_pass)

        root = ET.fromstring(second_pass)
        android_ns = f"{{{build_hooks.ANDROID_NS}}}"
        perms = [el.attrib.get(android_ns + "name") for el in root.findall("uses-permission")]
        self.assertEqual(len(perms), len(set(perms)), "Duplicate uses-permission entries found")
        self.assertIn("android.permission.READ_CONTACTS", perms)
        app = root.find("application")
        services = [el.attrib.get(android_ns + "name") for el in app.findall("service")]
        self.assertIn("com.agy.phone.AgyNotificationListenerService", services)

    def test_stage_addons_builds_web_injects_html_and_merges_agents(self):
        assets_dir = os.path.join(self.tmp_dir, "assets")
        web_dir = os.path.join(assets_dir, "web")
        rt_seed = os.path.join(assets_dir, "runtime", "seed")
        env_etc = os.path.join(assets_dir, "env", "overlay", "etc", "antigravity")
        import tarfile
        env_boot = os.path.join(assets_dir, "env", "bootstrap")
        env_pkg = os.path.join(assets_dir, "env", "pkg")
        os.makedirs(web_dir, exist_ok=True)
        os.makedirs(rt_seed, exist_ok=True)
        os.makedirs(env_etc, exist_ok=True)
        os.makedirs(env_boot, exist_ok=True)
        os.makedirs(env_pkg, exist_ok=True)
        with tarfile.open(os.path.join(env_boot, "bootstrap.tar.gz"), "w:gz"):
            pass

        shutil.copyfile(os.path.join(PROJECT_ROOT, "web", "index.html"), os.path.join(web_dir, "index.html"))
        with open(os.path.join(rt_seed, "AGENTS.md"), "w", encoding="utf-8") as f:
            f.write("# Base Agents\n")
        with open(os.path.join(env_etc, "AGENTS.md"), "w", encoding="utf-8") as f:
            f.write("# Base Agents\n")

        build_hooks.stage_addons(PROJECT_ROOT, assets_dir)

        # 1. Web bundles built and injected before bridge.core.js
        self.assertTrue(os.path.isfile(os.path.join(web_dir, "generated", "addons", "assistant_bridge.js")))
        self.assertTrue(os.path.isfile(os.path.join(web_dir, "generated", "addons", "phone_assistant_settings.js")))
        with open(os.path.join(web_dir, "index.html"), "r", encoding="utf-8") as f:
            html = f.read()
        idx_assist = html.find("./generated/addons/assistant_bridge.js")
        idx_phone = html.find("./generated/addons/phone_assistant_settings.js")
        idx_bridge = html.find("./generated/bridge.core.js")
        self.assertGreater(idx_assist, 0)
        self.assertGreater(idx_phone, idx_assist)
        self.assertGreater(idx_bridge, idx_phone)

        # 2. Staged AGENTS.md appended & runtime/env manifests regenerated
        with open(os.path.join(rt_seed, "AGENTS.md"), "r", encoding="utf-8") as f:
            self.assertIn("agy-phone", f.read())
        with open(os.path.join(env_etc, "AGENTS.md"), "r", encoding="utf-8") as f:
            self.assertIn("agy-phone", f.read())
        with open(os.path.join(assets_dir, "runtime", "manifest.json"), "r", encoding="utf-8") as f:
            rt_manifest = json.load(f)
        self.assertIn("seed/AGENTS.md", rt_manifest.get("files", {}))
        self.assertTrue(os.path.isfile(os.path.join(assets_dir, "env", "manifest.json")))


if __name__ == "__main__":
    unittest.main()
