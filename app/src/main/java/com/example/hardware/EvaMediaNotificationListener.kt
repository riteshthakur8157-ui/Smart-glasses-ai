package com.example.hardware

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import android.view.KeyEvent
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class HudMediaState(
    val isListenerAvailable: Boolean = false,
    val isPlaying: Boolean = false,
    val trackTitle: String? = null,
    val artist: String? = null
) {
    /**
     * Returns display text for top-left HUD when notification listener is enabled, or null to hide.
     */
    fun hudDisplayLine(): String? {
        if (!isListenerAvailable) return null
        val title = trackTitle?.trim().orEmpty()
        return if (title.isNotEmpty() && isPlaying) {
            val artistPart = artist?.trim()?.takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
            "♪ $title$artistPart"
        } else {
            "No music playing"
        }
    }
}

/**
 * Optional NotificationListenerService that observes active MediaSessions so the AR HUD
 * can show the current playing track title without any buttons or polling hacks.
 * If the user does not grant Notification Access, the HUD simply hides the music line.
 */
class EvaMediaNotificationListener : NotificationListenerService() {

    private var mediaSessionManager: MediaSessionManager? = null
    private val trackedControllers = mutableListOf<MediaController>()

    private val sessionsChangedListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        attachControllers(controllers.orEmpty())
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            refreshActiveTrack()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            refreshActiveTrack()
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        runCatching {
            val mgr = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            mediaSessionManager = mgr
            val component = ComponentName(this, EvaMediaNotificationListener::class.java)
            mgr?.addOnActiveSessionsChangedListener(sessionsChangedListener, component)
            val current = mgr?.getActiveSessions(component).orEmpty()
            _mediaState.value = _mediaState.value.copy(isListenerAvailable = true)
            attachControllers(current)
        }.onFailure { err ->
            EvaLogger.warn("MEDIA", "listener_connect_error", throwable = err)
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        detachAllControllers()
        runCatching {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        }
        _mediaState.value = HudMediaState(isListenerAvailable = false)
    }

    override fun onDestroy() {
        detachAllControllers()
        runCatching {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        }
        super.onDestroy()
    }

    private fun attachControllers(controllers: List<MediaController>) {
        detachAllControllers()
        for (controller in controllers) {
            runCatching {
                controller.registerCallback(controllerCallback)
                trackedControllers.add(controller)
            }
        }
        refreshActiveTrack()
    }

    private fun detachAllControllers() {
        for (controller in trackedControllers) {
            runCatching { controller.unregisterCallback(controllerCallback) }
        }
        trackedControllers.clear()
    }

    private fun refreshActiveTrack() {
        val active = trackedControllers.firstOrNull { controller ->
            val st = controller.playbackState?.state
            st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
        } ?: trackedControllers.firstOrNull()

        if (active == null) {
            _mediaState.value = HudMediaState(isListenerAvailable = true, isPlaying = false)
            return
        }

        val playing = active.playbackState?.state == PlaybackState.STATE_PLAYING
        val meta = active.metadata
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)

        _mediaState.value = HudMediaState(
            isListenerAvailable = true,
            isPlaying = playing,
            trackTitle = title?.takeIf { it.isNotBlank() },
            artist = artist?.takeIf { it.isNotBlank() }
        )
    }

    companion object {
        private val _mediaState = MutableStateFlow(HudMediaState())
        val mediaState: StateFlow<HudMediaState> = _mediaState.asStateFlow()

        fun refreshPermissionOnly(context: Context) {
            val enabled = PermissionHelper.isNotificationListenerEnabled(context)
            if (!enabled) {
                _mediaState.value = HudMediaState(isListenerAvailable = false)
            } else if (!_mediaState.value.isListenerAvailable) {
                _mediaState.value = _mediaState.value.copy(isListenerAvailable = true)
            }
        }

        fun dispatchMediaKey(context: Context, keyCode: Int) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            runCatching {
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            }
        }

        fun adjustMediaVolume(context: Context, direction: Int) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            runCatching {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
            }
        }
    }
}
