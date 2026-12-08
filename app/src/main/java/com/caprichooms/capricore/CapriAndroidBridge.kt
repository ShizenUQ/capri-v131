package com.caprichooms.capricore

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
            val raw = context.assets.open("capricore/runtime-catalog.json").bufferedReader().use { it.readText() }.replace("capri://desktop/", "https://appassets.androidplatform.net/assets/capricore/")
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
            "discoverAiProviders" -> JSONObject().apply {
                put("apps", JSONArray())
                put("servers", JSONArray())
            }
            "chatGPTPlan" -> JSONObject().apply {
                put("profiles", JSONArray())
                put("selectedId", "")
            }

            // ---- Chat & Streaming ----
            "send" -> handleChatSend(args)
            "sendAttachments" -> handleChatSend(args)
            "cancel" -> {
                CapriRuntime.brain.cancelActiveRequest()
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
                put("platform", "android")
                put("phase", "idle")
                put("models", JSONArray().put(JSONObject().apply {
                    put("id", "android-tts")
                    put("name", "Android System Voice")
                    put("backend", "espeak-ng")
                    put("installed", true)
                    put("languages", JSONArray(listOf("en", "ru", "es", "ja", "zh")))
                    put("devices", JSONArray(listOf("cpu")))
                }))
                put("selections", JSONObject())
                put("defaults", JSONObject().put("multilingual", "android-tts"))
                put("breezeSupported", false)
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
                val dev = JSONObject().put("deviceId", "default").put("deviceLabel", "Android Microphone")
                put("devices", JSONArray().put(dev))
                put("selection", dev)
            }
            "speechAvailability" -> JSONObject().apply {
                put("en", true); put("ru", true); put("es", true); put("ja", true); put("zh", true)
            }
            "speechInstallStatus" -> JSONObject().put("installing", false).put("installed", true)
            "setSpeechSettings" -> prefs.setSpeechSettings(argObj)
            "setDimming" -> {
                val next = prefs.setDimming(argObj)
                CapriRuntime.emitEvent(JSONObject().put("type", "dimming").put("settings", next))
                next
            }
            "setAvatarLayout" -> {
                val next = prefs.setAvatarLayout(argObj)
                CapriRuntime.emitEvent(JSONObject().put("type", "avatar.layout").put("layout", next))
                next
            }
            "avatarReady", "avatarFrameReady", "startAvatarDrag" -> true
            "endAvatarDrag" -> {
                val click = argObj.optBoolean("click", false)
                val pt = argObj.optJSONObject("point")
                if (click && pt != null) {
                    CapriRuntime.voice.playWakeChime()
                    if (pt.optDouble("y", 999.0) < 420.0) {
                        CapriRuntime.emitEvent(JSONObject().apply {
                            put("type", "avatar.headpat")
                            put("point", pt)
                        })
                    } else {
                        CapriRuntime.emitEvent(JSONObject().apply {
                            put("type", "avatar.tap")
                            put("point", pt)
                            put("count", 1)
                            put("pulse", true)
                            put("tone", "cyan")
                            put("part", "body")
                        })
                    }
                }
                true
            }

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
            "screenSources" -> JSONArray().put(
                JSONObject()
                    .put("id", "android_display")
                    .put("type", "monitor")
                    .put("label", "Android Screen")
            )
            "setScreenSettings" -> prefs.setScreenSettings(argObj)
            "screenFormCommand" -> {
                val cmdAction = argObj.optString("action", "state")
                when (cmdAction) {
                    "start" -> CapriRuntime.uiDelegate?.onRequestScreenWatchPermission(true)
                    "stop" -> CapriRuntime.screenWatchDelegate?.stopWatching()
                    "capture", "ask" -> {
                        val prompt = argObj.optString("question", "Describe what's on my screen right now.")
                        CapriRuntime.screenWatchDelegate?.captureSingleFrameAndAsk(prompt)
                    }
                }
                JSONObject().apply {
                    put("status", CapriRuntime.screenWatchDelegate?.getStatus() ?: JSONObject().put("active", false))
                    put("sources", JSONArray().put(
                        JSONObject()
                            .put("id", "android_display")
                            .put("type", "monitor")
                            .put("label", "Android Screen")
                    ))
                }
            }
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
            "privateMemory" -> {
                if (argObj.optString("action") == "chat") {
                    val reply = CapriRuntime.brain.askPrivateChat(
                        argObj.optString("text", ""),
                        argObj.optBoolean("allowApi", true)
                    )
                    JSONObject().put("text", reply)
                } else {
                    prefs.handlePrivateMemory(argObj)
                }
            }
            "privateMemoryStatus" -> prefs.getPrivateMemoryStatus()

            // ---- Music Awareness & Android MediaPlayer ----
            "musicStatus" ->
                CapriRuntime.mediaDelegate?.getMusicStatus() ?: JSONObject().apply {
                    put("enabled", false); put("captureActive", false); put("hearingMusic", false)
                    put("phase", "off"); put("settings", prefs.getMusicSettings())
                }
            "spotify", "spotifyStatus" -> JSONObject().apply {
                put("enabled", true)
                put("prepared", true)
                put("phase", "idle")
                put("connection", "connected")
            }
            "setSpotifyAccess", "checkSpotify" -> JSONObject().apply {
                put("enabled", args.optBoolean(0, true))
                put("prepared", true)
                put("phase", "idle")
                put("connection", "connected")
            }
            "setMusicSettings" -> {
                prefs.setMusicSettings(argObj)
                val status = CapriRuntime.mediaDelegate?.getMusicStatus() ?: JSONObject().apply {
                    val enabled = argObj.optBoolean("enabled", false)
                    put("enabled", enabled)
                    put("captureActive", enabled)
                    put("hearingMusic", false)
                    put("phase", if (enabled) "listening" else "off")
                    put("settings", prefs.getMusicSettings())
                }
                CapriRuntime.emitEvent(JSONObject(status.toString()).put("type", "music.status"))
                status
            }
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
            "applicationAccess" -> JSONObject().put("enabled", true)
            "appCatalog", "grantDiscoveredApp", "updateCatalogApp" ->
                CapriRuntime.launcherDelegate?.getAppCatalogArray() ?: JSONArray()
            "discoverApps" -> {
                val q = if (arg0 is String) arg0 else argObj.optString("query", "")
                CapriRuntime.launcherDelegate?.discoverAppsArray(q) ?: JSONArray()
            }
            "setApplications" -> JSONObject().apply {
                put("notepad", argObj.optBoolean("notepad", false))
                put("calculator", argObj.optBoolean("calculator", false))
            }
            "launchApp" -> {
                val query = arg0?.toString() ?: ""
                val launched = CapriRuntime.launcherDelegate?.launchByQuery(query)
                JSONObject().put("ok", launched != null).put("app", launched ?: "")
            }

            // ---- Timers & Reminders ----
            "timeStatus" -> buildTimeArray()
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
                val cmd = arg0?.toString() ?: ""
                when (cmd) {
                    "play" -> if (!prefs.isStartupIntroShown()) "play" else "skip"
                    "done", "complete", "cancel" -> {
                        prefs.markStartupIntroShown()
                        JSONObject().put("ok", true)
                    }
                    else -> JSONObject().put("ok", true)
                }
            }
            "resetSettings" -> {
                val res = prefs.resetAllUiSettings()
                CapriRuntime.emitEvent(JSONObject().apply {
                    put("type", "companion.settings")
                    put("settings", res.optJSONObject("companion"))
                    put("reset", true)
                })
                CapriRuntime.emitEvent(JSONObject().apply {
                    put("type", "avatar.layout")
                    put("layout", res.optJSONObject("avatarLayout"))
                    put("reset", true)
                })
                CapriRuntime.overlayDelegate?.notifyColorsChanged()
                res
            }
            "openNotificationListenerSettings" -> {
                mainHandler.post {
                    try {
                        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                    } catch (_: Throwable) {}
                }
                JSONObject().put("ok", true)
            }
            "addAttachment" -> {
                CapriRuntime.uiDelegate?.onPickAttachment()
                JSONObject().put("ok", true)
            }

            // ---- Safe PC-Disabled Status Stubs (Zero Loading Skeletons) ----
            "modelStatus" -> buildModelStatus()
            "modelDevices" -> JSONObject().apply {
                put("devices", JSONArray())
                put("current", JSONObject().put("language", "cloud").put("voice", "cloud"))
            }
            "huggingFaceStatus" -> JSONObject().apply {
                put("phase", "idle")
                put("results", JSONArray())
                put("installed", JSONArray())
                put("credentials", JSONObject().put("hasToken", false))
            }
            "fileAccess" -> JSONObject().apply {
                put("scopes", JSONArray())
                put("folders", JSONArray())
                put("supported", false)
                put("warning", "")
            }
            "fileRecovery" -> JSONArray()
            "audioRouting", "setAudioRoute" -> buildAudioRouting(prefs)
            "updateStatus" -> buildUpdatesStatus()
            "githubStatus" -> JSONObject().put("connected", false)
            "discordStatus" -> JSONObject().put("connected", false).put("enabled", false)
            "computerAccessStatus" -> JSONObject().put("enabled", false).put("supported", false)
            "computerTaskStatus" -> JSONObject().put("running", false).put("active", false).put("phase", "idle")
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
        val thinkingSel = prefs.setAvatarSelection("thinking")
        CapriRuntime.emitEvent(JSONObject().put("type", "avatar.selection").put("selection", thinkingSel))
        CapriRuntime.overlayDelegate?.setExpression("thinking")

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
                val replySel = prefs.setAvatarSelection("happy")
                CapriRuntime.emitEvent(JSONObject().put("type", "avatar.selection").put("selection", replySel))
                CapriRuntime.overlayDelegate?.setExpression("happy")
                CapriRuntime.overlayDelegate?.showFloatingReply(text)
                CapriRuntime.emitEvent(JSONObject().apply {
                    put("type", "turn.completed")
                    put("turnId", turnId)
                    put("assistant", stored)
                })
            },
            onError = { err ->
                CapriRuntime.voice.stopAll()
                val errSel = prefs.setAvatarSelection("neutral")
                CapriRuntime.emitEvent(JSONObject().put("type", "avatar.selection").put("selection", errSel))
                CapriRuntime.overlayDelegate?.setExpression("neutral")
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

    private fun buildTimeArray(): JSONArray {
        val raw = CapriRuntime.prefs.getTimers()
        val now = System.currentTimeMillis()
        val out = JSONArray()
        for (i in 0 until raw.length()) {
            val item = raw.optJSONObject(i) ?: continue
            val kind = item.optString("kind", "timer")
            val title = item.optString("title", item.optString("label", if (kind == "stopwatch") "Stopwatch" else "Timer"))
            val durationMs = item.optLong("durationMs", 60_000L)
            val endsAt = item.optLong("endsAt", now + durationMs)
            val paused = item.optBoolean("paused", false)
            val pausedRemaining = item.optLong("pausedRemainingMs", (endsAt - now).coerceAtLeast(0L))
            val remainingMs = if (paused) pausedRemaining else (endsAt - now).coerceAtLeast(0L)
            val elapsedMs = if (kind == "stopwatch") {
                if (paused) item.optLong("elapsedMs", 0L)
                else (now - item.optLong("startedAt", now)).coerceAtLeast(0L)
            } else 0L
            val state = when {
                paused -> "paused"
                kind != "stopwatch" && remainingMs <= 0L -> "due"
                else -> "running"
            }
            out.put(JSONObject().apply {
                put("id", item.optString("id", UUID.randomUUID().toString()))
                put("kind", kind)
                put("title", title)
                put("label", title)
                put("seconds", (durationMs / 1000L).toInt().coerceAtLeast(1))
                put("durationMs", durationMs)
                put("endsAt", endsAt)
                put("dueAt", endsAt)
                put("remainingMs", remainingMs)
                put("elapsedMs", elapsedMs)
                put("state", state)
            })
        }
        return out
    }

    private fun handleTimeAction(obj: JSONObject): JSONArray {
        val action = obj.optString("action", "status").lowercase()
        val timers = CapriRuntime.prefs.getTimers()
        val now = System.currentTimeMillis()
        when (action) {
            "create", "start", "timer", "reminder", "stopwatch" -> {
                val kind = if (action in listOf("timer", "reminder", "stopwatch")) action else obj.optString("kind", "timer")
                val sec = obj.optInt("seconds", 300).coerceAtLeast(1)
                val title = obj.optString("title", obj.optString("label", "")).ifBlank {
                    when (kind) {
                        "stopwatch" -> "Stopwatch"
                        "reminder" -> "Reminder"
                        else -> "Timer"
                    }
                }
                timers.put(JSONObject().apply {
                    put("id", UUID.randomUUID().toString())
                    put("kind", kind)
                    put("title", title)
                    put("label", title)
                    put("durationMs", sec * 1000L)
                    put("endsAt", now + sec * 1000L)
                    put("startedAt", now)
                    put("paused", false)
                })
                CapriRuntime.prefs.saveTimers(timers)
            }
            "pause" -> {
                val id = obj.optString("id", "")
                val next = JSONArray()
                for (i in 0 until timers.length()) {
                    val item = timers.optJSONObject(i) ?: continue
                    if (item.optString("id") == id && !item.optBoolean("paused", false)) {
                        val rem = (item.optLong("endsAt", now) - now).coerceAtLeast(0L)
                        val elapsed = (now - item.optLong("startedAt", now)).coerceAtLeast(0L)
                        item.put("paused", true)
                        item.put("pausedRemainingMs", rem)
                        item.put("elapsedMs", elapsed)
                    }
                    next.put(item)
                }
                CapriRuntime.prefs.saveTimers(next)
            }
            "resume" -> {
                val id = obj.optString("id", "")
                val next = JSONArray()
                for (i in 0 until timers.length()) {
                    val item = timers.optJSONObject(i) ?: continue
                    if (item.optString("id") == id && item.optBoolean("paused", false)) {
                        val rem = item.optLong("pausedRemainingMs", 60_000L)
                        val elapsed = item.optLong("elapsedMs", 0L)
                        item.put("paused", false)
                        item.put("endsAt", now + rem)
                        item.put("startedAt", now - elapsed)
                    }
                    next.put(item)
                }
                CapriRuntime.prefs.saveTimers(next)
            }
            "reset" -> {
                val id = obj.optString("id", "")
                val next = JSONArray()
                for (i in 0 until timers.length()) {
                    val item = timers.optJSONObject(i) ?: continue
                    if (item.optString("id") == id) {
                        item.put("startedAt", now)
                        item.put("elapsedMs", 0L)
                        item.put("endsAt", now + item.optLong("durationMs", 60_000L))
                    }
                    next.put(item)
                }
                CapriRuntime.prefs.saveTimers(next)
            }
            "snooze" -> {
                val id = obj.optString("id", "")
                val next = JSONArray()
                for (i in 0 until timers.length()) {
                    val item = timers.optJSONObject(i) ?: continue
                    if (item.optString("id") == id) {
                        item.put("paused", false)
                        item.put("endsAt", now + 300_000L)
                    }
                    next.put(item)
                }
                CapriRuntime.prefs.saveTimers(next)
            }
            "remove", "cancel", "dismiss" -> {
                val id = obj.optString("id", "")
                val next = JSONArray()
                for (i in 0 until timers.length()) {
                    val item = timers.optJSONObject(i) ?: continue
                    if (item.optString("id") != id) next.put(item)
                }
                CapriRuntime.prefs.saveTimers(next)
            }
        }
        val out = buildTimeArray()
        CapriRuntime.emitEvent(JSONObject().put("type", "time.changed").put("objects", out))
        return out
    }

    private fun buildModelStatus(): JSONObject = JSONObject().apply {
        put("profiles", JSONArray())
        put("models", JSONArray())
        put("current", "")
        put("nativeActive", true)
        put("nativeModel", "Cloud API")
        put("remoteActive", true)
        put("contextTokens", 128000)
        put("contextChoices", JSONArray(listOf(32768, 65536, 131072)))
        put("phase", "idle")
        put("androidCloudOnly", true)
        put("setupRequired", false)
        put("ready", true)
    }

    private fun buildUpdatesStatus(): JSONObject = JSONObject().apply {
        put("current", "v1.3.1")
        put("currentVersion", "1.3.1-android")
        put("mode", "archive")
        put("phase", "current")
        put("automatic", false)
        put("experimental", false)
        put("upToDate", true)
        put("available", false)
    }

    private fun buildAudioRouting(prefs: CapriPrefsStore): JSONObject = JSONObject().apply {
        val mic = JSONObject().put("deviceId", "default").put("deviceLabel", "Android Microphone")
        put("routes", JSONObject().put("speaker", "").put("microphone", "default"))
        put("routeLabels", JSONObject())
        put("devices", JSONObject().apply {
            put("endpoints", JSONArray())
            put("inputs", JSONArray())
            put("outputs", JSONArray())
            put("callOutputs", JSONArray())
        })
        put("microphone", mic)
        put("voiceVolume", (prefs.getVoiceVolume() * 100.0).toInt().coerceIn(0, 100))
    }

    private fun buildBootstrapPayload(): JSONObject {
        val prefs = CapriRuntime.prefs
        val catalog = getRuntimeCatalog()
        val langs = prefs.getLanguages()
        val speech = prefs.getSpeechSettings()
        val voiceApiEnabled = prefs.getVoiceApiStatus().optBoolean("enabled", false)
        val music = CapriRuntime.mediaDelegate?.getMusicStatus() ?: JSONObject().apply {
            put("enabled", false); put("captureActive", false); put("hearingMusic", false)
            put("phase", "off"); put("settings", prefs.getMusicSettings())
        }

        return JSONObject().apply {
            put("androidPlatform", true)
            put("attachmentVision", true)
            put("skills", prefs.getSkillSettings())
            put("thinking", JSONObject().put("enabled", prefs.getThinkingMode()))
            put("coding", JSONObject().put("enabled", false))
            put("internet", JSONObject().put("enabled", prefs.getInternetMode()))
            put("time", buildTimeArray())
            put("inference", prefs.getInferenceSummary())
            put("windowSettings", JSONObject().put("alwaysOnTop", true).put("focusMode", false).put("avatarOnly", false))
            if (role == "settings") {
                put("loginStartup", JSONObject().put("available", false).put("enabled", false).put("supported", false))
            }
            put("callCamera", JSONObject().put("enabled", false).put("supported", false).put("background", JSONObject()))
            put("settingsVersions", prefs.getRevisionsJson())
            put("screenSettings", prefs.getScreenSettings())
            put("screenObservation", JSONObject().put("phase", "idle"))
            put("spotify", JSONObject().put("enabled", true).put("prepared", true).put("phase", "idle").put("connection", "connected"))
            put("models", buildModelStatus())
            put("modelIdlePolicy", JSONObject().put("unloadMinutes", 0))
            put("modelMemory", "ready")
            put("updates", buildUpdatesStatus())
            if (role != "settings") {
                put("messages", prefs.getMessages())
                put("offerPatchNotes", false)
                put("portraitFallback", false)
                put("offerBeginnerGuide", !prefs.isStartupIntroShown())
            }
            put("companion", prefs.getCompanionSettings())
            put("startup", JSONObject().put("phase", "ready").put("ready", true).put("finished", true).put("stages", JSONArray()))
            put("backend", JSONObject().put("phase", "ready").put("ready", true).put("message", "Ready"))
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
            put("musicListening", music)
            put("audioRouting", buildAudioRouting(prefs))
            put("startupIntro", if (!prefs.isStartupIntroShown()) catalog.opt("startupIntro") ?: JSONObject.NULL else JSONObject.NULL)
            put("avatar", prefs.getAvatarState())
            put("avatarLayout", prefs.getAvatarLayout())
            put("dimming", prefs.getDimming())
            put("voice", JSONObject().apply {
                put("enabled", prefs.isVoiceEnabled())
                put("volume", (prefs.getVoiceVolume() * 100.0).toInt().coerceIn(0, 100))
                put("available", true)
                put("ready", true)
                put("source", if (voiceApiEnabled) "api" else "local")
                put("language", langs.optString("speech", "en"))
            })
            put("speech", speech)
            put("microphone", JSONObject().apply {
                put("available", true)
                put("active", false)
                put("microphoneGain", speech.optInt("microphoneGain", 100))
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
            put("speechInstallation", JSONObject().put("installing", false).put("phase", "idle"))
            put("fileAccess", JSONObject().apply {
                put("scopes", JSONArray())
                put("folders", JSONArray())
                put("supported", false)
                put("warning", "")
            })
            put("applications", JSONObject().put("notepad", false).put("calculator", false))
            put("applicationAccess", JSONObject().put("enabled", true))
            put("initiative", prefs.getInitiativeSettings())
            put("awareness", JSONObject().apply {
                put("active", CapriRuntime.screenWatchDelegate?.isWatching() ?: false)
                put("status", "ready")
                put("scheduling", JSONObject().put("reason", "ready").put("nextAt", System.currentTimeMillis() + 60_000L))
            })
            put("screen", CapriRuntime.screenWatchDelegate?.getStatus() ?: JSONObject().put("watching", false))
            put("overlayActive", prefs.isOverlayActive())
            put("overlayTouchLocked", prefs.isOverlayTouchLocked())
        }
    }
}
