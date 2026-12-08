#!/usr/bin/env python3
"""
tools/ci/check_core_isolation.py - CI guard ensuring fork add-ons do not modify
upstream core app files (while freely allowing add-on files to import core symbols).

Core app files are discovered dynamically from upstream/main (`git ls-tree`), so
any file added by upstream in future releases is automatically protected.
"""
import argparse
import json
import os
import subprocess
import sys
from typing import Dict, List, Optional, Set, Tuple


def run_git(repo_root: str, args: List[str], check: bool = True) -> subprocess.CompletedProcess:
    return subprocess.run(
        ["git", *args],
        cwd=repo_root,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        check=check,
    )


def load_config(config_path: str) -> Dict:
    with open(config_path, "r", encoding="utf-8") as f:
        return json.load(f)


def list_upstream_files(repo_root: str, upstream_ref: str) -> Set[str]:
    proc = run_git(repo_root, ["ls-tree", "-r", "--name-only", upstream_ref])
    return {line.strip() for line in proc.stdout.splitlines() if line.strip()}


def diff_name_status(repo_root: str, rev_spec: str) -> List[Tuple[str, str]]:
    """Return [(status, path)] for a git diff revision range (handles renames cleanly)."""
    proc = run_git(repo_root, ["diff", "--name-status", "--no-renames", rev_spec])
    entries: List[Tuple[str, str]] = []
    for raw in proc.stdout.splitlines():
        if not raw.strip():
            continue
        parts = raw.split("\t", 1)
        if len(parts) == 2:
            entries.append((parts[0].strip(), parts[1].strip()))
    return entries


def check_live_merge_conflicts(repo_root: str, head_ref: str, upstream_ref: str) -> Tuple[bool, List[str]]:
    """Dry-run 3-way merge using git merge-tree --write-tree without modifying the worktree."""
    proc = run_git(repo_root, ["merge-tree", "--write-tree", head_ref, upstream_ref], check=False)
    if proc.returncode == 0:
        return True, []
    conflicts: List[str] = []
    for line in proc.stdout.splitlines():
        if line.startswith("CONFLICT "):
            conflicts.append(line.strip())
    if not conflicts:
        msg = (proc.stderr or proc.stdout).strip()
        conflicts.append(msg or f"git merge-tree exited with code {proc.returncode}")
    return False, conflicts


def write_summary(summary_path: Optional[str], lines: List[str]) -> None:
    if not summary_path:
        return
    with open(summary_path, "a", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")


def cmd_pr_check(args: argparse.Namespace) -> int:
    repo_root = os.path.abspath(args.repo_root)
    config = load_config(os.path.join(repo_root, args.config))
    upstream_files = list_upstream_files(repo_root, args.upstream_ref)

    labels = {
        lbl.strip().lower()
        for lbl in (args.labels or "").split(",")
        if lbl.strip()
    }
    override_labels = {l.lower() for l in config.get("override_labels", [])}
    seam_override_labels = {l.lower() for l in config.get("seam_override_labels", [])}
    allowed_seams = set(config.get("allowed_core_seams", []))

    has_core_override = bool(labels & override_labels)
    has_seam_override = bool(labels & seam_override_labels)

    changes = diff_name_status(repo_root, f"{args.base}...{args.head}")
    addon_changes: List[Tuple[str, str]] = []
    core_seam_touches: List[Tuple[str, str]] = []
    core_file_touches: List[Tuple[str, str]] = []

    for status, path in changes:
        if path not in upstream_files:
            # Net-new file outside upstream/main -> fork add-on file (imports of core symbols are allowed).
            addon_changes.append((status, path))
        elif path in allowed_seams:
            core_seam_touches.append((status, path))
        else:
            core_file_touches.append((status, path))

    violations: List[Tuple[str, str]] = []
    if not has_core_override:
        violations.extend(core_file_touches)
    if not has_seam_override:
        violations.extend(core_seam_touches)

    summary = [
        "## Core Isolation Guard (PR Check)",
        "",
        f"- **Range:** `{args.base}...{args.head}`",
        f"- **Upstream Core Reference:** `{args.upstream_ref}` ({len(upstream_files)} core files)",
        f"- **PR Labels:** {', '.join(sorted(labels)) if labels else '_(none)_'}",
        f"- **Add-on / Fork Files Changed:** `{len(addon_changes)}` (importing core elements is allowed)",
        f"- **Core Seam Files Touched:** `{len(core_seam_touches)}`",
        f"- **Core App Files Touched:** `{len(core_file_touches)}`",
        "",
    ]

    if violations:
        summary.append("### Blocked Core App File Modifications")
        summary.append("")
        for status, path in violations:
            kind = "core seam" if path in allowed_seams else "core app file"
            summary.append(f"- `{status}` `{path}` ({kind})")
        summary.extend(
            [
                "",
                "**How to resolve:**",
                "- Move add-on logic into `addons/`, `app/src/main/java/com/agy/addons/`, `plugins/`, or standalone test files.",
                "- Use the existing extension seams (`manifest.fragment.xml`, `addons/web/*.manifest`, `AGENTS.addon.md`, `AddonGatewayRouter`, `AddonBridge`, `ActivityAddonDelegate`).",
                f"- If this PR is an intentional core bugfix or upstream sync, add one of these PR labels: `{'`, `'.join(sorted(override_labels))}`.",
                "",
            ]
        )
        print("\n".join(summary))
        write_summary(args.summary_out, summary)
        return 1

    if core_file_touches or core_seam_touches:
        summary.append("### Approved Core Touches (via PR Override Label)")
        for status, path in core_seam_touches + core_file_touches:
            summary.append(f"- `{status}` `{path}`")
        summary.append("")
    else:
        summary.append("All PR changes are cleanly isolated to add-on / fork files.")
        summary.append("")

    print("\n".join(summary))
    write_summary(args.summary_out, summary)
    return 0


def cmd_drift_audit(args: argparse.Namespace) -> int:
    repo_root = os.path.abspath(args.repo_root)
    config = load_config(os.path.join(repo_root, args.config))
    upstream_files = list_upstream_files(repo_root, args.upstream_ref)

    mb_proc = run_git(repo_root, ["merge-base", args.head, args.upstream_ref])
    merge_base = mb_proc.stdout.strip()

    allowed_seams = set(config.get("allowed_core_seams", []))
    tracked_fixes = set(config.get("tracked_core_fixes", []))

    changes = diff_name_status(repo_root, f"{merge_base}..{args.head}")

    addon_files: List[Tuple[str, str]] = []
    seam_files: List[Tuple[str, str]] = []
    tracked_fix_files: List[Tuple[str, str]] = []
    unapproved_core_files: List[Tuple[str, str]] = []

    for status, path in changes:
        if path not in upstream_files:
            addon_files.append((status, path))
        elif path in allowed_seams:
            seam_files.append((status, path))
        elif path in tracked_fixes:
            tracked_fix_files.append((status, path))
        else:
            unapproved_core_files.append((status, path))

    merge_clean, conflicts = check_live_merge_conflicts(repo_root, args.head, args.upstream_ref)

    summary = [
        "## Core Isolation Guard (Fork Drift & Upstream Mergeability Audit)",
        "",
        f"- **Fork HEAD:** `{args.head}`",
        f"- **Upstream Reference:** `{args.upstream_ref}` (merge-base `{merge_base[:12]}`)",
        f"- **Pure Add-on / Fork Files:** `{len(addon_files)}`",
        f"- **Approved Extension Seam Files:** `{len(seam_files)}` / `{len(allowed_seams)}`",
        f"- **Tracked Core Bugfix Files (ratchet):** `{len(tracked_fix_files)}` / `{len(tracked_fixes)}`",
        f"- **Unapproved Core Drift Files:** `{len(unapproved_core_files)}`",
        f"- **Live Upstream Dry-Run Merge:** {'CLEAN (0 conflicts)' if merge_clean else f'CONFLICTS ({len(conflicts)})'}",
        "",
    ]

    if unapproved_core_files:
        summary.append("### Unapproved Core App Drift Detected")
        summary.append("")
        for status, path in unapproved_core_files:
            summary.append(f"- `{status}` `{path}`")
        summary.append("")

    if not merge_clean:
        summary.append("### Upstream Merge Conflicts Detected")
        summary.append("")
        for line in conflicts:
            summary.append(f"- `{line}`")
        summary.append("")

    print("\n".join(summary))
    write_summary(args.summary_out, summary)

    if unapproved_core_files:
        return 1
    if args.fail_on_conflict and not merge_clean:
        return 1
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Core Isolation Guard for fork add-ons")
    parser.add_argument("--repo-root", default=".", help="Path to git repository root")
    parser.add_argument(
        "--config",
        default=".github/core-isolation.json",
        help="Path to core-isolation config relative to repo root",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_pr = sub.add_parser("pr-check", help="Verify PR does not modify core app files")
    p_pr.add_argument("--base", required=True, help="PR base git ref/SHA")
    p_pr.add_argument("--head", required=True, help="PR head git ref/SHA")
    p_pr.add_argument("--upstream-ref", required=True, help="Upstream core git ref (e.g. upstream/main)")
    p_pr.add_argument("--labels", default="", help="Comma-separated PR label names")
    p_pr.add_argument("--summary-out", default="", help="Optional markdown summary output file")
    p_pr.set_defaults(func=cmd_pr_check)

    p_drift = sub.add_parser("drift-audit", help="Audit total fork drift against upstream and dry-run merge")
    p_drift.add_argument("--head", default="HEAD", help="Fork git ref/SHA to audit")
    p_drift.add_argument("--upstream-ref", required=True, help="Upstream core git ref (e.g. upstream/main)")
    p_drift.add_argument("--fail-on-conflict", action="store_true", help="Exit non-zero if upstream merge has conflicts")
    p_drift.add_argument("--summary-out", default="", help="Optional markdown summary output file")
    p_drift.set_defaults(func=cmd_drift_audit)

    return parser


def main(argv: Optional[List[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
