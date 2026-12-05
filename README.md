# CapriCore Android (v1.3.1 Port)

Complete native Android port of **CapriCore v1.3.1** (`com.caprichooms.capricore`, `compileSdk 35`, `minSdk 26`, `targetSdk 35`).

## Key Capabilities
- **Portrait Mobile WebView HUD**: Served cleanly from `https://appassets.androidplatform.net/` with custom `?c=` hair/outfit recoloring (`CapriAvatarRecolor`), animations, lip-sync, CRT/Glitch FX, Avatar Gallery, themes, memories, private PIN vault, timers, and 1-column mobile Settings (`#settings-divider` hidden).
- **Cloud Brain API**: Encrypted API keys (`EncryptedSharedPreferences`), URL normalization, 8s `/models` auto-discovery dropdown, persistent drafts, and presets for Google Gemini (`gemini-3.5-flash-lite`), Groq, OpenRouter, OpenAI, DeepSeek, and Custom endpoints.
- **Cloud Voice Engine & Sentence Pipelining**: Fish Audio (`reference_id` + `model: "s2.1-pro-free"`), ElevenLabs, OpenAI-Compatible TTS, and Android `TextToSpeech` fallback, plus native `SpeechRecognizer` mic input.
- **Floating Overlay (`CapriOverlayService`)**: Speaks out loud & animates mouth lip-sync outside the app, snaps across all 8 edge poses, reacts to crown headpats with hearts, teleports with Lightning or Sandevistan FX, provides 1-tap Touch-Lock, local `MediaPlayer` / Spotify / YouTube Music awareness, app launching, and deferred Android 14+ `MediaProjection` Screen Watch (`3/5/10/15/30s`).

## Building Debug APK via GitHub Actions
1. Push the contents of this archive to a GitHub repository.
2. Open the **Actions** tab and run **Build CapriCore Android APK** (`.github/workflows/build-apk.yml`).
3. Download the built `capricore-android-debug-apk` artifact (`app-debug.apk`).
