#!/usr/bin/env python3
"""Unit tests for tools/ci/check_core_isolation.py using disposable git repositories."""
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

CI_DIR = os.path.dirname(os.path.abspath(__file__))
if CI_DIR not in sys.path:
    sys.path.insert(0, CI_DIR)

import check_core_isolation as guard  # noqa: E402


def _git(repo: str, *args: str) -> str:
    proc = subprocess.run(
        ["git", *args],
        cwd=repo,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        check=True,
    )
    return proc.stdout.strip()


class TestCoreIsolationGuard(unittest.TestCase):
    def setUp(self):
        self.tmp_dir = tempfile.mkdtemp(prefix="agy_core_guard_test_")
        self.repo = os.path.join(self.tmp_dir, "repo")
        os.makedirs(self.repo)
        _git(self.repo, "init", "-b", "main")
        _git(self.repo, "config", "user.name", "Test User")
        _git(self.repo, "config", "user.email", "test@example.com")

        # Initial upstream core files
        self._write("app/CoreActivity.java", "package com.agy;\npublic class CoreActivity {}\n")
        self._write("app/AndroidManifest.xml", "<manifest><application /></manifest>\n")
        self._write("app/SeamRouter.java", "package com.agy;\npublic class SeamRouter {}\n")
        self._write("app/ThemeCore.java", "package com.agy;\npublic class ThemeCore {}\n")
        _git(self.repo, "add", "-A")
        _git(self.repo, "commit", "-m", "upstream initial")
        _git(self.repo, "branch", "upstream_main")

        # Fork adds config + seam + tracked core fix
        self._write(
            ".github/core-isolation.json",
            json.dumps(
                {
                    "upstream_repo": "salmanbappi/antigravity-android",
                    "upstream_branch": "main",
                    "override_labels": ["core-fix", "upstream-sync", "release"],
                    "seam_override_labels": ["core-seam", "core-fix"],
                    "allowed_core_seams": ["app/SeamRouter.java"],
                    "tracked_core_fixes": ["app/ThemeCore.java"],
                },
                indent=2,
            ),
        )
        self._write("app/SeamRouter.java", "package com.agy;\npublic class SeamRouter { /* hook */ }\n")
        self._write("app/ThemeCore.java", "package com.agy;\npublic class ThemeCore { /* fix */ }\n")
        _git(self.repo, "add", "-A")
        _git(self.repo, "commit", "-m", "fork setup")
        self.base_sha = _git(self.repo, "rev-parse", "HEAD")

    def tearDown(self):
        shutil.rmtree(self.tmp_dir, ignore_errors=True)

    def _write(self, rel_path: str, content: str) -> None:
        full = os.path.join(self.repo, rel_path)
        os.makedirs(os.path.dirname(full), exist_ok=True)
        with open(full, "w", encoding="utf-8") as f:
            f.write(content)

    def test_addon_importing_core_passes_pr_check(self):
        self._write(
            "addons/NewAddon.java",
            "package com.agy.addons;\nimport com.agy.CoreActivity;\npublic class NewAddon { CoreActivity a; }\n",
        )
        _git(self.repo, "add", "-A")
        _git(self.repo, "commit", "-m", "feat(addon): add isolated addon importing core")

        rc = guard.main(
            [
                "--repo-root", self.repo,
                "pr-check",
                "--base", self.base_sha,
                "--head", "HEAD",
                "--upstream-ref", "upstream_main",
            ]
        )
        self.assertEqual(rc, 0)

    def test_touching_core_file_fails_pr_check_without_label(self):
        self._write("app/AndroidManifest.xml", "<manifest><application><!-- edited --></application></manifest>\n")
        _git(self.repo, "add", "-A")
        _git(self.repo, "commit", "-m", "bad addon touching manifest")

        rc = guard.main(
            [
                "--repo-root", self.repo,
                "pr-check",
                "--base", self.base_sha,
                "--head", "HEAD",
                "--upstream-ref", "upstream_main",
            ]
        )
        self.assertEqual(rc, 1)

        # Adding core-fix label explicitly approves the intentional core change.
        rc_labeled = guard.main(
            [
                "--repo-root", self.repo,
                "pr-check",
                "--base", self.base_sha,
                "--head", "HEAD",
                "--upstream-ref", "upstream_main",
                "--labels", "core-fix",
            ]
        )
        self.assertEqual(rc_labeled, 0)

    def test_seam_label_allows_seam_only_not_arbitrary_core(self):
        self._write("app/SeamRouter.java", "package com.agy;\npublic class SeamRouter { /* updated */ }\n")
        _git(self.repo, "add", "-A")
        _git(self.repo, "commit", "-m", "update seam")

        # Without core-seam label -> blocked
        rc_blocked = guard.main(
            [
                "--repo-root", self.repo,
                "pr-check",
                "--base", self.base_sha,
                "--head", "HEAD",
                "--upstream-ref", "upstream_main",
            ]
        )
        self.assertEqual(rc_blocked, 1)

        # With core-seam label -> allowed
        rc_seam = guard.main(
            [
                "--repo-root", self.repo,
                "pr-check",
                "--base", self.base_sha,
                "--head", "HEAD",
                "--upstream-ref", "upstream_main",
                "--labels", "core-seam",
            ]
        )
        self.assertEqual(rc_seam, 0)

        # Also touching CoreActivity with only core-seam label -> still blocked
        self._write("app/CoreActivity.java", "package com.agy;\npublic class CoreActivity { int x; }\n")
        _git(self.repo, "add", "-A")
        _git(self.repo, "commit", "-m", "also touch core activity")
        rc_mixed = guard.main(
            [
                "--repo-root", self.repo,
                "pr-check",
                "--base", self.base_sha,
                "--head", "HEAD",
                "--upstream-ref", "upstream_main",
                "--labels", "core-seam",
            ]
        )
        self.assertEqual(rc_mixed, 1)

    def test_drift_audit_ratchet_and_conflict_detection(self):
        # Clean fork state with only approved seam + tracked fix -> passes
        rc_clean = guard.main(
            [
                "--repo-root", self.repo,
                "drift-audit",
                "--head", "HEAD",
                "--upstream-ref", "upstream_main",
                "--fail-on-conflict",
            ]
        )
        self.assertEqual(rc_clean, 0)

        # Introduce unapproved core drift -> fails ratchet
        self._write("app/CoreActivity.java", "package com.agy;\npublic class CoreActivity { int drift; }\n")
        _git(self.repo, "add", "-A")
        _git(self.repo, "commit", "-m", "unapproved drift")
        rc_drift = guard.main(
            [
                "--repo-root", self.repo,
                "drift-audit",
                "--head", "HEAD",
                "--upstream-ref", "upstream_main",
            ]
        )
        self.assertEqual(rc_drift, 1)

        # Simulate conflicting upstream edit on ThemeCore.java
        _git(self.repo, "checkout", "upstream_main")
        self._write("app/ThemeCore.java", "package com.agy;\npublic class ThemeCore { /* upstream edit */ }\n")
        _git(self.repo, "add", "-A")
        _git(self.repo, "commit", "-m", "upstream conflict on ThemeCore")
        _git(self.repo, "checkout", "main")
        _git(self.repo, "reset", "--hard", self.base_sha)

        rc_conflict = guard.main(
            [
                "--repo-root", self.repo,
                "drift-audit",
                "--head", "HEAD",
                "--upstream-ref", "upstream_main",
                "--fail-on-conflict",
            ]
        )
        self.assertEqual(rc_conflict, 1)


if __name__ == "__main__":
    unittest.main()
