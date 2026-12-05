package com.caprichooms.capricore

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class CapriScreenWatcher(private val context: Context) : CapriRuntime.ScreenWatchDelegate {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var watchJob: Job? = null
    private val singleFlight = AtomicBoolean(false)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var width = 640
    private var height = 1280
    private var prevSignature: IntArray? = null

    init {
        CapriRuntime.screenWatchDelegate = this
    }

    fun startWithConsent(resultCode: Int, resultData: Intent) {
        stopWatching()
        val mgr = appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, resultData) ?: return
        mediaProjection = projection

        val dm = appContext.resources.displayMetrics
        val targetW = 640
        val scale = targetW.toFloat() / dm.widthPixels.coerceAtLeast(1)
        width = targetW
        height = (dm.heightPixels * scale).toInt().coerceIn(360, 1440)

        handlerThread = HandlerThread("CapriScreenCapture").apply { start() }
        captureHandler = Handler(handlerThread!!.looper)
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopWatching()
            }
        }, captureHandler)

        virtualDisplay = projection.createVirtualDisplay(
            "CapriScreenWatcher",
            width,
            height,
            dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            captureHandler
        )

        broadcastStatus(true)

        watchJob = scope.launch {
            while (isActive && mediaProjection != null) {
                val intervalSec = CapriRuntime.prefs.getInitiativeSettings()
                    .optInt("screenIntervalSec", 10)
                    .coerceIn(3, 30)
                delay(intervalSec * 1000L)
                if (!isActive || mediaProjection == null) break
                val initSettings = CapriRuntime.prefs.getInitiativeSettings()
                if (initSettings.optString("level", "occasional") == "off" ||
                    !initSettings.optBoolean("screenComments", true)
                ) {
                    continue
                }
                processFrame(explicitPrompt = null)
            }
        }
    }

    override fun isWatching(): Boolean = mediaProjection != null

    override fun captureSingleFrameAndAsk(prompt: String?): Boolean {
        if (mediaProjection == null) return false
        scope.launch {
            processFrame(explicitPrompt = prompt ?: "React naturally to what's on the screen.")
        }
        return true
    }

    private suspend fun processFrame(explicitPrompt: String?) {
        if (!singleFlight.compareAndSet(false, true)) return
        try {
            val jpegB64 = captureDownscaledJpegBase64(skipDiff = explicitPrompt != null) ?: return
            val response = CapriRuntime.brain.askVision(
                imageBase64 = jpegB64,
                prompt = explicitPrompt ?: "Look at my current phone screen and share a quick natural aftermath comment if anything cool or notable happened.",
                aftermathContext = explicitPrompt == null
            ).trim()

            if (response.isEmpty() || response.equals("[SKIP]", ignoreCase = true) || response.contains("[SKIP]")) {
                return
            }

            val turnId = UUID.randomUUID().toString()
            val stored = CapriRuntime.prefs.appendMessage("assistant", response, id = "ast_$turnId")
            CapriRuntime.voice.speakText(response)
            CapriRuntime.overlayDelegate?.showFloatingReply(response)
            CapriRuntime.emitEvent(JSONObject().apply {
                put("type", "turn.started")
                put("turnId", turnId)
                put("source", "screen")
                put("silent", false)
                put("assistant", stored)
            })
            CapriRuntime.emitEvent(JSONObject().apply {
                put("type", "turn.completed")
                put("turnId", turnId)
                put("assistant", stored)
            })
        } finally {
            singleFlight.set(false)
        }
    }

    private fun captureDownscaledJpegBase64(skipDiff: Boolean): String? {
        val reader = imageReader ?: return null
        val image = reader.acquireLatestImage() ?: return null
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width
            val bmp = Bitmap.createBitmap(
                width + rowPadding / pixelStride,
                height,
                Bitmap.Config.ARGB_8888
            )
            bmp.copyPixelsFromBuffer(buffer)
            val cropped = if (bmp.width != width) {
                Bitmap.createBitmap(bmp, 0, 0, width, height).also { bmp.recycle() }
            } else {
                bmp
            }

            if (!skipDiff) {
                val sig = compute8x8Signature(cropped)
                val prev = prevSignature
                prevSignature = sig
                if (prev != null && isFrameTooSimilar(prev, sig)) {
                    cropped.recycle()
                    return null
                }
            }

            val baos = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, 75, baos)
            cropped.recycle()
            return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } finally {
            image.close()
        }
    }

    private fun compute8x8Signature(bmp: Bitmap): IntArray {
        val thumb = Bitmap.createScaledBitmap(bmp, 8, 8, true)
        val pixels = IntArray(64)
        thumb.getPixels(pixels, 0, 8, 0, 0, 8, 8)
        thumb.recycle()
        return pixels
    }

    private fun isFrameTooSimilar(a: IntArray, b: IntArray): Boolean {
        var totalDiff = 0L
        for (i in a.indices) {
            val dr = abs(((a[i] shr 16) and 0xFF) - ((b[i] shr 16) and 0xFF))
            val dg = abs(((a[i] shr 8) and 0xFF) - ((b[i] shr 8) and 0xFF))
            val db = abs((a[i] and 0xFF) - (b[i] and 0xFF))
            totalDiff += (dr + dg + db)
        }
        val avgChannelDiff = totalDiff / (64f * 3f)
        return avgChannelDiff < 4.5f
    }

    override fun stopWatching() {
        watchJob?.cancel()
        watchJob = null
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null
        try { mediaProjection?.stop() } catch (_: Throwable) {}
        mediaProjection = null
        try { handlerThread?.quitSafely() } catch (_: Throwable) {}
        handlerThread = null
        captureHandler = null
        prevSignature = null
        broadcastStatus(false)
    }

    override fun getStatus(): JSONObject = JSONObject().put("watching", isWatching())

    private fun broadcastStatus(watching: Boolean) {
        CapriRuntime.emitEvent(JSONObject().apply {
            put("type", "screen.status")
            put("settings", JSONObject().put("watching", watching).put("active", watching))
        })
    }
}
