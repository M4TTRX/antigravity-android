#!/usr/bin/env python3
"""
test_auto_update.py - Offline unit tests for modules/runner/auto_update.py.
"""
import io
import os
import struct
import sys
import tempfile
import unittest
import zipfile

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, SCRIPT_DIR)
import auto_update


class TestAutoUpdate(unittest.TestCase):
    def test_upstream_url_regex(self):
        html = (
            '<a href="https://storage.googleapis.com/antigravity-public/'
            'antigravity-hub/2.37.1-9988776655443322/linux-arm/Antigravity.tar.gz">dl</a>'
        )
        m = auto_update.UPSTREAM_URL_RE.search(html)
        self.assertIsNotNone(m)
        self.assertEqual(m.group(1), "2.37.1")
        self.assertEqual(m.group(2), "9988776655443322")

    def test_compute_next_app_version(self):
        # Upstream version bump resets 4th segment (.0) and shifts versionCode cleanly
        self.assertEqual(
            auto_update.compute_next_app_version("2.37.0", "2.36.0.2", 2360002, current_core_ver="2.36.0"),
            ("2.37.0.0", 2370000),
        )
        self.assertEqual(
            auto_update.compute_next_app_version("2.36.1", "2.36.0.2", 2360002, current_core_ver="2.36.0"),
            ("2.36.1.0", 2360100),
        )
        # Same upstream semver (build-id rebuild) increments 4th segment
        self.assertEqual(
            auto_update.compute_next_app_version("2.36.0", "2.36.0.2", 2360002, current_core_ver="2.36.0"),
            ("2.36.0.3", 2360003),
        )

    def test_bump_app_rev(self):
        self.assertEqual(auto_update.bump_app_rev("2.36.0.2", "2.36.0", 2360002), ("2.36.0.3", 2360003))
        self.assertEqual(auto_update.bump_app_rev("3.0.1", "2.36.0", 30001), ("2.36.0.1", 2360001))
        # Guarantees strictly monotonic versionCode even if existing code is ahead
        self.assertEqual(auto_update.bump_app_rev("2.36.0.2", "2.36.0", 2360500), ("2.36.0.3", 2360501))

    def test_extract_embedded_web_zip_and_sync_preserves_custom_files(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as zf:
            zf.writestr("main.js", "console.log('new');")
            zf.writestr("compiled_tailwind.css", "body{}")
            zf.writestr("index.html", "<html>upstream</html>")
            zf.writestr("prism/components/prism-latex.min.js", "/*latex*/")

        fake_bin = b"\x7fELF" + b"\x00" * 128 + buf.getvalue() + b"\x7fELF" + b"\x00" * 64
        with tempfile.TemporaryDirectory() as tmp:
            ext_dir = os.path.join(tmp, "ext")
            web_dir = os.path.join(tmp, "web")
            os.makedirs(web_dir)
            with open(os.path.join(web_dir, "index.html"), "w", encoding="utf-8") as f:
                f.write("<html>custom-android</html>")
            with open(os.path.join(web_dir, "patch_main.py"), "w", encoding="utf-8") as f:
                f.write("# custom")

            n = auto_update.extract_embedded_web_zip(fake_bin, ext_dir)
            self.assertEqual(n, 4)
            synced = auto_update.sync_web_assets(ext_dir, web_dir)
            self.assertEqual(synced, 3)

            with open(os.path.join(web_dir, "index.html"), "r", encoding="utf-8") as f:
                self.assertEqual(f.read(), "<html>custom-android</html>")
            with open(os.path.join(web_dir, "main.js"), "r", encoding="utf-8") as f:
                self.assertEqual(f.read(), "console.log('new');")
            self.assertTrue(os.path.isfile(os.path.join(web_dir, "prism", "components", "prism-latex.min.js")))

    def test_update_app_version_files_inserts_upstream_note_when_missing(self):
        with tempfile.TemporaryDirectory() as tmp:
            os.makedirs(os.path.join(tmp, "config"))
            os.makedirs(os.path.join(tmp, "app", "src", "main"))
            os.makedirs(os.path.join(tmp, ".github", "workflows"))

            with open(os.path.join(tmp, "config", "app.env"), "w", encoding="utf-8") as f:
                f.write("APP_VERSION_NAME=2.36.0.5\nAPP_VERSION_CODE=2360005\nCORE_VERSION=2.36.0\n")
            with open(os.path.join(tmp, "app", "src", "main", "AndroidManifest.xml"), "w", encoding="utf-8") as f:
                f.write('<manifest android:versionCode="2360005" android:versionName="2.36.0.5">\n')
            with open(os.path.join(tmp, "README.md"), "w", encoding="utf-8") as f:
                f.write("App-v2.36.0.5 Core-2.36.0\n")
            with open(os.path.join(tmp, ".github", "workflows", "build-and-release.yml"), "w", encoding="utf-8") as f:
                f.write(
                    "description: 'Release Tag (e.g. v2.36.0.5)'\n"
                    "default: 'v2.36.0.5'\n"
                    "format('Antigravity for Android {0} (Core 2.36.0)', x)\n"
                    "<h3>Antigravity for Android &bull; Core 2.36.0</h3>\n"
                    "            ### What's New in v2.36.0.5 (Antigravity 2.36.0)\n\n"
                    "            * **App Fix:** Custom release bullet.\n"
                    "APP_VERSION_CODE=2360005\n"
                )

            auto_update.update_app_version_files(
                tmp,
                app_ver="2.37.0.0",
                app_code=2370000,
                core_ver="2.37.0",
                build_tag="2.37.0-6712985268387840",
            )
            with open(os.path.join(tmp, ".github", "workflows", "build-and-release.yml"), "r", encoding="utf-8") as f:
                wf = f.read()
            self.assertIn("### What's New in v2.37.0.0 (Antigravity 2.37.0)", wf)
            self.assertIn("            * **Upstream Antigravity 2.37.0:** Updated `language_server` (`2.37.0-6712985268387840`)", wf)
            self.assertIn("            * **App Fix:** Custom release bullet.", wf)
            self.assertIn("APP_VERSION_CODE=2370000", wf)


if __name__ == "__main__":
    unittest.main()
