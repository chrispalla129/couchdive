package inc.`fun`.joyride.skydive

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.service.notification.NotificationListenerService

/** Only here so Android lets Couchdive read media sessions; it ignores notifications. Enabled once over adb. */
class MediaListener : NotificationListenerService()

/** What's playing and seeking, for the TV's tv_media tool. */
internal object SkydiveMedia {
    private const val OFF = "Now-playing access is off on this TV, so this tool can't work; use the picture instead."

    private fun sessions(context: Context): List<MediaController>? = try {
        context.getSystemService(MediaSessionManager::class.java)!!
            .getActiveSessions(ComponentName(context, MediaListener::class.java))
    } catch (_: SecurityException) { null }

    /** The session that is playing, else the first paused or buffering one. */
    private fun current(context: Context) = sessions(context)?.let { list ->
        list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: list.firstOrNull { it.playbackState?.state in setOf(PlaybackState.STATE_PAUSED, PlaybackState.STATE_BUFFERING) }
    }

    /** The playback position now, extrapolated from the last update at the current speed. */
    fun position(state: PlaybackState): Long {
        if (state.state != PlaybackState.STATE_PLAYING || state.lastPositionUpdateTime <= 0) return state.position
        return state.position + ((SystemClock.elapsedRealtime() - state.lastPositionUpdateTime) * state.playbackSpeed).toLong()
    }

    fun clock(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    fun nowPlaying(context: Context): String {
        if (sessions(context) == null) return OFF
        val controller = current(context) ?: return "Nothing is playing or paused right now."
        val meta = controller.metadata
        val state = controller.playbackState!!
        fun text(key: String) = meta?.getString(key)?.trim()?.takeIf { it.isNotEmpty() }
        val title = text(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: text(MediaMetadata.METADATA_KEY_TITLE) ?: "unknown title"
        val by = text(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) ?: text(MediaMetadata.METADATA_KEY_ARTIST)
        val duration = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val app = runCatching {
            context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(controller.packageName, 0))
        }.getOrDefault(controller.packageName)
        val status = when (state.state) {
            PlaybackState.STATE_PLAYING -> "playing"
            PlaybackState.STATE_PAUSED -> "paused"
            else -> "buffering"
        }
        val at = clock(position(state)) + if (duration > 0) " of ${clock(duration)}" else ""
        val seek = if (state.actions and PlaybackState.ACTION_SEEK_TO != 0L) "seek_to and skip work here." else "This app doesn't allow seeking."
        return "$app is $status: \"$title\"" + (by?.let { " by $it" } ?: "") + ", at $at. $seek"
    }

    fun seek(context: Context, seconds: Int, relative: Boolean): String {
        if (sessions(context) == null) return OFF
        val controller = current(context) ?: return "Nothing is playing or paused right now."
        val state = controller.playbackState!!
        if (state.actions and PlaybackState.ACTION_SEEK_TO == 0L) return "This app doesn't allow seeking."
        val duration = controller.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        var target = (if (relative) position(state) else 0L) + seconds * 1000L
        target = target.coerceAtLeast(0)
        if (duration > 0) target = target.coerceAtMost(duration - 1000)
        controller.transportControls.seekTo(target)
        return "Jumped to ${clock(target)}" + (if (duration > 0) " of ${clock(duration)}" else "") + "."
    }
}
