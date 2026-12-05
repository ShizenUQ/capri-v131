(() => {
  'use strict';

  const pendingCalls = new Map();
  const eventListeners = new Set();
  let nextCallSeq = 1;

  window.__CAPRI_ANDROID__ = true;

  window.__capriResolveCall = (callId, value) => {
    const entry = pendingCalls.get(callId);
    if (!entry) return;
    pendingCalls.delete(callId);
    clearTimeout(entry.timer);
    entry.resolve(value);
  };

  window.__capriRejectCall = (callId, message) => {
    const entry = pendingCalls.get(callId);
    if (!entry) return;
    pendingCalls.delete(callId);
    clearTimeout(entry.timer);
    entry.reject(new Error(typeof message === 'string' && message ? message : 'Bridge error'));
  };

  window.__capriDispatchEvent = (payload) => {
    for (const listener of eventListeners) {
      try {
        listener(payload);
      } catch (err) {
        console.error('[CapriAndroidBridge] listener error:', err);
      }
    }
    try {
      window.dispatchEvent(new CustomEvent('capri:event', { detail: payload }));
    } catch {}
  };

  const LONG_TIMEOUT_METHODS = new Set([
    'send',
    'sendAttachments',
    'testInferenceApi',
    'testVoiceApi',
    'previewVoice',
    'askObservedScreen',
    'askScreen',
    'testInitiative',
  ]);

  const NETWORK_GUARD_METHODS = new Set([
    'discoverModels',
    'testInferenceApi',
    'testVoiceApi',
  ]);

  function invokeNative(method, args) {
    const nativeBridge = window.__CapriNative;
    if (!nativeBridge || typeof nativeBridge.invoke !== 'function') {
      return Promise.resolve({ ok: true });
    }
    const callId = `c_${nextCallSeq++}_${Date.now()}`;
    const timeoutMs = NETWORK_GUARD_METHODS.has(method)
      ? 10000
      : LONG_TIMEOUT_METHODS.has(method)
        ? 45000
        : 12000;

    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        if (!pendingCalls.has(callId)) return;
        pendingCalls.delete(callId);
        reject(new Error(`Request timed out (${method})`));
      }, timeoutMs);

      pendingCalls.set(callId, { resolve, reject, timer });
      try {
        nativeBridge.invoke(callId, String(method), JSON.stringify(args ?? []));
      } catch (err) {
        pendingCalls.delete(callId);
        clearTimeout(timer);
        reject(err);
      }
    });
  }

  const explicitMethods = {
    onEvent(callback) {
      if (typeof callback !== 'function') {
        throw new TypeError('Expected callback');
      }
      eventListeners.add(callback);
      return () => {
        eventListeners.delete(callback);
      };
    },
    onState(callback) {
      return explicitMethods.onEvent(callback);
    },
    isAndroid() {
      return true;
    },
  };

  const proxy = new Proxy(explicitMethods, {
    get(target, prop) {
      if (typeof prop === 'symbol') return undefined;
      if (Object.prototype.hasOwnProperty.call(target, prop)) {
        return target[prop];
      }
      return (...args) => invokeNative(prop, args);
    },
    has() {
      return true;
    },
  });

  if (!window.capri) {
    Object.defineProperty(window, 'capri', {
      value: Object.freeze(proxy),
      writable: false,
      configurable: false,
    });
  }
})();
