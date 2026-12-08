package com.caprichooms.capricore

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

object CapriRuntime {

    interface UiDelegate {
        fun onOpenSettings(section: String?)
        fun onCloseSettings()
        fun onHideWindow()
        fun onToggleOverlay(enable: Boolean)
        fun onStartVoiceMic()
        fun onStopVoiceMic()
        fun onRequestScreenWatchPermission(enable: Boolean)
        fun onPickAttachment()
    }

    interface OverlayDelegate {
        fun showFloatingReply(text: String)
        fun triggerTeleport(style: String)
        fun setTouchLock(locked: Boolean)
        fun notifyColorsChanged()
        fun notifyMusicPlaying(playing: Boolean, title: String, artist: String)
        fun setExpression(expressionId: String)
    }

    interface MediaDelegate {
        fun getMusicStatus(): JSONObject
        fun playRandomTrack(): JSONObject
        fun playQuery(query: String): JSONObject
        fun pausePlayback(): JSONObject
        fun resumePlayback(): JSONObject
        fun nextTrack(): JSONObject
        fun handleVoiceCommand(text: String): String?
    }

    interface LauncherDelegate {
        fun getAppCatalog(): JSONObject
        fun getAppCatalogArray(): JSONArray
        fun discoverApps(query: String): JSONObject
        fun discoverAppsArray(query: String): JSONArray
        fun launchByQuery(query: String): String?
    }

    interface ScreenWatchDelegate {
        fun isWatching(): Boolean
        fun captureSingleFrameAndAsk(prompt: String?): Boolean
        fun stopWatching()
        fun getStatus(): JSONObject
    }

    @Volatile
    private var initialized = false
    lateinit var prefs: CapriPrefsStore
        private set
    lateinit var brain: CapriBrainClient
        private set
    lateinit var voice: CapriVoiceEngine
        private set
    lateinit var recolor: CapriAvatarRecolor
        private set
    lateinit var appContext: Context
        private set

    @Volatile var uiDelegate: UiDelegate? = null
    @Volatile var overlayDelegate: OverlayDelegate? = null
    @Volatile var mediaDelegate: MediaDelegate? = null
    @Volatile var launcherDelegate: LauncherDelegate? = null
    @Volatile var screenWatchDelegate: ScreenWatchDelegate? = null

    private val eventListeners = CopyOnWriteArrayList<(JSONObject) -> Unit>()

    @Synchronized
    fun ensureInit(context: Context) {
        if (initialized) return
        appContext = context.applicationContext
        prefs = CapriPrefsStore(appContext)
        brain = CapriBrainClient(prefs)
        voice = CapriVoiceEngine(appContext, prefs)
        recolor = CapriAvatarRecolor(appContext)

        voice.addListener(object : CapriVoiceEngine.Listener {
            override fun onVoiceLevel(rms: Float) {
                emitEvent(JSONObject().apply {
                    put("type", "voice-level")
                    put("level", rms.toDouble())
                })
            }

            override fun onSpeakingChanged(speaking: Boolean) {
                emitEvent(JSONObject().apply {
                    put("type", "voice-state")
                    put("playing", speaking)
                    put("speaking", speaking)
                })
            }
        })
        initialized = true
    }

    /**
     * Applies a conversational mood everywhere at once: persists it as the avatar selection, tells the WebView
     * (`avatar.selection`) and the floating overlay, so her face matches her tone before speech begins.
     */
    fun applyMood(rawMood: String?) {
        if (!initialized) return
        val mood = CapriMood.normalize(rawMood) ?: CapriMood.FALLBACK
        val selection = prefs.setAvatarSelection(mood)
        emitEvent(JSONObject().put("type", "avatar.selection").put("selection", selection))
        overlayDelegate?.setExpression(mood)
    }

    fun addEventListener(listener: (JSONObject) -> Unit) {
        eventListeners.addIfAbsent(listener)
    }

    fun removeEventListener(listener: (JSONObject) -> Unit) {
        eventListeners.remove(listener)
    }

    fun emitEvent(event: JSONObject) {
        for (l in eventListeners) {
            try {
                l(event)
            } catch (_: Throwable) {
            }
        }
    }

    fun listInstalledLocales(context: Context): JSONArray = try {
        val raw = context.assets.open("capricore/shared/languages.json").bufferedReader().use { it.readText() }
        val trimmed = raw.trim()
        if (trimmed.startsWith("[")) {
            JSONArray(trimmed)
        } else {
            JSONObject(trimmed).optJSONArray("packs") ?: JSONArray()
        }
    } catch (_: Throwable) {
        JSONArray()
    }
}
