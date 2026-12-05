package com.caprichooms.capricore

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class CapriNotificationListenerService : NotificationListenerService() {

    private var sessionManager: MediaSessionManager? = null

    private val activeSessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        syncControllers(controllers.orEmpty())
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        CapriRuntime.ensureInit(applicationContext)
        try {
            sessionManager = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            val cn = ComponentName(this, CapriNotificationListenerService::class.java)
            sessionManager?.addOnActiveSessionsChangedListener(activeSessionsListener, cn)
            syncControllers(sessionManager?.getActiveSessions(cn).orEmpty())
        } catch (_: Throwable) {
        }
    }

    override fun onListenerDisconnected() {
        try {
            sessionManager?.removeOnActiveSessionsChangedListener(activeSessionsListener)
        } catch (_: Throwable) {
        }
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        refreshNow()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        refreshNow()
    }

    private fun refreshNow() {
        try {
            val cn = ComponentName(this, CapriNotificationListenerService::class.java)
            syncControllers(sessionManager?.getActiveSessions(cn).orEmpty())
        } catch (_: Throwable) {
        }
    }

    private fun syncControllers(controllers: List<MediaController>) {
        val active = controllers.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: controllers.firstOrNull()
        val mgr = CapriRuntime.mediaDelegate as? CapriMediaManager ?: return
        if (active == null) {
            mgr.onExternalMediaUpdated(false, "", "")
            return
        }
        val playing = active.playbackState?.state == PlaybackState.STATE_PLAYING
        val meta = active.metadata
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: ""
        mgr.onExternalMediaUpdated(playing, title, artist)
    }
}
