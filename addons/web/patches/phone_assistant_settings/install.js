/**
 * patches/phone_assistant_settings/install.js - Default Digital Assistant &
 * Phone Mode permissions status panel and Settings entry point backed by AndroidBridge.
 */
var global = typeof window !== 'undefined' ? window : this;

if (!global.__AG_PHONE_ASSISTANT_SETTINGS__) {
  global.__AG_PHONE_ASSISTANT_SETTINGS__ = true;

  var STYLE_ID = 'agy-phone-assistant-settings-style';
  var BACKDROP_ATTR = 'data-agy-phone-settings';
  var TRIGGER_TEST_ID = 'settings-nav-item-PhoneAssistant';
  var REFRESH_DELAY_MS = 250;

  var panelOpen = false;
  var backdropEl = null;
  var dialogEl = null;
  var bodyEl = null;
  var lastCapabilities = null;
  var refreshTimer = null;
  var scanScheduled = false;
  var observerInstalled = false;
  var lifecycleBound = false;

  function getDoc() {
    return typeof document !== 'undefined' ? document : null;
  }

  function getBridge() {
    var addons = global.AndroidAddons || null;
    if (addons && typeof addons.getPhoneCapabilities === 'function') {
      return addons;
    }
    return global.Android || global.AndroidBridge || addons || null;
  }

  function getBridgeToken() {
    return String(global.__AG_NATIVE_BRIDGE_TOKEN__ || '');
  }

  function hasCapabilitiesBridge() {
    var bridge = getBridge();
    return Boolean(bridge && typeof bridge.getPhoneCapabilities === 'function');
  }

  function normalizeCapabilities(parsed) {
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return null;
    }
    if (Object.keys(parsed).length === 0) {
      return null;
    }
    var perms = (parsed.permissions && typeof parsed.permissions === 'object') ? parsed.permissions : {};
    var elev = (parsed.elevation && typeof parsed.elevation === 'object') ? parsed.elevation : {};
    return {
      ok: parsed.ok !== false,
      error: typeof parsed.error === 'string' ? parsed.error : '',
      default_assistant: Boolean(parsed.default_assistant),
      notification_listener_connected: Boolean(parsed.notification_listener_connected),
      permissions: {
        read_contacts: Boolean(perms.read_contacts),
        call_phone: Boolean(perms.call_phone),
        send_sms: Boolean(perms.send_sms),
        record_audio: Boolean(perms.record_audio),
        write_settings: Boolean(perms.write_settings),
        dnd_access: Boolean(perms.dnd_access),
        notification_listener: Boolean(perms.notification_listener)
      },
      elevation: {
        root_available: Boolean(elev.root_available !== undefined ? elev.root_available : elev.root),
        shizuku_available: Boolean(elev.shizuku_available !== undefined ? elev.shizuku_available : elev.shizuku)
      }
    };
  }

  function getCapabilities() {
    var bridge = getBridge();
    var token = getBridgeToken();
    if (!bridge || !token || typeof bridge.getPhoneCapabilities !== 'function') {
      return null;
    }
    try {
      var raw = bridge.getPhoneCapabilities(token);
      if (raw === null || raw === undefined || raw === '') {
        return null;
      }
      var parsed = (typeof raw === 'string') ? JSON.parse(raw) : raw;
      return normalizeCapabilities(parsed);
    } catch (e) {
      if (typeof console !== 'undefined' && console.warn) {
        console.warn('[AGY_PHONE_SETTINGS] failed to parse phone capabilities', e);
      }
      return null;
    }
  }

  function scheduleRefresh() {
    if (typeof setTimeout !== 'function') {
      refresh();
      return;
    }
    if (refreshTimer !== null && typeof clearTimeout === 'function') {
      clearTimeout(refreshTimer);
    }
    refreshTimer = setTimeout(function () {
      refreshTimer = null;
      refresh();
    }, REFRESH_DELAY_MS);
  }

  function openTarget(target) {
    var cleanTarget = String(target || '').trim();
    if (!cleanTarget) {
      return false;
    }
    var bridge = getBridge();
    var token = getBridgeToken();
    if (!bridge || !token) {
      return false;
    }
    var ok = false;
    try {
      if (typeof bridge.openPhonePermissionSettings === 'function') {
        ok = Boolean(bridge.openPhonePermissionSettings(token, cleanTarget));
      } else if (cleanTarget === 'assistant' && typeof bridge.openAssistantSettings === 'function') {
        bridge.openAssistantSettings(token);
        ok = true;
      }
    } catch (e) {
      if (typeof console !== 'undefined' && console.warn) {
        console.warn('[AGY_PHONE_SETTINGS] openTarget failed for ' + cleanTarget, e);
      }
      ok = false;
    }
    scheduleRefresh();
    return ok;
  }

  function ensureStyles(doc) {
    if (!doc || typeof doc.createElement !== 'function') return;
    if (typeof doc.getElementById === 'function' && doc.getElementById(STYLE_ID)) return;
    if (typeof doc.querySelector === 'function' && doc.querySelector('style[data-agy="phone-assistant-settings"]')) return;
    var parent = doc.head || doc.documentElement;
    if (!parent || typeof parent.appendChild !== 'function') return;

    var st = doc.createElement('style');
    st.id = STYLE_ID;
    st.setAttribute('data-agy', 'phone-assistant-settings');
    st.textContent =
      '.agy-pa-backdrop{' +
        'position:fixed;inset:0;z-index:9500;display:flex;align-items:center;justify-content:center;' +
        'padding:16px;background:rgba(0,0,0,0.62);box-sizing:border-box;' +
      '}' +
      '.agy-pa-dialog{' +
        'width:100%;max-width:560px;max-height:88vh;display:flex;flex-direction:column;' +
        'overflow:hidden;border-radius:14px;' +
        'border:1px solid var(--card-border,rgba(148,163,184,0.28));' +
        'background:var(--background,#101010);color:var(--foreground,#e2e8f0);' +
        'box-shadow:0 20px 50px rgba(0,0,0,0.48);' +
        'font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;' +
      '}' +
      '.agy-pa-header{' +
        'display:flex;align-items:flex-start;justify-content:space-between;gap:12px;' +
        'padding:14px 16px;border-bottom:1px solid var(--border,rgba(148,163,184,0.2));' +
        'background:var(--card,#191919);' +
      '}' +
      '.agy-pa-title-wrap{display:flex;flex-direction:column;gap:3px;min-width:0;flex:1;}' +
      '.agy-pa-title{margin:0;font-size:16px;font-weight:600;line-height:1.3;color:var(--foreground,#e2e8f0);}' +
      '.agy-pa-subtitle{margin:0;font-size:12px;line-height:1.35;color:var(--muted-foreground,#94a3b8);}' +
      '.agy-pa-hdr-actions{display:flex;align-items:center;gap:6px;flex-shrink:0;}' +
      '.agy-pa-body{' +
        'overflow-y:auto;padding:14px 16px 18px;display:flex;flex-direction:column;gap:12px;' +
      '}' +
      '.agy-pa-section{' +
        'display:flex;flex-direction:column;border-radius:10px;overflow:hidden;' +
        'background:var(--card,#191919);' +
        'border:1px solid var(--card-border,rgba(148,163,184,0.22));' +
      '}' +
      '.agy-pa-section-hdr{' +
        'display:flex;align-items:center;justify-content:space-between;gap:8px;' +
        'padding:9px 12px;border-bottom:1px solid var(--border,rgba(148,163,184,0.18));' +
        'background:var(--muted,#151515);' +
      '}' +
      '.agy-pa-section-title{' +
        'margin:0;font-size:12px;font-weight:600;letter-spacing:0.03em;text-transform:uppercase;' +
        'color:var(--secondary-foreground,#9d9d9d);' +
      '}' +
      '.agy-pa-row{' +
        'display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap;' +
        'padding:10px 12px;border-bottom:1px solid var(--border,rgba(148,163,184,0.14));' +
      '}' +
      '.agy-pa-row:last-child{border-bottom:none;}' +
      '.agy-pa-row-info{display:flex;flex-direction:column;gap:2px;min-width:150px;flex:1;}' +
      '.agy-pa-row-label{font-size:13px;font-weight:500;line-height:1.35;color:var(--foreground,#e2e8f0);}' +
      '.agy-pa-row-desc{font-size:11.5px;line-height:1.35;color:var(--muted-foreground,#94a3b8);}' +
      '.agy-pa-row-controls{display:flex;align-items:center;gap:8px;flex-wrap:wrap;flex-shrink:0;}' +
      '.agy-pa-badge{' +
        'display:inline-flex;align-items:center;padding:3px 8px;border-radius:9999px;' +
        'font-size:11px;font-weight:600;line-height:1.2;border:1px solid transparent;white-space:nowrap;' +
      '}' +
      '.agy-pa-badge-ok{' +
        'background:rgba(122,174,102,0.16);color:var(--success,#7aae66);' +
        'border-color:rgba(122,174,102,0.42);' +
      '}' +
      '.agy-pa-badge-warn{' +
        'background:rgba(232,151,95,0.16);color:var(--warning,#e8975f);' +
        'border-color:rgba(232,151,95,0.42);' +
      '}' +
      '.agy-pa-badge-muted{' +
        'background:var(--secondary,#272727);color:var(--secondary-foreground,#9d9d9d);' +
        'border-color:var(--card-border,rgba(148,163,184,0.24));' +
      '}' +
      '.agy-pa-btn{' +
        'display:inline-flex;align-items:center;justify-content:center;gap:5px;' +
        'min-height:30px;padding:5px 10px;border-radius:7px;font-size:12px;font-weight:500;' +
        'line-height:1.2;cursor:pointer;white-space:nowrap;' +
        'border:1px solid var(--card-border,rgba(148,163,184,0.32));' +
        'background:var(--secondary,#272727);color:var(--foreground,#e2e8f0);' +
        'transition:opacity 140ms ease;' +
      '}' +
      '.agy-pa-btn:hover{opacity:0.9;}' +
      '.agy-pa-btn-primary{' +
        'background:var(--primary,#007acc);color:var(--primary-foreground,#ffffff);border-color:transparent;' +
      '}' +
      '.agy-pa-btn-ghost{' +
        'background:transparent;border-color:var(--card-border,rgba(148,163,184,0.24));min-width:30px;' +
      '}' +
      '.agy-pa-error{' +
        'padding:10px 12px;border-radius:8px;font-size:12px;line-height:1.4;' +
        'background:rgba(222,85,85,0.14);color:var(--error,#de5555);' +
        'border:1px solid rgba(222,85,85,0.35);' +
      '}' +
      '.agy-pa-nav-btn{' +
        'display:flex;align-items:center;justify-content:space-between;gap:6px;width:100%;' +
        'border-radius:8px;cursor:pointer;border:none;background:transparent;' +
        'color:var(--foreground,inherit);text-align:left;font-size:inherit;outline:none;' +
      '}' +
      '.agy-pa-nav-btn:hover{background:var(--sidebar-muted,rgba(148,163,184,0.12));}' +
      '.agy-pa-nav-pill{' +
        'font-size:10px;font-weight:600;padding:2px 6px;border-radius:9999px;' +
        'background:var(--secondary,#272727);color:var(--secondary-foreground,#9d9d9d);' +
      '}';
    parent.appendChild(st);
  }

  function makeEl(doc, tag, className, text) {
    var el = doc.createElement(tag);
    if (className) {
      el.className = className;
    }
    if (text !== undefined && text !== null) {
      el.textContent = String(text);
    }
    return el;
  }

  function clearChildren(el) {
    if (!el) return;
    if (typeof el.removeChild === 'function') {
      while (el.firstChild) {
        el.removeChild(el.firstChild);
      }
      while (el.children && el.children.length > 0) {
        el.removeChild(el.children[el.children.length - 1]);
      }
    }
    el.textContent = '';
  }

  function makeBadge(doc, statusKey, ok, okText, failText, warnStyle) {
    var cls = 'agy-pa-badge ' + (ok ? 'agy-pa-badge-ok' : (warnStyle ? 'agy-pa-badge-warn' : 'agy-pa-badge-muted'));
    var badge = makeEl(doc, 'span', cls, ok ? okText : failText);
    badge.setAttribute(BACKDROP_ATTR, 'status-' + statusKey);
    badge.setAttribute('data-status-ok', ok ? 'true' : 'false');
    return badge;
  }

  function makeActionButton(doc, actionTarget, label, primary) {
    var btn = makeEl(
      doc,
      'button',
      primary ? 'agy-pa-btn agy-pa-btn-primary' : 'agy-pa-btn',
      label
    );
    btn.type = 'button';
    btn.setAttribute(BACKDROP_ATTR, 'action-' + actionTarget);
    btn.setAttribute('data-testid', 'agy-phone-action-' + actionTarget);
    if (typeof btn.addEventListener === 'function') {
      btn.addEventListener('click', function () {
        openTarget(actionTarget);
      });
    }
    return btn;
  }

  function makeRow(doc, label, desc, badges, actionBtn) {
    var row = makeEl(doc, 'div', 'agy-pa-row');
    var info = makeEl(doc, 'div', 'agy-pa-row-info');
    info.appendChild(makeEl(doc, 'span', 'agy-pa-row-label', label));
    if (desc) {
      info.appendChild(makeEl(doc, 'span', 'agy-pa-row-desc', desc));
    }
    row.appendChild(info);

    var controls = makeEl(doc, 'div', 'agy-pa-row-controls');
    if (Array.isArray(badges)) {
      for (var i = 0; i < badges.length; i++) {
        if (badges[i]) controls.appendChild(badges[i]);
      }
    }
    if (actionBtn) {
      controls.appendChild(actionBtn);
    }
    row.appendChild(controls);
    return row;
  }

  function makeSection(doc, title, headerBtn) {
    var section = makeEl(doc, 'div', 'agy-pa-section');
    var hdr = makeEl(doc, 'div', 'agy-pa-section-hdr');
    hdr.appendChild(makeEl(doc, 'h3', 'agy-pa-section-title', title));
    if (headerBtn) {
      hdr.appendChild(headerBtn);
    }
    section.appendChild(hdr);
    return section;
  }

  function renderPanelBody() {
    var doc = getDoc();
    if (!doc || !bodyEl) return;
    clearChildren(bodyEl);

    var caps = lastCapabilities;
    if (!caps) {
      var unavail = makeEl(
        doc,
        'div',
        'agy-pa-error',
        'Phone capabilities bridge is unavailable. Ensure you are running inside Antigravity Android.'
      );
      unavail.setAttribute(BACKDROP_ATTR, 'unavailable');
      bodyEl.appendChild(unavail);
    } else if (!caps.ok) {
      var errBanner = makeEl(
        doc,
        'div',
        'agy-pa-error',
        caps.error ? ('Unable to read phone capabilities: ' + caps.error) : 'Unable to read phone capabilities.'
      );
      errBanner.setAttribute(BACKDROP_ATTR, 'error');
      bodyEl.appendChild(errBanner);
    }

    var safeCaps = caps || {
      default_assistant: false,
      notification_listener_connected: false,
      permissions: {
        read_contacts: false,
        call_phone: false,
        send_sms: false,
        write_settings: false,
        dnd_access: false,
        notification_listener: false
      },
      elevation: {
        root_available: false,
        shizuku_available: false
      }
    };
    var perms = safeCaps.permissions;
    var elev = safeCaps.elevation;

    // 1. Default Digital Assistant
    var assistSection = makeSection(doc, 'Default Digital Assistant');
    assistSection.appendChild(
      makeRow(
        doc,
        'Digital Assistant Role',
        'Use Antigravity as your device assistant for voice & screen context.',
        [makeBadge(doc, 'default_assistant', safeCaps.default_assistant, 'Active', 'Not Set', true)],
        makeActionButton(doc, 'assistant', 'Set Default Assistant', !safeCaps.default_assistant)
      )
    );
    bodyEl.appendChild(assistSection);

    // 2. Runtime Permissions
    var runtimeSection = makeSection(
      doc,
      'Runtime Permissions',
      makeActionButton(doc, 'app_details', 'App Settings', false)
    );
    runtimeSection.appendChild(
      makeRow(
        doc,
        'READ_CONTACTS',
        'Resolve contact names & phone numbers for calls and SMS.',
        [makeBadge(doc, 'read_contacts', perms.read_contacts, 'Granted', 'Not Granted', true)],
        makeActionButton(doc, 'contacts', 'Grant', !perms.read_contacts)
      )
    );
    runtimeSection.appendChild(
      makeRow(
        doc,
        'CALL_PHONE',
        'Place confirmed phone calls directly without extra dialer tap.',
        [makeBadge(doc, 'call_phone', perms.call_phone, 'Granted', 'Not Granted', true)],
        makeActionButton(doc, 'call', 'Grant', !perms.call_phone)
      )
    );
    runtimeSection.appendChild(
      makeRow(
        doc,
        'SEND_SMS',
        'Send confirmed SMS messages directly from Phone Mode.',
        [makeBadge(doc, 'send_sms', perms.send_sms, 'Granted', 'Not Granted', true)],
        makeActionButton(doc, 'sms', 'Grant', !perms.send_sms)
      )
    );
    bodyEl.appendChild(runtimeSection);

    // 3. Special Access
    var specialSection = makeSection(doc, 'Special Access');
    specialSection.appendChild(
      makeRow(
        doc,
        'WRITE_SETTINGS',
        'Modify system brightness and screen timeout.',
        [makeBadge(doc, 'write_settings', perms.write_settings, 'Granted', 'Not Granted', true)],
        makeActionButton(doc, 'write_settings', 'Open Settings', false)
      )
    );
    specialSection.appendChild(
      makeRow(
        doc,
        'DND / Notification Policy',
        'Toggle Do Not Disturb & ringer modes.',
        [makeBadge(doc, 'dnd_access', perms.dnd_access, 'Granted', 'Not Granted', true)],
        makeActionButton(doc, 'dnd', 'Open Settings', false)
      )
    );
    specialSection.appendChild(
      makeRow(
        doc,
        'Notification Listener',
        'Read active notifications, reply inline, and control media playback.',
        [
          makeBadge(doc, 'notification_listener', perms.notification_listener, 'Enabled', 'Disabled', true),
          makeBadge(
            doc,
            'notification_listener_connected',
            safeCaps.notification_listener_connected,
            'Connected',
            'Disconnected',
            false
          )
        ],
        makeActionButton(doc, 'notification_listener', 'Open Settings', false)
      )
    );
    bodyEl.appendChild(specialSection);

    // 4. Elevated Controls Tier
    var elevSection = makeSection(doc, 'Elevated Controls Tier');
    elevSection.appendChild(
      makeRow(
        doc,
        'Root',
        'Superuser (su) tier for privileged system toggles when granted.',
        [makeBadge(doc, 'root', elev.root_available, 'Available', 'Unavailable', false)],
        null
      )
    );
    elevSection.appendChild(
      makeRow(
        doc,
        'Shizuku',
        'Rootless ADB-privileged rish bridge for Wi-Fi / Bluetooth / settings.',
        [makeBadge(doc, 'shizuku', elev.shizuku_available, 'Available', 'Unavailable', false)],
        null
      )
    );
    bodyEl.appendChild(elevSection);
  }

  function ensurePanelMounted() {
    var doc = getDoc();
    if (!doc || typeof doc.createElement !== 'function') return false;
    var rootTarget = doc.body || doc.documentElement;
    if (!rootTarget || typeof rootTarget.appendChild !== 'function') return false;

    ensureStyles(doc);

    if (backdropEl && backdropEl.parentNode === rootTarget) {
      return true;
    }

    backdropEl = makeEl(doc, 'div', 'agy-pa-backdrop');
    backdropEl.setAttribute(BACKDROP_ATTR, 'backdrop');
    if (backdropEl.style) {
      backdropEl.style.zIndex = '9500';
    }
    if (typeof backdropEl.addEventListener === 'function') {
      backdropEl.addEventListener('click', function (ev) {
        if (ev && ev.target === backdropEl) {
          closePanel();
        }
      });
    }

    dialogEl = makeEl(doc, 'div', 'agy-pa-dialog');
    dialogEl.setAttribute('role', 'dialog');
    dialogEl.setAttribute('aria-modal', 'true');
    dialogEl.setAttribute('aria-label', 'Phone & Assistant Settings');
    dialogEl.setAttribute(BACKDROP_ATTR, 'dialog');
    dialogEl.setAttribute('data-testid', 'agy-phone-assistant-dialog');
    if (dialogEl.style) {
      dialogEl.style.zIndex = '9501';
    }
    if (typeof dialogEl.addEventListener === 'function') {
      dialogEl.addEventListener('keydown', function (ev) {
        if (ev && ev.key === 'Escape') {
          if (typeof ev.stopPropagation === 'function') ev.stopPropagation();
          closePanel();
        }
      });
    }

    var header = makeEl(doc, 'div', 'agy-pa-header');
    var titleWrap = makeEl(doc, 'div', 'agy-pa-title-wrap');
    titleWrap.appendChild(makeEl(doc, 'h2', 'agy-pa-title', 'Phone & Assistant'));
    titleWrap.appendChild(
      makeEl(
        doc,
        'p',
        'agy-pa-subtitle',
        'Default Digital Assistant, Phone Mode permissions, special access, and elevation.'
      )
    );
    header.appendChild(titleWrap);

    var hdrActions = makeEl(doc, 'div', 'agy-pa-hdr-actions');
    var refreshBtn = makeEl(doc, 'button', 'agy-pa-btn', 'Refresh');
    refreshBtn.type = 'button';
    refreshBtn.setAttribute(BACKDROP_ATTR, 'refresh-btn');
    refreshBtn.setAttribute('data-testid', 'agy-phone-refresh-btn');
    if (typeof refreshBtn.addEventListener === 'function') {
      refreshBtn.addEventListener('click', function () {
        refresh();
      });
    }
    hdrActions.appendChild(refreshBtn);

    var closeBtn = makeEl(doc, 'button', 'agy-pa-btn agy-pa-btn-ghost', '\u00d7');
    closeBtn.type = 'button';
    closeBtn.setAttribute('aria-label', 'Close');
    closeBtn.setAttribute('title', 'Close');
    closeBtn.setAttribute(BACKDROP_ATTR, 'close-btn');
    closeBtn.setAttribute('data-testid', 'agy-phone-close-btn');
    if (typeof closeBtn.addEventListener === 'function') {
      closeBtn.addEventListener('click', function () {
        closePanel();
      });
    }
    hdrActions.appendChild(closeBtn);
    header.appendChild(hdrActions);

    bodyEl = makeEl(doc, 'div', 'agy-pa-body');
    bodyEl.setAttribute(BACKDROP_ATTR, 'body');

    dialogEl.appendChild(header);
    dialogEl.appendChild(bodyEl);
    backdropEl.appendChild(dialogEl);
    rootTarget.appendChild(backdropEl);
    return true;
  }

  function refresh() {
    lastCapabilities = getCapabilities();
    if (panelOpen && bodyEl) {
      renderPanelBody();
    }
    return lastCapabilities;
  }

  function openPanel() {
    panelOpen = true;
    lastCapabilities = getCapabilities();
    if (ensurePanelMounted()) {
      renderPanelBody();
    }
    return lastCapabilities;
  }

  function closePanel() {
    panelOpen = false;
    if (refreshTimer !== null && typeof clearTimeout === 'function') {
      clearTimeout(refreshTimer);
      refreshTimer = null;
    }
    if (backdropEl && backdropEl.parentNode && typeof backdropEl.parentNode.removeChild === 'function') {
      backdropEl.parentNode.removeChild(backdropEl);
    }
    backdropEl = null;
    dialogEl = null;
    bodyEl = null;
  }

  function getAttr(el, name) {
    if (!el || typeof el.getAttribute !== 'function') return null;
    return el.getAttribute(name);
  }

  function isInsideScope(el, attrOrTestId, expectedVal) {
    var cur = el;
    while (cur) {
      if (typeof cur.getAttribute === 'function') {
        var val = cur.getAttribute(attrOrTestId);
        if (expectedVal === undefined ? val !== null : val === expectedVal) {
          return true;
        }
      }
      cur = cur.parentElement || cur.parentNode || null;
    }
    return false;
  }

  function isIgnoredMutationNode(node) {
    if (!node) return false;
    return isInsideScope(node, 'data-testid', 'conversation-view') ||
      isInsideScope(node, BACKDROP_ATTR);
  }

  function insertAfter(parent, newNode, refNode) {
    if (!parent) return;
    if (typeof parent.insertBefore === 'function') {
      var next = refNode ? refNode.nextSibling : null;
      if (!next && refNode && parent.children) {
        for (var i = 0; i < parent.children.length; i++) {
          if (parent.children[i] === refNode && i + 1 < parent.children.length) {
            next = parent.children[i + 1];
            break;
          }
        }
      }
      if (next) {
        parent.insertBefore(newNode, next);
        return;
      }
    }
    if (typeof parent.appendChild === 'function') {
      parent.appendChild(newNode);
    }
  }

  function createNavTriggerButton(doc, mobileLayout) {
    var btn = makeEl(
      doc,
      'button',
      mobileLayout
        ? 'agy-pa-nav-btn flex items-center gap-1.5 group mx-1 px-3 py-2.5 rounded-lg cursor-pointer border-none bg-transparent text-left outline-none transition-colors hover:bg-sidebar-muted'
        : 'agy-pa-nav-btn flex items-center gap-1.5 w-full px-2 py-1 rounded-lg cursor-pointer border-none text-left transition-all outline-none hover:bg-sidebar-muted'
    );
    btn.type = 'button';
    btn.setAttribute('data-testid', TRIGGER_TEST_ID);
    btn.setAttribute(BACKDROP_ATTR, 'trigger');
    btn.appendChild(makeEl(doc, 'span', 'flex-1 truncate text-foreground select-none', 'Phone & Assistant'));
    btn.appendChild(makeEl(doc, 'span', 'agy-pa-nav-pill', 'Device'));
    if (typeof btn.addEventListener === 'function') {
      btn.addEventListener('click', function (ev) {
        if (ev && typeof ev.stopPropagation === 'function') {
          ev.stopPropagation();
        }
        openPanel();
      });
    }
    return btn;
  }

  function hasTriggerInside(container) {
    if (!container) return false;
    if (typeof container.querySelector === 'function') {
      if (container.querySelector('[' + BACKDROP_ATTR + '="trigger"]') ||
          container.querySelector('[data-testid="' + TRIGGER_TEST_ID + '"]')) {
        return true;
      }
    }
    if (typeof container.querySelectorAll === 'function') {
      var all = container.querySelectorAll('button');
      for (var i = 0; i < all.length; i++) {
        if (getAttr(all[i], BACKDROP_ATTR) === 'trigger' ||
            getAttr(all[i], 'data-testid') === TRIGGER_TEST_ID) {
          return true;
        }
      }
    }
    return false;
  }

  function collectSettingsNavItems(container) {
    var out = [];
    if (!container || typeof container.querySelectorAll !== 'function') return out;
    var items = null;
    try {
      items = container.querySelectorAll('[data-testid^="settings-nav-item-"]');
    } catch (ignored) {
      items = null;
    }
    if (!items || items.length === 0) {
      // Fallback for simple DOM mocks whose querySelectorAll doesn't support ^= prefix selector
      var btns = container.querySelectorAll('button') || [];
      for (var b = 0; b < btns.length; b++) {
        var tid = getAttr(btns[b], 'data-testid') || '';
        if (tid.indexOf('settings-nav-item-') === 0) {
          out.push(btns[b]);
        }
      }
    } else {
      for (var i = 0; i < items.length; i++) {
        out.push(items[i]);
      }
    }
    return out.filter(function (el) {
      var tid = getAttr(el, 'data-testid') || '';
      return tid !== 'settings-nav-item-Account' && tid !== TRIGGER_TEST_ID;
    });
  }

  function isSettingsHeadingContainer(el) {
    if (!el || typeof el.querySelectorAll !== 'function') return false;
    var headings = el.querySelectorAll('h1, h2, h3, [role="heading"]');
    for (var i = 0; i < headings.length; i++) {
      var text = (headings[i].textContent || '').trim();
      if (text === 'Settings') {
        return true;
      }
    }
    return false;
  }

  function injectTriggerIntoSettingsContainer(doc, container) {
    if (!container || isIgnoredMutationNode(container)) return false;
    if (hasTriggerInside(container)) return false;

    var navItems = collectSettingsNavItems(container);
    if (navItems.length > 0) {
      var lastItem = navItems[navItems.length - 1];
      var parent = lastItem.parentElement || lastItem.parentNode;
      if (!parent) return false;
      var parentClass = String(parent.className || '');
      var isDesktopWrapped = parent.tagName === 'DIV' && parentClass.indexOf('nav-item') >= 0 &&
        (parent.parentElement || parent.parentNode);

      if (isDesktopWrapped) {
        var listParent = parent.parentElement || parent.parentNode;
        if (hasTriggerInside(listParent)) return false;
        var wrap = makeEl(doc, 'div', 'relative group/nav-item mx-2');
        wrap.setAttribute(BACKDROP_ATTR, 'trigger-wrap');
        wrap.appendChild(createNavTriggerButton(doc, false));
        insertAfter(listParent, wrap, parent);
        return true;
      }

      var btn = createNavTriggerButton(doc, true);
      insertAfter(parent, btn, lastItem);
      return true;
    }

    var tid = getAttr(container, 'data-testid') || '';
    var cls = String(container.className || '');
    var isExplicitSettingsRoot = tid === 'settings-sidebar' ||
      cls.indexOf('settings-modal-container') >= 0 ||
      isSettingsHeadingContainer(container);
    if (!isExplicitSettingsRoot) {
      return false;
    }

    var fallbackBtn = createNavTriggerButton(doc, true);
    container.appendChild(fallbackBtn);
    return true;
  }

  function scanSettingsTriggers() {
    if (!hasCapabilitiesBridge()) return 0;
    var doc = getDoc();
    if (!doc || typeof doc.querySelectorAll !== 'function') return 0;
    ensureStyles(doc);

    var injected = 0;
    var sidebars = doc.querySelectorAll('[data-testid="settings-sidebar"]');
    for (var s = 0; s < sidebars.length; s++) {
      if (injectTriggerIntoSettingsContainer(doc, sidebars[s])) {
        injected++;
      }
    }

    var overlays = doc.querySelectorAll('[data-bottom-sheet-popup], .settings-modal-container, [role="dialog"]');
    for (var i = 0; i < overlays.length; i++) {
      if (injectTriggerIntoSettingsContainer(doc, overlays[i])) {
        injected++;
      }
    }
    return injected;
  }

  function scheduleTriggerScan() {
    if (scanScheduled) return;
    scanScheduled = true;
    var run = function () {
      scanScheduled = false;
      scanSettingsTriggers();
    };
    if (typeof global.requestAnimationFrame === 'function') {
      global.requestAnimationFrame(run);
    } else if (typeof setTimeout === 'function') {
      setTimeout(run, 30);
    } else {
      run();
    }
  }

  function bindLifecycleAndObserver() {
    var doc = getDoc();
    if (!lifecycleBound) {
      lifecycleBound = true;
      if (doc && typeof doc.addEventListener === 'function') {
        doc.addEventListener('visibilitychange', function () {
          if (panelOpen && doc.visibilityState !== 'hidden') {
            refresh();
          }
        });
      }
      if (typeof global.addEventListener === 'function') {
        global.addEventListener('focus', function () {
          if (panelOpen) {
            refresh();
          }
        });
        global.addEventListener('agy:host-resume', function () {
          if (panelOpen) {
            refresh();
          }
        });
        global.addEventListener('agy:phone-permissions-updated', function () {
          if (panelOpen) {
            refresh();
          }
        });
      }
    }

    if (!observerInstalled && doc && typeof global.MutationObserver === 'function') {
      var target = doc.body || doc.documentElement;
      if (target) {
        observerInstalled = true;
        try {
          var obs = new global.MutationObserver(function (mutations) {
            if (!hasCapabilitiesBridge()) return;
            for (var i = 0; i < mutations.length; i++) {
              var m = mutations[i];
              if (isIgnoredMutationNode(m.target)) continue;
              var added = m.addedNodes;
              if (!added || added.length === 0) continue;
              for (var j = 0; j < added.length; j++) {
                var node = added[j];
                if (!node || node.nodeType !== 1 || isIgnoredMutationNode(node)) continue;
                scheduleTriggerScan();
                return;
              }
            }
          });
          obs.observe(target, { childList: true, subtree: true });
        } catch (ignored) {}
      }
    }
  }

  function install() {
    bindLifecycleAndObserver();
    scanSettingsTriggers();
  }

  global.__agPhoneAssistantSettings = {
    getCapabilities: getCapabilities,
    openTarget: openTarget,
    openPanel: openPanel,
    closePanel: closePanel,
    refresh: refresh,
    isOpen: function () { return panelOpen; },
    scan: scanSettingsTriggers
  };

  var doc = getDoc();
  if (doc && doc.readyState === 'loading' && typeof doc.addEventListener === 'function') {
    doc.addEventListener('DOMContentLoaded', install, { once: true });
  } else {
    install();
  }
}
