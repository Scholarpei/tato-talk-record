package tato

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

// ExoPlayer sees one resolved source at a time. Use the wall queue for system skips.
@OptIn(UnstableApi::class)
private class QueuePlayer(
    player: Player,
    private val skip: (Int) -> Unit,
    private val seek: (Long) -> Unit
) : ForwardingPlayer(player) {
    override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
        .addAll(COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        .removeAll(COMMAND_CHANGE_MEDIA_ITEMS, COMMAND_SET_MEDIA_ITEM, COMMAND_SET_REPEAT_MODE,
            COMMAND_SET_SHUFFLE_MODE, COMMAND_SET_SPEED_AND_PITCH)
        .build()

    override fun isCommandAvailable(command: Int) = availableCommands.contains(command)
    override fun seekToNext() = skip(1)
    override fun seekToPrevious() = skip(-1)
    override fun seekToNextMediaItem() = skip(1)
    override fun seekToPreviousMediaItem() = skip(-1)
    override fun seekTo(positionMs: Long) = seek(positionMs)
    override fun seekTo(mediaItemIndex: Int, positionMs: Long) = seek(positionMs)
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    internal inner class LocalBinder : Binder() {
        val service get() = this@PlaybackService
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == LOCAL) LocalBinder() else super.onBind(intent)

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = sessions.firstOrNull()

    internal fun attach(player: Player): MediaSession {
        val open = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val activity = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE)
        return MediaSession.Builder(this, player).setSessionActivity(activity).build().also { addSession(it) }
    }

    internal fun detach(session: MediaSession) {
        removeSession(session)
        session.release()
        if (sessions.isEmpty()) stopSelf()
    }

    companion object {
        internal const val LOCAL = "tato.BIND_PLAYBACK"
    }
}

@OptIn(UnstableApi::class)
internal class PlaybackConnection(
    private val context: Context,
    player: Player,
    skip: (Int) -> Unit,
    seek: (Long) -> Unit
) : ServiceConnection, AutoCloseable {
    private val controls = QueuePlayer(player, skip, seek)
    private var service: PlaybackService? = null
    private var session: MediaSession? = null
    private val bound = context.bindService(
        Intent(context, PlaybackService::class.java).setAction(PlaybackService.LOCAL), this, Context.BIND_AUTO_CREATE
    )

    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
        val connected = (binder as? PlaybackService.LocalBinder)?.service ?: return
        service = connected
        session = connected.attach(controls)
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        session?.release()
        session = null
        service = null
    }

    override fun close() {
        session?.let { service?.detach(it) }
        if (bound) context.unbindService(this)
    }
}
