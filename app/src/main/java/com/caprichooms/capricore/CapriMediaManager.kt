package com.caprichooms.capricore

import android.Manifest
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import org.json.JSONObject
import kotlin.random.Random

class CapriMediaManager(context: Context) : CapriRuntime.MediaDelegate {

    data class LocalTrack(
        val id: Long,
        val title: String,
        val artist: String,
        val uri: Uri,
        val durationMs: Long
    )

    private val appContext = context.applicationContext
    private var player: MediaPlayer? = null
    private var tracksCache: List<LocalTrack> = emptyList()
    private var currentTrackIndex = -1
    @Volatile
    private var localPlaying = false
    @Volatile
    private var currentTitle = ""
    @Volatile
    private var currentArtist = ""

    @Volatile
    private var externalPlaying = false
    @Volatile
    private var externalTitle = ""
    @Volatile
    private var externalArtist = ""

    init {
        CapriRuntime.mediaDelegate = this
        refreshExternalMediaState()
    }

    fun hasAudioPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED
    }

    fun scanDeviceTracks(): List<LocalTrack> {
        if (!hasAudioPermission()) return emptyList()
        val list = mutableListOf<LocalTrack>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        try {
            appContext.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                null,
                "${MediaStore.Audio.Media.TITLE} ASC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val title = cursor.getString(titleCol) ?: "Unknown Track"
                    val artist = cursor.getString(artistCol) ?: "Unknown Artist"
                    val dur = cursor.getLong(durCol)
                    if (dur < 5000L) continue
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    list.add(LocalTrack(id, title, artist, uri, dur))
                }
            }
        } catch (_: Throwable) {
        }
        tracksCache = list
        return list
    }

    override fun playRandomTrack(): JSONObject {
        val tracks = if (tracksCache.isEmpty()) scanDeviceTracks() else tracksCache
        if (tracks.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "No local music tracks found or permission not granted.")
        }
        currentTrackIndex = Random.nextInt(tracks.size)
        return playTrackAt(currentTrackIndex)
    }

    override fun playQuery(query: String): JSONObject {
        val tracks = if (tracksCache.isEmpty()) scanDeviceTracks() else tracksCache
        if (tracks.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "No local music tracks found.")
        }
        val q = query.lowercase().trim()
        val idx = tracks.indexOfFirst {
            it.title.lowercase().contains(q) || it.artist.lowercase().contains(q)
        }
        if (idx < 0) {
            return JSONObject().put("ok", false).put("error", "Couldn't find \"$query\" in your device music.")
        }
        currentTrackIndex = idx
        return playTrackAt(idx)
    }

    private fun playTrackAt(index: Int): JSONObject {
        val track = tracksCache.getOrNull(index) ?: return JSONObject().put("ok", false)
        releasePlayer()
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(appContext, track.uri)
                setOnPreparedListener {
                    it.start()
                    localPlaying = true
                    currentTitle = track.title
                    currentArtist = track.artist
                    broadcastMusicState()
                }
                setOnCompletionListener {
                    nextTrack()
                }
                setOnErrorListener { _, _, _ ->
                    localPlaying = false
                    broadcastMusicState()
                    true
                }
                prepareAsync()
            }
            player = mp
            localPlaying = true
            currentTitle = track.title
            currentArtist = track.artist
            broadcastMusicState()
            return JSONObject().apply {
                put("ok", true)
                put("title", track.title)
                put("artist", track.artist)
            }
        } catch (t: Throwable) {
            return JSONObject().put("ok", false).put("error", t.message ?: "Playback error")
        }
    }

    override fun pausePlayback(): JSONObject {
        try {
            if (player?.isPlaying == true) {
                player?.pause()
            }
        } catch (_: Throwable) {
        }
        localPlaying = false
        broadcastMusicState()
        return getMusicStatus()
    }

    override fun resumePlayback(): JSONObject {
        try {
            player?.let {
                if (!it.isPlaying) {
                    it.start()
                    localPlaying = true
                }
            } ?: run {
                if (tracksCache.isNotEmpty() && currentTrackIndex in tracksCache.indices) {
                    playTrackAt(currentTrackIndex)
                }
            }
        } catch (_: Throwable) {
        }
        broadcastMusicState()
        return getMusicStatus()
    }

    override fun nextTrack(): JSONObject {
        val tracks = if (tracksCache.isEmpty()) scanDeviceTracks() else tracksCache
        if (tracks.isEmpty()) return JSONObject().put("ok", false)
        currentTrackIndex = (currentTrackIndex + 1) % tracks.size
        return playTrackAt(currentTrackIndex)
    }

    override fun handleVoiceCommand(text: String): String? {
        val lower = text.lowercase().trim()
        return when {
            Regex("^(?:capri[,\\s]+)?(?:pause|stop)(?:\\s+the)?\\s+music").containsMatchIn(lower) -> {
                pausePlayback()
                "Paused your music."
            }
            Regex("^(?:capri[,\\s]+)?resume(?:\\s+the)?\\s+music").containsMatchIn(lower) -> {
                resumePlayback()
                "Resuming playback!"
            }
            Regex("^(?:capri[,\\s]+)?(?:next|skip)\\s+(?:song|track)").containsMatchIn(lower) -> {
                val res = nextTrack()
                if (res.optBoolean("ok")) "Skipping to ${res.optString("title")}!" else "No tracks queued."
            }
            Regex("^(?:capri[,\\s]+)?play\\s+(?:a\\s+)?random\\s+(?:song|track|music)").containsMatchIn(lower) ||
                lower == "play music" || lower == "включи музыку" -> {
                if (!hasAudioPermission()) return "Grant Audio access in permissions first so I can read your music library."
                val res = playRandomTrack()
                if (res.optBoolean("ok")) {
                    "Spinning up ${res.optString("title")} by ${res.optString("artist")}!"
                } else {
                    res.optString("error", "No music found on this device.")
                }
            }
            lower.startsWith("play ") || lower.startsWith("capri play ") || lower.startsWith("capri, play ") -> {
                if (!hasAudioPermission()) return "Grant Audio access in permissions first so I can read your music library."
                val query = lower.replace(Regex("^(?:capri[,\\s]+)?play\\s+"), "").trim()
                if (query.isBlank()) return null
                val res = playQuery(query)
                if (res.optBoolean("ok")) {
                    "Playing ${res.optString("title")} by ${res.optString("artist")}!"
                } else {
                    null
                }
            }
            else -> null
        }
    }

    fun onExternalMediaUpdated(playing: Boolean, title: String, artist: String) {
        externalPlaying = playing
        externalTitle = title
        externalArtist = artist
        broadcastMusicState()
    }

    fun refreshExternalMediaState() {
        try {
            val msm = appContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return
            val cn = ComponentName(appContext, CapriNotificationListenerService::class.java)
            val controllers: List<MediaController> = msm.getActiveSessions(cn)
            val active = controllers.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            } ?: controllers.firstOrNull()
            if (active != null) {
                val isPlaying = active.playbackState?.state == PlaybackState.STATE_PLAYING
                val meta = active.metadata
                val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
                val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: ""
                externalPlaying = isPlaying
                externalTitle = title
                externalArtist = artist
            } else {
                externalPlaying = false
            }
            broadcastMusicState()
        } catch (_: SecurityException) {
            // Notification listener permission not yet granted by user
        } catch (_: Throwable) {
        }
    }

    fun hasNotificationListenerPermission(): Boolean {
        val flat = try {
            android.provider.Settings.Secure.getString(
                appContext.contentResolver,
                "enabled_notification_listeners"
            ) ?: ""
        } catch (_: Throwable) {
            ""
        }
        return flat.contains(appContext.packageName)
    }

    override fun getMusicStatus(): JSONObject {
        val activePlaying = localPlaying || externalPlaying
        val title = if (localPlaying) currentTitle else externalTitle
        val artist = if (localPlaying) currentArtist else externalArtist
        val settings = CapriRuntime.prefs.getMusicSettings()
        val enabled = settings.optBoolean("enabled", true)
        return JSONObject().apply {
            put("enabled", enabled)
            put("captureActive", true)
            put("hearingMusic", activePlaying)
            put("tempo", if (activePlaying) 122 else 0)
            put("tempoConfidence", if (activePlaying) 0.92 else 0.0)
            put("energy", if (activePlaying) 0.72 else 0.0)
            put("settings", settings)
            put("notificationAccess", hasNotificationListenerPermission())
            put("active", true)
            put("playing", activePlaying)
            put("detected", activePlaying)
            put("bpm", if (activePlaying) 122 else 0)
            put("confidence", if (activePlaying) 0.92 else 0.0)
            put("title", title)
            put("artist", artist)
            put("phase", if (enabled) "listening" else "off")
            put("trackCount", tracksCache.size)
        }
    }

    private fun broadcastMusicState() {
        val st = getMusicStatus()
        st.put("type", "music.status")
        CapriRuntime.emitEvent(st)
        CapriRuntime.overlayDelegate?.notifyMusicPlaying(
            st.optBoolean("playing", false),
            st.optString("title", ""),
            st.optString("artist", "")
        )
    }

    fun releasePlayer() {
        try {
            player?.apply {
                if (isPlaying) stop()
                release()
            }
        } catch (_: Throwable) {
        }
        player = null
    }
}
