#!/usr/bin/env python3
"""
test_phone_addon.py - Integration tests for Digital Assistant & Phone Mode add-on
manifest fragment merging, plugin assets, CLI wrapper, and web add-on bundles.

Auto-discovered by modules/builder/tests/run_all.sh without modifying core test_builder.py.
"""
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

TEST_DIR = os.path.dirname(os.path.abspath(__file__))
BUILDER_DIR = os.path.dirname(TEST_DIR)
PROJECT_ROOT = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"


class TestPhoneAddonBuilder(unittest.TestCase):
    def setUp(self):
        self.tmp_dir = tempfile.mkdtemp(prefix="agy_phone_addon_test_")

    def tearDown(self):
        shutil.rmtree(self.tmp_dir, ignore_errors=True)

    def test_01_assistant_manifest_and_xml_metadata(self):
        vis_xml = os.path.join(
            PROJECT_ROOT, "app", "src", "main", "res", "xml", "voice_interaction_service.xml"
        )
        self.assertTrue(os.path.isfile(vis_xml), "voice_interaction_service.xml missing")
        vis_root = ET.parse(vis_xml).getroot()
        self.assertEqual(vis_root.tag, "voice-interaction-service")
        self.assertEqual(
            vis_root.attrib.get(ANDROID_NS + "sessionService"),
            "com.agy.assistant.AgyVoiceInteractionSessionService",
        )
        self.assertEqual(
            vis_root.attrib.get(ANDROID_NS + "recognitionService"),
            "com.agy.assistant.AgyRecognitionService",
        )
        self.assertEqual(
            vis_root.attrib.get(ANDROID_NS + "supportsLaunchVoiceAssistFromKeyguard"),
            "false",
        )

        for mode_name, dev_env in [("release", "0"), ("dev", "1")]:
            build_dir = os.path.join(self.tmp_dir, f"build_assist_{mode_name}")
            subprocess.run(
                [sys.executable, os.path.join(BUILDER_DIR, "01_gen_config.py"), build_dir],
                check=True,
                cwd=PROJECT_ROOT,
                env={**os.environ, "DEV_MODE": dev_env},
            )
            manifest_path = os.path.join(build_dir, "AndroidManifest.xml")
            root = ET.parse(manifest_path).getroot()
            uses_sdk = root.find("uses-sdk")
            self.assertIsNotNone(uses_sdk)
            self.assertEqual(uses_sdk.attrib.get(ANDROID_NS + "targetSdkVersion"), "28")

            app_el = root.find("application")
            self.assertIsNotNone(app_el)

            activities = {el.attrib.get(ANDROID_NS + "name"): el for el in app_el.findall("activity")}
            self.assertIn("com.agy.assistant.AgyAssistActivity", activities)
            assist_act = activities["com.agy.assistant.AgyAssistActivity"]
            self.assertEqual(assist_act.attrib.get(ANDROID_NS + "exported"), "true")
            act_actions = [
                a.attrib.get(ANDROID_NS + "name")
                for flt in assist_act.findall("intent-filter")
                for a in flt.findall("action")
            ]
            self.assertIn("android.intent.action.ASSIST", act_actions)

            services = {el.attrib.get(ANDROID_NS + "name"): el for el in app_el.findall("service")}
            self.assertIn("com.agy.assistant.AgyVoiceInteractionService", services)
            self.assertIn("com.agy.assistant.AgyVoiceInteractionSessionService", services)
            self.assertIn("com.agy.assistant.AgyRecognitionService", services)

            vis_svc = services["com.agy.assistant.AgyVoiceInteractionService"]
            self.assertEqual(
                vis_svc.attrib.get(ANDROID_NS + "permission"),
                "android.permission.BIND_VOICE_INTERACTION",
            )
            self.assertEqual(
                services["com.agy.assistant.AgyVoiceInteractionSessionService"].attrib.get(
                    ANDROID_NS + "permission"
                ),
                "android.permission.BIND_VOICE_INTERACTION",
            )

    def test_02_notification_listener_manifest(self):
        for mode_name, dev_env, expected_pkg in [("release", "0", "com.agy"), ("dev", "1", "com.agy.dev")]:
            build_dir = os.path.join(self.tmp_dir, f"build_nls_{mode_name}")
            subprocess.run(
                [sys.executable, os.path.join(BUILDER_DIR, "01_gen_config.py"), build_dir],
                check=True,
                cwd=PROJECT_ROOT,
                env={**os.environ, "DEV_MODE": dev_env},
            )
            manifest_path = os.path.join(build_dir, "AndroidManifest.xml")
            root = ET.parse(manifest_path).getroot()
            self.assertEqual(root.attrib.get("package"), expected_pkg)

            uses_sdk = root.find("uses-sdk")
            self.assertIsNotNone(uses_sdk)
            self.assertEqual(uses_sdk.attrib.get(ANDROID_NS + "minSdkVersion"), "24")
            self.assertEqual(uses_sdk.attrib.get(ANDROID_NS + "targetSdkVersion"), "28")

            app_el = root.find("application")
            self.assertIsNotNone(app_el)

            activities = {el.attrib.get(ANDROID_NS + "name"): el for el in app_el.findall("activity")}
            self.assertIn("com.agy.ui.MainActivity", activities)
            self.assertEqual(activities["com.agy.ui.MainActivity"].attrib.get(ANDROID_NS + "exported"), "false")

            services = {el.attrib.get(ANDROID_NS + "name"): el for el in app_el.findall("service")}
            self.assertIn("com.agy.phone.AgyNotificationListenerService", services)
            nls = services["com.agy.phone.AgyNotificationListenerService"]
            self.assertEqual(nls.attrib.get(ANDROID_NS + "exported"), "true")
            self.assertEqual(
                nls.attrib.get(ANDROID_NS + "permission"),
                "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
            )
            self.assertEqual(nls.attrib.get(ANDROID_NS + "label"), "Antigravity Phone Listener")
            nls_actions = [
                a.attrib.get(ANDROID_NS + "name")
                for flt in nls.findall("intent-filter")
                for a in flt.findall("action")
            ]
            self.assertIn("android.service.notification.NotificationListenerService", nls_actions)

    def test_03_phone_mode_manifest_and_assets(self):
        phone_permissions = [
            "com.android.alarm.permission.SET_ALARM",
            "android.permission.READ_CONTACTS",
            "android.permission.CALL_PHONE",
            "android.permission.SEND_SMS",
            "android.permission.ACCESS_NOTIFICATION_POLICY",
            "android.permission.WRITE_SETTINGS",
            "android.permission.VIBRATE",
        ]
        assistant_services = [
            "com.agy.assistant.AgyVoiceInteractionService",
            "com.agy.assistant.AgyVoiceInteractionSessionService",
            "com.agy.assistant.AgyRecognitionService",
        ]

        for mode_name, dev_env, expected_pkg in [("release", "0", "com.agy"), ("dev", "1", "com.agy.dev")]:
            build_dir = os.path.join(self.tmp_dir, f"build_phone_{mode_name}")
            subprocess.run(
                [sys.executable, os.path.join(BUILDER_DIR, "01_gen_config.py"), build_dir],
                check=True,
                cwd=PROJECT_ROOT,
                env={**os.environ, "DEV_MODE": dev_env},
            )
            manifest_path = os.path.join(build_dir, "AndroidManifest.xml")
            root = ET.parse(manifest_path).getroot()
            self.assertEqual(root.attrib.get("package"), expected_pkg)

            uses_perms = {el.attrib.get(ANDROID_NS + "name") for el in root.findall("uses-permission")}
            for perm in phone_permissions:
                self.assertIn(perm, uses_perms, f"Missing permission {perm} in {mode_name} manifest")

            app_el = root.find("application")
            self.assertIsNotNone(app_el)
            activities = {el.attrib.get(ANDROID_NS + "name"): el for el in app_el.findall("activity")}
            self.assertIn("com.agy.assistant.AgyAssistActivity", activities)
            services = {el.attrib.get(ANDROID_NS + "name"): el for el in app_el.findall("service")}
            self.assertIn("com.agy.phone.AgyNotificationListenerService", services)
            for svc in assistant_services:
                self.assertIn(svc, services, f"Missing assistant service {svc} in {mode_name} manifest")

        plugin_json = os.path.join(PROJECT_ROOT, "plugins", "phone", "plugin.json")
        self.assertTrue(os.path.isfile(plugin_json), "plugins/phone/plugin.json missing")
        with open(plugin_json, "r", encoding="utf-8") as f:
            plugin_meta = json.load(f)
        self.assertEqual(plugin_meta.get("name"), "phone")

        logo_svg = os.path.join(PROJECT_ROOT, "plugins", "phone", "assets", "logo.svg")
        self.assertTrue(os.path.isfile(logo_svg), "plugins/phone/assets/logo.svg missing")
        with open(logo_svg, "r", encoding="utf-8") as f:
            self.assertIn("<svg", f.read())

        skill_md = os.path.join(PROJECT_ROOT, "plugins", "phone", "skills", "phone", "SKILL.md")
        self.assertTrue(os.path.isfile(skill_md), "plugins/phone/skills/phone/SKILL.md missing")
        with open(skill_md, "r", encoding="utf-8") as f:
            self.assertTrue(f.read().strip(), "plugins/phone/skills/phone/SKILL.md is empty")

        agy_phone = os.path.join(PROJECT_ROOT, "env", "overlay", "bin", "agy-phone")
        self.assertTrue(os.path.isfile(agy_phone), "env/overlay/bin/agy-phone missing")
        self.assertTrue(os.access(agy_phone, os.X_OK), "env/overlay/bin/agy-phone not executable")

        agents_addon = os.path.join(PROJECT_ROOT, "addons", "phone", "AGENTS.addon.md")
        self.assertTrue(os.path.isfile(agents_addon), "addons/phone/AGENTS.addon.md missing")
        with open(agents_addon, "r", encoding="utf-8") as f:
            self.assertIn("agy-phone", f.read())

        web_out = os.path.join(self.tmp_dir, "web_addons_out")
        subprocess.run(
            [sys.executable, os.path.join(PROJECT_ROOT, "addons", "build_hooks.py"), "build-web", web_out],
            check=True,
            cwd=PROJECT_ROOT,
        )
        for bundle_name in ("assistant_bridge.js", "phone_assistant_settings.js"):
            bundle_path = os.path.join(web_out, bundle_name)
            self.assertTrue(os.path.isfile(bundle_path), f"Missing built web addon: {bundle_name}")
            self.assertGreater(os.path.getsize(bundle_path), 0, f"Empty web addon: {bundle_name}")


if __name__ == "__main__":
    unittest.main()
