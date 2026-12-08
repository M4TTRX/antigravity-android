#!/usr/bin/env bash
# Run all fork add-on tests (build hooks + web add-on bundles).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "=== [1/2] Add-on Build Hooks Unit Tests ==="
python3 "$SCRIPT_DIR/test_build_hooks.py"

echo "=== [2/2] Web Add-on Behavioral Tests ==="
bash "$SCRIPT_DIR/test_web_addons.sh"

echo "=== ALL ADD-ON TESTS PASSED ==="
