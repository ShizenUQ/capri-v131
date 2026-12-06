// CapriCore Android Mobile Enhancements (Loaded alongside app.js & settings-app.mjs)
document.documentElement.dataset.android = 'true';

const isSettingsPage = document.body.classList.contains('settings-window');
const api = window.capri;

// Desktop-only Settings sections stripped cleanly on Android
const PC_ONLY_SECTIONS = new Set([
  'models',
  'resources',
  'updates',
  'calls',
  'computer',
  'coding',
  'files',
  'discord',
  'audio',
]);

const ANDROID_API_PROVIDERS = {
  gemini: {
    label: 'Google Gemini',
    url: 'https://generativelanguage.googleapis.com/v1beta/openai',
    model: 'gemini-3.5-flash-lite',
  },
  groq: {
    label: 'Groq (Fast Cloud)',
    url: 'https://api.groq.com/openai/v1',
    model: 'llama-3.3-70b-versatile',
  },
  openrouter: {
    label: 'OpenRouter',
    url: 'https://openrouter.ai/api/v1',
    model: 'google/gemini-2.5-flash',
  },
  openai: {
    label: 'OpenAI',
    url: 'https://api.openai.com/v1',
    model: 'gpt-4o-mini',
  },
  deepseek: {
    label: 'DeepSeek',
    url: 'https://api.deepseek.com',
    model: 'deepseek-chat',
  },
  custom: {
    label: 'Custom OpenAI-Compatible',
    url: '',
    model: '',
  },
};

function setupMainHudEnhancements() {
  const handleActions =
    document.querySelector('#handle .window-actions') ||
    document.querySelector('#handle');
  if (handleActions && !document.getElementById('android-overlay-btn')) {
    const overlayBtn = document.createElement('button');
    overlayBtn.id = 'android-overlay-btn';
    overlayBtn.type = 'button';
    overlayBtn.className = 'android-overlay-pill';
    overlayBtn.textContent = 'Overlay';
    overlayBtn.setAttribute('aria-pressed', 'false');
    overlayBtn.onclick = async () => {
      const next = overlayBtn.getAttribute('aria-pressed') !== 'true';
      const res = await api.toggleOverlay(next).catch(() => ({ overlayActive: next }));
      overlayBtn.setAttribute('aria-pressed', String(Boolean(res?.overlayActive ?? next)));
    };

    const lockBtn = document.createElement('button');
    lockBtn.id = 'android-lock-btn';
    lockBtn.type = 'button';
    lockBtn.className = 'android-overlay-pill';
    lockBtn.textContent = 'Lock';
    lockBtn.setAttribute('aria-pressed', 'false');
    lockBtn.onclick = async () => {
      const next = lockBtn.getAttribute('aria-pressed') !== 'true';
      const res = await api.toggleTouchLock(next).catch(() => ({ locked: next }));
      lockBtn.setAttribute('aria-pressed', String(Boolean(res?.locked ?? next)));
    };

    handleActions.prepend(lockBtn);
    handleActions.prepend(overlayBtn);

    void api.bootstrap?.().then((boot) => {
      if (!boot) return;
      overlayBtn.setAttribute('aria-pressed', String(Boolean(boot.overlayActive)));
      lockBtn.setAttribute('aria-pressed', String(Boolean(boot.overlayTouchLocked)));
    }).catch(() => {});
  }

  // Hook Android SpeechRecognizer transcripts, attachments, voice level & overlay state
  api?.onEvent?.((event) => {
    if (!event || !event.type) return;
    if (event.type === 'overlay.state') {
      const overlayBtn = document.getElementById('android-overlay-btn');
      const lockBtn = document.getElementById('android-lock-btn');
      if (overlayBtn && typeof event.active === 'boolean') {
        overlayBtn.setAttribute('aria-pressed', String(event.active));
      }
      if (lockBtn && typeof event.locked === 'boolean') {
        lockBtn.setAttribute('aria-pressed', String(event.locked));
      }
    }
    if (event.type === 'microphone.transcript' && typeof event.text === 'string') {
      const msgBox = document.getElementById('message');
      if (msgBox) {
        msgBox.value = event.text;
        msgBox.dispatchEvent(new Event('input', { bubbles: true }));
        if (event.final && event.text.trim()) {
          const sendBtn = document.getElementById('send');
          if (sendBtn && !sendBtn.disabled) sendBtn.click();
        }
      }
    }
    if (event.type === 'android.attachments-picked' && Array.isArray(event.items) && event.items.length) {
      const msgBox = document.getElementById('message');
      const prompt = (msgBox?.value || '').trim() || 'Look at this image and tell me what you see.';
      if (msgBox) msgBox.value = '';
      void api.sendAttachments({ text: prompt, attachments: event.items });
    }
    if (event.type === 'voice-level') {
      document.documentElement.style.setProperty('--android-voice-rms', String(event.level ?? 0));
    }
  });
}

function hideDesktopOnlySettingsItems() {
  const navButtons = document.querySelectorAll('[data-section], [data-settings-section]');
  for (const el of navButtons) {
    const sec = el.dataset.section || el.dataset.settingsSection || '';
    if (PC_ONLY_SECTIONS.has(sec)) {
      el.dataset.androidHidden = 'true';
    }
  }
  const navTabCandidates = document.querySelectorAll('#settings-navigation button, #settings-navigation a, #settings-navigation li');
  for (const item of navTabCandidates) {
    const text = (item.textContent || '').trim().toLowerCase();
    if (
      text === 'language model' ||
      text === 'resource monitoring' ||
      text === 'updates' ||
      text === 'calls' ||
      text === 'computer control' ||
      text === 'coding' ||
      text === 'file access' ||
      text === 'discord'
    ) {
      item.dataset.androidHidden = 'true';
    }
  }
}

function enhanceInferencePanel() {
  const providerSelect = document.getElementById('api-provider');
  const urlInput = document.getElementById('api-url');
  const modelInput = document.getElementById('api-model');
  const keyInput = document.getElementById('api-key');
  const saveBtn = document.getElementById('api-save');
  if (!providerSelect || !urlInput || !modelInput || !keyInput) return;
  if (providerSelect.dataset.androidEnhanced === 'true') return;
  providerSelect.dataset.androidEnhanced = 'true';

  // Ensure Groq + Gemini 3.5 Flash Lite presets exist and Lemonade local is removed
  const optLemonade = providerSelect.querySelector('option[value="lemonade"]');
  if (optLemonade) optLemonade.remove();
  if (!providerSelect.querySelector('option[value="groq"]')) {
    const groqOpt = document.createElement('option');
    groqOpt.value = 'groq';
    groqOpt.textContent = 'Groq';
    groqOpt.setAttribute('data-untranslated', '');
    providerSelect.insertBefore(groqOpt, providerSelect.querySelector('option[value="custom"]'));
  }

  // Restore saved draft if user reopened settings
  void api.draftState?.().then((draft) => {
    if (!draft || !draft.inferenceDraft) return;
    const d = draft.inferenceDraft;
    if (d.provider && providerSelect.querySelector(`option[value="${d.provider}"]`)) {
      providerSelect.value = d.provider;
    }
    if (d.baseUrl && !urlInput.value) urlInput.value = d.baseUrl;
    if (d.model && !modelInput.value) modelInput.value = d.model;
    if (d.apiKey && !keyInput.value) keyInput.value = d.apiKey;
  }).catch(() => {});

  const persistDraft = () => {
    void api.draftState?.({
      inferenceDraft: {
        provider: providerSelect.value,
        baseUrl: urlInput.value,
        model: modelInput.value,
        apiKey: keyInput.value,
      },
    });
  };

  providerSelect.addEventListener('change', () => {
    const p = ANDROID_API_PROVIDERS[providerSelect.value];
    if (p) {
      if (p.url) urlInput.value = p.url;
      if (p.model) modelInput.value = p.model;
    }
    persistDraft();
  });
  urlInput.addEventListener('input', persistDraft);
  modelInput.addEventListener('input', persistDraft);
  keyInput.addEventListener('input', persistDraft);

  // Inject Fetch Models dropdown row right beneath #api-model
  if (!document.getElementById('android-model-picker-row')) {
    const row = document.createElement('div');
    row.id = 'android-model-picker-row';
    row.className = 'android-model-picker-row';

    const fetchBtn = document.createElement('button');
    fetchBtn.type = 'button';
    fetchBtn.textContent = 'Fetch /models';

    const select = document.createElement('select');
    select.id = 'android-model-select';
    select.hidden = true;

    const status = document.createElement('span');
    status.className = 'settings-help';

    const runFetch = async () => {
      const k = keyInput.value.trim();
      const base = urlInput.value.trim();
      if (!k || !base) {
        status.textContent = 'Enter Base URL & API key first.';
        return;
      }
      fetchBtn.disabled = true;
      status.textContent = 'Fetching models…';
      try {
        const res = await api.discoverModels({
          baseUrl: base,
          apiKey: k,
          provider: providerSelect.value,
        });
        const list = Array.isArray(res?.models) ? res.models : [];
        select.innerHTML = '';
        for (const id of list) {
          const o = document.createElement('option');
          o.value = id;
          o.textContent = id;
          select.appendChild(o);
        }
        if (list.length) {
          select.hidden = false;
          if (!modelInput.value || !list.includes(modelInput.value)) {
            const preferred = list.find((m) => m.includes('gemini-3.5-flash-lite')) || list[0];
            modelInput.value = preferred;
            select.value = preferred;
          } else {
            select.value = modelInput.value;
          }
          modelInput.dispatchEvent(new Event('input', { bubbles: true }));
          status.textContent = `${list.length} models loaded`;
        } else {
          status.textContent = 'No models returned.';
        }
      } catch (err) {
        status.textContent = err?.message || 'Failed to fetch /models';
      } finally {
        fetchBtn.disabled = false;
      }
    };

    fetchBtn.onclick = runFetch;
    keyInput.addEventListener('blur', () => {
      if (keyInput.value.trim().length >= 16 && urlInput.value.trim()) {
        void runFetch();
      }
    });
    select.onchange = () => {
      modelInput.value = select.value;
      modelInput.dispatchEvent(new Event('input', { bubbles: true }));
      persistDraft();
    };

    row.append(fetchBtn, select, status);
    modelInput.insertAdjacentElement('afterend', row);
  }

  saveBtn?.addEventListener('click', () => {
    void api.draftState?.({ inferenceDraft: null });
  });
}

function enhanceVoiceApiPanel() {
  const provider = document.getElementById('tts-api-provider');
  const voiceInput = document.getElementById('tts-api-voice');
  if (!provider || !voiceInput) return;
  if (provider.dataset.androidEnhanced === 'true') return;
  provider.dataset.androidEnhanced = 'true';

  if (voiceInput.value === '[object Object]') voiceInput.value = '';
}

function enhanceMusicPanel() {
  const panel = document.getElementById('music-listening-panel');
  if (!panel || panel.dataset.androidEnhanced === 'true') return;
  panel.dataset.androidEnhanced = 'true';

  const content = panel.querySelector('.preferences-content');
  if (!content) return;

  const card = document.createElement('div');
  card.className = 'settings-card android-interval-card';
  card.innerHTML = `
    <h3>Android media access</h3>
    <p class="settings-help">Allow Capri to detect Spotify, YouTube Music, and other system players via Notification Access.</p>
    <p id="android-notif-status" role="status" class="settings-help"></p>
    <div class="settings-actions">
      <button id="android-notif-grant" type="button">Grant Notification Access</button>
    </div>
  `;
  content.append(card);

  const status = card.querySelector('#android-notif-status');
  const grantBtn = card.querySelector('#android-notif-grant');
  const refresh = () => {
    void api.musicStatus?.().then((st) => {
      if (!st || !status) return;
      status.textContent = st.notificationAccess
        ? 'Notification access granted — external players connected.'
        : 'Notification access not enabled yet.';
    }).catch(() => {});
  };
  refresh();

  grantBtn?.addEventListener('click', () => {
    void api.openNotificationListenerSettings?.();
  });
}

function enhanceInitiativePanel() {
  const panel = document.getElementById('initiative-panel');
  if (!panel || panel.dataset.androidEnhanced === 'true') return;
  panel.dataset.androidEnhanced = 'true';

  const applyBtn = document.getElementById('initiative-apply');
  if (!applyBtn) return;

  const box = document.createElement('div');
  box.className = 'android-interval-card';
  box.innerHTML = `
    <label for="android-screen-interval">Screen Observation Interval (MediaProjection)</label>
    <div class="android-model-picker-row">
      <select id="android-screen-interval">
        <option value="3">Every 3 seconds (Fast gaming)</option>
        <option value="5">Every 5 seconds</option>
        <option value="10" selected>Every 10 seconds (Balanced)</option>
        <option value="15">Every 15 seconds</option>
        <option value="30">Every 30 seconds (Battery saver)</option>
      </select>
      <button id="android-watch-toggle" type="button">Watch Screen Now</button>
    </div>
  `;
  applyBtn.parentElement?.insertAdjacentElement('beforebegin', box);

  const sel = document.getElementById('android-screen-interval');
  const watchBtn = document.getElementById('android-watch-toggle');

  void api.bootstrap?.().then((boot) => {
    const sec = boot?.initiative?.screenIntervalSec;
    if (sel && sec) sel.value = String(sec);
  }).catch(() => {});

  sel?.addEventListener('change', () => {
    void api.setInitiative({ screenIntervalSec: Number(sel.value) });
  });

  watchBtn?.addEventListener('click', async () => {
    const watching = watchBtn.dataset.active === 'true';
    if (watching) {
      await api.stopScreenWatch();
      watchBtn.dataset.active = 'false';
      watchBtn.textContent = 'Watch Screen Now';
    } else {
      await api.prepareScreenWatch(true);
      watchBtn.dataset.active = 'true';
      watchBtn.textContent = 'Stop Watching';
    }
  });
}

function initAndroidEnhancements() {
  if (isSettingsPage) {
    hideDesktopOnlySettingsItems();
    enhanceInferencePanel();
    enhanceVoiceApiPanel();
    enhanceInitiativePanel();
    enhanceMusicPanel();

    const observer = new MutationObserver(() => {
      hideDesktopOnlySettingsItems();
      enhanceInferencePanel();
      enhanceVoiceApiPanel();
      enhanceInitiativePanel();
      enhanceMusicPanel();
    });
    observer.observe(document.body, { childList: true, subtree: true });
  } else {
    setupMainHudEnhancements();
    enhanceInitiativePanel();
    enhanceMusicPanel();
  }
}

if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', initAndroidEnhancements);
} else {
  initAndroidEnhancements();
}
