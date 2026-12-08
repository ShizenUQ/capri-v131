package com.caprichooms.capricore

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

class CapriOverlayService : Service(), CapriRuntime.OverlayDelegate, CapriVoiceEngine.Listener {

    companion object {
        const val ACTION_START_OVERLAY = "com.caprichooms.capricore.START_OVERLAY"
        const val ACTION_STOP_OVERLAY = "com.caprichooms.capricore.STOP_OVERLAY"
        const val ACTION_ELEVATE_PROJECTION = "com.caprichooms.capricore.ELEVATE_PROJECTION"
        const val ACTION_TOGGLE_LOCK = "com.caprichooms.capricore.TOGGLE_LOCK"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        private const val CHANNEL_ID = "capri_overlay_channel"
        private const val NOTIF_ID = 1331

        // Standing-sprite face geometry from avatar-face-rig.mjs / avatar-mouth.mjs (1254px source art).
        private const val SPRITE_SOURCE_SIZE = 1254f
        private const val SPRITE_JAW_X = 634f
        private const val SPRITE_JAW_Y = 426f
        private const val SPRITE_MOUTH_DEGREES = -20.9f
    }

    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var screenWatcher: CapriScreenWatcher? = null
    private var projectionElevated = false

    private var spriteContainer: FrameLayout? = null
    private var spriteView: CapriOverlaySpriteView? = null
    private var spriteParams: WindowManager.LayoutParams? = null

    private var actionBar: LinearLayout? = null
    private var actionBarParams: WindowManager.LayoutParams? = null
    private var actionBarVisible = false

    private var unlockPill: TextView? = null
    private var unlockPillParams: WindowManager.LayoutParams? = null

    private var bubbleView: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var bubbleDismissRunnable = Runnable { hideSpeechBubble() }

    private var quickChatContainer: LinearLayout? = null
    private var quickChatParams: WindowManager.LayoutParams? = null

    private var teleportFxView: TeleportFxView? = null

    @Volatile
    private var touchLocked = false
    private var lastVoiceRms = 0f
    private var isSpeaking = false
    private var isMusicPlaying = false

    override fun onCreate() {
        super.onCreate()
        CapriRuntime.ensureInit(applicationContext)
        if (CapriRuntime.mediaDelegate == null) CapriMediaManager(applicationContext)
        if (CapriRuntime.launcherDelegate == null) CapriAppLauncher(applicationContext)
        screenWatcher = (CapriRuntime.screenWatchDelegate as? CapriScreenWatcher)
            ?: CapriScreenWatcher(applicationContext)

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        CapriRuntime.overlayDelegate = this
        CapriRuntime.voice.addListener(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_OVERLAY -> {
                CapriRuntime.prefs.setOverlayActive(false)
                CapriRuntime.emitEvent(JSONObject().put("type", "overlay.state").put("active", false).put("locked", false))
                screenWatcher?.stopWatching()
                projectionElevated = false
                removeOverlayViews()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_LOCK -> {
                setTouchLock(!touchLocked)
                return START_STICKY
            }
            ACTION_ELEVATE_PROJECTION -> {
                val resCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val resData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resCode == Activity.RESULT_OK && resData != null) {
                    // Android 14+ safe: ONLY elevate FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION AFTER consent
                    startForegroundSafe(elevateProjection = true)
                    projectionElevated = true
                    screenWatcher?.startWithConsent(resCode, resData)
                }
                if (spriteContainer == null) {
                    ensureOverlayCreated()
                }
                return START_STICKY
            }
            else -> {
                startForegroundSafe(elevateProjection = projectionElevated)
                CapriRuntime.prefs.setOverlayActive(true)
                CapriRuntime.emitEvent(JSONObject().put("type", "overlay.state").put("active", true).put("locked", touchLocked))
                ensureOverlayCreated()
                return START_STICKY
            }
        }
    }

    private fun startForegroundSafe(elevateProjection: Boolean) {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            if (elevateProjection) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIF_ID, notification, types)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.overlay_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.overlay_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggleLock = PendingIntent.getService(
            this, 2,
            Intent(this, CapriOverlayService::class.java).setAction(ACTION_TOGGLE_LOCK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopOverlay = PendingIntent.getService(
            this, 3,
            Intent(this, CapriOverlayService::class.java).setAction(ACTION_STOP_OVERLAY),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_capri_notif)
            .setContentTitle("CapriCore Active")
            .setContentText(if (touchLocked) "Touch-Lock ON (tap to toggle)" else "Floating companion & voice active")
            .setContentIntent(openApp)
            .addAction(0, if (touchLocked) "Unlock" else "Touch-Lock", toggleLock)
            .addAction(0, "Hide Overlay", stopOverlay)
            .setOngoing(true)
            .build()
    }

    private fun ensureOverlayCreated() {
        if (spriteContainer != null) return
        val dm = resources.displayMetrics
        val spriteSize = dp(170)

        val container = FrameLayout(this)
        val view = CapriOverlaySpriteView(this)
        container.addView(view, FrameLayout.LayoutParams(spriteSize, spriteSize))

        val params = WindowManager.LayoutParams(
            spriteSize,
            spriteSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dm.widthPixels - spriteSize - dp(8)
            y = (dm.heightPixels * 0.42f).toInt()
        }

        setupTouchHandling(container, view, params)
        windowManager.addView(container, params)
        spriteContainer = container
        spriteView = view
        spriteParams = params
        snapPoseToScreenPosition(params.x, params.y)
    }

    private fun setupTouchHandling(
        container: View,
        view: CapriOverlaySpriteView,
        params: WindowManager.LayoutParams
    ) {
        var initialX = 0
        var initialY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var dragging = false

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (e.y < container.height * 0.36f) {
                    view.triggerHeadpat(e.x, e.y)
                } else {
                    toggleActionBar()
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val style = CapriRuntime.prefs.getCompanionSettings()
                    .optString("teleportStyle", "lightning")
                triggerTeleport(style)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                toggleActionBar(forceShow = true)
            }
        })

        container.setOnTouchListener { _, event ->
            if (touchLocked) return@setOnTouchListener false
            detector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (!dragging && (abs(dx) > dp(6) || abs(dy) > dp(6))) {
                        dragging = true
                        hideActionBar()
                    }
                    if (dragging) {
                        val dm = resources.displayMetrics
                        params.x = (initialX + dx).coerceIn(-dp(24), dm.widthPixels - container.width + dp(24))
                        params.y = (initialY + dy).coerceIn(0, dm.heightPixels - container.height)
                        safeUpdateView(container, params)
                        snapPoseToScreenPosition(params.x, params.y)
                        repositionSpeechBubble()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        snapToNearestEdge(params)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun snapToNearestEdge(params: WindowManager.LayoutParams) {
        val dm = resources.displayMetrics
        val w = spriteContainer?.width ?: dp(170)
        val h = spriteContainer?.height ?: dp(170)
        when {
            params.y < dp(36) -> params.y = 0
            params.x < dm.widthPixels * 0.25f -> params.x = -dp(14)
            params.x > dm.widthPixels * 0.75f - w -> params.x = dm.widthPixels - w + dp(14)
            params.y > dm.heightPixels - h - dp(48) -> params.y = dm.heightPixels - h - dp(12)
        }
        spriteContainer?.let { safeUpdateView(it, params) }
        snapPoseToScreenPosition(params.x, params.y)
        repositionSpeechBubble()
    }

    private fun snapPoseToScreenPosition(x: Int, y: Int) {
        val dm = resources.displayMetrics
        val w = spriteContainer?.width ?: dp(170)
        val h = spriteContainer?.height ?: dp(170)
        val poseId = when {
            isMusicPlaying -> if (y < dm.heightPixels * 0.65f) "music-window" else "music-floor"
            y <= dp(20) -> "pose-ceiling"
            x <= dp(8) -> "pose-dock-left"
            x >= dm.widthPixels - w - dp(8) -> "pose-dock-right"
            y >= dm.heightPixels - h - dp(40) -> "pose-sit-floor"
            else -> "pose-sit-edge"
        }
        spriteView?.setPoseId(poseId)
    }

    private fun toggleActionBar(forceShow: Boolean? = null) {
        val show = forceShow ?: !actionBarVisible
        if (!show) {
            hideActionBar()
            return
        }
        hideActionBar()
        val sp = spriteParams ?: return
        val dm = resources.displayMetrics

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(235, 11, 16, 24))
                setStroke(dp(1), Color.parseColor("#68EEFF"))
                cornerRadius = dp(10).toFloat()
            }
        }

        fun addBtn(label: String, onClick: () -> Unit) {
            val btn = TextView(this).apply {
                text = label
                setTextColor(Color.parseColor("#E6F9FF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener {
                    hideActionBar()
                    onClick()
                }
            }
            bar.addView(btn)
        }

        addBtn("Chat") { showQuickChatPopup() }
        addBtn("Teleport") {
            val style = CapriRuntime.prefs.getCompanionSettings()
                .optString("teleportStyle", "lightning")
            triggerTeleport(style)
        }
        addBtn("Lock") { setTouchLock(true) }
        addBtn("App") {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (sp.x - dp(20)).coerceIn(dp(8), dm.widthPixels - dp(240))
            y = if (sp.y > dm.heightPixels * 0.72f) sp.y - dp(46) else sp.y + (spriteContainer?.height ?: dp(170)) + dp(4)
        }
        windowManager.addView(bar, lp)
        actionBar = bar
        actionBarParams = lp
        actionBarVisible = true
    }

    private fun hideActionBar() {
        actionBar?.let { safeRemoveView(it) }
        actionBar = null
        actionBarParams = null
        actionBarVisible = false
    }

    private fun showQuickChatPopup() {
        if (quickChatContainer != null) {
            safeRemoveView(quickChatContainer)
            quickChatContainer = null
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.argb(242, 12, 17, 25))
                setStroke(dp(1), Color.parseColor("#68EEFF"))
                cornerRadius = dp(14).toFloat()
            }
        }
        val input = EditText(this).apply {
            hint = "Talk to Capri..."
            setHintTextColor(Color.parseColor("#6F889B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            imeOptions = EditorInfo.IME_ACTION_SEND
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(dp(200), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val sendBtn = TextView(this).apply {
            text = "SEND"
            setTextColor(Color.parseColor("#090C11"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#68EEFF"))
                cornerRadius = dp(8).toFloat()
            }
        }
        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#FF4F6D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(10), dp(6), dp(6), dp(6))
            setOnClickListener {
                safeRemoveView(quickChatContainer)
                quickChatContainer = null
            }
        }

        val submit = {
            val txt = input.text.toString().trim()
            if (txt.isNotEmpty()) {
                safeRemoveView(quickChatContainer)
                quickChatContainer = null
                sendOverlayMessage(txt)
            }
        }
        sendBtn.setOnClickListener { submit() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submit(); true
            } else false
        }

        box.addView(input)
        box.addView(sendBtn)
        box.addView(closeBtn)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
            y = dp(90)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        }
        windowManager.addView(box, lp)
        quickChatContainer = box
        quickChatParams = lp
        input.requestFocus()
    }

    private fun sendOverlayMessage(userText: String) {
        val turnId = UUID.randomUUID().toString()
        val assistantId = "ast_$turnId"
        CapriRuntime.prefs.appendMessage("user", userText, id = "usr_$turnId")
        serviceScope.launch {
            val launchMatch = Regex("^(?:capri[,\\s]+)?(?:open|launch|start)\\s+(.+)$", RegexOption.IGNORE_CASE).find(userText)
            if (launchMatch != null) {
                val app = CapriRuntime.launcherDelegate?.launchByQuery(launchMatch.groupValues[1])
                if (app != null) {
                    val reply = "Opening $app right now."
                    CapriRuntime.prefs.appendMessage("assistant", reply, id = assistantId)
                    CapriRuntime.voice.speakText(reply)
                    showFloatingReply(reply)
                    return@launch
                }
            }
            val musicReply = CapriRuntime.mediaDelegate?.handleVoiceCommand(userText)
            if (musicReply != null) {
                CapriRuntime.prefs.appendMessage("assistant", musicReply, id = assistantId)
                CapriRuntime.voice.speakText(musicReply)
                showFloatingReply(musicReply)
                return@launch
            }

            CapriRuntime.voice.resetPipeline()
            CapriRuntime.brain.streamChat(
                userText = userText,
                onMood = { mood -> CapriRuntime.applyMood(mood) },
                onDelta = { delta -> CapriRuntime.voice.pushStreamToken(delta) },
                onComplete = { full ->
                    CapriRuntime.voice.flushStreamPipeline()
                    val text = full.ifBlank { "..." }
                    CapriRuntime.prefs.appendMessage("assistant", text, id = assistantId)
                    showFloatingReply(text)
                },
                onError = { err -> showFloatingReply(err) }
            )
        }
    }

    // ---- CapriRuntime.OverlayDelegate ----

    override fun showFloatingReply(text: String) {
        mainHandler.post {
            if (spriteContainer == null || text.isBlank()) return@post
            mainHandler.removeCallbacks(bubbleDismissRunnable)
            if (bubbleView == null) {
                val tv = TextView(this).apply {
                    setTextColor(Color.parseColor("#E9FAFF"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    maxWidth = dp(235)
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    background = GradientDrawable().apply {
                        setColor(Color.argb(236, 10, 16, 26))
                        setStroke(dp(1), Color.parseColor("#68EEFF"))
                        cornerRadius = dp(12).toFloat()
                    }
                    setOnClickListener { hideSpeechBubble() }
                }
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                }
                windowManager.addView(tv, lp)
                bubbleView = tv
                bubbleParams = lp
            }
            bubbleView?.text = text
            repositionSpeechBubble()
            val delayMs = (3500L + text.length * 48L).coerceIn(4500L, 12000L)
            mainHandler.postDelayed(bubbleDismissRunnable, delayMs)
        }
    }

    private fun repositionSpeechBubble() {
        val sp = spriteParams ?: return
        val bv = bubbleView ?: return
        val bp = bubbleParams ?: return
        val dm = resources.displayMetrics
        val sw = spriteContainer?.width ?: dp(170)
        bp.x = (sp.x + sw / 2 - dp(110)).coerceIn(dp(10), dm.widthPixels - dp(245))
        bp.y = if (sp.y > dp(110)) sp.y - dp(68) else sp.y + (spriteContainer?.height ?: dp(170)) + dp(6)
        safeUpdateView(bv, bp)
    }

    private fun hideSpeechBubble() {
        bubbleView?.let { safeRemoveView(it) }
        bubbleView = null
        bubbleParams = null
    }

    override fun triggerTeleport(style: String) {
        mainHandler.post {
            val sp = spriteParams ?: return@post
            val dm = resources.displayMetrics
            val w = spriteContainer?.width ?: dp(170)
            val h = spriteContainer?.height ?: dp(170)
            val oldX = sp.x + w / 2f
            val oldY = sp.y + h / 2f

            val targets = listOf(
                Pair(dp(4), dp(80)),
                Pair(dm.widthPixels - w - dp(4), dp(80)),
                Pair(dm.widthPixels - w - dp(4), (dm.heightPixels * 0.45f).toInt()),
                Pair(dp(4), (dm.heightPixels * 0.45f).toInt()),
                Pair((dm.widthPixels - w) / 2, dp(6))
            ).filter { abs(it.first - sp.x) > dp(60) || abs(it.second - sp.y) > dp(60) }
            val next = targets.randomOrNull() ?: Pair(dp(8), dp(120))

            val newX = next.first + w / 2f
            val newY = next.second + h / 2f

            val compSettings = CapriRuntime.prefs.getCompanionSettings()
            val soundPreset = compSettings.optString("teleportSound", "spark")
            CapriRuntime.voice.playTeleportSound(soundPreset)

            showTransientTeleportFx(
                startX = oldX,
                startY = oldY,
                endX = newX,
                endY = newY,
                sandevistan = style.contains("sandevistan", ignoreCase = true),
                sprite = spriteView?.getCurrentBitmap(),
                boltColorHex = compSettings.optString("teleportColor", "#68eeff"),
                sandevistanCopies = compSettings.optInt("sandevistanCopies", 5).coerceIn(2, 10),
                sandevistanHoldMs = compSettings.optInt("sandevistanHoldMs", 420).toLong().coerceIn(200L, 1200L),
                sandevistanHue = compSettings.optInt("sandevistanHue", 188).toFloat(),
                sandevistanHueStep = compSettings.optInt("sandevistanHueStep", 24).toFloat()
            )

            sp.x = next.first
            sp.y = next.second
            spriteContainer?.let { safeUpdateView(it, sp) }
            snapPoseToScreenPosition(sp.x, sp.y)
            repositionSpeechBubble()
        }
    }

    private fun showTransientTeleportFx(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        sandevistan: Boolean,
        sprite: Bitmap?,
        boltColorHex: String = "#68eeff",
        sandevistanCopies: Int = 5,
        sandevistanHoldMs: Long = 420L,
        sandevistanHue: Float = 188f,
        sandevistanHueStep: Float = 24f
    ) {
        teleportFxView?.let { safeRemoveView(it) }
        val fx = TeleportFxView(
            this, startX, startY, endX, endY, sandevistan, sprite,
            boltColorHex, sandevistanCopies, sandevistanHoldMs, sandevistanHue, sandevistanHueStep
        ) {
            safeRemoveView(teleportFxView)
            teleportFxView = null
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(fx, lp)
        teleportFxView = fx
    }

    override fun setTouchLock(locked: Boolean) {
        touchLocked = locked
        CapriRuntime.prefs.setOverlayTouchLocked(locked)
        CapriRuntime.emitEvent(JSONObject().put("type", "overlay.state").put("active", CapriRuntime.prefs.isOverlayActive()).put("locked", locked))
        mainHandler.post {
            val container = spriteContainer ?: return@post
            val sp = spriteParams ?: return@post
            if (locked) {
                sp.flags = sp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                container.alpha = 0.72f
                showUnlockPill()
            } else {
                sp.flags = sp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                container.alpha = 1.0f
                hideUnlockPill()
            }
            safeUpdateView(container, sp)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification())
        }
    }

    private fun showUnlockPill() {
        if (unlockPill != null) return
        val pill = TextView(this).apply {
            text = "🔓"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(190, 12, 18, 28))
                setStroke(dp(1), Color.parseColor("#68EEFF"))
                cornerRadius = dp(18).toFloat()
            }
            setOnClickListener { setTouchLock(false) }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(6)
            y = dp(120)
        }
        windowManager.addView(pill, lp)
        unlockPill = pill
        unlockPillParams = lp
    }

    private fun hideUnlockPill() {
        unlockPill?.let { safeRemoveView(it) }
        unlockPill = null
        unlockPillParams = null
    }

    override fun notifyColorsChanged() {
        mainHandler.post {
            spriteView?.clearBitmapCache()
            spriteView?.invalidate()
        }
    }

    override fun notifyMusicPlaying(playing: Boolean, title: String, artist: String) {
        isMusicPlaying = playing
        mainHandler.post {
            spriteView?.setMusicPlaying(playing)
            spriteParams?.let { snapPoseToScreenPosition(it.x, it.y) }
        }
    }

    override fun setExpression(expressionId: String) {
        mainHandler.post {
            spriteView?.setExpressionOverride(expressionId)
        }
    }

    override fun onVoiceLevel(rms: Float) {
        lastVoiceRms = rms
        mainHandler.post { spriteView?.setVoiceLevel(rms) }
    }

    override fun onSpeakingChanged(speaking: Boolean) {
        isSpeaking = speaking
        mainHandler.post { spriteView?.setSpeaking(speaking) }
    }

    private fun removeOverlayViews() {
        hideActionBar()
        hideSpeechBubble()
        hideUnlockPill()
        quickChatContainer?.let { safeRemoveView(it) }
        quickChatContainer = null
        teleportFxView?.let { safeRemoveView(it) }
        teleportFxView = null
        spriteContainer?.let { safeRemoveView(it) }
        spriteContainer = null
        spriteView = null
    }

    private fun safeUpdateView(view: View?, lp: WindowManager.LayoutParams?) {
        if (view == null || lp == null) return
        try {
            if (view.isAttachedToWindow) windowManager.updateViewLayout(view, lp)
        } catch (_: Throwable) {
        }
    }

    private fun safeRemoveView(view: View?) {
        if (view == null) return
        try { view.visibility = View.GONE } catch (_: Throwable) {}
        try {
            windowManager.removeViewImmediate(view)
        } catch (_: Throwable) {
            try { windowManager.removeView(view) } catch (_: Throwable) {}
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    override fun onDestroy() {
        CapriRuntime.voice.removeListener(this)
        if (CapriRuntime.overlayDelegate === this) CapriRuntime.overlayDelegate = null
        screenWatcher?.stopWatching()
        removeOverlayViews()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---- Custom Canvas Sprite Renderer (Poses, Lip-Sync Mouth, Blinking, Headpat, Music Notes) ----

    private inner class CapriOverlaySpriteView(context: Context) : View(context) {
        private val bitmapCache = object : LruCache<String, Bitmap>(16) {}
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        // Layered speech mouth: the active expression sprite stays the base; these paint only the jaw.
        private val jawPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#07060B") // same jaw colour the PC face rig erases to
            style = Paint.Style.FILL
        }
        private val mouthFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val mouthLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2.4f
            strokeCap = Paint.Cap.BUTT
            strokeJoin = Paint.Join.MITER
            strokeMiter = 5f
        }
        private val teethPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#07060B")
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
        }
        private val mouthPath = Path()
        private val heartPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF4F87")
            style = Paint.Style.FILL
        }

        private var poseId = "neutral"
        private var expressionOverride: String? = null
        private var expressionUntil = 0L
        private var speaking = false
        private var voiceRms = 0f
        private var currentMood = "neutral"
        private var visemeShape = 0 // 0 closed, 1 small, 2 round, 3 wide
        private var visemeAt = 0L
        private var visemeLevel = 0f
        private var musicPlaying = false
        private var headpatUntil = 0L
        private var heartOriginX = 0f
        private var heartOriginY = 0f
        private var nextBlinkAt = System.currentTimeMillis() + 3400L
        private var blinkUntil = 0L
        private var musicNoteTick = 0f

        private val frameRunnable = object : Runnable {
            override fun run() {
                val now = System.currentTimeMillis()
                if (now >= nextBlinkAt) {
                    blinkUntil = now + 140L
                    nextBlinkAt = now + 3200L + Random.nextLong(3800L)
                }
                if (musicPlaying) {
                    musicNoteTick += 0.08f
                }
                invalidate()
                postDelayed(this, 33L) // Smooth ~30fps loop
            }
        }

        init {
            post(frameRunnable)
        }

        fun clearBitmapCache() {
            bitmapCache.evictAll()
        }

        fun setPoseId(id: String) {
            if (poseId != id) {
                poseId = id
                invalidate()
            }
        }

        fun setExpressionOverride(id: String) {
            expressionOverride = id
            currentMood = id
            expressionUntil = System.currentTimeMillis() + 8000L
            invalidate()
        }

        fun setSpeaking(s: Boolean) {
            if (speaking && !s && expressionOverride != null) {
                // Let the mood linger a moment after the last word instead of snapping back to neutral.
                expressionUntil = max(expressionUntil, System.currentTimeMillis() + 4500L)
            }
            speaking = s
            if (!s) {
                visemeShape = 0
                visemeLevel = 0f
                visemeAt = 0L
            }
            invalidate()
        }

        fun setVoiceLevel(rms: Float) {
            voiceRms = rms
        }

        fun setMusicPlaying(playing: Boolean) {
            musicPlaying = playing
            invalidate()
        }

        fun triggerHeadpat(x: Float, y: Float) {
            headpatUntil = System.currentTimeMillis() + 1450L
            heartOriginX = x
            heartOriginY = y
            CapriRuntime.voice.playWakeChime()
            invalidate()
        }

        fun getCurrentBitmap(): Bitmap? = loadSpriteBitmap(resolveActiveFrameId())

        private fun resolveActiveFrameId(): String {
            val now = System.currentTimeMillis()
            val standing = poseId == "neutral" || poseId == "pose-sit-edge"
            if (headpatUntil > now && !poseId.startsWith("pose-") && !poseId.startsWith("music-")) return "idle-laughing"
            var exp = expressionOverride
            if (exp != null && !speaking && now >= expressionUntil) {
                // Mood expired and she is silent: drop it so a later mood-less line (e.g. "Opening Spotify")
                // cannot resurrect a stale expression or mouth-corner bias.
                expressionOverride = null
                currentMood = "neutral"
                exp = null
            }
            // The expression sprite stays the base for the whole time she talks. Speech only adds a mouth layer
            // on top (see drawSpeechMouth); it never swaps in an idle-mouth_* sprite, which would replace her
            // whole body and wipe out annoyed / smirk / concerned.
            if (exp != null && standing && (speaking || now < expressionUntil)) return exp
            if (standing && now < blinkUntil) return "idle-blink_closed"
            return poseId
        }

        /** Same hysteresis and 90 ms clock as AvatarVisemes in avatar-mouth.mjs, so overlay == WebView == PC. */
        private fun sampleViseme(now: Long): Int {
            val amplitude = voiceRms
            if (!speaking || amplitude < 0.006f) {
                visemeAt = 0L
                visemeLevel = 0f
                visemeShape = 0
                return 0
            }
            if (now - visemeAt < 90L) return visemeShape
            visemeAt = now
            visemeLevel = visemeLevel * 0.25f + amplitude * 0.75f
            val previous = visemeShape
            visemeShape = when {
                visemeLevel > (if (previous == 3) 0.055f else 0.075f) -> 3
                visemeLevel > (if (previous == 2) 0.022f else 0.03f) -> 2
                else -> 1
            }
            return visemeShape
        }

        /** Mouth-corner lift (left, right) in source pixels per mood; positive raises the corner. */
        private fun moodCornerLift(mood: String): FloatArray = when (mood) {
            "happy" -> floatArrayOf(2.5f, 2.5f)
            "flirty" -> floatArrayOf(0.5f, 3.5f)
            "smirk" -> floatArrayOf(-0.5f, 4f)
            "annoyed" -> floatArrayOf(-3f, -3f)
            "concerned" -> floatArrayOf(-2f, -2f)
            "skeptical" -> floatArrayOf(-1.5f, 1.5f)
            "sleepy" -> floatArrayOf(-1f, -1f)
            else -> floatArrayOf(0f, 0f)
        }

        /**
         * Draws Capri's cyberpunk speech mouth over the jaw of whatever expression sprite is showing.
         * Geometry is the PC rig's: jaw anchor (634, 426) in the 1254px source, mouth axis rotated -20.9deg
         * (mouthOnJaw: x' = 634 + 0.934x + 0.357y, y' = 426 - 0.357x + 0.934y). [k] = screen px per source px.
         */
        private fun drawSpeechMouth(canvas: Canvas, left: Float, top: Float, k: Float, shape: Int) {
            val lift = moodCornerLift(currentMood)
            val lL = lift[0]
            val lR = lift[1]
            canvas.save()
            canvas.translate(left + SPRITE_JAW_X * k, top + SPRITE_JAW_Y * k)
            canvas.rotate(SPRITE_MOUTH_DEGREES)
            canvas.scale(k, k)

            // 1) cover the baked mouth so the old one never shows through the new shape
            canvas.drawRoundRect(-26f, -10f, 26f, 22f, 7f, 7f, jawPaint)

            // 2) the shape itself, in jaw-local units
            mouthPath.reset()
            when (shape) {
                1 -> { // small: compact hexagonal opening
                    mouthPath.moveTo(-8.5f, -lL * 0.6f)
                    mouthPath.lineTo(-4.5f, -3.4f)
                    mouthPath.lineTo(4.5f, -3.4f)
                    mouthPath.lineTo(8.5f, -lR * 0.6f)
                    mouthPath.lineTo(4.5f, 4.4f)
                    mouthPath.lineTo(-4.5f, 4.4f)
                    mouthPath.close()
                    canvas.drawPath(mouthPath, mouthFillPaint)
                }
                2 -> { // round: vertical oval
                    canvas.drawOval(-6.5f, -5.5f, 6.5f, 13f, mouthFillPaint)
                }
                3 -> { // wide: chamfered grin with a teeth line
                    mouthPath.moveTo(-19f, -3f - lL)
                    mouthPath.lineTo(-11f, -5.5f)
                    mouthPath.lineTo(11f, -5.5f)
                    mouthPath.lineTo(19f, -3f - lR)
                    mouthPath.lineTo(13f, 5.5f)
                    mouthPath.lineTo(6f, 10.5f)
                    mouthPath.lineTo(-6f, 10.5f)
                    mouthPath.lineTo(-13f, 5.5f)
                    mouthPath.close()
                    canvas.drawPath(mouthPath, mouthFillPaint)
                    canvas.drawLine(-15f, 1.8f, 15f, 1.8f, teethPaint)
                }
                else -> { // closed: sharp mood-aware line
                    mouthPath.moveTo(-14f, -lL)
                    mouthPath.lineTo(-6f, 1f)
                    mouthPath.lineTo(6f, 1f)
                    mouthPath.lineTo(14f, -lR)
                    canvas.drawPath(mouthPath, mouthLinePaint)
                }
            }
            canvas.restore()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val now = System.currentTimeMillis()
            val frameId = resolveActiveFrameId()
            val bmp = loadSpriteBitmap(frameId) ?: loadSpriteBitmap(poseId) ?: return

            val scale = min(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
            val drawW = bmp.width * scale
            val drawH = bmp.height * scale
            val left = (width - drawW) / 2f
            val top = (height - drawH) / 2f
            val bobY = if (musicPlaying) sin(musicNoteTick * 2f) * dp(4) else 0f

            canvas.save()
            canvas.translate(0f, bobY)
            canvas.drawBitmap(bmp, null, RectF(left, top, left + drawW, top + drawH), paint)

            // Layered speech mouth over the expression sprite (never a neutral sprite swap)
            if (speaking && !musicPlaying && poseId == "neutral" &&
                headpatUntil <= now && frameId != "idle-laughing" && frameId != "idle-blink_closed"
            ) {
                drawSpeechMouth(canvas, left, top, drawW / SPRITE_SOURCE_SIZE, sampleViseme(now))
            }

            // Headpat heart burst particles
            if (headpatUntil > now) {
                val p = 1f - (headpatUntil - now) / 1450f
                heartPaint.alpha = ((1f - p) * 255).toInt().coerceIn(0, 255)
                for (i in 0..3) {
                    val angle = -Math.PI / 2 + (i - 1.5) * 0.55
                    val dist = dp(12) + p * dp(46)
                    val hx = heartOriginX + (cos(angle) * dist).toFloat()
                    val hy = heartOriginY + (sin(angle) * dist).toFloat()
                    drawHeart(canvas, hx, hy, dp(6).toFloat())
                }
            }

            // Floating music notes during playback
            if (musicPlaying) {
                val noteFiles = arrayOf("01-eighth-cyan.png", "02-beamed-lime.png", "03-quarter-pink.png")
                for (i in noteFiles.indices) {
                    val nb = loadAssetBitmap("capricore/music/${noteFiles[i]}") ?: continue
                    val phase = (musicNoteTick + i * 0.85f) % 2.4f
                    val ny = height * 0.28f - phase * dp(18)
                    val nx = width * (0.24f + i * 0.22f) + sin(phase * 3f) * dp(6)
                    val nSize = dp(20).toFloat()
                    paint.alpha = ((1f - phase / 2.4f) * 230).toInt().coerceIn(40, 230)
                    canvas.drawBitmap(nb, null, RectF(nx, ny, nx + nSize, ny + nSize), paint)
                    paint.alpha = 255
                }
            }
            canvas.restore()
        }

        private fun loadSpriteBitmap(id: String): Bitmap? {
            val artKey = CapriRuntime.prefs.computeArtKey()
            val cacheKey = "$id|$artKey"
            bitmapCache.get(cacheKey)?.let { return it }

            val assetPath = "capricore/sprites/$id.png"
            val bmp = try {
                if (artKey.length == 18) {
                    val bytes = CapriRuntime.recolor.getRecoloredPng(assetPath, artKey)
                    if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    else context.assets.open(assetPath).use { BitmapFactory.decodeStream(it) }
                } else {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    context.assets.open(assetPath).use { BitmapFactory.decodeStream(it, null, opts) }
                }
            } catch (_: Throwable) {
                null
            } ?: return null

            bitmapCache.put(cacheKey, bmp)
            return bmp
        }

        private fun loadAssetBitmap(assetPath: String): Bitmap? {
            bitmapCache.get(assetPath)?.let { return it }
            val bmp = try {
                val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                context.assets.open(assetPath).use { BitmapFactory.decodeStream(it, null, opts) }
            } catch (_: Throwable) {
                null
            } ?: return null
            bitmapCache.put(assetPath, bmp)
            return bmp
        }

        private fun drawHeart(canvas: Canvas, cx: Float, cy: Float, size: Float) {
            val p = Path().apply {
                moveTo(cx, cy + size * 0.35f)
                cubicTo(cx - size * 0.9f, cy - size * 0.2f, cx - size * 0.55f, cy - size * 0.95f, cx, cy - size * 0.3f)
                cubicTo(cx + size * 0.55f, cy - size * 0.95f, cx + size * 0.9f, cy - size * 0.2f, cx, cy + size * 0.35f)
                close()
            }
            canvas.drawPath(p, heartPaint)
        }
    }

    // ---- Full-screen Lightning / Sandevistan Teleport Overlay View ----

    private inner class TeleportFxView(
        context: Context,
        private val x0: Float,
        private val y0: Float,
        private val x1: Float,
        private val y1: Float,
        private val sandevistan: Boolean,
        private val ghostBitmap: Bitmap?,
        boltColorHex: String = "#68eeff",
        private val sandevistanCopies: Int = 5,
        sandevistanHoldMs: Long = 420L,
        private val sandevistanHue: Float = 188f,
        private val sandevistanHueStep: Float = 24f,
        private val onDone: () -> Unit
    ) : View(context) {
        private val startMs = System.currentTimeMillis()
        private val durationMs = if (sandevistan) sandevistanHoldMs else 380L
        private val boltColor = try { Color.parseColor(boltColorHex) } catch (_: Throwable) { Color.parseColor("#68EEFF") }
        private val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = boltColor
            strokeWidth = dp(4).toFloat()
            style = Paint.Style.STROKE
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(120, Color.red(boltColor), Color.green(boltColor), Color.blue(boltColor))
            strokeWidth = dp(12).toFloat()
            style = Paint.Style.STROKE
        }
        private val ghostPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            val elapsed = System.currentTimeMillis() - startMs
            if (elapsed >= durationMs) {
                onDone()
                return
            }
            val p = elapsed.toFloat() / durationMs
            val alpha = ((1f - p) * 255).toInt().coerceIn(0, 255)

            if (sandevistan && ghostBitmap != null) {
                val copies = sandevistanCopies.coerceIn(2, 10)
                for (i in 0 until copies) {
                    val t = i.toFloat() / copies
                    val gx = x0 + (x1 - x0) * t
                    val gy = y0 + (y1 - y0) * t
                    ghostPaint.alpha = (alpha * (0.4f + 0.5f * t)).toInt().coerceIn(0, 255)
                    val hueShift = (sandevistanHue + i * sandevistanHueStep) % 360f
                    val cm = ColorMatrix().apply { setRotate(0, hueShift) }
                    ghostPaint.colorFilter = ColorMatrixColorFilter(cm)
                    val half = dp(70).toFloat()
                    canvas.drawBitmap(ghostBitmap, null, RectF(gx - half, gy - half, gx + half, gy + half), ghostPaint)
                }
            } else {
                val path = Path().apply {
                    moveTo(x0, y0)
                    val steps = 7
                    for (i in 1 until steps) {
                        val t = i.toFloat() / steps
                        val jx = (Random.nextFloat() - 0.5f) * dp(44)
                        val jy = (Random.nextFloat() - 0.5f) * dp(44)
                        lineTo(x0 + (x1 - x0) * t + jx, y0 + (y1 - y0) * t + jy)
                    }
                    lineTo(x1, y1)
                }
                glowPaint.alpha = (alpha * 0.55f).toInt()
                boltPaint.alpha = alpha
                canvas.drawPath(path, glowPaint)
                canvas.drawPath(path, boltPaint)
            }
            postInvalidateOnAnimation()
        }
    }
}
