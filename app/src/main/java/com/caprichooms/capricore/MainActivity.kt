package com.caprichooms.capricore

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import android.view.View
import android.webkit.MimeTypeMap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Locale

class MainActivity : AppCompatActivity(), CapriRuntime.UiDelegate {

    private lateinit var rootContainer: FrameLayout
    private lateinit var mainWebView: WebView
    private var settingsWebView: WebView? = null
    private lateinit var mainBridge: CapriAndroidBridge
    private var settingsBridge: CapriAndroidBridge? = null

    private var speechRecognizer: SpeechRecognizer? = null
    private var mediaManager: CapriMediaManager? = null
    private var appLauncher: CapriAppLauncher? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        mediaManager?.scanDeviceTracks()
    }

    private val overlayPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        if (Settings.canDrawOverlays(this)) {
            startOverlayService(elevate = false)
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(this, CapriOverlayService::class.java).apply {
                action = CapriOverlayService.ACTION_ELEVATE_PROJECTION
                putExtra(CapriOverlayService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(CapriOverlayService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, intent)
        } else {
            Toast.makeText(this, "Screen Watch cancelled.", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickAttachmentLauncher = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        val arr = JSONArray()
        for (uri in uris.take(4)) {
            encodeUriToBase64(uri)?.let { b64 ->
                arr.put(JSONObject().put("base64", b64).put("name", uri.lastPathSegment ?: "image.jpg"))
            }
        }
        if (arr.length() > 0) {
            CapriRuntime.emitEvent(JSONObject().apply {
                put("type", "android.attachments-picked")
                put("items", arr)
            })
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CapriRuntime.ensureInit(applicationContext)
        CapriRuntime.uiDelegate = this
        mediaManager = (CapriRuntime.mediaDelegate as? CapriMediaManager) ?: CapriMediaManager(applicationContext)
        appLauncher = (CapriRuntime.launcherDelegate as? CapriAppLauncher) ?: CapriAppLauncher(applicationContext)

        rootContainer = FrameLayout(this)
        setContentView(rootContainer)

        mainWebView = WebView(this).apply {
            setBackgroundColor(0xFF090C11.toInt())
        }
        configureWebView(mainWebView)
        mainBridge = CapriAndroidBridge(applicationContext, mainWebView, role = "companion")
        mainWebView.addJavascriptInterface(mainBridge, "__CapriNative")
        rootContainer.addView(
            mainWebView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        mainWebView.loadUrl("https://appassets.androidplatform.net/index.html")
        requestInitialPermissions()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(wv: WebView) {
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return interceptCapriRequest(request.url)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val url = request.url.toString()
                if (url.startsWith("https://appassets.androidplatform.net/") ||
                    url.startsWith("capri://desktop/")
                ) {
                    return false
                }
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                } catch (_: Throwable) {
                }
                return true
            }
        }
    }

    private fun interceptCapriRequest(uri: Uri): WebResourceResponse? {
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: ""
        val isAppAssets = scheme == "https" && host == "appassets.androidplatform.net"
        val isCapriScheme = scheme == "capri" && host == "desktop"
        if (!isAppAssets && !isCapriScheme) return null

        var cleanPath = (uri.path ?: "/index.html").removePrefix("/")
        if (cleanPath.isEmpty()) cleanPath = "index.html"
        if (cleanPath.startsWith("assets/capricore/")) {
            cleanPath = cleanPath.removePrefix("assets/capricore/")
        }
        val assetPath = "capricore/$cleanPath"
        val artKey = uri.getQueryParameter("c")?.trim() ?: ""

        // Handle custom hair/body color tinting (?c=<18-hex-key>)
        if (artKey.length == 18 && cleanPath.endsWith(".png", ignoreCase = true)) {
            val recolored = CapriRuntime.recolor.getRecoloredPng(assetPath, artKey)
            if (recolored != null) {
                return WebResourceResponse(
                    "image/png",
                    null,
                    200,
                    "OK",
                    mapOf("Access-Control-Allow-Origin" to "*"),
                    ByteArrayInputStream(recolored)
                )
            }
        }

        return try {
            val stream = assets.open(assetPath)
            val mime = guessMimeType(cleanPath)
            val enc = if (mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json") || mime.contains("svg")) {
                "UTF-8"
            } else {
                null
            }
            WebResourceResponse(
                mime,
                enc,
                200,
                "OK",
                mapOf(
                    "Access-Control-Allow-Origin" to "*",
                    "Cache-Control" to "no-store"
                ),
                stream
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun guessMimeType(path: String): String {
        val lower = path.lowercase(Locale.US)
        return when {
            lower.endsWith(".html") -> "text/html"
            lower.endsWith(".mjs") || lower.endsWith(".js") -> "text/javascript"
            lower.endsWith(".css") -> "text/css"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".ttf") -> "font/ttf"
            lower.endsWith(".mp3") -> "audio/mpeg"
            else -> MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(path.substringAfterLast('.', ""))
                ?: "application/octet-stream"
        }
    }

    private fun requestInitialPermissions() {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.READ_MEDIA_AUDIO)
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    // ---- UiDelegate Implementations ----

    override fun onOpenSettings(section: String?) {
        runOnUiThread {
            if (settingsWebView == null) {
                val swv = WebView(this).apply { setBackgroundColor(0xFF090C11.toInt()) }
                configureWebView(swv)
                val sb = CapriAndroidBridge(applicationContext, swv, role = "settings")
                swv.addJavascriptInterface(sb, "__CapriNative")
                rootContainer.addView(
                    swv,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                settingsWebView = swv
                settingsBridge = sb
                val hash = if (!section.isNullOrBlank()) "#$section" else ""
                swv.loadUrl("https://appassets.androidplatform.net/settings.html$hash")
            } else {
                settingsWebView?.visibility = View.VISIBLE
                if (!section.isNullOrBlank()) {
                    settingsWebView?.evaluateJavascript(
                        "window.location.hash = ${JSONObject.quote("#$section")};",
                        null
                    )
                }
            }
        }
    }

    override fun onCloseSettings() {
        runOnUiThread {
            settingsBridge?.dispose()
            settingsBridge = null
            settingsWebView?.let {
                rootContainer.removeView(it)
                it.destroy()
            }
            settingsWebView = null
        }
    }

    override fun onHideWindow() {
        runOnUiThread {
            onToggleOverlay(true)
            moveTaskToBack(true)
        }
    }

    override fun onToggleOverlay(enable: Boolean) {
        runOnUiThread {
            if (!enable) {
                startService(Intent(this, CapriOverlayService::class.java).setAction(CapriOverlayService.ACTION_STOP_OVERLAY))
                return@runOnUiThread
            }
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                overlayPermLauncher.launch(intent)
                return@runOnUiThread
            }
            startOverlayService(elevate = false)
        }
    }

    private fun startOverlayService(elevate: Boolean) {
        val intent = Intent(this, CapriOverlayService::class.java).apply {
            action = if (elevate) CapriOverlayService.ACTION_ELEVATE_PROJECTION else CapriOverlayService.ACTION_START_OVERLAY
        }
        ContextCompat.startForegroundService(this, intent)
    }

    override fun onRequestScreenWatchPermission(enable: Boolean) {
        runOnUiThread {
            if (!enable) {
                CapriRuntime.screenWatchDelegate?.stopWatching()
                return@runOnUiThread
            }
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Please grant Overlay permission first.", Toast.LENGTH_SHORT).show()
                onToggleOverlay(true)
                return@runOnUiThread
            }
            // Start normal overlay foreground service first (no MEDIA_PROJECTION yet)
            startOverlayService(elevate = false)
            val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mgr.createScreenCaptureIntent())
        }
    }

    override fun onStartVoiceMic() {
        runOnUiThread {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                return@runOnUiThread
            }
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                Toast.makeText(this, "Speech recognition unavailable on this device.", Toast.LENGTH_SHORT).show()
                return@runOnUiThread
            }
            speechRecognizer?.destroy()
            val sr = SpeechRecognizer.createSpeechRecognizer(this)
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    CapriRuntime.emitEvent(JSONObject().put("type", "microphone.state").put("active", true))
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    CapriRuntime.emitEvent(JSONObject().put("type", "microphone.state").put("active", false))
                }
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    CapriRuntime.emitEvent(JSONObject().apply {
                        put("type", "microphone.transcript")
                        put("text", text)
                        put("final", true)
                    })
                    CapriRuntime.emitEvent(JSONObject().put("type", "microphone.state").put("active", false))
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        CapriRuntime.emitEvent(JSONObject().apply {
                            put("type", "microphone.transcript")
                            put("text", text)
                            put("final", false)
                        })
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, CapriRuntime.prefs.getLanguages().optString("speech", "en"))
            }
            sr.startListening(intent)
            speechRecognizer = sr
        }
    }

    override fun onStopVoiceMic() {
        runOnUiThread {
            try { speechRecognizer?.stopListening() } catch (_: Throwable) {}
            CapriRuntime.emitEvent(JSONObject().put("type", "microphone.state").put("active", false))
        }
    }

    override fun onPickAttachment() {
        runOnUiThread {
            pickAttachmentLauncher.launch("image/*")
        }
    }

    private fun encodeUriToBase64(uri: Uri): String? = try {
        contentResolver.openInputStream(uri)?.use { stream ->
            val orig = BitmapFactory.decodeStream(stream) ?: return null
            val scale = minOf(1024f / orig.width.coerceAtLeast(1), 1024f / orig.height.coerceAtLeast(1), 1f)
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(orig, (orig.width * scale).toInt(), (orig.height * scale).toInt(), true)
                    .also { orig.recycle() }
            } else orig
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 82, baos)
            scaled.recycle()
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        }
    } catch (_: Throwable) {
        null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (settingsWebView != null && settingsWebView?.visibility == View.VISIBLE) {
            onCloseSettings()
        } else {
            super.onBackPressed()
        }
    }

    override fun onResume() {
        super.onResume()
        mediaManager?.refreshExternalMediaState()
    }

    override fun onDestroy() {
        if (CapriRuntime.uiDelegate === this) CapriRuntime.uiDelegate = null
        speechRecognizer?.destroy()
        mainBridge.dispose()
        settingsBridge?.dispose()
        super.onDestroy()
    }
}
