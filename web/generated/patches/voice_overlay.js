(function(){
/**
 * patches/voice_overlay/install.js - Tracks the active live-voice pill in the DOM
 * and syncs active/muted/state to AndroidBridge.onVoiceStateChanged so the native
 * floating overlay pill mirrors the in-app orb colors and controls.
 */
var global = typeof window !== 'undefined' ? window : this;
if (!global.__AG_VOICE_OVERLAY_INSTALLED__) {
  global.__AG_VOICE_OVERLAY_INSTALLED__ = true;

  var lastKey = null;
  var checkScheduled = false;

  function getBridge() {
    return global.Android || global.AndroidBridge || null;
  }

  function findMuteButton() {
    if (typeof document === 'undefined') return null;
    return document.querySelector('[data-testid="voice-mute-button"]');
  }

  function findEndButton() {
    if (typeof document === 'undefined') return null;
    return document.querySelector('[data-testid="voice-end-button"]');
  }

  function detectVoiceState(active, muted) {
    if (!active) return 'off';
    if (muted) return 'muted';
    var statusSlot = document.querySelector('[data-testid="voice-status-slot"]');
    if (statusSlot) {
      var txt = (statusSlot.textContent || '').toLowerCase();
      if (txt.indexOf('connect') !== -1) return 'connecting';
      if (txt.indexOf('speak') !== -1 || txt.indexOf('reply') !== -1 || txt.indexOf('talk') !== -1) {
        return 'speaking';
      }
    }
    var speedReveal = document.querySelector('[data-testid="voice-speed-reveal"]');
    if (speedReveal && speedReveal.className && String(speedReveal.className).indexOf('grid-cols-[0fr]') !== -1) {
      return 'connecting';
    }
    return 'listening';
  }

  function syncVoiceState() {
    checkScheduled = false;
    var btn = findMuteButton();
    var active = !!btn;
    var muted = active ? (btn.getAttribute('aria-pressed') === 'true') : false;
    var state = detectVoiceState(active, muted);
    var key = active + ':' + muted + ':' + state;
    if (key === lastKey) {
      return;
    }
    lastKey = key;
    try {
      var bridge = getBridge();
      var token = global.__AG_NATIVE_BRIDGE_TOKEN__ || '';
      if (bridge && typeof bridge.onVoiceStateChanged === 'function') {
        bridge.onVoiceStateChanged(token, active, muted, state);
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
      attributes: true,
      attributeFilter: ['aria-pressed', 'data-testid', 'class']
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
