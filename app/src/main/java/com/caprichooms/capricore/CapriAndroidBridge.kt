package com.caprichooms.capricore

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class CapriAndroidBridge(
    private val context: Context,
    private val webView: WebView,
    private val role: String = "companion"
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var runtimeCatalogCache: JSONObject? = null

    private val eventSink: (JSONObject) -> Unit = { event ->
        dispatchJsEvent(event)
    }

    init {
        CapriRuntime.ensureInit(context)
        CapriRuntime.addEventListener(eventSink)
    }

    fun dispose() {
        CapriRuntime.removeEventListener(eventSink)
    }

    private fun getRuntimeCatalog(): JSONObject {
        runtimeCatalogCache?.let { return it }
        val parsed = try {
            val raw = context.assets.open("capricore/runtime-catalog.json").bufferedReader().use { it.readText() }
            JSONObject(raw)
        } catch (_: Throwable) {
            JSONObject()
        }
        runtimeCatalogCache = parsed
        return parsed
    }

    fun dispatchJsEvent(event: JSONObject) {
        val payload = JSONObject.quote(event.toString())
        mainHandler.post {
            webView.evaluateJavascript(
                "window.__capriDispatchEvent && window.__capriDispatchEvent(JSON.parse($payload));",
                null
            )
        }
    }

    private fun resolvePromise(callId: String, result: Any?) {
        val serialized = when (result) {
            null, JSONObject.NULL -> "null"
            is JSONObject, is JSONArray -> JSONObject.quote(result.toString())
            is Boolean -> result.toString()
            is Number -> result.toString()
            else -> JSONObject.quote(result.toString())
        }
        val parseWrapped = result is JSONObject || result is JSONArray
        val expr = if (parseWrapped) {
            "window.__capriResolveCall(${JSONObject.quote(callId)}, JSON.parse($serialized));"
        } else {
            "window.__capriResolveCall(${JSONObject.quote(callId)}, $serialized);"
        }
        mainHandler.post { webView.evaluateJavascript(expr, null) }
    }

    private fun rejectPromise(callId: String, message: String) {
        val qId = JSONObject.quote(callId)
        val qMsg = JSONObject.quote(message)
        mainHandler.post {
            webView.evaluateJavascript("window.__capriRejectCall($qId, $qMsg);", null)
        }
    }

    @JavascriptInterface
    fun invoke(callId: String, method: String, argsJson: String) {
        scope.launch {
            try {
                val args = try { JSONArray(argsJson) } catch (_: Throwable) { JSONArray() }
                val res = dispatchMethod(method, args)
                resolvePromise(callId, res)
            } catch (t: Throwable) {
                rejectPromise(callId, t.message ?: "Android bridge error in $method")
            }
        }
    }

    private suspend fun dispatchMethod(method: String, args: JSONArray): Any? {
        val prefs = CapriRuntime.prefs
        val arg0 = args.opt(0)
        val argObj = arg0 as? JSONObject ?: JSONObject()

        return when (method) {
            "bootstrap" -> buildBootstrapPayload()
            "reconnect" -> buildBootstrapPayload()

            // ---- Inference & Cloud Brain ----
            "getInferenceStatus" -> prefs.getInferenceSummary()
            "inferenceApiStatus" -> prefs.getInferenceApiStatus()
            "saveInferenceApi" -> {
                val st = prefs.saveInferenceConnection(argObj)
                CapriRuntime.emitEvent(JSONObject().put("type", "inference-status").put("inference", prefs.getInferenceSummary()))
                st
            }
            "useInferenceApi" -> {
                val id = arg0?.toString() ?: ""
                val st = prefs.useInferenceConnection(id)
                CapriRuntime.emitEvent(JSONObject().put("type", "inference-status").put("inference", prefs.getInferenceSummary()))
                st
            }
            "removeInferenceApi" -> {
                val id = arg0?.toString() ?: ""
                val st = prefs.removeInferenceConnection(id)
                CapriRuntime.emitEvent(JSONObject().put("type", "inference-status").put("inference", prefs.getInferenceSummary()))
                st
            }
            "testInferenceApi" -> {
                val id = arg0?.toString() ?: ""
                CapriRuntime.brain.testConnection(id)
            }
            "discoverModels" -> {
                val baseUrl = argObj.optString("baseUrl", "")
                val key = argObj.optString("apiKey", "").ifBlank {
                    val connId = argObj.optString("connectionId", "")
                    if (connId.isNotEmpty()) prefs.getApiKey(connId) else prefs.getActiveInferenceConnection()?.let { prefs.getApiKey(it.optString("id")) } ?: ""
                }
                val provider = argObj.optString("provider", "custom")
                val models = CapriRuntime.brain.fetchModels(baseUrl, key, provider)
                JSONObject().apply {
                    put("ok", true)
                    put("models", JSONArray(models))
                }
            }
            "setInferenceStartup" -> prefs.setInferenceStartup(argObj)
            "discoverAiProviders" -> JSONObject().put("providers", JSONArray())

            // ---- Chat & Streaming ----
            "send" -> handleChatSend(args)
            "sendAttachments" -> handleChatSend(args)
            "cancel" -> {
                CapriRuntime.voice.stopAll()
                JSONObject().put("ok", true)
            }
            "resetContext" -> {
                prefs.clearMessages()
                CapriRuntime.emitEvent(JSONObject().put("type", "conversation.cleared"))
                JSONObject().put("ok", true)
            }
            "copyMessage" -> {
                val text = arg0?.toString() ?: ""
                mainHandler.post {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Capri Reply", text))
                }
                JSONObject().put("ok", true)
            }

            // ---- Voice & TTS Engine ----
            "voiceCatalog" -> JSONObject().apply {
                put("providers", JSONArray().apply {
                    put(JSONObject().put("id", "fish").put("name", "Fish Audio"))
                    put(JSONObject().put("id", "elevenlabs").put("name", "ElevenLabs"))
                    put(JSONObject().put("id", "openai").put("name", "OpenAI-Compatible"))
                    put(JSONObject().put("id", "android").put("name", "Android System TTS"))
                })
                put("active", "android")
                put("ready", true)
            }
            "voiceApiStatus" -> prefs.getVoiceApiStatus()
            "saveVoiceApi" -> prefs.saveVoiceApi(argObj)
            "testVoiceApi" -> CapriRuntime.voice.testCloudVoice()
            "removeVoiceApi" -> prefs.removeVoiceApi()
            "setVoiceEnabled" -> {
                val en = args.optBoolean(0, true)
                prefs.setVoiceEnabled(en)
                if (!en) CapriRuntime.voice.stopAll()
                val vs = JSONObject().apply {
                    put("type", "voice.settings")
                    put("enabled", en)
                    put("ready", true)
                    put("language", prefs.getLanguages().optString("speech", "en"))
                    put("error", JSONObject.NULL)
                    put("idle", false)
                    put("volume", prefs.getVoiceVolume())
                }
                CapriRuntime.emitEvent(vs)
                JSONObject().put("enabled", en)
            }
            "setVoiceVolume" -> {
                val vol = args.optDouble(0, 0.9)
                prefs.setVoiceVolume(vol)
                JSONObject().put("volume", prefs.getVoiceVolume())
            }
            "setVoiceEffects" -> prefs.setVoiceEffects(argObj)
            "previewVoice" -> {
                CapriRuntime.voice.speakText("Hey there! Capri voice systems are calibrated and sounding crisp.")
                JSONObject().put("ok", true)
            }
            "stopVoice" -> {
                CapriRuntime.voice.stopAll()
                JSONObject().put("ok", true)
            }
            "playbackState" -> JSONObject().put("playing", false)

            // ---- Microphone (Android SpeechRecognizer) ----
            "startMicrophone", "listenNow", "microphoneReady" -> {
                CapriRuntime.voice.playWakeChime()
                CapriRuntime.uiDelegate?.onStartVoiceMic()
                JSONObject().put("active", true)
            }
            "stopMicrophone" -> {
                CapriRuntime.uiDelegate?.onStopVoiceMic()
                JSONObject().put("active", false)
            }
            "microphoneDevices" -> JSONObject().apply {
                put("devices", JSONArray().put(JSONObject().put("id", "default").put("label", "Android Microphone")))
                put("selected", "default")
            }
            "speechAvailability" -> JSONObject().apply {
                put("en", true); put("ru", true); put("es", true); put("ja", true); put("zh", true)
            }
            "speechInstallStatus" -> JSONObject().put("installing", false).put("installed", true)
            "setSpeechSettings" -> prefs.setSpeechSettings(argObj)

            // ---- Companion, Colors, Avatar & Overlay ----
            "setCompanionSettings" -> {
                val res = prefs.setCompanionSettings(argObj)
                val settingsObj = res.optJSONObject("settings") ?: JSONObject()
                CapriRuntime.overlayDelegate?.notifyColorsChanged()
                CapriRuntime.emitEvent(JSONObject().put("type", "companion.settings").put("settings", settingsObj))
                res
            }
            "draftState" -> {
                if (arg0 is JSONObject) prefs.setDraftState(arg0) else prefs.getDraftState()
            }
            "settingsVersions" -> prefs.getRevisionsJson()
            "setLanguages" -> {
                val res = prefs.setLanguages(argObj)
                CapriRuntime.emitEvent(JSONObject().put("type", "languages").put("settings", res.optJSONObject("settings")))
                res
            }
            "setSkill" -> {
                val nextSkills = prefs.setSkill(argObj)
                CapriRuntime.emitEvent(JSONObject().apply {
                    put("type", "skills.settings")
                    put("settings", nextSkills)
                    put("changed", argObj.optString("id", ""))
                })
                nextSkills
            }
            "setThinkingMode" -> {
                val res = prefs.setThinkingMode(args.optBoolean(0, false))
                CapriRuntime.emitEvent(JSONObject().put("type", "thinking.settings").put("settings", res))
                res
            }
            "setInternetMode" -> {
                val res = prefs.setInternetMode(args.optBoolean(0, false))
                CapriRuntime.emitEvent(JSONObject().put("type", "internet.settings").put("settings", res))
                res
            }
            "getPersonality" -> prefs.getPersonality()
            "savePersonality" -> prefs.savePersonality(argObj)
            "setCommunicationStyle" -> prefs.savePersonality(JSONObject().put("style", arg0?.toString() ?: "default"))

            // ---- Initiative & Screen Observation ----
            "setInitiative" -> {
                val res = prefs.setInitiativeSettings(argObj)
                CapriRuntime.emitEvent(JSONObject().put("type", "initiative.settings").put("settings", res.optJSONObject("settings")))
                res
            }
            "testInitiative" -> triggerTestInitiative()
            "dismissInitiative" -> JSONObject().put("ok", true)
            "restoreInitiative" -> JSONObject().put("ok", true)
            "activity" -> JSONObject().put("phase", "active").put("reason", "android_active").put("nextAt", System.currentTimeMillis() + 60000L)
            "prepareScreenWatch", "prepareScreen" -> {
                CapriRuntime.uiDelegate?.onRequestScreenWatchPermission(true)
                JSONObject().put("ok", true).put("ready", true)
            }
            "stopScreenWatch", "cancelScreen", "closeScreen" -> {
                CapriRuntime.screenWatchDelegate?.stopWatching()
                JSONObject().put("ok", true)
            }
            "askObservedScreen", "askScreen" -> {
                val prompt = if (arg0 is JSONObject) arg0.optString("prompt", "Describe what's on my screen right now.") else arg0?.toString()
                CapriRuntime.screenWatchDelegate?.captureSingleFrameAndAsk(prompt)
                JSONObject().put("ok", true)
            }
            "screenSources" -> JSONObject().put("sources", JSONArray().put(JSONObject().put("id", "android_display").put("name", "Android Screen")))
            "screenshotSound" -> {
                CapriRuntime.voice.playShutterSound()
                JSONObject().put("ok", true)
            }

            // ---- Memory & Private Vault ----
            "memoryStatus" -> JSONObject().apply {
                put("enabled", true)
                put("count", prefs.getSavedMemories().length())
                put("usedPercent", 12)
            }
            "readSavedMemory" -> JSONObject().put("items", prefs.getSavedMemories())
            "changeSavedMemory" -> {
                val action = argObj.optString("action", "list")
                val items = when (action) {
                    "add" -> prefs.addSavedMemory(argObj.optString("text", ""))
                    "remove", "delete" -> prefs.removeSavedMemory(argObj.optString("id", ""))
                    else -> prefs.getSavedMemories()
                }
                JSONObject().put("items", items)
            }
            "saveMemory" -> {
                val txt = arg0?.toString() ?: ""
                JSONObject().put("items", prefs.addSavedMemory(txt))
            }
            "resetMemory" -> {
                prefs.clearAllMemories()
                JSONObject().put("ok", true)
            }
            "privateMemory" -> prefs.handlePrivateMemory(argObj)

            // ---- Music Awareness & Android MediaPlayer ----
            "musicStatus", "spotifyStatus" ->
                CapriRuntime.mediaDelegate?.getMusicStatus() ?: JSONObject().apply {
                    put("active", false); put("playing", false); put("phase", "idle")
                }
            "setMusicSettings" -> prefs.setMusicSettings(argObj)
            "musicCommand" -> {
                val cmd = arg0?.toString() ?: "random"
                when (cmd) {
                    "pause" -> CapriRuntime.mediaDelegate?.pausePlayback()
                    "resume" -> CapriRuntime.mediaDelegate?.resumePlayback()
                    "next" -> CapriRuntime.mediaDelegate?.nextTrack()
                    else -> CapriRuntime.mediaDelegate?.playRandomTrack()
                } ?: JSONObject().put("ok", false)
            }

            // ---- App Launcher ----
            "appCatalog" -> CapriRuntime.launcherDelegate?.getAppCatalog() ?: JSONObject().put("apps", JSONArray())
            "discoverApps" -> CapriRuntime.launcherDelegate?.discoverApps(argObj.optString("query", "")) ?: JSONObject().put("apps", JSONArray())
            "launchApp" -> {
                val query = arg0?.toString() ?: ""
                val launched = CapriRuntime.launcherDelegate?.launchByQuery(query)
                JSONObject().put("ok", launched != null).put("app", launched ?: "")
            }

            // ---- Timers & Reminders ----
            "timeStatus" -> JSONObject().apply {
                put("timers", prefs.getTimers())
                put("reminders", JSONArray())
                put("stopwatches", JSONArray())
            }
            "timeAction" -> handleTimeAction(argObj)

            // ---- Windows, Settings UI & Overlay Controls ----
            "openSettings" -> {
                CapriRuntime.uiDelegate?.onOpenSettings(arg0?.toString())
                JSONObject().put("ok", true)
            }
            "closeSettings" -> {
                CapriRuntime.uiDelegate?.onCloseSettings()
                JSONObject().put("ok", true)
            }
            "hide" -> {
                CapriRuntime.uiDelegate?.onHideWindow()
                JSONObject().put("ok", true)
            }
            "toggleOverlay" -> {
                val enable = args.optBoolean(0, !prefs.isOverlayActive())
                CapriRuntime.uiDelegate?.onToggleOverlay(enable)
                JSONObject().put("overlayActive", enable)
            }
            "toggleTouchLock" -> {
                val lock = args.optBoolean(0, !prefs.isOverlayTouchLocked())
                CapriRuntime.overlayDelegate?.setTouchLock(lock)
                JSONObject().put("locked", lock)
            }
            "triggerTeleport" -> {
                val style = arg0?.toString() ?: "lightning"
                CapriRuntime.overlayDelegate?.triggerTeleport(style)
                JSONObject().put("ok", true)
            }
            "settingsLoading", "settingsReady", "settingsRendered" -> JSONObject().put("ok", true)
            "startupIntro" -> {
                if (arg0?.toString() == "done" || arg0?.toString() == "complete") {
                    prefs.markStartupIntroShown()
                }
                JSONObject().put("ok", true)
            }
            "addAttachment" -> {
                CapriRuntime.uiDelegate?.onPickAttachment()
                JSONObject().put("ok", true)
            }

            // ---- Safe PC-Disabled Status Stubs (Zero Loading Skeletons) ----
            "modelStatus" -> JSONObject().put("models", JSONArray()).put("installed", JSONArray()).put("androidCloudOnly", true)
            "modelDevices" -> JSONObject().put("devices", JSONArray()).put("mode", "cloud")
            "huggingFaceStatus" -> JSONObject().put("models", JSONArray()).put("hasToken", false)
            "audioRouting" -> JSONObject().put("routes", JSONObject().put("speaker", "default")).put("devices", JSONArray())
            "updateStatus" -> JSONObject().put("currentVersion", "1.3.1-android").put("upToDate", true).put("available", false)
            "githubStatus" -> JSONObject().put("connected", false)
            "discordStatus" -> JSONObject().put("connected", false).put("enabled", false)
            "computerAccessStatus" -> JSONObject().put("enabled", false).put("supported", false)
            "computerTaskStatus" -> JSONObject().put("running", false)
            "voiceTrainingStatus" -> JSONObject().put("supported", false).put("stage", "idle")
            "developerDiagnostics" -> JSONObject().put("platform", "android").put("version", "1.3.1")
            "resourceMonitorSample" -> JSONObject().put("cpu", 0).put("memoryMb", 0).put("supported", false)

            else -> JSONObject().put("ok", true)
        }
    }

    private suspend fun handleChatSend(args: JSONArray): JSONObject {
        val prefs = CapriRuntime.prefs
        val raw = args.opt(0)
        val userText = when (raw) {
            is JSONObject -> raw.optString("text", raw.optString("message", ""))
            else -> raw?.toString() ?: ""
        }.trim()

        val attachments = mutableListOf<String>()
        if (raw is JSONObject) {
            val attArr = raw.optJSONArray("attachments")
            if (attArr != null) {
                for (i in 0 until attArr.length()) {
                    val b64 = attArr.optJSONObject(i)?.optString("base64", "")
                        ?: attArr.optString(i, "")
                    if (b64.isNotBlank()) attachments.add(b64)
                }
            }
        }

        if (userText.isBlank() && attachments.isEmpty()) {
            return JSONObject().put("ok", false).put("message", "Empty message")
        }

        val turnId = (raw as? JSONObject)?.optString("id", "")?.ifBlank { null } ?: UUID.randomUUID().toString()
        val assistantId = "ast_$turnId"
        val userMsg = prefs.appendMessage("user", userText, id = "usr_$turnId", status = "completed")
        val assistantPlaceholder = JSONObject().apply {
            put("id", assistantId)
            put("role", "assistant")
            put("text", "")
            put("status", "streaming")
            put("createdAt", System.currentTimeMillis())
        }

        CapriRuntime.emitEvent(JSONObject().apply {
            put("type", "turn.started")
            put("turnId", turnId)
            put("source", "chat")
            put("silent", false)
            put("user", userMsg)
            put("assistant", assistantPlaceholder)
        })

        // Fast native Android skills: App Launch & Local Music Commands
        val launchMatch = Regex("^(?:capri[,\\s]+)?(?:open|launch|start|открой|запусти)\\s+(.+)$", RegexOption.IGNORE_CASE).find(userText)
        if (launchMatch != null) {
            val query = launchMatch.groupValues[1].trim()
            val appName = CapriRuntime.launcherDelegate?.launchByQuery(query)
            if (appName != null) {
                val reply = "Opening $appName right now."
                finishAssistantTurn(turnId, assistantId, reply)
                return JSONObject().put("ok", true).put("reply", reply)
            }
        }

        val musicReply = CapriRuntime.mediaDelegate?.handleVoiceCommand(userText)
        if (musicReply != null) {
            finishAssistantTurn(turnId, assistantId, musicReply)
            return JSONObject().put("ok", true).put("reply", musicReply)
        }

        // Stream Cloud Brain LLM + Sentence-by-Sentence Voice Pipelining
        CapriRuntime.voice.resetPipeline()
        CapriRuntime.brain.streamChat(
            userText = userText.ifBlank { "Describe this image." },
            attachmentsBase64 = attachments,
            onDelta = { delta ->
                CapriRuntime.voice.pushStreamToken(delta)
                CapriRuntime.emitEvent(JSONObject().apply {
                    put("type", "turn.delta")
                    put("turnId", turnId)
                    put("text", delta)
                })
            },
            onComplete = { full ->
                CapriRuntime.voice.flushStreamPipeline()
                val text = full.ifBlank { "..." }
                val stored = prefs.appendMessage("assistant", text, id = assistantId, status = "completed")
                CapriRuntime.overlayDelegate?.showFloatingReply(text)
                CapriRuntime.emitEvent(JSONObject().apply {
                    put("type", "turn.completed")
                    put("turnId", turnId)
                    put("assistant", stored)
                })
            },
            onError = { err ->
                CapriRuntime.voice.stopAll()
                val failedMsg = JSONObject().apply {
                    put("id", assistantId)
                    put("role", "assistant")
                    put("text", err)
                    put("status", "failed")
                    put("createdAt", System.currentTimeMillis())
                }
                CapriRuntime.emitEvent(JSONObject().apply {
                    put("type", "turn.failed")
                    put("turnId", turnId)
                    put("message", err)
                    put("assistant", failedMsg)
                })
            }
        )
        return JSONObject().put("ok", true).put("turnId", turnId)
    }

    private fun finishAssistantTurn(turnId: String, assistantId: String, reply: String) {
        val stored = CapriRuntime.prefs.appendMessage("assistant", reply, id = assistantId, status = "completed")
        CapriRuntime.voice.speakText(reply)
        CapriRuntime.overlayDelegate?.showFloatingReply(reply)
        CapriRuntime.emitEvent(JSONObject().apply {
            put("type", "turn.completed")
            put("turnId", turnId)
            put("assistant", stored)
        })
    }

    private suspend fun triggerTestInitiative(): JSONObject {
        val handledScreen = CapriRuntime.screenWatchDelegate?.captureSingleFrameAndAsk(
            "React naturally to whatever is currently visible on the user's screen right now."
        ) ?: false
        if (!handledScreen) {
            val turnId = UUID.randomUUID().toString()
            val assistantId = "ast_$turnId"
            val placeholder = JSONObject().apply {
                put("id", assistantId)
                put("role", "assistant")
                put("text", "")
                put("status", "streaming")
                put("createdAt", System.currentTimeMillis())
            }
            CapriRuntime.emitEvent(JSONObject().apply {
                put("type", "turn.started")
                put("turnId", turnId)
                put("source", "initiative")
                put("silent", false)
                put("assistant", placeholder)
            })
            val prompt = "[PROACTIVE CHECK-IN] Give a brief, lively 1-sentence spontaneous greeting or observation to check in with the user."
            CapriRuntime.voice.resetPipeline()
            CapriRuntime.brain.streamChat(
                userText = prompt,
                onDelta = { d ->
                    CapriRuntime.voice.pushStreamToken(d)
                    CapriRuntime.emitEvent(JSONObject().apply {
                        put("type", "turn.delta")
                        put("turnId", turnId)
                        put("text", d)
                    })
                },
                onComplete = { full ->
                    CapriRuntime.voice.flushStreamPipeline()
                    val text = full.ifBlank { "Hey! All systems nominal—need a hand with anything?" }
                    finishAssistantTurn(turnId, assistantId, text)
                },
                onError = {
                    val fallback = "Hey! I'm online and hanging out whenever you want to chat."
                    finishAssistantTurn(turnId, assistantId, fallback)
                }
            )
        }
        return JSONObject().apply {
            put("reason", "initiative_triggered")
            put("nextAt", System.currentTimeMillis() + 60_000L)
        }
    }

    private fun handleTimeAction(obj: JSONObject): JSONObject {
        val action = obj.optString("action", "status")
        val timers = CapriRuntime.prefs.getTimers()
        if (action == "create" || action == "start") {
            val sec = obj.optInt("seconds", 60).coerceAtLeast(1)
            val label = obj.optString("label", "Timer")
            timers.put(JSONObject().apply {
                put("id", UUID.randomUUID().toString())
                put("label", label)
                put("durationMs", sec * 1000L)
                put("endsAt", System.currentTimeMillis() + sec * 1000L)
            })
            CapriRuntime.prefs.saveTimers(timers)
        } else if (action == "remove" || action == "cancel") {
            val id = obj.optString("id", "")
            val next = JSONArray()
            for (i in 0 until timers.length()) {
                val item = timers.optJSONObject(i) ?: continue
                if (item.optString("id") != id) next.put(item)
            }
            CapriRuntime.prefs.saveTimers(next)
        }
        return JSONObject().put("timers", CapriRuntime.prefs.getTimers()).put("reminders", JSONArray()).put("stopwatches", JSONArray())
    }

    private fun buildBootstrapPayload(): JSONObject {
        val prefs = CapriRuntime.prefs
        val catalog = getRuntimeCatalog()
        val extras = prefs.getDefaultBootstrapExtras()
        val langs = prefs.getLanguages()

        return JSONObject().apply {
            put("androidPlatform", true)
            put("attachmentVision", true)
            put("skills", prefs.getSkillSettings())
            put("thinking", JSONObject().put("enabled", prefs.getThinkingMode()))
            put("coding", JSONObject().put("enabled", false))
            put("internet", JSONObject().put("enabled", prefs.getInternetMode()))
            put("time", JSONObject().put("timers", prefs.getTimers()).put("reminders", JSONArray()).put("stopwatches", JSONArray()))
            put("inference", prefs.getInferenceSummary())
            put("windowSettings", JSONObject().put("alwaysOnTop", true).put("focusMode", false).put("avatarOnly", false))
            if (role == "settings") {
                put("loginStartup", JSONObject().put("enabled", false).put("supported", false))
            }
            put("callCamera", JSONObject().put("enabled", false).put("supported", false))
            put("settingsVersions", prefs.getRevisionsJson())
            put("screenSettings", extras.optJSONObject("screenSettings"))
            put("spotify", JSONObject().put("connected", true).put("enabled", true))
            put("models", JSONObject().put("models", JSONArray()).put("androidCloudOnly", true))
            put("modelIdlePolicy", JSONObject().put("unloadMinutes", 0))
            put("modelMemory", JSONObject().put("usedPercent", 0))
            put("updates", JSONObject().put("currentVersion", "1.3.1-android").put("upToDate", true))
            if (role == "companion") {
                put("messages", prefs.getMessages())
                put("offerPatchNotes", false)
                put("portraitFallback", false)
                put("offerBeginnerGuide", !prefs.isStartupIntroShown())
            }
            put("companion", prefs.getCompanionSettings())
            put("startup", JSONObject().put("phase", "ready").put("ready", true))
            put("backend", JSONObject().put("phase", "ready").put("ready", true))
            put("power", JSONObject().put("phase", "awake"))
            put("warning", JSONObject.NULL)
            put("artwork", catalog.optJSONObject("artwork") ?: JSONObject().put("mode", "capri"))
            put("activeTurnId", JSONObject.NULL)
            put("language", langs.optString("conversation", "en"))
            put("sprite", catalog.optJSONObject("sprite") ?: JSONObject().put("width", 1254).put("height", 1254))
            put("avatars", catalog.opt("avatars") ?: JSONObject())
            put("animation", catalog.optJSONObject("animation") ?: JSONObject())
            if (role == "settings") {
                put("avatarGallery", catalog.optJSONObject("avatarGallery") ?: JSONObject())
            }
            put("musicArtwork", catalog.optJSONObject("musicArtwork") ?: JSONObject())
            put("musicListening", CapriRuntime.mediaDelegate?.getMusicStatus() ?: JSONObject().put("active", false).put("playing", false))
            put("audioRouting", JSONObject().put("routes", JSONObject().put("speaker", "default")))
            put("startupIntro", if (!prefs.isStartupIntroShown()) catalog.opt("startupIntro") ?: JSONObject.NULL else JSONObject.NULL)
            put("avatar", prefs.getAvatarState())
            put("avatarLayout", JSONObject().put("edge", "bottom").put("mode", "standing"))
            put("dimming", extras.optJSONObject("dimming"))
            put("voice", JSONObject().apply {
                put("enabled", prefs.isVoiceEnabled())
                put("volume", prefs.getVoiceVolume())
                put("available", true)
            })
            put("speech", prefs.getSpeechSettings())
            put("microphone", JSONObject().apply {
                put("available", true)
                put("active", false)
                put("microphoneGain", 1.0)
                put("resumeAfterRestart", false)
            })
            put("presence", JSONObject().put("pinned", false))
            put("voiceEffects", prefs.getVoiceEffects())
            put("allowModelCallAudio", false)
            put("callVoiceVolume", 50)
            put("languages", langs)
            put("languagePacks", CapriRuntime.listInstalledLocales(context))
            put("speechPlatform", "android")
            put("recognitionAvailability", JSONObject().put("available", true))
            put("speechAvailability", JSONObject().put("en", true).put("ru", true))
            put("speechInstallation", JSONObject().put("installing", false))
            put("fileAccess", JSONObject().put("folders", JSONArray()).put("supported", false))
            put("applications", CapriRuntime.launcherDelegate?.getAppCatalog() ?: JSONObject().put("apps", JSONArray()))
            put("applicationAccess", JSONObject().put("enabled", true))
            put("initiative", prefs.getInitiativeSettings())
            put("awareness", JSONObject().apply {
                put("active", CapriRuntime.screenWatchDelegate?.isWatching() ?: false)
                put("status", "ready")
                put("scheduling", JSONObject().put("reason", "ready").put("nextAt", System.currentTimeMillis() + 60_000L))
            })
            put("screen", CapriRuntime.screenWatchDelegate?.getStatus() ?: JSONObject().put("watching", false))
        }
    }
}
