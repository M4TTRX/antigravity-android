#!/usr/bin/env bash
# Build and verify fork web add-on bundles (assistant_bridge.js, phone_assistant_settings.js)
# without touching core web/tests/selftest.sh.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP_DIR="${TMPDIR:-${HOME:-.}/.tmp}"
mkdir -p "$TMP_DIR"
TMP="$(mktemp -d "$TMP_DIR/agy-web-addons-test.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT

python3 "$ROOT/addons/build_hooks.py" build-web "$TMP/addons_web"

# Verify no double IIFE wrappers in generated add-on bundles
for f in "$TMP"/addons_web/*.js; do
    [ -f "$f" ] || continue
    if awk '
        BEGIN { iife_opens = 0; in_block = 0 }
        {
            line = $0
            if (in_block) {
                if (line ~ /\*\//) { sub(/^.*\*\//, "", line); in_block = 0 }
                else next
            }
            if (line ~ /\/\*/) { sub(/\/\*.*$/, "", line); in_block = 1 }
            sub(/^[ \t]+/, "", line)
            if (line ~ /^\(function/) iife_opens++
        }
        END { if (iife_opens > 1) exit 0; exit 1 }
    ' "$f"; then
        echo "Double IIFE wrapper detected in $f" >&2
        exit 1
    fi
done

if command -v node >/dev/null 2>&1; then
    # Behavioral test: patches/assistant_bridge.js drains pending assistant
    # payload & screenshot image, formats screen context into the composer, and
    # supports startVoice clicks.
    node - "$TMP/addons_web/assistant_bridge.js" <<'EOF'
const fs = require('fs');
const vm = require('vm');
const assert = require('assert');

const code = fs.readFileSync(process.argv[2], 'utf8');

const inputEvents = [];
let voiceClicked = 0;

const textarea = {
  tagName: 'TEXTAREA',
  value: '',
  getBoundingClientRect: () => ({ width: 300, height: 60 }),
  focus() {},
  dispatchEvent(ev) {
    inputEvents.push(ev.type);
    return true;
  }
};

const voiceBtn = {
  tagName: 'BUTTON',
  disabled: false,
  textContent: '',
  getBoundingClientRect: () => ({ width: 40, height: 40 }),
  getAttribute(k) {
    return k === 'aria-label' ? 'Voice Mode' : null;
  },
  click() {
    voiceClicked++;
  }
};

const pastedImages = [];
const mockDocument = {
  activeElement: textarea,
  documentElement: {},
  querySelectorAll(sel) {
    if (sel === 'textarea') return [textarea];
    if (sel.indexOf('button') >= 0) return [voiceBtn];
    return [];
  }
};

const sandbox = {
  console,
  document: mockDocument,
  Event: function (type, init) { return Object.assign({ type }, init); },
  setTimeout: (fn) => { fn(); return 1; },
  clearTimeout: () => {},
  __agPasteImage(b64, mimeType, filename) {
    pastedImages.push({ b64, mimeType, filename });
    return true;
  },
  __AG_PENDING_ASSISTANT_PAYLOAD__: {
    prompt: 'Summarize this page',
    sourcePackage: 'com.android.chrome',
    webUrl: 'https://example.com/docs',
    screenText: 'Heading\nParagraph body',
    startVoice: false,
    autoSend: false
  },
  __AG_PENDING_ASSISTANT_IMAGE__: {
    base64: 'iVBORw0KGgo=',
    mimeType: 'image/png',
    filename: 'assistant_screen.png'
  }
};
sandbox.window = sandbox;
sandbox.globalThis = sandbox;

vm.runInNewContext(code, sandbox);

assert.strictEqual(sandbox.__AG_PENDING_ASSISTANT_PAYLOAD__, null, 'pending payload must be drained');
assert.strictEqual(sandbox.__AG_PENDING_ASSISTANT_IMAGE__, null, 'pending image must be drained');
assert.ok(textarea.value.includes('App: com.android.chrome'), 'composer text must include sourcePackage');
assert.ok(textarea.value.includes('URL: https://example.com/docs'), 'composer text must include webUrl');
assert.ok(textarea.value.includes('[Screen Context]\nHeading\nParagraph body'), 'composer text must include screenText');
assert.ok(textarea.value.endsWith('Summarize this page'), 'composer text must include prompt');
assert.ok(inputEvents.includes('input'), 'input event must fire when updating composer');
assert.strictEqual(pastedImages.length, 1, 'pending screenshot must be forwarded to __agPasteImage');
assert.strictEqual(pastedImages[0].b64, 'iVBORw0KGgo=');
assert.strictEqual(pastedImages[0].filename, 'assistant_screen.png');

sandbox.__agHandleAssistantPayload({ startVoice: true });
assert.strictEqual(voiceClicked, 1, 'startVoice payload must click visible Voice button');
EOF

    # Behavioral test: patches/phone_assistant_settings.js passes bridge token,
    # injects Settings entry trigger, renders live capability badges, dispatches all
    # permission/settings targets on click, auto-refreshes, and is double-load idempotent.
    node - "$TMP/addons_web/phone_assistant_settings.js" <<'EOF'
const fs = require('fs');
const vm = require('vm');
const assert = require('assert');

const code = fs.readFileSync(process.argv[2], 'utf8');

function createDomEnv() {
  const docListeners = new Map();
  const winListeners = new Map();

  function makeEl(tag, attrs = {}, text = '') {
    const attrMap = new Map();
    const listeners = new Map();
    const el = {
      tagName: String(tag).toUpperCase(),
      nodeType: 1,
      id: attrs.id || '',
      className: attrs.className || '',
      type: attrs.type || '',
      style: {},
      parentNode: null,
      parentElement: null,
      children: [],
      ownerDocument: null,
      _text: text,
      get firstChild() {
        return this.children[0] || null;
      },
      get nextSibling() {
        if (!this.parentNode) return null;
        const idx = this.parentNode.children.indexOf(this);
        return (idx >= 0 && idx + 1 < this.parentNode.children.length)
          ? this.parentNode.children[idx + 1]
          : null;
      },
      setAttribute(k, v) {
        const sv = String(v);
        attrMap.set(k, sv);
        if (k === 'id') this.id = sv;
        if (k === 'class') this.className = sv;
      },
      getAttribute(k) {
        return attrMap.has(k) ? attrMap.get(k) : null;
      },
      hasAttribute(k) {
        return attrMap.has(k);
      },
      appendChild(child) {
        child.parentNode = this;
        child.parentElement = this;
        child.ownerDocument = this.ownerDocument;
        this.children.push(child);
        return child;
      },
      insertBefore(newNode, refNode) {
        newNode.parentNode = this;
        newNode.parentElement = this;
        newNode.ownerDocument = this.ownerDocument;
        const idx = this.children.indexOf(refNode);
        if (idx >= 0) this.children.splice(idx, 0, newNode);
        else this.children.push(newNode);
        return newNode;
      },
      removeChild(child) {
        const idx = this.children.indexOf(child);
        if (idx >= 0) {
          this.children.splice(idx, 1);
          child.parentNode = null;
          child.parentElement = null;
        }
        return child;
      },
      addEventListener(type, fn) {
        if (!listeners.has(type)) listeners.set(type, []);
        listeners.get(type).push(fn);
      },
      dispatchEvent(ev) {
        const e = Object.assign({ target: this }, ev);
        for (const fn of (listeners.get(e.type) || [])) fn(e);
        return true;
      },
      click() {
        this.dispatchEvent({ type: 'click', stopPropagation() {} });
      },
      matches(sel) {
        return sel.split(',').some((raw) => {
          const s = raw.trim();
          if (!s) return false;
          if (s === 'button' || s === 'h1' || s === 'h2' || s === 'h3') {
            return this.tagName === s.toUpperCase();
          }
          if (s === '.settings-modal-container') {
            return this.className.split(/\s+/).includes('settings-modal-container');
          }
          const prefixAttr = s.match(/^\[([^=^]+)\^="([^"]+)"\]$/);
          if (prefixAttr) {
            const val = this.getAttribute(prefixAttr[1]);
            return val !== null && val.startsWith(prefixAttr[2]);
          }
          const eqAttr = s.match(/^\[([^=\]]+)="([^"]+)"\]$/);
          if (eqAttr) {
            return this.getAttribute(eqAttr[1]) === eqAttr[2];
          }
          const hasAttr = s.match(/^\[([^\]]+)\]$/);
          if (hasAttr) {
            return this.hasAttribute(hasAttr[1]);
          }
          return false;
        });
      },
      querySelectorAll(sel) {
        const out = [];
        const walk = (n) => {
          for (const ch of n.children) {
            if (ch.matches(sel)) out.push(ch);
            walk(ch);
          }
        };
        walk(this);
        return out;
      },
      querySelector(sel) {
        return this.querySelectorAll(sel)[0] || null;
      }
    };
    for (const [k, v] of Object.entries(attrs)) {
      if (k !== 'id' && k !== 'className' && k !== 'type') {
        attrMap.set(k, String(v));
      }
    }
    if (attrs.id) attrMap.set('id', String(attrs.id));
    Object.defineProperty(el, 'textContent', {
      get() {
        if (this.children.length === 0) return this._text;
        return this._text + this.children.map((c) => c.textContent).join('');
      },
      set(v) {
        this._text = String(v);
        this.children = [];
      }
    });
    return el;
  }

  const head = makeEl('head');
  const body = makeEl('body');
  const mockDoc = {
    readyState: 'complete',
    visibilityState: 'visible',
    head,
    body,
    documentElement: body,
    createElement(tag) {
      const el = makeEl(tag);
      el.ownerDocument = mockDoc;
      return el;
    },
    getElementById(id) {
      const inHead = head.children.find((c) => c.id === id);
      if (inHead) return inHead;
      return body.querySelectorAll('style, div').find((c) => c.id === id) || null;
    },
    querySelector: (sel) => head.querySelector(sel) || body.querySelector(sel),
    querySelectorAll: (sel) => body.querySelectorAll(sel),
    addEventListener(type, fn) {
      if (!docListeners.has(type)) docListeners.set(type, []);
      docListeners.get(type).push(fn);
    },
    dispatchEvent(ev) {
      for (const fn of (docListeners.get(ev.type) || [])) fn(ev);
      return true;
    }
  };
  head.ownerDocument = mockDoc;
  body.ownerDocument = mockDoc;

  return {
    makeEl,
    head,
    body,
    mockDoc,
    winListeners
  };
}

// 1. Full bridge lifecycle, Settings trigger injection, panel badges, clicks, refresh, and double-load idempotency.
{
  const env = createDomEnv();
  const settingsSheet = env.makeEl('div', { 'data-bottom-sheet-popup': '', 'data-sheet-depth': '0' });
  const navGeneral = env.makeEl('button', { 'data-testid': 'settings-nav-item-General' }, 'General');
  const navAppearance = env.makeEl('button', { 'data-testid': 'settings-nav-item-Appearance' }, 'Appearance');
  const footer = env.makeEl('div', { className: 'footer' });
  const navAccount = env.makeEl('button', { 'data-testid': 'settings-nav-item-Account' }, 'Account');
  footer.appendChild(navAccount);
  settingsSheet.appendChild(navGeneral);
  settingsSheet.appendChild(navAppearance);
  settingsSheet.appendChild(footer);
  env.body.appendChild(settingsSheet);

  const capState = {
    ok: true,
    default_assistant: false,
    notification_listener_connected: false,
    permissions: {
      read_contacts: true,
      call_phone: false,
      send_sms: true,
      record_audio: true,
      write_settings: false,
      dnd_access: true,
      notification_listener: false
    },
    elevation: {
      root_available: false,
      shizuku_available: true
    }
  };

  const capTokens = [];
  const openCalls = [];

  const sandbox = {
    console,
    document: env.mockDoc,
    __AG_NATIVE_BRIDGE_TOKEN__: 'phone-tok-secret',
    AndroidBridge: {
      getPhoneCapabilities(tok) {
        capTokens.push(tok);
        if (tok !== 'phone-tok-secret') return '{}';
        return JSON.stringify(capState);
      },
      openPhonePermissionSettings(tok, target) {
        openCalls.push({ tok, target });
        return tok === 'phone-tok-secret';
      }
    },
    setTimeout: (fn) => { fn(); return 1; },
    clearTimeout: () => {},
    addEventListener(type, fn) {
      if (!env.winListeners.has(type)) env.winListeners.set(type, []);
      env.winListeners.get(type).push(fn);
    },
    dispatchEvent(ev) {
      for (const fn of (env.winListeners.get(ev.type) || [])) fn(ev);
      return true;
    }
  };
  sandbox.window = sandbox;
  sandbox.self = sandbox;
  sandbox.globalThis = sandbox;

  vm.runInNewContext(code, sandbox);

  const api = sandbox.__agPhoneAssistantSettings;
  assert.ok(api, '__agPhoneAssistantSettings must be exposed');
  assert.strictEqual(typeof api.getCapabilities, 'function');
  assert.strictEqual(typeof api.openTarget, 'function');
  assert.strictEqual(typeof api.openPanel, 'function');
  assert.strictEqual(typeof api.closePanel, 'function');
  assert.strictEqual(typeof api.refresh, 'function');

  // Verify Settings trigger injected cleanly (once, not in Account footer)
  const triggers = settingsSheet.querySelectorAll('[data-agy-phone-settings="trigger"]');
  assert.strictEqual(triggers.length, 1, 'Phone & Assistant trigger must be injected once in Settings');
  assert.strictEqual(footer.querySelector('[data-agy-phone-settings="trigger"]'), null, 'must not inject into Account footer');

  // Verify getCapabilities passes token and returns structured object
  const caps = api.getCapabilities();
  assert.ok(capTokens.length >= 1 && capTokens.every((t) => t === 'phone-tok-secret'), 'getPhoneCapabilities must receive bridge token');
  assert.strictEqual(caps.default_assistant, false);
  assert.strictEqual(caps.permissions.read_contacts, true);
  assert.strictEqual(caps.permissions.call_phone, false);
  assert.strictEqual(caps.permissions.send_sms, true);
  assert.strictEqual(caps.permissions.write_settings, false);
  assert.strictEqual(caps.permissions.dnd_access, true);
  assert.strictEqual(caps.permissions.notification_listener, false);
  assert.strictEqual(caps.notification_listener_connected, false);
  assert.strictEqual(caps.elevation.root_available, false);
  assert.strictEqual(caps.elevation.shizuku_available, true);

  // Open panel via Settings trigger click
  triggers[0].click();
  const dialog = env.body.querySelector('[data-agy-phone-settings="dialog"]');
  assert.ok(dialog, 'clicking Settings trigger must open Phone & Assistant panel');
  assert.strictEqual(api.isOpen(), true);

  const badgeOk = (key) => {
    const el = dialog.querySelector(`[data-agy-phone-settings="status-${key}"]`);
    assert.ok(el, `missing status badge for ${key}`);
    return el.getAttribute('data-status-ok');
  };
  assert.strictEqual(badgeOk('default_assistant'), 'false');
  assert.strictEqual(badgeOk('read_contacts'), 'true');
  assert.strictEqual(badgeOk('call_phone'), 'false');
  assert.strictEqual(badgeOk('send_sms'), 'true');
  assert.strictEqual(badgeOk('write_settings'), 'false');
  assert.strictEqual(badgeOk('dnd_access'), 'true');
  assert.strictEqual(badgeOk('notification_listener'), 'false');
  assert.strictEqual(badgeOk('notification_listener_connected'), 'false');
  assert.strictEqual(badgeOk('root'), 'false');
  assert.strictEqual(badgeOk('shizuku'), 'true');

  // Click all action buttons and verify token + target
  const expectedTargets = [
    'assistant',
    'notification_listener',
    'write_settings',
    'dnd',
    'contacts',
    'call',
    'sms',
    'app_details'
  ];
  for (const tgt of expectedTargets) {
    const btn = dialog.querySelector(`[data-agy-phone-settings="action-${tgt}"]`);
    assert.ok(btn, `missing action button for target ${tgt}`);
    btn.click();
  }
  assert.deepStrictEqual(
    openCalls,
    expectedTargets.map((t) => ({ tok: 'phone-tok-secret', target: t })),
    'every action button must call openPhonePermissionSettings(token, target)'
  );

  // Mutate capabilities and test manual Refresh + visibilitychange + focus auto-refresh
  capState.default_assistant = true;
  capState.permissions.call_phone = true;
  capState.permissions.notification_listener = true;
  capState.notification_listener_connected = true;
  capState.elevation.root_available = true;
  const refreshBtn = dialog.querySelector('[data-agy-phone-settings="refresh-btn"]');
  assert.ok(refreshBtn, 'Refresh button must exist');
  refreshBtn.click();
  assert.strictEqual(badgeOk('default_assistant'), 'true');
  assert.strictEqual(badgeOk('call_phone'), 'true');
  assert.strictEqual(badgeOk('notification_listener'), 'true');
  assert.strictEqual(badgeOk('notification_listener_connected'), 'true');
  assert.strictEqual(badgeOk('root'), 'true');

  capState.permissions.write_settings = true;
  env.mockDoc.visibilityState = 'visible';
  env.mockDoc.dispatchEvent({ type: 'visibilitychange' });
  assert.strictEqual(badgeOk('write_settings'), 'true', 'visibilitychange must auto-refresh badges');

  capState.permissions.dnd_access = false;
  sandbox.dispatchEvent({ type: 'focus' });
  assert.strictEqual(badgeOk('dnd_access'), 'false', 'focus must auto-refresh badges');

  // Double-load idempotency check
  const capCallsBeforeReload = capTokens.length;
  const openCallsBeforeReload = openCalls.length;
  vm.runInNewContext(code, sandbox);
  assert.strictEqual(
    settingsSheet.querySelectorAll('[data-agy-phone-settings="trigger"]').length,
    1,
    'double-load must not duplicate Settings trigger'
  );
  assert.strictEqual(
    env.body.querySelectorAll('[data-agy-phone-settings="dialog"]').length,
    1,
    'double-load must not duplicate dialog'
  );
  assert.strictEqual(capTokens.length, capCallsBeforeReload, 'double-load must be a no-op');
  dialog.querySelector('[data-agy-phone-settings="action-assistant"]').click();
  assert.strictEqual(openCalls.length, openCallsBeforeReload + 1, 'double-load must not double-bind listeners');

  // Close panel via close button
  const closeBtn = dialog.querySelector('[data-agy-phone-settings="close-btn"]');
  assert.ok(closeBtn, 'Close button must exist');
  closeBtn.click();
  assert.strictEqual(api.isOpen(), false);
  assert.strictEqual(env.body.querySelector('[data-agy-phone-settings="dialog"]'), null, 'close button must remove dialog');
}

// 2. Fallback check: openTarget('assistant') falls back to openAssistantSettings(token) when openPhonePermissionSettings is absent.
{
  const env = createDomEnv();
  const assistCalls = [];
  const sandbox = {
    console,
    document: env.mockDoc,
    __AG_NATIVE_BRIDGE_TOKEN__: 'legacy-tok',
    AndroidBridge: {
      getPhoneCapabilities: () => JSON.stringify({ ok: true, default_assistant: false }),
      openAssistantSettings: (tok) => assistCalls.push(tok)
    },
    setTimeout: (fn) => { fn(); return 1; },
    clearTimeout: () => {}
  };
  sandbox.window = sandbox;
  sandbox.self = sandbox;
  sandbox.globalThis = sandbox;
  vm.runInNewContext(code, sandbox);

  const ok = sandbox.__agPhoneAssistantSettings.openTarget('assistant');
  assert.strictEqual(ok, true, 'openTarget(assistant) fallback must return true');
  assert.deepStrictEqual(assistCalls, ['legacy-tok'], 'openAssistantSettings fallback must receive bridge token');
}
EOF

    # Verify dedicated window.AndroidAddons bridge is preferred over window.Android/AndroidBridge.
    node - "$TMP/addons_web/phone_assistant_settings.js" <<'EOF'
const fs = require('fs');
const vm = require('vm');
const assert = require('assert');
const code = fs.readFileSync(process.argv[2], 'utf8');
let addonCapCalls = 0;
let addonOpenCalls = 0;
let coreCalls = 0;
const sandbox = {
  console,
  __AG_NATIVE_BRIDGE_TOKEN__: 'tok-addons',
  AndroidAddons: {
    getPhoneCapabilities: (tok) => { addonCapCalls++; assert.strictEqual(tok, 'tok-addons'); return JSON.stringify({ ok: true, default_assistant: true }); },
    openPhonePermissionSettings: (tok, target) => { addonOpenCalls++; return target === 'assistant'; }
  },
  Android: {
    getPhoneCapabilities: () => { coreCalls++; return '{}'; }
  },
  setTimeout: (fn) => { fn(); return 1; },
  clearTimeout: () => {}
};
sandbox.window = sandbox;
sandbox.self = sandbox;
sandbox.globalThis = sandbox;
vm.runInNewContext(code, sandbox);
const caps = sandbox.__agPhoneAssistantSettings.getCapabilities();
assert.strictEqual(caps.default_assistant, true, 'must read capabilities from window.AndroidAddons');
assert.strictEqual(sandbox.__agPhoneAssistantSettings.openTarget('assistant'), true);
assert.ok(addonCapCalls >= 1, 'AndroidAddons.getPhoneCapabilities must be called');
assert.strictEqual(addonOpenCalls, 1, 'AndroidAddons.openPhonePermissionSettings must be called once');
assert.strictEqual(coreCalls, 0, 'core Android bridge must not be called when AndroidAddons is present');
EOF
fi

echo "web addons selftest: OK"
