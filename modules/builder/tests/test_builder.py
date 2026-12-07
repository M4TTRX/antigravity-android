#!/usr/bin/env python3
"""
test_builder.py - Unit tests for modules/builder components.
"""
import unittest
import tempfile
import zipfile
import shutil
import sys
import os

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))
BUILDER_DIR = os.path.dirname(TESTS_DIR)
sys.path.insert(0, BUILDER_DIR)

import align


class TestBuilder(unittest.TestCase):

    def setUp(self):
        self.tmp_dir = tempfile.mkdtemp(prefix="test_builder_")

    def tearDown(self):
        shutil.rmtree(self.tmp_dir, ignore_errors=True)

    def test_python_zipalign(self):
        raw_zip = os.path.join(self.tmp_dir, "raw.zip")
        aligned_zip = os.path.join(self.tmp_dir, "aligned.zip")

        # Create an unaligned zip with uncompressed entries of odd lengths
        with zipfile.ZipFile(raw_zip, "w") as z:
            z.writestr("test1.txt", "123", compress_type=zipfile.ZIP_STORED)
            z.writestr("test2.bin", "1234567", compress_type=zipfile.ZIP_STORED)
            z.writestr("compressed.dat", "Hello world compressed content", compress_type=zipfile.ZIP_DEFLATED)

        # Run pure Python 4-byte aligner
        ok = align.align_with_python(raw_zip, aligned_zip, alignment=4)
        self.assertTrue(ok)
        self.assertTrue(os.path.isfile(aligned_zip))

        # Inspect offsets in aligned zip
        with open(aligned_zip, "rb") as f:
            data = f.read()

        with zipfile.ZipFile(aligned_zip, "r") as z:
            self.assertIsNone(z.testzip(), "CRC-32 verification failed on aligned ZIP!")
            self.assertEqual(z.read("test1.txt"), b"123")
            self.assertEqual(z.read("test2.bin"), b"1234567")
            self.assertEqual(z.read("compressed.dat"), b"Hello world compressed content")
            for info in z.infolist():
                if info.compress_type == 0:
                    # In a local header: fixed 30 bytes + len(name) + len(extra)
                    # We verify data start offset is a multiple of 4
                    header_offset = info.header_offset
                    data_offset = header_offset + 30 + len(info.filename.encode("utf-8")) + len(info.extra)
                    self.assertEqual(data_offset % 4, 0, f"Entry {info.filename} at offset {data_offset} not 4-byte aligned!")

    def test_01_gen_config_build_dir(self):
        import subprocess
        project_root = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
        build_dir = os.path.join(self.tmp_dir, "build")
        cmd = [sys.executable, os.path.join(BUILDER_DIR, "01_gen_config.py"), build_dir]
        res = subprocess.run(cmd, capture_output=True, text=True, cwd=project_root)
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertTrue(os.path.isfile(os.path.join(build_dir, "res", "values", "gen.xml")))
        self.assertTrue(os.path.isfile(os.path.join(build_dir, "gen", "com", "agy", "BuildConfig.java")))
        self.assertTrue(os.path.isfile(os.path.join(build_dir, "AndroidManifest.xml")))

    def test_02_r_java_overlay_and_dedup(self):
        import subprocess
        project_root = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
        tools_dir = os.path.join(project_root, "tools")
        android_jar = os.path.join(tools_dir, "android.jar")
        res_dir = os.path.join(project_root, "app", "src", "main", "res")

        # Test release mode (com.agy) -> single call
        build_dir = os.path.join(self.tmp_dir, "build_rel")
        cmd_cfg = [sys.executable, os.path.join(BUILDER_DIR, "01_gen_config.py"), build_dir]
        subprocess.run(cmd_cfg, check=True, cwd=project_root)
        gen_dir = os.path.join(build_dir, "gen")
        manifest = os.path.join(build_dir, "AndroidManifest.xml")
        overlay_res = os.path.join(build_dir, "res")

        cmd_r = ["bash", os.path.join(BUILDER_DIR, "02_r_java.sh"), gen_dir, manifest, res_dir, android_jar, overlay_res]
        res = subprocess.run(cmd_r, capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertNotIn("Generating fallback com.agy.R", res.stdout)
        self.assertTrue(os.path.isfile(os.path.join(gen_dir, "com", "agy", "R.java")))

        # Test dev mode (com.agy.dev) -> generates both com.agy.dev.R and fallback com.agy.R
        build_dir_dev = os.path.join(self.tmp_dir, "build_dev")
        subprocess.run(cmd_cfg[:2] + [build_dir_dev], check=True, cwd=project_root, env={**os.environ, "DEV_MODE": "1"})
        gen_dir_dev = os.path.join(build_dir_dev, "gen")
        manifest_dev = os.path.join(build_dir_dev, "AndroidManifest.xml")
        overlay_res_dev = os.path.join(build_dir_dev, "res")

        cmd_r_dev = ["bash", os.path.join(BUILDER_DIR, "02_r_java.sh"), gen_dir_dev, manifest_dev, res_dir, android_jar, overlay_res_dev]
        res_dev = subprocess.run(cmd_r_dev, capture_output=True, text=True)
        self.assertEqual(res_dev.returncode, 0, res_dev.stderr)
        self.assertIn("Generating fallback com.agy.R", res_dev.stdout)
        self.assertTrue(os.path.isfile(os.path.join(gen_dir_dev, "com", "agy", "R.java")))
        self.assertTrue(os.path.isfile(os.path.join(gen_dir_dev, "com", "agy", "dev", "R.java")))

    def test_03_and_04_compile_and_dex_argfile(self):
        import subprocess
        project_root = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
        tools_dir = os.path.join(project_root, "tools")
        android_jar = os.path.join(tools_dir, "android.jar")
        r8_jar = os.path.join(tools_dir, "r8.jar")

        build_dir = os.path.join(self.tmp_dir, "build_pipeline")
        subprocess.run([sys.executable, os.path.join(BUILDER_DIR, "01_gen_config.py"), build_dir], check=True, cwd=project_root)
        gen_dir = os.path.join(build_dir, "gen")
        manifest = os.path.join(build_dir, "AndroidManifest.xml")
        res_dir = os.path.join(project_root, "app", "src", "main", "res")
        overlay_res = os.path.join(build_dir, "res")
        subprocess.run(["bash", os.path.join(BUILDER_DIR, "02_r_java.sh"), gen_dir, manifest, res_dir, android_jar, overlay_res], check=True)

        obj_dir = os.path.join(build_dir, "obj")
        src_dir = os.path.join(project_root, "app", "src", "main", "java")
        cmd_comp = ["bash", os.path.join(BUILDER_DIR, "03_compile_java.sh"), obj_dir, gen_dir, src_dir, android_jar]
        res_comp = subprocess.run(cmd_comp, capture_output=True, text=True, env={**os.environ, "BUILD_DIR": build_dir})
        self.assertEqual(res_comp.returncode, 0, res_comp.stderr)
        self.assertTrue(os.path.isfile(os.path.join(build_dir, "java_sources.txt")))

        dex_dir = os.path.join(build_dir, "dex")
        cmd_dex = ["bash", os.path.join(BUILDER_DIR, "04_dex.sh"), dex_dir, obj_dir, r8_jar, android_jar, "24"]
        res_dex = subprocess.run(cmd_dex, capture_output=True, text=True, env={**os.environ, "BUILD_DIR": build_dir})
        self.assertEqual(res_dex.returncode, 0, res_dex.stderr)
        self.assertTrue(os.path.isfile(os.path.join(build_dir, "class_files.txt")))
        self.assertTrue(os.path.isfile(os.path.join(dex_dir, "classes.dex")))

    def test_05_assistant_manifest_and_xml_metadata(self):
        import subprocess
        import xml.etree.ElementTree as ET

        project_root = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
        android_ns = "{http://schemas.android.com/apk/res/android}"

        vis_xml = os.path.join(project_root, "app", "src", "main", "res", "xml", "voice_interaction_service.xml")
        self.assertTrue(os.path.isfile(vis_xml), "voice_interaction_service.xml missing")
        vis_root = ET.parse(vis_xml).getroot()
        self.assertEqual(vis_root.tag, "voice-interaction-service")
        self.assertEqual(
            vis_root.attrib.get(android_ns + "sessionService"),
            "com.agy.assistant.AgyVoiceInteractionSessionService",
        )
        self.assertEqual(
            vis_root.attrib.get(android_ns + "recognitionService"),
            "com.agy.assistant.AgyRecognitionService",
        )
        self.assertEqual(
            vis_root.attrib.get(android_ns + "supportsLaunchVoiceAssistFromKeyguard"),
            "false",
        )

        for mode_name, dev_env in [("release", "0"), ("dev", "1")]:
            build_dir = os.path.join(self.tmp_dir, f"build_assist_{mode_name}")
            subprocess.run(
                [sys.executable, os.path.join(BUILDER_DIR, "01_gen_config.py"), build_dir],
                check=True,
                cwd=project_root,
                env={**os.environ, "DEV_MODE": dev_env},
            )
            manifest_path = os.path.join(build_dir, "AndroidManifest.xml")
            root = ET.parse(manifest_path).getroot()
            uses_sdk = root.find("uses-sdk")
            self.assertIsNotNone(uses_sdk)
            self.assertEqual(uses_sdk.attrib.get(android_ns + "targetSdkVersion"), "28")

            app_el = root.find("application")
            self.assertIsNotNone(app_el)

            activities = {el.attrib.get(android_ns + "name"): el for el in app_el.findall("activity")}
            self.assertIn("com.agy.assistant.AgyAssistActivity", activities)
            assist_act = activities["com.agy.assistant.AgyAssistActivity"]
            self.assertEqual(assist_act.attrib.get(android_ns + "exported"), "true")
            act_actions = [
                a.attrib.get(android_ns + "name")
                for flt in assist_act.findall("intent-filter")
                for a in flt.findall("action")
            ]
            self.assertIn("android.intent.action.ASSIST", act_actions)

            services = {el.attrib.get(android_ns + "name"): el for el in app_el.findall("service")}
            self.assertIn("com.agy.assistant.AgyVoiceInteractionService", services)
            self.assertIn("com.agy.assistant.AgyVoiceInteractionSessionService", services)
            self.assertIn("com.agy.assistant.AgyRecognitionService", services)

            vis_svc = services["com.agy.assistant.AgyVoiceInteractionService"]
            self.assertEqual(vis_svc.attrib.get(android_ns + "permission"), "android.permission.BIND_VOICE_INTERACTION")
            self.assertEqual(
                services["com.agy.assistant.AgyVoiceInteractionSessionService"].attrib.get(android_ns + "permission"),
                "android.permission.BIND_VOICE_INTERACTION",
            )

    def test_06_notification_listener_manifest(self):
        import subprocess
        import xml.etree.ElementTree as ET

        project_root = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
        android_ns = "{http://schemas.android.com/apk/res/android}"

        for mode_name, dev_env, expected_pkg in [("release", "0", "com.agy"), ("dev", "1", "com.agy.dev")]:
            build_dir = os.path.join(self.tmp_dir, f"build_nls_{mode_name}")
            subprocess.run(
                [sys.executable, os.path.join(BUILDER_DIR, "01_gen_config.py"), build_dir],
                check=True,
                cwd=project_root,
                env={**os.environ, "DEV_MODE": dev_env},
            )
            manifest_path = os.path.join(build_dir, "AndroidManifest.xml")
            root = ET.parse(manifest_path).getroot()
            self.assertEqual(root.attrib.get("package"), expected_pkg)

            uses_sdk = root.find("uses-sdk")
            self.assertIsNotNone(uses_sdk)
            self.assertEqual(uses_sdk.attrib.get(android_ns + "minSdkVersion"), "24")
            self.assertEqual(uses_sdk.attrib.get(android_ns + "targetSdkVersion"), "28")

            app_el = root.find("application")
            self.assertIsNotNone(app_el)

            activities = {el.attrib.get(android_ns + "name"): el for el in app_el.findall("activity")}
            self.assertIn("com.agy.ui.MainActivity", activities)
            self.assertEqual(activities["com.agy.ui.MainActivity"].attrib.get(android_ns + "exported"), "false")

            services = {el.attrib.get(android_ns + "name"): el for el in app_el.findall("service")}
            self.assertIn("com.agy.phone.AgyNotificationListenerService", services)
            nls = services["com.agy.phone.AgyNotificationListenerService"]
            self.assertEqual(nls.attrib.get(android_ns + "exported"), "true")
            self.assertEqual(
                nls.attrib.get(android_ns + "permission"),
                "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
            )
            self.assertEqual(nls.attrib.get(android_ns + "label"), "Antigravity Phone Listener")
            nls_actions = [
                a.attrib.get(android_ns + "name")
                for flt in nls.findall("intent-filter")
                for a in flt.findall("action")
            ]
            self.assertIn("android.service.notification.NotificationListenerService", nls_actions)

    def test_07_phone_mode_manifest_and_assets(self):
        import hashlib
        import json
        import subprocess
        import xml.etree.ElementTree as ET

        project_root = os.path.abspath(os.path.join(BUILDER_DIR, "..", ".."))
        android_ns = "{http://schemas.android.com/apk/res/android}"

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
                cwd=project_root,
                env={**os.environ, "DEV_MODE": dev_env},
            )
            manifest_path = os.path.join(build_dir, "AndroidManifest.xml")
            root = ET.parse(manifest_path).getroot()
            self.assertEqual(root.attrib.get("package"), expected_pkg)

            uses_sdk = root.find("uses-sdk")
            self.assertIsNotNone(uses_sdk)
            self.assertEqual(uses_sdk.attrib.get(android_ns + "minSdkVersion"), "24")
            self.assertEqual(uses_sdk.attrib.get(android_ns + "targetSdkVersion"), "28")

            uses_perms = {el.attrib.get(android_ns + "name") for el in root.findall("uses-permission")}
            for perm in phone_permissions:
                self.assertIn(perm, uses_perms, f"Missing permission {perm} in {mode_name} manifest")

            app_el = root.find("application")
            self.assertIsNotNone(app_el)

            activities = {el.attrib.get(android_ns + "name"): el for el in app_el.findall("activity")}
            self.assertIn("com.agy.ui.MainActivity", activities)
            self.assertEqual(activities["com.agy.ui.MainActivity"].attrib.get(android_ns + "exported"), "false")
            self.assertIn("com.agy.assistant.AgyAssistActivity", activities)

            services = {el.attrib.get(android_ns + "name"): el for el in app_el.findall("service")}
            self.assertIn("com.agy.phone.AgyNotificationListenerService", services)
            for svc in assistant_services:
                self.assertIn(svc, services, f"Missing assistant service {svc} in {mode_name} manifest")

        plugin_json = os.path.join(project_root, "plugins", "phone", "plugin.json")
        self.assertTrue(os.path.isfile(plugin_json), "plugins/phone/plugin.json missing")
        with open(plugin_json, "r", encoding="utf-8") as f:
            plugin_meta = json.load(f)
        self.assertEqual(plugin_meta.get("name"), "phone")

        logo_svg = os.path.join(project_root, "plugins", "phone", "assets", "logo.svg")
        self.assertTrue(os.path.isfile(logo_svg), "plugins/phone/assets/logo.svg missing")
        with open(logo_svg, "r", encoding="utf-8") as f:
            self.assertIn("<svg", f.read())

        skill_md = os.path.join(project_root, "plugins", "phone", "skills", "phone", "SKILL.md")
        self.assertTrue(os.path.isfile(skill_md), "plugins/phone/skills/phone/SKILL.md missing")
        with open(skill_md, "r", encoding="utf-8") as f:
            self.assertTrue(f.read().strip(), "plugins/phone/skills/phone/SKILL.md is empty")

        agy_phone = os.path.join(project_root, "env", "overlay", "bin", "agy-phone")
        self.assertTrue(os.path.isfile(agy_phone), "env/overlay/bin/agy-phone missing")
        self.assertTrue(os.access(agy_phone, os.X_OK), "env/overlay/bin/agy-phone not executable")

        agents_paths = [
            os.path.join(project_root, "modules", "core", "seed", "AGENTS.md"),
            os.path.join(project_root, "config", "AGENTS.md"),
            os.path.join(project_root, "env", "overlay", "etc", "antigravity", "AGENTS.md"),
        ]
        digests = []
        for path in agents_paths:
            self.assertTrue(os.path.isfile(path), f"AGENTS.md missing: {path}")
            with open(path, "rb") as f:
                digests.append(hashlib.sha256(f.read()).hexdigest())
        self.assertEqual(len(set(digests)), 1, f"AGENTS.md copies do not match: {dict(zip(agents_paths, digests))}")

        for patch_rel in (
            os.path.join("web", "generated", "patches", "assistant_bridge.js"),
            os.path.join("web", "generated", "patches", "phone_assistant_settings.js"),
        ):
            patch_path = os.path.join(project_root, patch_rel)
            self.assertTrue(os.path.isfile(patch_path), f"Missing web patch: {patch_rel}")
            self.assertGreater(os.path.getsize(patch_path), 0, f"Empty web patch: {patch_rel}")


if __name__ == "__main__":
    unittest.main()
