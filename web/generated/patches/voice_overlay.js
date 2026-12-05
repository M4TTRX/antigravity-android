(function(){
/**
 * patches/voice_overlay/install.js - Extracts the live [data-testid="voice-pill"]
 * DOM + theme attributes from the WebView and syncs them to AndroidBridge so the
 * floating overlay renders the exact in-app voice pill UI, icons, and colors.
 */
var global = typeof window !== 'undefined' ? window : this;
if (!global.__AG_VOICE_OVERLAY_INSTALLED__) {
  global.__AG_VOICE_OVERLAY_INSTALLED__ = true;

  var lastPayloadKey = null;
  var checkScheduled = false;

  function getBridge() {
    return global.Android || global.AndroidBridge || null;
  }

  function findVoicePill() {
    if (typeof document === 'undefined') return null;
    return document.querySelector('[data-testid="voice-pill"]');
  }

  function findMuteButton() {
    if (typeof document === 'undefined') return null;
    return document.querySelector('[data-testid="voice-mute-button"]');
  }

  function findEndButton() {
    if (typeof document === 'undefined') return null;
    return document.querySelector('[data-testid="voice-end-button"]');
  }

  function syncVoiceState() {
    checkScheduled = false;
    var muteBtn = findMuteButton();
    var pill = findVoicePill();
    var active = !!(muteBtn || pill);
    var muted = muteBtn ? (muteBtn.getAttribute('aria-pressed') === 'true') : false;
    var pillHtml = active && pill ? pill.outerHTML : '';
    var rootEl = typeof document !== 'undefined' ? document.documentElement : null;
    var htmlClass = rootEl ? (rootEl.className || '') : '';
    var htmlStyle = rootEl ? (rootEl.getAttribute('style') || '') : '';
    var payloadKey = active + '|' + muted + '|' + htmlClass + '|' + pillHtml;

    if (payloadKey === lastPayloadKey) {
      return;
    }
    lastPayloadKey = payloadKey;
    try {
      var bridge = getBridge();
      var token = global.__AG_NATIVE_BRIDGE_TOKEN__ || '';
      if (bridge && typeof bridge.onVoicePillUpdated === 'function') {
        bridge.onVoicePillUpdated(token, active, muted, pillHtml, htmlClass, htmlStyle);
      } else if (bridge && typeof bridge.onVoiceStateChanged === 'function') {
        bridge.onVoiceStateChanged(token, active, muted, muted ? 'muted' : 'listening');
      }
    } catch (ignored) {}
  }

  function scheduleSync() {
    if (checkScheduled) return;
    checkScheduled = true;
    setTimeout(syncVoiceState, 60);
  }

  global.__agVoiceOverlay = {
    toggleMute: function () {
      var btn = findMuteButton();
      if (btn) {
        btn.click();
        setTimeout(syncVoiceState, 40);
        return true;
      }
      return false;
    },
    endVoice: function () {
      var btn = findEndButton();
      if (btn) {
        btn.click();
        setTimeout(syncVoiceState, 40);
        return true;
      }
      return false;
    }
  };

  function installObserver() {
    if (typeof document === 'undefined' || !document.body) {
      setTimeout(installObserver, 200);
      return;
    }
    var observer = new MutationObserver(scheduleSync);
    observer.observe(document.body, {
      childList: true,
      subtree: true,
      characterData: true,
      attributes: true,
      attributeFilter: ['aria-pressed', 'data-testid', 'class', 'style']
    });
    syncVoiceState();
  }

  if (typeof document !== 'undefined') {
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', installObserver);
    } else {
      installObserver();
    }
  }
}


})();
