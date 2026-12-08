package com.caprichooms.capricore

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class CapriVoiceEngine(
    context: Context,
    private val prefs: CapriPrefsStore
) {
    interface Listener {
        fun onVoiceLevel(rms: Float)
        fun onSpeakingChanged(speaking: Boolean)
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()

    private val ttsHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private var androidTts: TextToSpeech? = null
    @Volatile
    private var androidTtsReady = false
    private val utteranceWaiters = mutableMapOf<String, CompletableDeferred<Unit>>()

    @Volatile
    private var currentPlayer: MediaPlayer? = null
    @Volatile
    private var isSpeaking = false

    private val sentenceQueue = ArrayDeque<Deferred<File?>>()
    private val queueLock = Any()
    @Volatile
    private var playerLoopActive = false
    private val streamBuffer = StringBuilder()

    init {
        initAndroidTts()
    }

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    private fun initAndroidTts() {
        mainHandler.post {
            try {
                androidTts = TextToSpeech(appContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        val langTag = prefs.getLanguages().optString("speech", "en")
                        val locale = if (langTag == "off" || langTag.isBlank()) Locale.US else Locale.forLanguageTag(langTag)
                        androidTts?.language = locale
                        androidTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                setSpeakingState(true)
                                startSyntheticVoiceMeter()
                            }

                            override fun onDone(utteranceId: String?) {
                                stopSyntheticVoiceMeter()
                                utteranceId?.let { utteranceWaiters.remove(it)?.complete(Unit) }
                            }

                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                stopSyntheticVoiceMeter()
                                utteranceId?.let { utteranceWaiters.remove(it)?.complete(Unit) }
                            }
                        })
                        androidTtsReady = true
                    }
                }
            } catch (_: Throwable) {
                androidTtsReady = false
            }
        }
    }

    // ---- Sentence-by-sentence streaming pipeline ----

    fun resetPipeline() {
        stopAllPlaybackOnly()
        synchronized(queueLock) {
            streamBuffer.clear()
        }
    }

    fun pushStreamToken(delta: String) {
        if (!prefs.isVoiceEnabled()) return
        val sentences = mutableListOf<String>()
        synchronized(queueLock) {
            streamBuffer.append(delta)
            var boundary = findSentenceBoundary(streamBuffer)
            while (boundary > 0) {
                val sentence = streamBuffer.substring(0, boundary).trim()
                streamBuffer.delete(0, boundary)
                val cleaned = sanitizeForSpeech(sentence)
                if (cleaned.isNotEmpty()) {
                    sentences.add(cleaned)
                }
                boundary = findSentenceBoundary(streamBuffer)
            }
        }
        sentences.forEach { enqueueSentence(it) }
    }

    fun flushStreamPipeline() {
        if (!prefs.isVoiceEnabled()) {
            synchronized(queueLock) { streamBuffer.clear() }
            return
        }
        val tail = synchronized(queueLock) {
            val s = streamBuffer.toString().trim()
            streamBuffer.clear()
            sanitizeForSpeech(s)
        }
        if (tail.isNotEmpty()) {
            enqueueSentence(tail)
        }
    }

    fun speakText(text: String) {
        if (!prefs.isVoiceEnabled()) return
        resetPipeline()
        val cleaned = sanitizeForSpeech(text)
        if (cleaned.isEmpty()) return
        val sb = StringBuilder(cleaned)
        val parts = mutableListOf<String>()
        var boundary = findSentenceBoundary(sb)
        while (boundary > 0) {
            val piece = sanitizeForSpeech(sb.substring(0, boundary))
            sb.delete(0, boundary)
            if (piece.isNotEmpty()) parts.add(piece)
            boundary = findSentenceBoundary(sb)
        }
        val rem = sanitizeForSpeech(sb.toString())
        if (rem.isNotEmpty()) parts.add(rem)
        parts.forEach { enqueueSentence(it) }
    }

    fun stopAll() {
        synchronized(queueLock) {
            streamBuffer.clear()
        }
        stopAllPlaybackOnly()
    }

    private fun stopAllPlaybackOnly() {
        scope.coroutineContext.cancelChildren()
        synchronized(queueLock) {
            while (sentenceQueue.isNotEmpty()) {
                val d = sentenceQueue.removeFirst()
                d.cancel()
            }
            playerLoopActive = false
        }
        try {
            currentPlayer?.apply {
                if (isPlaying) stop()
                release()
            }
        } catch (_: Throwable) {
        }
        currentPlayer = null
        try {
            androidTts?.stop()
        } catch (_: Throwable) {
        }
        utteranceWaiters.values.forEach { it.complete(Unit) }
        utteranceWaiters.clear()
        stopSyntheticVoiceMeter()
        setSpeakingState(false)
    }

    private fun enqueueSentence(sentence: String) {
        val status = prefs.getVoiceApiStatus()
        val useCloud = status.optBoolean("enabled", false) && prefs.getVoiceApiKey().isNotEmpty()
        val job: Deferred<File?> = if (useCloud) {
            scope.async {
                try {
                    fetchCloudTtsAudioFile(sentence, status, prefs.getVoiceApiKey())
                } catch (_: Throwable) {
                    null
                }
            }
        } else {
            CompletableDeferred(null)
        }

        val shouldStartLoop: Boolean
        synchronized(queueLock) {
            jobFallbackTexts[job] = sentence
            sentenceQueue.addLast(job)
            shouldStartLoop = !playerLoopActive
            if (shouldStartLoop) playerLoopActive = true
        }
        if (shouldStartLoop) {
            scope.launch { runPlaybackLoop(sentenceQueueFallbackText = sentence) }
        }
    }

    private val jobFallbackTexts = java.util.concurrent.ConcurrentHashMap<Deferred<File?>, String>()

    private suspend fun runPlaybackLoop(sentenceQueueFallbackText: String) {
        try {
            while (coroutineContextActive()) {
                val nextJob: Deferred<File?> = synchronized(queueLock) {
                    if (sentenceQueue.isEmpty()) {
                        playerLoopActive = false
                        return@synchronized null
                    }
                    sentenceQueue.removeFirst()
                } ?: break

                val fallbackText = jobFallbackTexts.remove(nextJob) ?: sentenceQueueFallbackText
                val audioFile = try {
                    nextJob.await()
                } catch (_: Throwable) {
                    null
                }
                if (audioFile != null && audioFile.exists() && audioFile.length() > 64) {
                    playAudioFileBlocking(audioFile)
                    try { audioFile.delete() } catch (_: Throwable) {}
                } else {
                    speakAndroidTtsBlocking(fallbackText)
                }
            }
        } finally {
            synchronized(queueLock) { playerLoopActive = false }
            notifyVoiceLevel(0f)
            setSpeakingState(false)
        }
    }

    private fun coroutineContextActive(): Boolean = scope.isActive

    suspend fun testCloudVoice(sampleText: String = "Capri voice link online. Ready when you are."): JSONObject {
        val status = prefs.getVoiceApiStatus()
        val key = prefs.getVoiceApiKey()
        val silentPcm = android.util.Base64.encodeToString(ByteArray(2400 * 4), android.util.Base64.NO_WRAP)
        if (key.isBlank()) {
            speakAndroidTtsBlocking(sampleText)
            return JSONObject().apply {
                put("ok", true)
                put("provider", "android")
                put("pcm", silentPcm)
                put("sampleRate", 24000)
                put("message", "No cloud voice key set; tested Android system voice.")
            }
        }
        return try {
            val file = fetchCloudTtsAudioFile(sampleText, status, key)
            if (file != null && file.exists()) {
                scope.launch {
                    setSpeakingState(true)
                    playAudioFileBlocking(file)
                    setSpeakingState(false)
                    try { file.delete() } catch (_: Throwable) {}
                }
                JSONObject().apply {
                    put("ok", true)
                    put("provider", status.optString("provider"))
                    put("pcm", silentPcm)
                    put("sampleRate", 24000)
                }
            } else {
                JSONObject().put("ok", false).put("error", "Empty audio response")
            }
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("error", t.message ?: "Voice API test failed")
        }
    }

    private fun fetchCloudTtsAudioFile(
        text: String,
        status: JSONObject,
        apiKey: String
    ): File? {
        val provider = status.optString("provider", "fish").lowercase()
        val baseUrl = CapriBrainClient.normalizeBaseUrl(status.optString("baseUrl"))
        val model = status.optString("model", "").trim()
        // Always String, never JSONObject
        val voice = status.optString("voice", "").trim()

        val req: Request = when (provider) {
            "fish" -> {
                val fishModel = model.ifBlank { "s2.1-pro-free" }
                val refId = voice.ifBlank { "8ef4a238714b45718ce04243307c87a7" }
                val json = JSONObject().apply {
                    put("text", text)
                    put("reference_id", refId)
                    put("format", "mp3")
                    put("mp3_bitrate", 128)
                    put("model", fishModel)
                }
                val endpoint = if (baseUrl.endsWith("/v1")) "$baseUrl/tts" else "$baseUrl/v1/tts"
                Request.Builder()
                    .url(endpoint)
                    .header("Authorization", "Bearer $apiKey")
                    .header("model", fishModel)
                    .post(json.toString().toRequestBody(jsonMediaType))
                    .build()
            }
            "elevenlabs" -> {
                val voiceId = voice.ifBlank { "EXAVITQu4vr4xnSDxMaL" }
                val elModel = model.ifBlank { "eleven_multilingual_v2" }
                val json = JSONObject().apply {
                    put("text", text)
                    put("model_id", elModel)
                }
                val endpoint = if (baseUrl.endsWith("/v1")) {
                    "$baseUrl/text-to-speech/$voiceId"
                } else {
                    "$baseUrl/v1/text-to-speech/$voiceId"
                }
                Request.Builder()
                    .url(endpoint)
                    .header("xi-api-key", apiKey)
                    .header("Accept", "audio/mpeg")
                    .post(json.toString().toRequestBody(jsonMediaType))
                    .build()
            }
            else -> {
                val oaiModel = model.ifBlank { "gpt-4o-mini-tts" }
                val oaiVoice = voice.ifBlank { "coral" }
                val json = JSONObject().apply {
                    put("model", oaiModel)
                    put("voice", oaiVoice)
                    put("input", text)
                    put("response_format", "mp3")
                }
                val endpoint = CapriBrainClient.buildEndpoint(baseUrl, "/audio/speech")
                Request.Builder()
                    .url(endpoint)
                    .header("Authorization", "Bearer $apiKey")
                    .post(json.toString().toRequestBody(jsonMediaType))
                    .build()
            }
        }

        ttsHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string()?.take(200) ?: ""
                throw IllegalStateException("TTS HTTP ${resp.code}: $errBody")
            }
            val bytes = resp.body?.bytes() ?: return null
            val outFile = File(appContext.cacheDir, "tts_${UUID.randomUUID()}.mp3")
            outFile.writeBytes(bytes)
            return outFile
        }
    }

    private suspend fun playAudioFileBlocking(file: File) {
        val done = CompletableDeferred<Unit>()
        val volume = prefs.getVoiceVolume().toFloat()
        val lipSync = LipSyncMeter()
        // ~30 Hz mouth clock. Targets come from the real waveform (Visualizer); the ticker only smooths them
        // (instant attack, quick release) so the mouth snaps open on vowels and closes between words.
        val meterJob = scope.launch {
            var level = 0f
            while (isActive && !done.isCompleted) {
                if (lipSync.playing) {
                    val target = lipSync.currentTarget(SystemClock.elapsedRealtime())
                    level += (target - level) * (if (target > level) 0.85f else 0.45f)
                    notifyVoiceLevel(level.coerceIn(LipSyncMeter.LEVEL_MIN, LipSyncMeter.LEVEL_MAX))
                }
                delay(33)
            }
        }
        mainHandler.post {
            try {
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(file.absolutePath)
                    setVolume(volume, volume)
                    setOnPreparedListener {
                        lipSync.attach(it.audioSessionId)
                        lipSync.playing = true
                        setSpeakingState(true)
                        it.start()
                    }
                    setOnCompletionListener {
                        lipSync.playing = false
                        lipSync.release()
                        setSpeakingState(false)
                        notifyVoiceLevel(0f)
                        try { it.release() } catch (_: Throwable) {}
                        if (currentPlayer === it) currentPlayer = null
                        done.complete(Unit)
                    }
                    setOnErrorListener { player, _, _ ->
                        lipSync.playing = false
                        lipSync.release()
                        try { player.release() } catch (_: Throwable) {}
                        if (currentPlayer === player) currentPlayer = null
                        done.complete(Unit)
                        true
                    }
                    prepareAsync()
                }
                currentPlayer = mp
            } catch (_: Throwable) {
                lipSync.release()
                done.complete(Unit)
            }
        }
        try {
            done.await()
        } finally {
            meterJob.cancel()
            lipSync.playing = false
            // Covers normal completion, errors and cancellation (stopAll / new reply): never leak a Visualizer.
            mainHandler.post { lipSync.release() }
            notifyVoiceLevel(0f)
        }
    }

    /**
     * Turns the MediaPlayer's real output into mouth levels in the 0.002..0.14 range that AvatarVisemes expects
     * (closed < 0.006, small, round > 0.03, wide > 0.075).
     *
     * Primary source is android.media.audiofx.Visualizer attached to the player's audio session (needs the
     * RECORD_AUDIO permission, already declared). If the Visualizer cannot be created, or it never reports any
     * signal, [currentTarget] falls back to a syllable-pulse envelope with exponential decay instead of
     * freezing her mouth.
     */
    private class LipSyncMeter {
        @Volatile var playing = false
        @Volatile private var visualizerActive = false
        @Volatile private var signalSeen = false
        @Volatile private var closed = false
        @Volatile private var target = LEVEL_MIN
        private var visualizer: Visualizer? = null
        private var agcPeak = 0.12f
        private var startedAt = 0L

        // synthetic fallback state
        private var nextPulseAt = 0L
        private var pulse = 0f

        /** Must run on a thread with a Looper (main): Visualizer callbacks are delivered on that thread. */
        @Synchronized
        fun attach(audioSessionId: Int) {
            if (closed) return
            releaseVisualizerLocked()
            try {
                val v = Visualizer(audioSessionId)
                val range = Visualizer.getCaptureSizeRange()
                v.setCaptureSize(range[1].coerceAtMost(1024).coerceAtLeast(range[0]))
                // milliHertz; devices cap this (often 20 Hz). The ticker upsamples to ~30 Hz.
                val rate = minOf(40_000, Visualizer.getMaxCaptureRate())
                v.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(vis: Visualizer?, waveform: ByteArray?, samplingRate: Int) {
                        onWaveform(waveform)
                    }

                    override fun onFftDataCapture(vis: Visualizer?, fft: ByteArray?, samplingRate: Int) {}
                }, rate, true, false)
                v.setEnabled(true)
                visualizer = v
                visualizerActive = true
                startedAt = SystemClock.elapsedRealtime()
            } catch (_: Throwable) {
                // Missing permission, effect library unavailable, session not supported, ...
                releaseVisualizerLocked()
                visualizerActive = false
            }
        }

        @Synchronized
        fun release() {
            closed = true
            releaseVisualizerLocked()
        }

        private fun releaseVisualizerLocked() {
            val v = visualizer ?: return
            visualizer = null
            visualizerActive = false
            try { v.setEnabled(false) } catch (_: Throwable) {}
            try { v.setDataCaptureListener(null, 0, false, false) } catch (_: Throwable) {}
            try { v.release() } catch (_: Throwable) {}
        }

        private fun onWaveform(w: ByteArray?) {
            if (w == null || w.isEmpty()) return
            // Visualizer waveform = unsigned 8-bit PCM centred on 128: rms = sqrt(mean(sample^2)).
            var sum = 0.0
            for (b in w) {
                val sample = ((b.toInt() and 0xFF) - 128) / 128f
                sum += sample * sample
            }
            val rms = sqrt(sum / w.size).toFloat()
            if (rms > SIGNAL_EPSILON) signalSeen = true
            target = levelFromRms(rms)
        }

        /** Adaptive gain, so quiet and loud voices both use the full closed..wide range. */
        private fun levelFromRms(rms: Float): Float {
            agcPeak = max(agcPeak * 0.985f, rms).coerceAtLeast(0.08f)
            val gate = 0.012f
            val t = ((rms - gate) / (agcPeak - gate)).coerceIn(0f, 1f).pow(0.85f)
            return (LEVEL_MIN + t * (LEVEL_MAX - LEVEL_MIN)).coerceIn(LEVEL_MIN, LEVEL_MAX)
        }

        fun currentTarget(nowMs: Long): Float {
            val realSignalExpected = visualizerActive &&
                (signalSeen || nowMs - startedAt < SIGNAL_GRACE_MS)
            return if (realSignalExpected) target else fallbackTarget(nowMs)
        }

        /** Syllable pulses (with occasional pauses) and exponential decay between them. */
        fun fallbackTarget(nowMs: Long): Float {
            if (nowMs >= nextPulseAt) {
                pulse = if (Random.nextFloat() < 0.12f) 0f else 0.35f + Random.nextFloat() * 0.65f
                nextPulseAt = nowMs + 110L + Random.nextLong(120L)
            } else {
                pulse *= 0.86f
            }
            return LEVEL_MIN + pulse * (LEVEL_MAX - LEVEL_MIN)
        }

        companion object {
            const val LEVEL_MIN = 0.002f
            const val LEVEL_MAX = 0.14f
            private const val SIGNAL_EPSILON = 0.0008f
            private const val SIGNAL_GRACE_MS = 900L
        }
    }

    private suspend fun speakAndroidTtsBlocking(text: String) {
        if (!androidTtsReady || androidTts == null) return
        val id = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<Unit>()
        utteranceWaiters[id] = deferred
        val fx = prefs.getVoiceEffects()
        val fxEnabled = fx.optBoolean("enabled", false)
        val semitones = if (fxEnabled) fx.optInt("pitch", 0).coerceIn(-12, 12) else 0
        val pitch = Math.pow(2.0, semitones / 12.0).toFloat().coerceIn(0.6f, 1.5f)
        val params = android.os.Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, prefs.getVoiceVolume().toFloat())
        }
        mainHandler.post {
            try {
                androidTts?.setPitch(pitch)
                val res = androidTts?.speak(text, TextToSpeech.QUEUE_ADD, params, id)
                if (res != TextToSpeech.SUCCESS) {
                    utteranceWaiters.remove(id)?.complete(Unit)
                }
            } catch (_: Throwable) {
                utteranceWaiters.remove(id)?.complete(Unit)
            }
        }
        deferred.await()
    }

    @Volatile
    private var synthMeterActive = false

    private fun startSyntheticVoiceMeter() {
        synthMeterActive = true
        scope.launch {
            // Android system TTS exposes no waveform, so this stays a pulse envelope (now in the 0.002..0.14
            // range AvatarVisemes expects instead of the old 0.05..1.0 that pinned her mouth wide open).
            val envelope = LipSyncMeter()
            var level = 0f
            while (isActive && synthMeterActive) {
                val target = envelope.fallbackTarget(SystemClock.elapsedRealtime())
                level += (target - level) * (if (target > level) 0.85f else 0.45f)
                notifyVoiceLevel(level)
                delay(45)
            }
            notifyVoiceLevel(0f)
        }
    }

    private fun stopSyntheticVoiceMeter() {
        synthMeterActive = false
        notifyVoiceLevel(0f)
    }

    private fun notifyVoiceLevel(rms: Float) {
        for (l in listeners) l.onVoiceLevel(rms)
    }

    private fun setSpeakingState(speaking: Boolean) {
        if (isSpeaking == speaking) return
        isSpeaking = speaking
        for (l in listeners) l.onSpeakingChanged(speaking)
    }

    // ---- Native SFX Synths ----

    fun playTeleportSound(kind: String = "spark") {
        scope.launch {
            val sr = 22050
            val durSec = when (kind) {
                "thunder" -> 0.36f
                "pulse" -> 0.25f
                else -> 0.16f
            }
            val total = (sr * durSec).toInt()
            val pcm = ShortArray(total)
            var phase = 0.0
            for (i in 0 until total) {
                val p = i.toFloat() / total
                val env = (1f - p) * (1f - p)
                val freq = when (kind) {
                    "thunder" -> 132.0 - 87.0 * p
                    "pulse" -> 360.0 + 560.0 * p
                    else -> 1900.0 - 1270.0 * p
                }
                phase += 2.0 * PI * freq / sr
                val tone = sin(phase)
                val noise = if (kind == "pulse") 0.0 else (Random.nextDouble() * 2.0 - 1.0) * 0.28
                val sample = ((tone * 0.55 + noise) * env * 0.4 * Short.MAX_VALUE).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                pcm[i] = sample.toShort()
            }
            playPcmSamples(pcm, sr)
        }
    }

    fun playWakeChime() {
        scope.launch {
            val sr = 22050
            val total = (sr * 0.25f).toInt()
            val half = total / 2
            val pcm = ShortArray(total)
            var phase = 0.0
            for (i in 0 until total) {
                val freq = if (i < half) 740.0 else 1110.0
                val localP = if (i < half) i.toFloat() / half else (i - half).toFloat() / (total - half)
                val env = (1f - localP) * 0.55f
                phase += 2.0 * PI * freq / sr
                pcm[i] = (sin(phase) * env * Short.MAX_VALUE * 0.35).toInt().toShort()
            }
            playPcmSamples(pcm, sr)
        }
    }

    fun playShutterSound() {
        scope.launch {
            try {
                appContext.assets.openFd("capricore/sounds/screenshot-capture.mp3").use { afd ->
                    val latch = CompletableDeferred<Unit>()
                    mainHandler.post {
                        try {
                            MediaPlayer().apply {
                                setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                                setOnPreparedListener { it.start() }
                                setOnCompletionListener { it.release(); latch.complete(Unit) }
                                setOnErrorListener { mp, _, _ -> mp.release(); latch.complete(Unit); true }
                                prepareAsync()
                            }
                        } catch (_: Throwable) {
                            latch.complete(Unit)
                        }
                    }
                    latch.await()
                }
            } catch (_: Throwable) {
                playWakeChime()
            }
        }
    }

    private fun playPcmSamples(pcm: ShortArray, sampleRate: Int) {
        try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcm, 0, pcm.size)
            track.play()
            Thread.sleep(((pcm.size * 1000L) / sampleRate) + 40L)
            track.stop()
            track.release()
        } catch (_: Throwable) {
        }
    }

    fun destroy() {
        stopAll()
        try { androidTts?.shutdown() } catch (_: Throwable) {}
    }

    companion object {
        private fun sanitizeForSpeech(raw: String): String =
            raw.replace(Regex("[*_`~#>]"), "")
                .replace(Regex("\\s+"), " ")
                .trim()

        private fun findSentenceBoundary(sb: StringBuilder): Int {
            val str = sb.toString()
            for (i in str.indices) {
                val c = str[i]
                if (c == '\n') return i + 1
                if ((c == '.' || c == '!' || c == '?' || c == '。' || c == '！' || c == '？') && i >= 6) {
                    val next = if (i + 1 < str.length) str[i + 1] else ' '
                    if (next == ' ' || next == '\n' || next == '"' || next == '\'' || i == str.lastIndex) {
                        // Avoid splitting numbers like 1.3.1 or short abbreviations
                        val prev = if (i > 0) str[i - 1] else ' '
                        if (c == '.' && prev.isDigit() && i + 1 < str.length && str[i + 1].isDigit()) {
                            continue
                        }
                        if (c == '.' && i + 1 < str.length && str[i + 1] == '.') {
                            continue
                        }
                        return i + 1
                    }
                }
            }
            return -1
        }
    }
}
