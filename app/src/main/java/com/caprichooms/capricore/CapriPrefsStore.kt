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
        val conn = input.optJSONObject("settings") ?: input.optJSONObject("connection") ?: input
        val rawKey = input.optString("key", conn.optString("apiKey", "")).trim()
        var id = input.optString("id", conn.optString("id", "")).trim()
        if (id.isEmpty()) id = UUID.randomUUID().toString()

        val provider = conn.optString("provider", input.optString("provider", "gemini")).ifBlank { "custom" }
        val baseUrl = CapriBrainClient.normalizeBaseUrl(
            conn.optString("baseUrl", input.optString("baseUrl", defaultBaseUrlForProvider(provider)))
        )
        val model = conn.optString("model", input.optString("model", defaultModelForProvider(provider)))
            .ifBlank { defaultModelForProvider(provider) }
        val name = input.optString("name", conn.optString("name", ""))
            .trim()
            .ifBlank { displayNameForProvider(provider, baseUrl) }

        if (rawKey.isNotEmpty()) {
            saveApiKey(id, rawKey)
        }
        val hasKey = getApiKey(id).isNotEmpty()
        val ctxTokens = conn.optInt("contextTokens", conn.optInt("contextLimit", 128000))

        val record = JSONObject().apply {
            put("id", id)
            put("name", name)
            put("provider", provider)
            put("baseUrl", baseUrl)
            put("model", model)
            put("tools", conn.optBoolean("tools", true))
            put("vision", conn.optBoolean("vision", true))
            put("contextTokens", ctxTokens)
            put("contextLimit", ctxTokens)
            put("hasKey", hasKey)
            put("canConnect", hasKey)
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
            val hasKey = getApiKey(cid).isNotEmpty()
            val ctxTokens = item.optInt("contextTokens", item.optInt("contextLimit", 128000))
            val copy = JSONObject(item.toString()).apply {
                put("hasKey", hasKey)
                put("canConnect", hasKey)
                put("contextTokens", ctxTokens)
                put("active", cid == activeId)
            }
            sanitized.put(copy)
        }
        val resolvedId = active?.optString("id", "") ?: ""
        val activeHasKey = resolvedId.isNotEmpty() val activeHasKey = activeId.isNotEmpty() && getApiKey(activeId).isNotEmpty()val activeHasKey = activeId.isNotEmpty() && getApiKey(activeId).isNotEmpty() getApiKey(resolvedId).isNotEmpty()
        return JSONObject().apply {
            put("profiles", sanitized)
            put("connections", sanitized)
            put("activeId", resolvedId)
            put("remote", active != null && activeHasKey)
            put("setupRequired", active == null || !activeHasKey)
            put("secureStorage", true)
            put("localModel", "")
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
            try { mergeJson(defaultLanguages(), JSONObject(raw)) } catch (_: Throwable) { defaultInferenceStartup() }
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
            try { mergeJson(defaultLanguages(), JSONObject(raw)) } catch (_: Throwable) { JSONObject() }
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
            try { mergeJson(defaultLanguages(), JSONObject(raw)) } catch (_: Throwable) { JSONObject() }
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
            val stored = JSONObject(raw)
            // Migrate off legacy nested buckets so flat keys prevail cleanly
            stored.remove("theme")
            stored.remove("glitch")
            stored.remove("teleport")
            stored.remove("motion")
            mergeJson(base, stored)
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
        put("windowLayout", "vertical")
        put("horizontalMonitorPosition", "between")
        put("restoreFromTrayOnWake", true)
        put("wakeSound", "tone")
        put("wakePhrase", "Hey Capri")
        put("wakeVolume", 0.8)
        put("followUp", true)
        put("followUpAfterAnyReply", false)
        put("followUpSeconds", 12)
        put("conversationMode", false)
        put("microphoneOnStart", false)
        put("freshContext", false)
        put("unrestrictedConversation", false)
        put("wildCloseAiTabs", false)
        put("wildDesktopPranks", false)
        put("wakeOnReminder", true)
        put("expandOnReply", true)
        put("replyAnimation", false)
        put("replyAutoHide", true)
        put("replyAutoHideSeconds", 8)
        put("minimizedChip", true)
        put("detachedStyle", "character")
        put("floatEnabled", true)
        put("floatAmplitude", 6)
        put("floatPeriodSeconds", 10)
        put("memoryMonitor", false)
        put("processGraphs", false)
        put("memoryStyle", "rings")
        put("memoryIntervalSeconds", 3)
        put("graphMetrics", JSONArray(listOf("cpu", "gpu", "ram", "vram")))
        put("meterMetrics", JSONArray(listOf("cpu", "gpu", "ram", "vram")))
        put("glitchEnabled", true)
        put("glitchStrength", 65)
        put("glitchIntervalSeconds", 35)
        put("glitchEvents", true)
        put("teleportStyle", "lightning")
        put("teleportTravelMs", 380)
        put("teleportColor", "#68eeff")
        put("teleportReducedFlash", false)
        put("teleportIntensity", 80)
        put("teleportJaggedness", 60)
        put("teleportBranches", 4)
        put("teleportThickness", 3)
        put("teleportGlow", 12)
        put("teleportSparkAmount", 24)
        put("teleportSparkTravel", 45)
        put("sandevistanHoldMs", 420)
        put("sandevistanCopies", 5)
        put("sandevistanHue", 188)
        put("sandevistanHueStep", 24)
        put("sandevistanTint", 72)
        put("teleportSound", "spark")
        put("avatarDragTether", true)
        put("avatarDragTetherColor", "#68eeff")
        put("avatarDragTetherIntensity", 45)
        put("avatarDragTetherChaos", 55)
        put("avatarDragTetherDeadZone", 30)
        put("avatarRoaming", false)
        put("avatarRoamCursorPranks", false)
        put("avatarRoamMonitors", false)
        put("avatarRoamIntervalSeconds", 45)
        put("avatarSnapRadius", 48)
        put("avatarTapGapSeconds", 0.25)
        put("showStarterTips", true)
        put("communicationStyle", "neutral")
        put("interfaceTheme", JSONObject().apply {
            put("preset", "capri")
            put("hue", 174)
            put("saturation", 84)
            put("backgroundHue", 174)
            put("backgroundSaturation", 40)
            put("backgroundBrightness", 8)
            put("panelHue", JSONObject.NULL)
            put("panelSaturation", JSONObject.NULL)
        })
        put("avatarColors", JSONObject().apply {
            put("enabled", false)
            put("greenBody", "#2af598")
            put("redBody", "#ff003d")
            put("hair", "#2bf2d6")
        })
    }

    fun getAvatarColors(): JSONObject =
        getCompanionSettings().optJSONObject("avatarColors") ?: JSONObject()

    fun getAvatarRevision(): Int = plainPrefs.getInt("avatar_revision", 1)

    fun setAvatarSelection(id: String): JSONObject {
        val cleanId = id.ifBlank { "neutral" }
        val nextRev = getAvatarRevision() + 1
        plainPrefs.edit()
            .putString("avatar_id", cleanId)
            .putString("avatar_frame_id", cleanId)
            .putString("avatar_expression", cleanId)
            .putInt("avatar_revision", nextRev)
            .apply()
        return getAvatarState()
    }

    fun getAvatarState(): JSONObject {
        val colors = getAvatarColors()
        val artKey = computeArtKey(colors)
        val id = plainPrefs.getString("avatar_id", "neutral") ?: "neutral"
        return JSONObject().apply {
            put("id", id)
            put("revision", getAvatarRevision())
            put("frameId", plainPrefs.getString("avatar_frame_id", id) ?: id)
            put("expression", plainPrefs.getString("avatar_expression", id) ?: id)
            put("artKey", artKey)
            put("colors", colors)
            put("overlayActive", isOverlayActive())
            put("overlayTouchLocked", isOverlayTouchLocked())
        }
    }

    fun computeArtKey(colors: JSONObject = getAvatarColors()): String {
        if (!colors.optBoolean("enabled", false)) return ""
        val g = colors.optString("greenBody", "#2af598").removePrefix("#").lowercase()
        val r = colors.optString("redBody", "#ff003d").removePrefix("#").lowercase()
        val h = colors.optString("hair", "#2bf2d6").removePrefix("#").lowercase()
        val hex = (g + r + h).filter { it in '0'..'9' || it in 'a'..'f' }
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
        val parsed = if (!raw.isNullOrBlank()) {
            try { mergeJson(defaultLanguages(), JSONObject(raw)) } catch (_: Throwable) { JSONObject() }
        } else JSONObject()
        return sanitizeVoiceEffects(parsed)
    }

    fun setVoiceEffects(value: JSONObject): JSONObject {
        val merged = sanitizeVoiceEffects(mergeJson(getVoiceEffects(), value))
        plainPrefs.edit().putString("voice_effects", merged.toString()).apply()
        return merged
    }

    private fun sanitizeVoiceEffects(src: JSONObject): JSONObject {
        val def = defaultVoiceEffects()
        return JSONObject().apply {
            put("enabled", src.optBoolean("enabled", def.optBoolean("enabled")))
            put("preset", src.optString("preset", "clean").ifBlank { "clean" })
            put("pitch", src.optInt("pitch", 0).coerceIn(-12, 12))
            put("intensity", src.optInt("intensity", 40).coerceIn(0, 100))
            put("mix", src.optInt("mix", 25).coerceIn(0, 100))
            put("reverb", src.optInt("reverb", 0).coerceIn(0, 100))
            put("delay", src.optInt("delay", 0).coerceIn(0, 100))
            put("filter", src.optInt("filter", 0).coerceIn(0, 100))
            put("glitch", src.optInt("glitch", 0).coerceIn(0, 100))
            put("electronicMix", src.optInt("electronicMix", 0).coerceIn(0, 100))
            put("carrierHz", src.optInt("carrierHz", 60).coerceIn(30, 120))
        }
    }

    private fun defaultVoiceEffects(): JSONObject = JSONObject().apply {
        put("enabled", false)
        put("preset", "clean")
        put("pitch", 0)
        put("intensity", 40)
        put("mix", 25)
        put("reverb", 0)
        put("delay", 0)
        put("filter", 0)
        put("glitch", 0)
        put("electronicMix", 0)
        put("carrierHz", 60)
    }

    fun getSpeechSettings(): JSONObject {
        val raw = plainPrefs.getString("speech_settings", null)
        val parsed = if (!raw.isNullOrBlank()) {
            try { mergeJson(defaultLanguages(), JSONObject(raw)) } catch (_: Throwable) { JSONObject() }
        } else JSONObject()
        return sanitizeSpeechSettings(parsed)
    }

    fun setSpeechSettings(value: JSONObject): JSONObject {
        val payload = value.optJSONObject("payload") ?: value
        val merged = sanitizeSpeechSettings(mergeJson(getSpeechSettings(), payload))
        plainPrefs.edit().putString("speech_settings", merged.toString()).apply()
        val rev = bumpRevision("speech")
        return JSONObject().apply {
            put("revision", rev)
            put("settings", merged)
        }
    }

    private fun sanitizeSpeechSettings(src: JSONObject): JSONObject {
        val pause = ((src.optDouble("trailingSilenceSeconds", 1.0) * 10.0).let { Math.round(it) } / 10.0)
            .coerceIn(0.5, 5.0)
        val rawGain = src.optInt("microphoneGain", 100)
        val gain = if (rawGain <= 5 && src.has("enabled")) 100 else rawGain.coerceIn(0, 800)
        return JSONObject().apply {
            put("trailingSilenceSeconds", pause)
            put("microphoneGain", gain)
        }
    }

    private fun defaultSpeechSettings(): JSONObject = JSONObject().apply {
        put("trailingSilenceSeconds", 1.0)
        put("microphoneGain", 100)
    }

    // ---- Languages ----

    fun getLanguages(): JSONObject {
        val raw = plainPrefs.getString("languages_settings", null)
        return if (!raw.isNullOrBlank()) {
            try { mergeJson(defaultLanguages(), JSONObject(raw)) } catch (_: Throwable) { defaultLanguages() }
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
        put("autoDetect", false)
        put("recognition", "follow")
        put("customConversation", "")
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
            try { mergeJson(defaultLanguages(), JSONObject(raw)) } catch (_: Throwable) { defaultSkills() }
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
            try { mergeJson(defaultLanguages(), JSONObject(raw)) } catch (_: Throwable) { defaultMusicSettings() }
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

    @Volatile
    private var privateUnlockedUntil: Long = 0L

    private fun isPrivateUnlocked(): Boolean = System.currentTimeMillis() < privateUnlockedUntil

    fun getPrivateMemoryStatus(): JSONObject {
        val exists = !encryptedPrefs.getString("private_pw_hash", null).isNullOrBlank()
        val unlocked = exists && isPrivateUnlocked()
        return JSONObject().apply {
            put("exists", exists)
            put("unlocked", unlocked)
            put("busy", false)
        }
    }

    fun handlePrivateMemory(value: JSONObject): Any {
        val action = value.optString("action", "status")
        val password = value.optString("password", "")
        when (action) {
            "create" -> {
                if (password.length < 8) {
                    throw IllegalStateException("Use a password with at least 8 characters.")
                }
                encryptedPrefs.edit().putString("private_pw_hash", sha256(password)).apply()
                privateUnlockedUntil = System.currentTimeMillis() + 5 * 60_000L
                return getPrivateMemoryStatus()
            }
            "unlock" -> {
                val saved = encryptedPrefs.getString("private_pw_hash", "") ?: ""
                if (saved.isEmpty()) {
                    throw IllegalStateException("Create a private memory password first.")
                }
                if (saved != sha256(password)) {
                    throw IllegalStateException("Incorrect password.")
                }
                privateUnlockedUntil = System.currentTimeMillis() + 5 * 60_000L
                return getPrivateMemoryStatus()
            }
            "lock" -> {
                privateUnlockedUntil = 0L
                return getPrivateMemoryStatus()
            }
            "password" -> {
                val oldPw = value.optString("oldPassword", "")
                val saved = encryptedPrefs.getString("private_pw_hash", "") ?: ""
                if (saved != sha256(oldPw)) {
                    throw IllegalStateException("Current password is incorrect.")
                }
                if (password.length < 8) {
                    throw IllegalStateException("Use a password with at least 8 characters.")
                }
                encryptedPrefs.edit().putString("private_pw_hash", sha256(password)).apply()
                privateUnlockedUntil = System.currentTimeMillis() + 5 * 60_000L
                return getPrivateMemoryStatus()
            }
            "list" -> {
                if (!isPrivateUnlocked()) throw IllegalStateException("Private memory is locked.")
                privateUnlockedUntil = System.currentTimeMillis() + 5 * 60_000L
                return getPrivateNotes()
            }
            "add" -> {
                if (!isPrivateUnlocked()) throw IllegalStateException("Private memory is locked.")
                privateUnlockedUntil = System.currentTimeMillis() + 5 * 60_000L
                val txt = value.optString("text", "").trim()
                val notes = getPrivateNotes()
                if (txt.isNotEmpty()) {
                    notes.put(JSONObject().apply {
                        put("id", UUID.randomUUID().toString())
                        put("text", txt)
                        put("createdAt", System.currentTimeMillis())
                    })
                    encryptedPrefs.edit().putString("private_notes", notes.toString()).apply()
                }
                return notes
            }
            "remove" -> {
                if (!isPrivateUnlocked()) throw IllegalStateException("Private memory is locked.")
                privateUnlockedUntil = System.currentTimeMillis() + 5 * 60_000L
                val target = value.optString("id", "")
                val notes = getPrivateNotes()
                val next = JSONArray()
                for (i in 0 until notes.length()) {
                    val item = notes.optJSONObject(i) ?: continue
                    if (item.optString("id") != target) next.put(item)
                }
                encryptedPrefs.edit().putString("private_notes", next.toString()).apply()
                return next
            }
        }
        return getPrivateMemoryStatus()
    }

    private fun sha256(text: String): String = try {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    } catch (_: Throwable) {
        text.hashCode().toString()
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
            try { mergeJson(defaultLanguages(), JSONObject(raw)) } catch (_: Throwable) { defaultPersonality() }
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

    fun getDimming(): JSONObject {
        val raw = plainPrefs.getString("dimming_settings", null)
        val obj = if (!raw.isNullOrBlank()) {
            try { mergeJson(defaultLanguages(), JSONObject(raw)) } catch (_: Throwable) { JSONObject() }
        } else JSONObject()
        return JSONObject().apply {
            put("enabled", obj.optBoolean("enabled", false))
            put("level", obj.optInt("level", 35).coerceIn(0, 85))
            put("softness", obj.optInt("softness", 140).coerceIn(0, 320))
        }
    }

    fun setDimming(value: JSONObject): JSONObject {
        val next = JSONObject().apply {
            put("enabled", value.optBoolean("enabled", false))
            put("level", value.optInt("level", 35).coerceIn(0, 85))
            put("softness", value.optInt("softness", 140).coerceIn(0, 320))
        }
        plainPrefs.edit().putString("dimming_settings", next.toString()).apply()
        return next
    }

    fun getScreenSettings(): JSONObject {
        val raw = plainPrefs.getString("screen_settings", null)
        val obj = if (!raw.isNullOrBlank()) {
            try { mergeJson(defaultLanguages(), JSONObject(raw)) } catch (_: Throwable) { JSONObject() }
        } else JSONObject()
        return JSONObject().apply {
            put("intervalMs", obj.optLong("intervalMs", 10000L).coerceIn(1000L, 120000L))
            put("durationMs", obj.optLong("durationMs", 600000L).coerceIn(60000L, 7200000L))
        }
    }

    fun setScreenSettings(value: JSONObject): JSONObject {
        val next = JSONObject().apply {
            put("intervalMs", value.optLong("intervalMs", 10000L).coerceIn(1000L, 120000L))
            put("durationMs", value.optLong("durationMs", 600000L).coerceIn(60000L, 7200000L))
        }
        plainPrefs.edit().putString("screen_settings", next.toString()).apply()
        return next
    }

    fun getAvatarLayout(): JSONObject {
        val raw = plainPrefs.getString("avatar_layout", null)
        val obj = if (!raw.isNullOrBlank()) {
            try { mergeJson(defaultLanguages(), JSONObject(raw)) } catch (_: Throwable) { JSONObject() }
        } else JSONObject()
        return JSONObject().apply {
            put("x", obj.optDouble("x", 0.5).coerceIn(0.0, 1.0))
            put("y", obj.optDouble("y", 1.0).coerceIn(0.0, 1.0))
            put("zoom", obj.optDouble("zoom", 1.15).coerceIn(0.6, 3.0))
            if (obj.optString("framing", "") == "full") {
                put("framing", "full")
            }
        }
    }

    fun setAvatarLayout(value: JSONObject): JSONObject {
        val next = JSONObject().apply {
            put("x", value.optDouble("x", 0.5).coerceIn(0.0, 1.0))
            put("y", value.optDouble("y", 1.0).coerceIn(0.0, 1.0))
            put("zoom", value.optDouble("zoom", 1.15).coerceIn(0.6, 3.0))
            if (value.optString("framing", "") == "full") {
                put("framing", "full")
            }
        }
        plainPrefs.edit().putString("avatar_layout", next.toString()).apply()
        return next
    }

    fun resetAllUiSettings(): JSONObject {
        plainPrefs.edit()
            .remove("companion_settings")
            .remove("dimming_settings")
            .remove("avatar_layout")
            .remove("voice_effects")
            .remove("speech_settings")
            .remove("initiative_settings")
            .remove("screen_settings")
            .remove("music_settings")
            .apply()
        bumpRevision("companion")
        bumpRevision("speech")
        bumpRevision("initiative")
        return JSONObject().apply {
            put("companion", getCompanionSettings())
            put("dimming", getDimming())
            put("avatarLayout", getAvatarLayout())
            put("voiceEffects", getVoiceEffects())
            put("speech", getSpeechSettings())
            put("initiative", getInitiativeSettings())
            put("screenSettings", getScreenSettings())
            put("musicListening", CapriRuntime.mediaDelegate?.getMusicStatus() ?: JSONObject())
            put("loginStartup", JSONObject().put("available", false).put("enabled", false))
            put("alwaysOnTop", true)
            put("portrait", false)
            put("computerAppearance", JSONObject())
            put("settingsVersions", getRevisionsJson())
        }
    }

    fun getDefaultBootstrapExtras(): JSONObject = JSONObject().apply {
        put("dimming", getDimming())
        put("screenSettings", getScreenSettings())
        put("avatarLayout", getAvatarLayout())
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
