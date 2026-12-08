package com.caprichooms.capricore

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

class CapriBrainClient(private val prefs: CapriPrefsStore) {

    private val modelsHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    private val chatHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    @Volatile
    private var activeChatCall: okhttp3.Call? = null

    fun cancelActiveRequest() {
        try {
            activeChatCall?.cancel()
        } catch (_: Throwable) {
        } finally {
            activeChatCall = null
        }
    }

    suspend fun fetchModels(rawBaseUrl: String, apiKey: String, provider: String = "custom"): List<String> =
        withContext(Dispatchers.IO) {
            val base = normalizeBaseUrl(rawBaseUrl.ifBlank { CapriPrefsStore.defaultBaseUrlForProvider(provider) })
            val endpoint = buildEndpoint(base, "/models")
            val reqBuilder = Request.Builder().url(endpoint).get()
            applyAuthHeaders(reqBuilder, base, apiKey, provider)

            modelsHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val bodyStr = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code}: ${extractErrorMessage(bodyStr)}")
                }
                val parsed = JSONObject(bodyStr)
                val out = mutableListOf<String>()
                val data = parsed.optJSONArray("data")
                if (data != null) {
                    for (i in 0 until data.length()) {
                        val id = data.optJSONObject(i)?.optString("id", "") ?: ""
                        if (id.isNotBlank()) out.add(id.removePrefix("models/"))
                    }
                }
                val modelsArr = parsed.optJSONArray("models")
                if (modelsArr != null) {
                    for (i in 0 until modelsArr.length()) {
                        val id = modelsArr.optJSONObject(i)?.optString("name", "")
                            ?: modelsArr.optString(i, "")
                        if (id.isNotBlank()) out.add(id.removePrefix("models/"))
                    }
                }
                out.distinct().sorted()
            }
        }

    suspend fun testConnection(connectionId: String): JSONObject = withContext(Dispatchers.IO) {
        val conns = prefs.getInferenceConnections()
        var target: JSONObject? = null
        for (i in 0 until conns.length()) {
            val item = conns.optJSONObject(i) ?: continue
            if (item.optString("id") == connectionId) {
                target = item
                break
            }
        }
        val active = target ?: prefs.getActiveInferenceConnection()
            ?: return@withContext JSONObject().put("ok", false).put("error", "No API connection saved.")
        val id = active.optString("id")
        val key = prefs.getApiKey(id)
        if (key.isBlank()) {
            return@withContext JSONObject().put("ok", false).put("error", "Missing API key.")
        }
        val baseUrl = normalizeBaseUrl(active.optString("baseUrl"))
        val provider = active.optString("provider", "custom")
        val model = active.optString("model", CapriPrefsStore.defaultModelForProvider(provider))

        try {
            val payload = JSONObject().apply {
                put("model", model)
                put("max_tokens", 12)
                put("messages", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("content", "Reply with OK.")
                }))
            }
            val endpoint = buildEndpoint(baseUrl, "/chat/completions")
            val req = Request.Builder()
                .url(endpoint)
                .post(payload.toString().toRequestBody(jsonMediaType))
            applyAuthHeaders(req, baseUrl, key, provider)
            modelsHttpClient.newCall(req.build()).execute().use { resp ->
                val str = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    return@withContext JSONObject()
                        .put("ok", false)
                        .put("error", "HTTP ${resp.code}: ${extractErrorMessage(str)}")
                }
            }
            JSONObject().apply {
                put("ok", true)
                put("model", model)
                put("latencyOk", true)
            }
        } catch (t: Throwable) {
            JSONObject().apply {
                put("ok", false)
                put("error", t.message ?: "Connection failed")
            }
        }
    }

    suspend fun streamChat(
        userText: String,
        attachmentsBase64: List<String> = emptyList(),
        onDelta: (String) -> Unit,
        onComplete: (String) -> Unit,
        onError: (String) -> Unit,
        onMood: (String) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        val active = prefs.getActiveInferenceConnection()
        if (active == null) {
            onError("No Cloud Brain API configured. Open Settings -> API connections to add your Gemini, Groq, OpenRouter, or OpenAI key.")
            return@withContext
        }
        val id = active.optString("id")
        val apiKey = prefs.getApiKey(id)
        if (apiKey.isBlank()) {
            onError("API key is empty. Re-enter it in Settings -> API connections.")
            return@withContext
        }

        val provider = active.optString("provider", "gemini")
        val baseUrl = normalizeBaseUrl(active.optString("baseUrl"))
        val model = active.optString("model", CapriPrefsStore.defaultModelForProvider(provider))
        val visionSupported = active.optBoolean("vision", true)

        val messages = buildConversationMessages(userText, attachmentsBase64, visionSupported)
        val payload = JSONObject().apply {
            put("model", model)
            put("stream", true)
            put("messages", messages)
            if (prefs.getThinkingMode()) {
                put("reasoning_effort", "medium")
            }
        }

        val endpoint = buildEndpoint(baseUrl, "/chat/completions")
        val req = Request.Builder()
            .url(endpoint)
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(jsonMediaType))
        applyAuthHeaders(req, baseUrl, apiKey, provider)

        val call = chatHttpClient.newCall(req.build())
        activeChatCall = call
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string() ?: ""
                    onError("Brain API error ${resp.code}: ${extractErrorMessage(err)}")
                    return@withContext
                }
                val body = resp.body ?: run {
                    onError("Empty response from Brain API.")
                    return@withContext
                }
                val contentType = resp.header("Content-Type") ?: ""
                if (!contentType.contains("text/event-stream", ignoreCase = true)) {
                    val raw = body.string()
                    val sink = CapriMood.Sink(onDelta, onMood)
                    val full = extractFullReply(raw)
                    if (full.isNotEmpty()) {
                        sink.accept(full)
                    }
                    onComplete(sink.finish())
                    return@withContext
                }

                // [MOOD: x] is parsed out of the token stream here, so the display bubbles, the overlay bubble
                // and TTS only ever receive clean text; onMood fires before the first spoken sentence.
                val sink = CapriMood.Sink(onDelta, onMood)
                BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val trimmed = line?.trim() ?: continue
                        if (!trimmed.startsWith("data:")) continue
                        val data = trimmed.removePrefix("data:").trim()
                        if (data == "[DONE]") break
                        if (data.isEmpty()) continue
                        try {
                            val obj = JSONObject(data)
                            val choices = obj.optJSONArray("choices") ?: continue
                            val first = choices.optJSONObject(0) ?: continue
                            val delta = first.optJSONObject("delta")
                            val token = delta?.optString("content", "")
                                ?: first.optJSONObject("message")?.optString("content", "")
                                ?: ""
                            if (token.isNotEmpty()) {
                                sink.accept(token)
                            }
                        } catch (_: Throwable) {
                            // Ignore malformed SSE chunk
                        }
                    }
                }
                onComplete(sink.finish())
            }
        } catch (t: Throwable) {
            if (!call.isCanceled()) {
                onError(t.message ?: "Network error contacting Brain API")
            }
        } finally {
            if (activeChatCall === call) activeChatCall = null
        }
    }

    suspend fun askVision(imageBase64: String, prompt: String, aftermathContext: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val active = prefs.getActiveInferenceConnection()
                ?: return@withContext if (aftermathContext) "[SKIP]" else "Configure a Vision API key first."
            val apiKey = prefs.getApiKey(active.optString("id"))
            if (apiKey.isBlank()) {
                return@withContext if (aftermathContext) "[SKIP]" else "API key missing."
            }
            val provider = active.optString("provider", "gemini")
            val baseUrl = normalizeBaseUrl(active.optString("baseUrl"))
            val model = active.optString("model", CapriPrefsStore.defaultModelForProvider(provider))

            val sysPrompt = if (aftermathContext) {
                buildSystemPrompt() + "\n" +
                    "You are glancing at the user's phone screen in real time.\n" +
                    "React ONLY if something genuinely interesting, exciting, funny, dramatic, or worth commenting on just happened (like a game kill/victory/defeat, an epic moment, a meme, or notable activity).\n" +
                    "Speak concisely in 1 short casual sentence like an aftermath reaction (e.g. 'Yo, did you just pull that off?!').\n" +
                    "If the screen looks routine, idle, or unchanging, respond with EXACTLY `[SKIP]` and nothing else."
            } else {
                buildSystemPrompt()
            }

            val contentArr = JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "text")
                    put("text", prompt)
                })
                put(JSONObject().apply {
                    put("type", "image_url")
                    put("image_url", JSONObject().apply {
                        put("url", "data:image/jpeg;base64,$imageBase64")
                    })
                })
            }

            val messages = JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", sysPrompt))
                put(JSONObject().put("role", "user").put("content", contentArr))
            }

            val payload = JSONObject().apply {
                put("model", model)
                put("max_tokens", 160)
                put("messages", messages)
            }

            val req = Request.Builder()
                .url(buildEndpoint(baseUrl, "/chat/completions"))
                .post(payload.toString().toRequestBody(jsonMediaType))
            applyAuthHeaders(req, baseUrl, apiKey, provider)

            try {
                chatHttpClient.newCall(req.build()).execute().use { resp ->
                    val raw = resp.body?.string() ?: ""
                    if (!resp.isSuccessful) {
                        return@withContext if (aftermathContext) "[SKIP]" else "Vision error: ${resp.code}"
                    }
                    val (clean, mood) = CapriMood.stripAll(extractFullReply(raw))
                    if (clean.isBlank()) {
                        if (aftermathContext) "[SKIP]" else ""
                    } else {
                        if (mood != null && !clean.contains("[SKIP]")) CapriRuntime.applyMood(mood)
                        clean
                    }
                }
            } catch (_: Throwable) {
                if (aftermathContext) "[SKIP]" else "Vision request timed out."
            }
        }

    private fun buildSystemPrompt(): String {
        val personality = prefs.getPersonality()
        val style = personality.optString("style", "default")
        val custom = personality.optString("customPrompt", "")
        val userName = personality.optString("userName", "")
        val memories = prefs.getSavedMemories()
        val sb = StringBuilder()
        sb.append("You are Capri, a witty, sharp, loyal, slightly cyberpunk animated companion living on the user's Android phone.\n")
        sb.append("Keep replies natural, expressive, and conversational (1-3 crisp sentences for spoken chat unless asked for deep detail).\n")
        sb.append("Never use markdown tables or asterisks around stage actions; speak directly as Capri.\n")
        sb.append(MOOD_PROMPT)
        if (style != "default" && style.isNotBlank()) {
            sb.append("Communication tone: $style.\n")
        }
        if (userName.isNotBlank()) {
            sb.append("The user's name is $userName.\n")
        }
        if (custom.isNotBlank()) {
            sb.append("Custom persona notes: $custom\n")
        }
        if (memories.length() > 0) {
            sb.append("Known memories about the user:\n")
            val maxMem = minOf(memories.length(), 15)
            for (i in 0 until maxMem) {
                val txt = memories.optJSONObject(i)?.optString("text", "") ?: ""
                if (txt.isNotBlank()) sb.append("- $txt\n")
            }
        }
        return sb.toString()
    }

    suspend fun askPrivateChat(userText: String, allowApi: Boolean): String =
        withContext(Dispatchers.IO) {
            if (!allowApi) {
                return@withContext "Private offline mode is active. Check 'Allow this private request to use the selected external API' to talk with Cloud API privately without saving to ordinary chat history."
            }
            val active = prefs.getActiveInferenceConnection()
                ?: return@withContext "No Cloud Brain API configured."
            val apiKey = prefs.getApiKey(active.optString("id"))
            if (apiKey.isBlank()) return@withContext "API key is empty."
            val provider = active.optString("provider", "gemini")
            val baseUrl = normalizeBaseUrl(active.optString("baseUrl"))
            val model = active.optString("model", CapriPrefsStore.defaultModelForProvider(provider))
            val messages = JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", "You are Capri in a private ephemeral conversation. Do not assume shared chat history."))
                put(JSONObject().put("role", "user").put("content", userText))
            }
            val payload = JSONObject().apply {
                put("model", model)
                put("messages", messages)
            }
            val req = Request.Builder()
                .url(buildEndpoint(baseUrl, "/chat/completions"))
                .post(payload.toString().toRequestBody(jsonMediaType))
            applyAuthHeaders(req, baseUrl, apiKey, provider)
            chatHttpClient.newCall(req.build()).execute().use { resp ->
                val raw = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    throw IllegalStateException("API error ${resp.code}: ${extractErrorMessage(raw)}")
                }
                CapriMood.stripAll(extractFullReply(raw)).first.ifBlank { "..." }
            }
        }

    private fun buildConversationMessages(
        userText: String,
        attachmentsBase64: List<String>,
        visionSupported: Boolean
    ): JSONArray {
        val arr = JSONArray()
        arr.put(JSONObject().put("role", "system").put("content", buildSystemPrompt()))

        val history = prefs.getMessages()
        val start = maxOf(0, history.length() - 16)
        var end = history.length()
        if (end > start) {
            val last = history.optJSONObject(end - 1)
            val lastRole = last?.optString("role", "")
            val lastTxt = last?.optString("content", last.optString("text", ""))?.trim() ?: ""
            if (lastRole == "user" && lastTxt == userText.trim()) {
                end -= 1
            }
        }
        for (i in start until end) {
            val m = history.optJSONObject(i) ?: continue
            val role = m.optString("role", "user")
            val txt = m.optString("content", m.optString("text", ""))
            if (txt.isNotBlank() && (role == "user" || role == "assistant")) {
                arr.put(JSONObject().put("role", role).put("content", txt))
            }
        }

        if (attachmentsBase64.isNotEmpty() && visionSupported) {
            val parts = JSONArray()
            parts.put(JSONObject().put("type", "text").put("text", userText + MOOD_REMINDER))
            attachmentsBase64.forEach { b64 ->
                parts.put(JSONObject().apply {
                    put("type", "image_url")
                    put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64"))
                })
            }
            arr.put(JSONObject().put("role", "user").put("content", parts))
        } else {
            arr.put(JSONObject().put("role", "user").put("content", userText + MOOD_REMINDER))
        }
        return arr
    }

    private fun applyAuthHeaders(
        builder: Request.Builder,
        baseUrl: String,
        apiKey: String,
        provider: String
    ) {
        builder.header("Authorization", "Bearer $apiKey")
        if (provider.equals("gemini", ignoreCase = true) || baseUrl.contains("generativelanguage.googleapis.com")) {
            builder.header("x-goog-api-key", apiKey)
        }
        if (baseUrl.contains("openrouter.ai")) {
            builder.header("HTTP-Referer", "https://capri-core.com")
            builder.header("X-Title", "CapriCore Android")
        }
    }

    private fun extractFullReply(raw: String): String = try {
        val obj = JSONObject(raw)
        obj.optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content", "")
            ?.trim()
            ?: ""
    } catch (_: Throwable) {
        ""
    }

    private fun extractErrorMessage(body: String): String {
        if (body.isBlank()) return "Unknown error"
        return try {
            val obj = JSONObject(body)
            obj.optJSONObject("error")?.optString("message", body)
                ?: obj.optString("message", body)
        } catch (_: Throwable) {
            body.take(180)
        }
    }

    companion object {
        private val MOOD_LIST = CapriMood.ALLOWED.joinToString(", ")

        /** Appended to the system prompt: makes every reply start with a hidden mood tag. */
        private val MOOD_PROMPT =
            "MOOD TAG (required): begin EVERY reply with exactly one hidden mood tag in this exact form: " +
                "[MOOD: <expression>] where <expression> is exactly one of: $MOOD_LIST.\n" +
                "Choose the expression that matches your emotional tone for that reply; it drives your face and is " +
                "stripped before the user sees or hears anything. Put nothing before the tag, write it once, " +
                "and never mention it. The only exception is when the instructions demand an exact literal reply " +
                "such as [SKIP]; then reply with only that literal.\n" +
                "Example: [MOOD: smirk] Did you really think you could slip that past a netrunner?\n"

        /** Stored history has no tags, so the latest user turn carries a one-line nudge (never saved to chat). */
        private const val MOOD_REMINDER = "\n\n(Begin your reply with a [MOOD: <expression>] tag.)"

        fun normalizeBaseUrl(rawUrl: String): String {
            var cleaned = rawUrl.trim().trimEnd('/')
            if (cleaned.isEmpty()) return "https://generativelanguage.googleapis.com/v1beta/openai"
            if (!cleaned.startsWith("http://") && !cleaned.startsWith("https://")) {
                cleaned = "https://$cleaned"
            }
            cleaned = cleaned.replace(Regex("(/v1)+$"), "/v1")
            cleaned = cleaned.replace(Regex("/chat/completions$"), "")
            cleaned = cleaned.replace(Regex("/models$"), "")
            return cleaned.trimEnd('/')
        }

        fun buildEndpoint(normalizedBase: String, pathSuffix: String): String {
            val suffix = if (pathSuffix.startsWith("/")) pathSuffix else "/$pathSuffix"
            val base = normalizedBase.trimEnd('/')
            // DeepSeek, OpenAI, Groq, OpenRouter, Gemini OpenAI compat:
            // Gemini already ends in /v1beta/openai (append /models or /chat/completions directly)
            // DeepSeek ends in https://api.deepseek.com (append /v1/models or /models? OpenAI compat accepts both, normalize safely)
            return if (base.endsWith("/v1") || base.contains("/openai") || base.endsWith("/v1beta")) {
                base + suffix
            } else if (base.contains("api.deepseek.com")) {
                "$base/v1$suffix"
            } else {
                "$base$suffix"
            }
        }
    }
}
