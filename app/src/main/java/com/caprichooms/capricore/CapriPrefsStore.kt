package com.caprichooms.capricore

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class CapriPrefsStore(context: Context) {

    private val appContext = context.applicationContext

    private val plainPrefs: SharedPreferences =
        appContext.getSharedPreferences("capri_prefs_v1", Context.MODE_PRIVATE)

    private val encryptedPrefs: SharedPreferences by lazy {
        try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                "capri_secure_keys_v1",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Throwable) {
            appContext.getSharedPreferences("capri_secure_fallback_v1", Context.MODE_PRIVATE)
        }
    }

    private val revisions = mutableMapOf(
        "companion" to plainPrefs.getInt("rev_companion", 1),
        "languages" to plainPrefs.getInt("rev_languages", 1),
        "speech" to plainPrefs.getInt("rev_speech", 1),
        "initiative" to plainPrefs.getInt("rev_initiative", 1)
    )

    fun getRevisionsJson(): JSONObject = JSONObject().apply {
        revisions.forEach { (k, v) -> put(k, v) }
    }

    private fun bumpRevision(group: String): Int {
        val next = (revisions[group] ?: 1) + 1
        revisions[group] = next
        plainPrefs.edit().putInt("rev_$group", next).apply()
        return next
    }

    // ---- API Keys (Encrypted) ----

    fun saveApiKey(connectionId: String, key: String) {
        encryptedPrefs.edit().putString("api_key_$connectionId", key.trim()).apply()
    }

    fun getApiKey(connectionId: String): String =
        encryptedPrefs.getString("api_key_$connectionId", "") ?: ""

    fun removeApiKey(connectionId: String) {
        encryptedPrefs.edit().remove("api_key_$connectionId").apply()
    }

    fun saveVoiceApiKey(key: String) {
        encryptedPrefs.edit().putString("voice_api_key", key.trim()).apply()
    }

    fun getVoiceApiKey(): String =
        encryptedPrefs.getString("voice_api_key", "") ?: ""

    fun removeVoiceApiKey() {
        encryptedPrefs.edit().remove("voice_api_key").apply()
    }

    // ---- Inference API Connections ----

    fun getInferenceConnections(): JSONArray {
        val raw = plainPrefs.getString("inference_connections", null)
        if (raw.isNullOrBlank()) return JSONArray()
        return try {
            JSONArray(raw)
        } catch (_: Throwable) {
            JSONArray()
        }
    }

    fun getActiveInferenceId(): String =
        plainPrefs.getString("active_inference_id", "") ?: ""

    fun setActiveInferenceId(id: String) {
        plainPrefs.edit().putString("active_inference_id", id).apply()
    }

    fun getActiveInferenceConnection(): JSONObject? {
        val id = getActiveInferenceId()
        val arr = getInferenceConnections()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("id") == id) return item
        }
        return if (arr.length() > 0) arr.optJSONObject(0) else null
    }

    fun saveInferenceConnection(input: JSONObject): JSONObject {
        val conn = input.optJSONObject("connection") ?: input
        val rawKey = input.optString("key", conn.optString("apiKey", "")).trim()
        var id = conn.optString("id", "").trim()
        if (id.isEmpty()) id = UUID.randomUUID().toString()

        val provider = conn.optString("provider", "gemini").ifBlank { "custom" }
        val baseUrl = CapriBrainClient.normalizeBaseUrl(
            conn.optString("baseUrl", defaultBaseUrlForProvider(provider))
        )
        val model = conn.optString("model", defaultModelForProvider(provider))
            .ifBlank { defaultModelForProvider(provider) }
        val name = conn.optString("name", "").ifBlank { displayNameForProvider(provider, baseUrl) }

        if (rawKey.isNotEmpty()) {
            saveApiKey(id, rawKey)
        }
        val hasKey = getApiKey(id).isNotEmpty()

        val record = JSONObject().apply {
            put("id", id)
            put("name", name)
            put("provider", provider)
            put("baseUrl", baseUrl)
            put("model", model)
            put("tools", conn.optBoolean("tools", true))
            put("vision", conn.optBoolean("vision", true))
            put("contextLimit", conn.optInt("contextLimit", 128000))
            put("hasKey", hasKey)
        }

        val existing = getInferenceConnections()
        val updated = JSONArray()
        var replaced = false
        for (i in 0 until existing.length()) {
            val item = existing.optJSONObject(i) ?: continue
            if (item.optString("id") == id) {
                updated.put(record)
                replaced = true
            } else {
                updated.put(item)
            }
        }
        if (!replaced) updated.put(record)
        plainPrefs.edit().putString("inference_connections", updated.toString()).apply()

        if (getActiveInferenceId().isEmpty() || input.optBoolean("use", true)) {
            setActiveInferenceId(id)
        }
        return getInferenceApiStatus()
    }

    fun useInferenceConnection(id: String): JSONObject {
        setActiveInferenceId(id)
        return getInferenceApiStatus()
    }

    fun removeInferenceConnection(id: String): JSONObject {
        removeApiKey(id)
        val existing = getInferenceConnections()
        val updated = JSONArray()
        for (i in 0 until existing.length()) {
            val item = existing.optJSONObject(i) ?: continue
            if (item.optString("id") != id) updated.put(item)
        }
        plainPrefs.edit().putString("inference_connections", updated.toString()).apply()
        if (getActiveInferenceId() == id) {
            val nextId = if (updated.length() > 0) updated.optJSONObject(0)?.optString("id", "") ?: "" else ""
            setActiveInferenceId(nextId)
        }
        return getInferenceApiStatus()
    }

    fun getInferenceApiStatus(): JSONObject {
        val active = getActiveInferenceConnection()
        val conns = getInferenceConnections()
        val activeId = active?.optString("id", "") ?: ""
        val sanitized = JSONArray()
        for (i in 0 until conns.length()) {
            val item = conns.optJSONObject(i) ?: continue
            val cid = item.optString("id", "")
            val copy = JSONObject(item.toString()).apply {
                put("hasKey", getApiKey(cid).isNotEmpty())
                put("active", cid == activeId)
            }
            sanitized.put(copy)
        }
        val activeHasKey = activeId.isNotEmpty() && getApiKey(activeId).isNotEmpty()
        return JSONObject().apply {
            put("connections", sanitized)
            put("activeId", activeId)
            put("remote", active != null && activeHasKey)
            put("setupRequired", active == null || !activeHasKey)
            put("model", active?.optString("model", "gemini-3.5-flash-lite") ?: "gemini-3.5-flash-lite")
            put("provider", active?.optString("provider", "gemini") ?: "gemini")
            put("baseUrl", active?.optString("baseUrl", defaultBaseUrlForProvider("gemini")) ?: defaultBaseUrlForProvider("gemini"))
            put("vision", active?.optBoolean("vision", true) ?: true)
            put("tools", active?.optBoolean("tools", true) ?: true)
            put("providerHost", extractHost(active?.optString("baseUrl", "") ?: ""))
            put("startup", getInferenceStartup())
        }
    }

    fun getInferenceSummary(): JSONObject {
        val st = getInferenceApiStatus()
        val remoteReady = st.optBoolean("remote", false)
        return JSONObject().apply {
            put("remote", remoteReady)
            put("vision", st.optBoolean("vision", true))
            put("setupRequired", !remoteReady)
            put("model", st.optString("model", "gemini-3.5-flash-lite"))
            if (remoteReady) {
                put("providerHost", st.optString("providerHost", "generativelanguage.googleapis.com"))
            }
        }
    }

    fun getInferenceStartup(): JSONObject {
        val raw = plainPrefs.getString("inference_startup", null)
        return if (!raw.isNullOrBlank()) {
            try { JSONObject(raw) } catch (_: Throwable) { defaultInferenceStartup() }
        } else {
            defaultInferenceStartup()
        }
    }

    fun setInferenceStartup(value: JSONObject): JSONObject {
        plainPrefs.edit().putString("inference_startup", value.toString()).apply()
        return getInferenceApiStatus()
    }

    private fun defaultInferenceStartup(): JSONObject = JSONObject().apply {
        put("mode", "api")
        put("skipLocalModelOnApi", true)
    }

    // ---- Voice API (External TTS) ----

    fun saveVoiceApi(input: JSONObject): JSONObject {
        val settings = input.optJSONObject("settings") ?: input
        val rawKey = input.optString("key", "").trim()
        if (rawKey.isNotEmpty()) {
            saveVoiceApiKey(rawKey)
        }
        val current = getVoiceApiRaw()
        val provider = settings.optString("provider", current.optString("provider", "fish")).ifBlank { "fish" }
        val defaultUrl = when (provider) {
            "fish" -> "https://api.fish.audio/v1"
            "elevenlabs" -> "https://api.elevenlabs.io/v1"
            else -> "https://api.openai.com/v1"
        }
        val defaultModel = when (provider) {
            "fish" -> "s2.1-pro-free"
            "elevenlabs" -> "eleven_multilingual_v2"
            else -> "gpt-4o-mini-tts"
        }
        val voiceVal = settings.optString("voice", current.optString("voice", "")).trim()
        val stored = JSONObject().apply {
            put("enabled", settings.optBoolean("enabled", current.optBoolean("enabled", false)))
            put("provider", provider)
            put("baseUrl", CapriBrainClient.normalizeBaseUrl(settings.optString("baseUrl", defaultUrl)))
            put("model", settings.optString("model", defaultModel).ifBlank { defaultModel })
            put("voice", voiceVal)
        }
        plainPrefs.edit().putString("voice_api_settings", stored.toString()).apply()
        return getVoiceApiStatus()
    }

    fun removeVoiceApi(): JSONObject {
        removeVoiceApiKey()
        plainPrefs.edit().remove("voice_api_settings").apply()
        return getVoiceApiStatus()
    }

    private fun getVoiceApiRaw(): JSONObject {
        val raw = plainPrefs.getString("voice_api_settings", null)
        return if (!raw.isNullOrBlank()) {
            try { JSONObject(raw) } catch (_: Throwable) { JSONObject() }
        } else {
            JSONObject()
        }
    }

    fun getVoiceApiStatus(): JSONObject {
        val v = getVoiceApiRaw()
        val provider = v.optString("provider", "fish").ifBlank { "fish" }
        val defaultUrl = when (provider) {
            "fish" -> "https://api.fish.audio/v1"
            "elevenlabs" -> "https://api.elevenlabs.io/v1"
            else -> "https://api.openai.com/v1"
        }
        val defaultModel = when (provider) {
            "fish" -> "s2.1-pro-free"
            "elevenlabs" -> "eleven_multilingual_v2"
            else -> "gpt-4o-mini-tts"
        }
        // Strictly return "voice" as a String — never a JSONObject / "[object Object]"
        val voiceStr = v.optString("voice", "")
        val hasKey = getVoiceApiKey().isNotEmpty()
        return JSONObject().apply {
            put("enabled", v.optBoolean("enabled", false))
            put("provider", provider)
            put("baseUrl", v.optString("baseUrl", defaultUrl).ifBlank { defaultUrl })
            put("model", v.optString("model", defaultModel).ifBlank { defaultModel })
            put("voice", voiceStr)
            put("hasKey", hasKey)
            put("loadError", false)
            put("fallbackTts", true)
        }
    }

    // ---- Draft State (never wipe typed Settings fields on close) ----

    fun getDraftState(): JSONObject {
        val raw = plainPrefs.getString("settings_draft_state", null)
        return if (!raw.isNullOrBlank()) {
            try { JSONObject(raw) } catch (_: Throwable) { JSONObject() }
        } else {
            JSONObject()
        }
    }

    fun setDraftState(value: JSONObject): JSONObject {
        plainPrefs.edit().putString("settings_draft_state", value.toString()).apply()
        return value
    }

    // ---- Companion, Theme, Avatar Colors & Layout ----

    fun getCompanionSettings(): JSONObject {
        val raw = plainPrefs.getString("companion_settings", null)
        val base = defaultCompanionSettings()
        if (raw.isNullOrBlank()) return base
        return try {
            mergeJson(base, JSONObject(raw))
        } catch (_: Throwable) {
            base
        }
    }

    fun setCompanionSettings(value: JSONObject): JSONObject {
        val payload = value.optJSONObject("payload") ?: value
        val merged = mergeJson(getCompanionSettings(), payload)
        plainPrefs.edit().putString("companion_settings", merged.toString()).apply()
        val rev = bumpRevision("companion")
        return JSONObject().apply {
            put("revision", rev)
            put("settings", merged)
        }
    }

    private fun defaultCompanionSettings(): JSONObject = JSONObject().apply {
        put("microphoneOnStart", false)
        put("showStarterTips", true)
        put("theme", JSONObject().apply {
            put("preset", "capri")
        })
        put("glitch", JSONObject().apply {
            put("enabled", true)
            put("intensity", 0.55)
            put("crt", true)
        })
        put("teleport", JSONObject().apply {
            put("style", "lightning")
            put("color", "#68eeff")
            put("intensity", 0.8)
            put("sound", "spark")
            put("sandevistanCopies", 5)
            put("sandevistanHoldMs", 420)
            put("sandevistanHue", 188)
            put("sandevistanHueStep", 24)
            put("sandevistanTint", 0.72)
        })
        put("avatarColors", JSONObject().apply {
            put("enabled", false)
            put("hair", "#2bf2d6")
            put("greenBody", "#2af598")
            put("redBody", "#ff003d")
        })
        put("motion", JSONObject().apply {
            put("enabled", true)
            put("amplitude", 6)
            put("periodSec", 10)
        })
    }

    fun getAvatarColors(): JSONObject =
        getCompanionSettings().optJSONObject("avatarColors") ?: JSONObject()

    fun getAvatarState(): JSONObject {
        val colors = getAvatarColors()
        val artKey = computeArtKey(colors)
        return JSONObject().apply {
            put("frameId", plainPrefs.getString("avatar_frame_id", "neutral") ?: "neutral")
            put("expression", plainPrefs.getString("avatar_expression", "neutral") ?: "neutral")
            put("artKey", artKey)
            put("colors", colors)
            put("overlayActive", isOverlayActive())
            put("overlayTouchLocked", isOverlayTouchLocked())
        }
    }

    fun computeArtKey(colors: JSONObject = getAvatarColors()): String {
        if (!colors.optBoolean("enabled", false)) return ""
        val h = colors.optString("hair", "#2bf2d6").removePrefix("#").lowercase()
        val g = colors.optString("greenBody", "#2af598").removePrefix("#").lowercase()
        val r = colors.optString("redBody", "#ff003d").removePrefix("#").lowercase()
        val hex = (h + g + r).filter { it in '0'..'9' || it in 'a'..'f' }
        return if (hex.length == 18) hex else ""
    }

    // ---- Voice & Speech Preferences ----

    fun isVoiceEnabled(): Boolean = plainPrefs.getBoolean("voice_enabled", true)
    fun setVoiceEnabled(enabled: Boolean): Boolean {
        plainPrefs.edit().putBoolean("voice_enabled", enabled).apply()
        return enabled
    }

    fun getVoiceVolume(): Double = plainPrefs.getFloat("voice_volume", 0.9f).toDouble()
    fun setVoiceVolume(volume: Double): Double {
        val clamped = volume.coerceIn(0.0, 1.0)
        plainPrefs.edit().putFloat("voice_volume", clamped.toFloat()).apply()
        return clamped
    }

    fun getVoiceEffects(): JSONObject {
        val raw = plainPrefs.getString("voice_effects", null)
        return if (!raw.isNullOrBlank()) {
            try { JSONObject(raw) } catch (_: Throwable) { defaultVoiceEffects() }
        } else defaultVoiceEffects()
    }

    fun setVoiceEffects(value: JSONObject): JSONObject {
        val merged = mergeJson(getVoiceEffects(), value)
        plainPrefs.edit().putString("voice_effects", merged.toString()).apply()
        return merged
    }

    private fun defaultVoiceEffects(): JSONObject = JSONObject().apply {
        put("preset", "clean")
        put("pitch", 1.0)
        put("intensity", 0.5)
        put("mix", 0.4)
        put("carrierHz", 80)
    }

    fun getSpeechSettings(): JSONObject {
        val raw = plainPrefs.getString("speech_settings", null)
        return if (!raw.isNullOrBlank()) {
            try { JSONObject(raw) } catch (_: Throwable) { defaultSpeechSettings() }
        } else defaultSpeechSettings()
    }

    fun setSpeechSettings(value: JSONObject): JSONObject {
        val payload = value.optJSONObject("payload") ?: value
        val merged = mergeJson(getSpeechSettings(), payload)
        plainPrefs.edit().putString("speech_settings", merged.toString()).apply()
        val rev = bumpRevision("speech")
        return JSONObject().apply {
            put("revision", rev)
            put("settings", merged)
        }
    }

    private fun defaultSpeechSettings(): JSONObject = JSONObject().apply {
        put("enabled", true)
        put("autoSend", true)
        put("wakeWordEnabled", false)
        put("microphoneGain", 1.0)
        put("provider", "android")
    }

    // ---- Languages ----

    fun getLanguages(): JSONObject {
        val raw = plainPrefs.getString("languages_settings", null)
        return if (!raw.isNullOrBlank()) {
            try { JSONObject(raw) } catch (_: Throwable) { defaultLanguages() }
        } else defaultLanguages()
    }

    fun setLanguages(value: JSONObject): JSONObject {
        val payload = value.optJSONObject("payload") ?: value
        val merged = mergeJson(getLanguages(), payload)
        plainPrefs.edit().putString("languages_settings", merged.toString()).apply()
        val rev = bumpRevision("languages")
        return JSONObject().apply {
            put("revision", rev)
            put("settings", merged)
        }
    }

    private fun defaultLanguages(): JSONObject = JSONObject().apply {
        put("interface", "en")
        put("conversation", "en")
        put("speech", "en")
    }

    // ---- Initiative & Screen Watch ----

    fun getInitiativeSettings(): JSONObject {
        val raw = plainPrefs.getString("initiative_settings", null)
        val base = defaultInitiativeSettings()
        if (raw.isNullOrBlank()) return base
        return try { mergeJson(base, JSONObject(raw)) } catch (_: Throwable) { base }
    }

    fun setInitiativeSettings(value: JSONObject): JSONObject {
        val payload = value.optJSONObject("payload") ?: value
        val merged = mergeJson(getInitiativeSettings(), payload)
        plainPrefs.edit().putString("initiative_settings", merged.toString()).apply()
        val rev = bumpRevision("initiative")
        return JSONObject().apply {
            put("revision", rev)
            put("settings", merged)
        }
    }

    private fun defaultInitiativeSettings(): JSONObject = JSONObject().apply {
        put("level", "occasional")
        put("hourlyLimit", 12)
        put("quietHoursEnabled", false)
        put("quietStart", 23)
        put("quietEnd", 8)
        put("spontaneous", true)
        put("returnReactions", true)
        put("appReactions", true)
        put("screenComments", true)
        put("watchTogether", true)
        put("screenIntervalSec", 10)
        put("appExclusionsEnabled", false)
        put("excludedApps", JSONArray())
    }

    // ---- Skills, Turn Modes, Personality, Overlay Flags ----

    fun getSkillSettings(): JSONObject {
        val raw = plainPrefs.getString("skill_settings", null)
        return if (!raw.isNullOrBlank()) {
            try { JSONObject(raw) } catch (_: Throwable) { defaultSkills() }
        } else defaultSkills()
    }

    fun setSkill(change: JSONObject): JSONObject {
        val id = change.optString("id", "")
        val current = getSkillSettings()
        if (id.isNotEmpty()) {
            val enabled = change.optBoolean("enabled", true)
            val entry = current.optJSONObject(id) ?: JSONObject()
            entry.put("enabled", enabled)
            current.put(id, entry)
        }
        plainPrefs.edit().putString("skill_settings", current.toString()).apply()
        return current
    }

    private fun defaultSkills(): JSONObject = JSONObject().apply {
        fun skill(enabled: Boolean) = JSONObject().put("enabled", enabled)
        put("capri.voice-output", skill(true))
        put("capri.microphone", skill(true))
        put("capri.music", skill(true))
        put("capri.music-listening", skill(true))
        put("capri.attachment-viewer", skill(true))
        put("capri.reasoning", skill(false))
        put("capri.web-search", skill(true))
        put("capri.screen-observation", skill(true))
        put("capri.applications", skill(true))
        put("capri.time", skill(true))
        put("capri.memory", skill(true))
        put("capri.calculator", skill(true))
        put("capri.initiative", skill(true))
    }

    fun getThinkingMode(): Boolean = plainPrefs.getBoolean("thinking_mode", false)
    fun setThinkingMode(enabled: Boolean): JSONObject {
        plainPrefs.edit().putBoolean("thinking_mode", enabled).apply()
        return JSONObject().put("enabled", enabled)
    }

    fun getInternetMode(): Boolean = plainPrefs.getBoolean("internet_mode", false)
    fun setInternetMode(enabled: Boolean): JSONObject {
        plainPrefs.edit().putBoolean("internet_mode", enabled).apply()
        return JSONObject().put("enabled", enabled)
    }

    fun getMusicSettings(): JSONObject {
        val raw = plainPrefs.getString("music_settings", null)
        return if (!raw.isNullOrBlank()) {
            try { JSONObject(raw) } catch (_: Throwable) { defaultMusicSettings() }
        } else defaultMusicSettings()
    }

    fun setMusicSettings(value: JSONObject): JSONObject {
        val merged = mergeJson(getMusicSettings(), value)
        plainPrefs.edit().putString("music_settings", merged.toString()).apply()
        return merged
    }

    private fun defaultMusicSettings(): JSONObject = JSONObject().apply {
        put("enabled", true)
        put("deviceAudio", true)
        put("notifications", true)
    }

    fun isOverlayActive(): Boolean = plainPrefs.getBoolean("overlay_active", false)
    fun setOverlayActive(active: Boolean) {
        plainPrefs.edit().putBoolean("overlay_active", active).apply()
    }

    fun isOverlayTouchLocked(): Boolean = plainPrefs.getBoolean("overlay_touch_locked", false)
    fun setOverlayTouchLocked(locked: Boolean) {
        plainPrefs.edit().putBoolean("overlay_touch_locked", locked).apply()
    }

    // ---- Chat History & Memories ----

    fun getMessages(): JSONArray {
        val raw = plainPrefs.getString("chat_messages", null)
        return if (!raw.isNullOrBlank()) {
            try { JSONArray(raw) } catch (_: Throwable) { JSONArray() }
        } else JSONArray()
    }

    fun saveMessages(messages: JSONArray) {
        val trimmed = JSONArray()
        val start = maxOf(0, messages.length() - 80)
        for (i in start until messages.length()) {
            trimmed.put(messages.get(i))
        }
        plainPrefs.edit().putString("chat_messages", trimmed.toString()).apply()
    }

    fun appendMessage(
        role: String,
        content: String,
        id: String = UUID.randomUUID().toString(),
        status: String = "completed"
    ): JSONObject {
        val now = System.currentTimeMillis()
        val msg = JSONObject().apply {
            put("id", id)
            put("role", role)
            put("text", content)
            put("content", content)
            put("status", status)
            put("createdAt", now)
            put("timestamp", now)
        }
        val arr = getMessages()
        arr.put(msg)
        saveMessages(arr)
        return msg
    }

    fun clearMessages() {
        plainPrefs.edit().remove("chat_messages").apply()
    }

    fun getSavedMemories(): JSONArray {
        val raw = plainPrefs.getString("saved_memories", null)
        return if (!raw.isNullOrBlank()) {
            try { JSONArray(raw) } catch (_: Throwable) { JSONArray() }
        } else JSONArray()
    }

    fun addSavedMemory(text: String): JSONArray {
        val arr = getSavedMemories()
        arr.put(JSONObject().apply {
            put("id", UUID.randomUUID().toString())
            put("text", text.trim())
            put("createdAt", System.currentTimeMillis())
        })
        plainPrefs.edit().putString("saved_memories", arr.toString()).apply()
        return arr
    }

    fun removeSavedMemory(id: String): JSONArray {
        val arr = getSavedMemories()
        val next = JSONArray()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("id") != id) next.put(item)
        }
        plainPrefs.edit().putString("saved_memories", next.toString()).apply()
        return next
    }

    fun clearAllMemories() {
        plainPrefs.edit().remove("saved_memories").apply()
    }

    // ---- Private Memory Vault ----

    fun getPrivateMemoryStatus(): JSONObject {
        val configured = !encryptedPrefs.getString("private_pin_hash", null).isNullOrBlank()
        return JSONObject().apply {
            put("configured", configured)
            put("unlocked", !configured)
            put("items", if (!configured) getPrivateNotes() else JSONArray())
        }
    }

    fun handlePrivateMemory(value: JSONObject): JSONObject {
        val action = value.optString("action", "status")
        val pin = value.optString("pin", "")
        when (action) {
            "setup", "setPin" -> {
                if (pin.length >= 4) {
                    encryptedPrefs.edit().putString("private_pin_hash", pin.hashCode().toString()).apply()
                }
            }
            "unlock" -> {
                val saved = encryptedPrefs.getString("private_pin_hash", "") ?: ""
                val ok = saved.isEmpty() || saved == pin.hashCode().toString()
                return JSONObject().apply {
                    put("configured", saved.isNotEmpty())
                    put("unlocked", ok)
                    put("error", if (ok) JSONObject.NULL else "Incorrect PIN")
                    put("items", if (ok) getPrivateNotes() else JSONArray())
                }
            }
            "add" -> {
                val notes = getPrivateNotes()
                notes.put(JSONObject().apply {
                    put("id", UUID.randomUUID().toString())
                    put("text", value.optString("text", ""))
                    put("createdAt", System.currentTimeMillis())
                })
                encryptedPrefs.edit().putString("private_notes", notes.toString()).apply()
                return JSONObject().apply {
                    put("configured", true)
                    put("unlocked", true)
                    put("items", notes)
                }
            }
            "remove" -> {
                val target = value.optString("id", "")
                val notes = getPrivateNotes()
                val next = JSONArray()
                for (i in 0 until notes.length()) {
                    val item = notes.optJSONObject(i) ?: continue
                    if (item.optString("id") != target) next.put(item)
                }
                encryptedPrefs.edit().putString("private_notes", next.toString()).apply()
                return JSONObject().apply {
                    put("configured", true)
                    put("unlocked", true)
                    put("items", next)
                }
            }
        }
        return getPrivateMemoryStatus()
    }

    private fun getPrivateNotes(): JSONArray {
        val raw = encryptedPrefs.getString("private_notes", null)
        return if (!raw.isNullOrBlank()) {
            try { JSONArray(raw) } catch (_: Throwable) { JSONArray() }
        } else JSONArray()
    }

    // ---- Timers & Personality ----

    fun getPersonality(): JSONObject {
        val raw = plainPrefs.getString("personality_settings", null)
        return if (!raw.isNullOrBlank()) {
            try { JSONObject(raw) } catch (_: Throwable) { defaultPersonality() }
        } else defaultPersonality()
    }

    fun savePersonality(value: JSONObject): JSONObject {
        val merged = mergeJson(getPersonality(), value)
        plainPrefs.edit().putString("personality_settings", merged.toString()).apply()
        return merged
    }

    private fun defaultPersonality(): JSONObject = JSONObject().apply {
        put("style", "default")
        put("customPrompt", "")
        put("userName", "")
    }

    fun getTimers(): JSONArray {
        val raw = plainPrefs.getString("timers_list", null)
        return if (!raw.isNullOrBlank()) {
            try { JSONArray(raw) } catch (_: Throwable) { JSONArray() }
        } else JSONArray()
    }

    fun saveTimers(timers: JSONArray) {
        plainPrefs.edit().putString("timers_list", timers.toString()).apply()
    }

    fun isStartupIntroShown(): Boolean = plainPrefs.getBoolean("startup_intro_done", false)
    fun markStartupIntroShown() {
        plainPrefs.edit().putBoolean("startup_intro_done", true).apply()
    }

    fun getDefaultBootstrapExtras(): JSONObject = JSONObject().apply {
        put("dimming", JSONObject().apply {
            put("enabled", false)
            put("opacity", 0.35)
        })
        put("screenSettings", JSONObject().apply {
            put("enabled", true)
            put("visionModel", true)
        })
    }

    // ---- Helpers ----

    private fun mergeJson(base: JSONObject, overlay: JSONObject): JSONObject {
        val out = JSONObject(base.toString())
        val keys = overlay.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = overlay.get(k)
            val existing = out.opt(k)
            if (v is JSONObject && existing is JSONObject) {
                out.put(k, mergeJson(existing, v))
            } else {
                out.put(k, v)
            }
        }
        return out
    }

    companion object {
        fun defaultBaseUrlForProvider(provider: String): String = when (provider.lowercase()) {
            "gemini" -> "https://generativelanguage.googleapis.com/v1beta/openai"
            "groq" -> "https://api.groq.com/openai/v1"
            "openrouter" -> "https://openrouter.ai/api/v1"
            "openai" -> "https://api.openai.com/v1"
            "deepseek" -> "https://api.deepseek.com"
            "claude" -> "https://api.anthropic.com/v1"
            "huggingface" -> "https://router.huggingface.co/v1"
            "proxyapi" -> "https://api.proxyapi.ru/v1"
            else -> "https://generativelanguage.googleapis.com/v1beta/openai"
        }

        fun defaultModelForProvider(provider: String): String = when (provider.lowercase()) {
            "gemini" -> "gemini-3.5-flash-lite"
            "groq" -> "llama-3.3-70b-versatile"
            "openrouter" -> "google/gemini-2.5-flash"
            "openai" -> "gpt-4o-mini"
            "deepseek" -> "deepseek-chat"
            "claude" -> "claude-3-5-sonnet-latest"
            else -> "gemini-3.5-flash-lite"
        }

        fun displayNameForProvider(provider: String, baseUrl: String): String = when (provider.lowercase()) {
            "gemini" -> "Google Gemini"
            "groq" -> "Groq"
            "openrouter" -> "OpenRouter"
            "openai" -> "OpenAI"
            "deepseek" -> "DeepSeek"
            "claude" -> "Claude"
            else -> extractHost(baseUrl).ifBlank { "Custom API" }
        }

        fun extractHost(url: String): String = try {
            java.net.URI(url).host ?: ""
        } catch (_: Throwable) {
            ""
        }
    }
}
