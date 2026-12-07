(function(){
/**
 * patches/assistant_bridge/install.js - Receives prompt, opt-in screen context,
 * voice-mode trigger, and opt-in screenshot attachments from native Android
 * Assistant entry points (AgyVoiceInteractionSession / AgyAssistActivity).
 */
var global = typeof window !== 'undefined' ? window : this;
if (!global.__AG_ASSISTANT_BRIDGE__) {
  global.__AG_ASSISTANT_BRIDGE__ = true;

  var COMPOSER_TIMEOUT_MS = 15000;
  var POLL_INTERVAL_MS = 200;

  function isVisible(el) {
    if (!el) return false;
    if (typeof el.getBoundingClientRect === 'function') {
      var rect = el.getBoundingClientRect();
      return Boolean(rect && rect.width > 0 && rect.height > 0);
    }
    return false;
  }

  function findComposerTarget() {
    var doc = global.document;
    if (!doc) return null;
    var active = doc.activeElement;
    if (active && isVisible(active)
        && (active.tagName === 'TEXTAREA' || active.tagName === 'INPUT' || active.isContentEditable)) {
      return active;
    }
    var selectors = ['textarea', '[contenteditable="true"]', '[role="textbox"]'];
    for (var s = 0; s < selectors.length; s++) {
      var list = doc.querySelectorAll(selectors[s]);
      if (list) {
        for (var i = list.length - 1; i >= 0; i--) {
          if (isVisible(list[i])) {
            return list[i];
          }
        }
      }
    }
    return null;
  }

  function waitForComposer(callback, timeoutMs) {
    var existing = findComposerTarget();
    if (existing) {
      callback(existing);
      return;
    }
    var doc = global.document;
    if (!doc) return;
    var deadline = Date.now() + (timeoutMs || COMPOSER_TIMEOUT_MS);
    var done = false;
    var timer = null;
    var observer = null;

    function finish(target) {
      if (done) return;
      done = true;
      if (timer) {
        try { clearTimeout(timer); } catch (ignored) {}
        timer = null;
      }
      if (observer) {
        try { observer.disconnect(); } catch (ignored) {}
        observer = null;
      }
      if (target) {
        callback(target);
      }
    }

    function check() {
      if (done) return;
      var target = findComposerTarget();
      if (target) {
        finish(target);
        return;
      }
      if (Date.now() >= deadline) {
        finish(null);
        return;
      }
      timer = setTimeout(check, POLL_INTERVAL_MS);
    }

    if (typeof global.MutationObserver === 'function' && doc.documentElement) {
      try {
        observer = new global.MutationObserver(function () {
          var target = findComposerTarget();
          if (target) {
            finish(target);
          }
        });
        observer.observe(doc.documentElement, { childList: true, subtree: true });
      } catch (ignored) {}
    }

    timer = setTimeout(check, POLL_INTERVAL_MS);
  }

  function setComposerValue(el, text) {
    if (!el) return false;
    try {
      if (typeof el.focus === 'function') {
        el.focus();
      }
    } catch (ignored) {}

    var tag = el.tagName ? String(el.tagName).toUpperCase() : '';
    if (tag === 'TEXTAREA' || tag === 'INPUT') {
      try {
        var proto = tag === 'TEXTAREA'
          ? (global.HTMLTextAreaElement && global.HTMLTextAreaElement.prototype)
          : (global.HTMLInputElement && global.HTMLInputElement.prototype);
        var desc = proto ? Object.getOwnPropertyDescriptor(proto, 'value') : null;
        if (desc && typeof desc.set === 'function') {
          desc.set.call(el, text);
        } else {
          el.value = text;
        }
      } catch (ignored) {
        el.value = text;
      }
    } else {
      el.textContent = text;
    }

    if (typeof el.dispatchEvent === 'function') {
      var Ev = typeof global.Event === 'function' ? global.Event : null;
      try {
        el.dispatchEvent(Ev ? new Ev('input', { bubbles: true }) : { type: 'input', bubbles: true });
      } catch (ignored) {}
      try {
        el.dispatchEvent(Ev ? new Ev('change', { bubbles: true }) : { type: 'change', bubbles: true });
      } catch (ignored) {}
    }
    return true;
  }

  function findVisibleButtonByKeyword(keywords) {
    var doc = global.document;
    if (!doc || typeof doc.querySelectorAll !== 'function') return null;
    var buttons = doc.querySelectorAll('button, [role="button"]');
    if (!buttons) return null;
    for (var i = buttons.length - 1; i >= 0; i--) {
      var btn = buttons[i];
      if (!btn || btn.disabled || !isVisible(btn)) continue;
      var label = (
        (btn.getAttribute && (btn.getAttribute('aria-label') || btn.getAttribute('title') || btn.getAttribute('data-testid'))) || ''
      ).toLowerCase();
      var text = (btn.textContent || '').toLowerCase();
      for (var k = 0; k < keywords.length; k++) {
        if (label.indexOf(keywords[k]) >= 0 || text.indexOf(keywords[k]) >= 0) {
          return btn;
        }
      }
    }
    return null;
  }

  function triggerSend(composer) {
    var doc = global.document;
    if (doc && typeof doc.querySelectorAll === 'function') {
      var submitBtns = doc.querySelectorAll('button[type="submit"]');
      if (submitBtns) {
        for (var i = submitBtns.length - 1; i >= 0; i--) {
          if (!submitBtns[i].disabled && isVisible(submitBtns[i])) {
            submitBtns[i].click();
            return true;
          }
        }
      }
    }
    var sendBtn = findVisibleButtonByKeyword(['send']);
    if (sendBtn && typeof sendBtn.click === 'function') {
      sendBtn.click();
      return true;
    }
    if (composer && typeof composer.dispatchEvent === 'function') {
      var KE = typeof global.KeyboardEvent === 'function' ? global.KeyboardEvent : null;
      try {
        var ev = KE
          ? new KE('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true })
          : { type: 'keydown', key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };
        composer.dispatchEvent(ev);
        return true;
      } catch (ignored) {}
    }
    return false;
  }

  function triggerVoiceMode() {
    var voiceBtn = findVisibleButtonByKeyword(['voice', 'microphone', 'mic']);
    if (voiceBtn && typeof voiceBtn.click === 'function') {
      voiceBtn.click();
      return true;
    }
    return false;
  }

  function formatAssistantText(payload) {
    if (!payload || typeof payload !== 'object') return '';
    var parts = [];
    var meta = [];
    if (payload.sourcePackage) {
      meta.push('App: ' + String(payload.sourcePackage));
    }
    if (payload.webUrl) {
      meta.push('URL: ' + String(payload.webUrl));
    }
    if (meta.length > 0) {
      parts.push('[' + meta.join(' | ') + ']');
    }
    if (payload.screenText) {
      parts.push('[Screen Context]\n' + String(payload.screenText));
    }
    var header = parts.join('\n');
    var prompt = payload.prompt ? String(payload.prompt).trim() : '';
    if (header && prompt) {
      return header + '\n\n' + prompt;
    }
    return header || prompt;
  }

  global.__agQueueAssistantImage = function (base64, mimeType, filename) {
    if (!base64) return false;
    var type = mimeType || 'image/png';
    var name = filename || 'assistant_screen.png';
    waitForComposer(function () {
      if (typeof global.__agPasteImage === 'function') {
        global.__agPasteImage(base64, type, name);
      }
    }, COMPOSER_TIMEOUT_MS);
    return true;
  };

  global.__agHandleAssistantPayload = function (payload) {
    if (!payload || typeof payload !== 'object') return false;
    var formatted = formatAssistantText(payload);
    waitForComposer(function (composer) {
      if (formatted) {
        setComposerValue(composer, formatted);
      }
      if (payload.startVoice) {
        setTimeout(triggerVoiceMode, 60);
      } else if (payload.autoSend && formatted) {
        setTimeout(function () {
          triggerSend(composer);
        }, 80);
      }
    }, COMPOSER_TIMEOUT_MS);
    return true;
  };

  try {
    if (global.__AG_PENDING_ASSISTANT_IMAGE__) {
      var pendingImg = global.__AG_PENDING_ASSISTANT_IMAGE__;
      global.__AG_PENDING_ASSISTANT_IMAGE__ = null;
      if (pendingImg && pendingImg.base64) {
        global.__agQueueAssistantImage(pendingImg.base64, pendingImg.mimeType, pendingImg.filename);
      }
    }
    if (global.__AG_PENDING_ASSISTANT_PAYLOAD__) {
      var pendingPayload = global.__AG_PENDING_ASSISTANT_PAYLOAD__;
      global.__AG_PENDING_ASSISTANT_PAYLOAD__ = null;
      global.__agHandleAssistantPayload(pendingPayload);
    }
  } catch (e) {
    if (typeof console !== 'undefined' && console.warn) {
      console.warn('[AGY_ASSIST] pending payload drain failed', e);
    }
  }
}


})();
