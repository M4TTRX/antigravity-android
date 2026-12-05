(function(){
/**
 * patches/voice_overlay/install.js - Tracks the active live-voice pill in the DOM
 * and syncs active/muted state to AndroidBridge.onVoiceStateChanged so the native
 * floating overlay orb can appear when the user leaves Antigravity (e.g. for Maps).
 */
var global = typeof window !== 'undefined' ? window : this;
if (!global.__AG_VOICE_OVERLAY_INSTALLED__) {
  global.__AG_VOICE_OVERLAY_INSTALLED__ = true;

  var lastActive = null;
  var lastMuted = null;
  var checkScheduled = false;

  function getBridge() {
    return global.Android || global.AndroidBridge || null;
  }

  function findMuteButton() {
    if (typeof document === 'undefined') return null;
    return document.querySelector('[data-testid="voice-mute-button"]');
  }

  function syncVoiceState() {
    checkScheduled = false;
    var btn = findMuteButton();
    var active = !!btn;
    var muted = active ? (btn.getAttribute('aria-pressed') === 'true') : false;
    if (active === lastActive && muted === lastMuted) {
      return;
    }
    lastActive = active;
    lastMuted = muted;
    try {
      var bridge = getBridge();
      var token = global.__AG_NATIVE_BRIDGE_TOKEN__ || '';
      if (bridge && typeof bridge.onVoiceStateChanged === 'function') {
        bridge.onVoiceStateChanged(token, active, muted);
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
      attributes: true,
      attributeFilter: ['aria-pressed', 'data-testid']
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
