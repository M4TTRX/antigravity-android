# Fork Add-ons Architecture

This directory houses fork-specific add-ons (Digital Assistant, Phone Mode, and future extensions) kept **isolated from upstream core app files** (`salmanbappi/antigravity-android`) so upstream updates merge cleanly with minimal or zero conflicts.

## Design Rules

1. **Never edit upstream core app files for an add-on.**
   - Importing core Java/JS/Python symbols from add-on code is encouraged.
   - Modifying files tracked by `salmanbappi/antigravity-android` `main` is blocked in PR CI by [`.github/workflows/core-isolation-guard.yml`](../.github/workflows/core-isolation-guard.yml) unless explicitly labeled (`core-fix`, `upstream-sync`, `release`).
2. **Use the fixed extension seams:**
   - **AndroidManifest:** Add `addons/<name>/manifest.fragment.xml` — merged automatically into `build/AndroidManifest.xml` by `addons/build_hooks.py` (invoked by `modules/builder/01_gen_config.py`).
   - **Web JS patches:** Add `addons/web/<name>.manifest` + `addons/web/patches/...` — built into `assets/web/generated/addons/` and injected into staged `assets/web/index.html` by `addons/build_hooks.py` (invoked by `modules/builder/05_stage_assets.py`).
   - **Agent rules (`AGENTS.md`):** Add `addons/<name>/AGENTS.addon.md` — appended into staged `assets/runtime/seed/AGENTS.md` and `assets/env/overlay/etc/antigravity/AGENTS.md` with refreshed cryptographic manifests.
   - **System Gateway handlers:** Register in `app/src/main/java/com/agy/addons/AddonGatewayRouter.java` (invoked via fallback seam in `GatewayDispatcher.java`).
   - **WebView JS bridge:** Expose methods on `app/src/main/java/com/agy/addons/AddonBridge.java` (`window.AndroidAddons`, attached via 1-line seam in `WebViewFactory.java`).
   - **Activity lifecycle / permissions:** Add hooks in `app/src/main/java/com/agy/addons/ActivityAddonDelegate.java` (invoked via thin 1-line delegates in `MainActivity.java`).
   - **Plugins & CLI:** Drop self-contained plugins in `plugins/<name>/` and shell helpers in `env/overlay/bin/`.
   - **Tests:** Add standalone `addons/tests/*`, `modules/builder/tests/test_*addon*.py`, and `modules/env/tests/test_*.py` files rather than appending to upstream test scripts.

## Bundled Add-ons

### Digital Assistant & Phone Mode
- **Manifest fragment:** `addons/phone/manifest.fragment.xml` (Phone permissions, `AgyAssistActivity`, `AgyVoiceInteractionService`, `AgyVoiceInteractionSessionService`, `AgyRecognitionService`, `AgyNotificationListenerService`).
- **Java packages:** `com.agy.addons.*`, `com.agy.assistant.*`, `com.agy.phone.*`, and Phone Mode handlers in `com.agy.gateway.handlers.*`.
- **Web add-ons (`addons/web/phone_assistant.manifest`):**
  - `assistant_bridge.js` — receives assistant prompts, opt-in screen context, voice triggers, and screenshot attachments.
  - `phone_assistant_settings.js` — injects the **Phone & Assistant** settings panel backed by `window.AndroidAddons`.
- **CLI & Skill:** `env/overlay/bin/agy-phone` + `plugins/phone/` + `addons/phone/AGENTS.addon.md`.

## Running Add-on Tests

```bash
bash addons/tests/run_all.sh
python3 modules/builder/tests/test_phone_addon.py
python3 modules/env/tests/test_agy_phone.py
python3 tools/ci/test_core_isolation.py
```
