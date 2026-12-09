package dev.okarin.azurose.media

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture

/** The UI's handle on the media service: transport via `MediaController`, queue ops via custom commands. */
class PlaybackClient(private val context: Context) {
    private val lock = Any()
    private var future: ListenableFuture<MediaController>? = null

    /**
     * Commands issued while the controller is still connecting. One listener drains this list on
     * connection (instead of attaching a new listener per command, which used to pile up while the
     * service was stopped). Bounded: a disconnected UI cannot queue forever.
     */
    private val pending = ArrayDeque<(MediaController) -> Unit>()
    private var draining = false

    @Volatile
    private var released = false

    private val mainExecutor by lazy { ContextCompat.getMainExecutor(context) }

    /** Binds (and thereby starts) the media service. */
    fun connect() {
        synchronized(lock) {
            if (!released) connectLocked()
        }
    }

    private fun connectLocked(): ListenableFuture<MediaController> =
        future ?: MediaController.Builder(
            context,
            SessionToken(context, ComponentName(context, AzuroseMediaService::class.java)),
        ).buildAsync().also { future = it }

    fun release() {
        synchronized(lock) {
            released = true
            pending.clear()
            draining = false
            future?.let { MediaController.releaseFuture(it) }
            future = null
        }
    }

    fun playAlbum(key: String, startIndex: Int? = null) =
        command(PlaybackCommands.PLAY_ALBUM, Bundle().apply {
            putString(PlaybackCommands.ARG_KEY, key)
            if (startIndex != null) putInt(PlaybackCommands.ARG_INDEX, startIndex)
        })

    fun playAlbumShuffled(key: String) =
        command(PlaybackCommands.PLAY_ALBUM_SHUFFLED, Bundle().apply {
            putString(PlaybackCommands.ARG_KEY, key)
        })

    fun playTracks(ids: List<String>, startIndex: Int? = null) =
        command(PlaybackCommands.PLAY_TRACKS, idsBundle(ids, startIndex))

    fun playTracksShuffled(ids: List<String>) =
        command(PlaybackCommands.PLAY_TRACKS_SHUFFLED, idsBundle(ids, null))

    fun playNext(ids: List<String>) = command(PlaybackCommands.PLAY_NEXT, idsBundle(ids, 0))
    fun enqueue(ids: List<String>) = command(PlaybackCommands.ENQUEUE, idsBundle(ids, 0))
    fun removeAt(index: Int) = command(PlaybackCommands.REMOVE_AT, Bundle().apply { putInt(PlaybackCommands.ARG_INDEX, index) })
    fun jumpTo(index: Int) = command(PlaybackCommands.JUMP_TO, Bundle().apply { putInt(PlaybackCommands.ARG_INDEX, index) })
    /** Drag and drop in the queue: the track at [from] goes to [to]. */
    fun moveItem(from: Int, to: Int) = command(PlaybackCommands.MOVE_ITEM, Bundle().apply {
        putInt(PlaybackCommands.ARG_INDEX, from)
        putInt(PlaybackCommands.ARG_TO, to)
    })
    fun pause() = withController { it.pause() }
    fun reloadCurrent() = command(PlaybackCommands.RELOAD_CURRENT, Bundle.EMPTY)
    fun clearQueue() = command(PlaybackCommands.CLEAR_QUEUE, Bundle.EMPTY)
    fun cycleRepeat() = command(PlaybackCommands.CYCLE_REPEAT, Bundle.EMPTY)
    fun refreshFx() = command(PlaybackCommands.REFRESH_FX, Bundle.EMPTY)
    fun syncLibrary() = command(PlaybackCommands.SYNC_LIBRARY, Bundle.EMPTY)
    fun requestUsbPermission() = command(PlaybackCommands.USB_REQUEST_PERMISSION, Bundle.EMPTY)
    fun setUsbVolume(normalized: Float) =
        command(PlaybackCommands.SET_USB_VOLUME, Bundle().apply { putFloat(PlaybackCommands.ARG_FLOAT, normalized) })

    fun togglePlay() = withController { if (it.isPlaying) it.pause() else it.play() }
    fun next() = withController { it.seekToNext() }
    fun previous() = withController { it.seekToPrevious() }
    fun seekTo(positionMs: Long) = withController { it.seekTo(positionMs) }
    fun toggleShuffle() = withController { it.shuffleModeEnabled = !it.shuffleModeEnabled }

    private fun idsBundle(ids: List<String>, index: Int?) = Bundle().apply {
        putStringArrayList(PlaybackCommands.ARG_IDS, ArrayList(ids))
        if (index != null) putInt(PlaybackCommands.ARG_INDEX, index)
    }

    private fun command(action: String, args: Bundle) = withController {
        it.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args)
    }

    private fun withController(block: (MediaController) -> Unit) {
        synchronized(lock) {
            if (released) return
            if (pending.size >= MAX_PENDING_ACTIONS) pending.removeFirst()
            pending.addLast(block)
            if (draining) return
            draining = true
            attachDrain(future ?: connectLocked())
        }
    }

    private fun attachDrain(f: ListenableFuture<MediaController>) {
        f.addListener({ drain(f) }, mainExecutor)
    }

    /** The single connection listener: runs everything queued, or reconnects once and retries. */
    private fun drain(f: ListenableFuture<MediaController>) {
        val controller = runCatching { if (f.isCancelled) null else f.get() }.getOrNull()
        if (controller != null && controller.isConnected) {
            drainPending(controller)
            return
        }
        val retry = synchronized(lock) {
            if (released) {
                draining = false
                pending.clear()
                null
            } else {
                if (future === f) {
                    MediaController.releaseFuture(f)
                    future = null
                }
                connectLocked()
            }
        } ?: return
        retry.addListener({
            val retried = runCatching { retry.get() }.getOrNull()
            if (retried != null && retried.isConnected) {
                drainPending(retried)
            } else {
                // Still down: drop the backlog and let the next command try a fresh connection.
                synchronized(lock) {
                    draining = false
                    pending.clear()
                    if (future === retry) {
                        MediaController.releaseFuture(retry)
                        future = null
                    }
                }
            }
        }, mainExecutor)
    }

    private fun drainPending(controller: MediaController) {
        while (true) {
            val action = synchronized(lock) {
                if (released) {
                    draining = false
                    pending.clear()
                    return
                }
                val next = pending.removeFirstOrNull()
                if (next == null) {
                    draining = false
                    return
                }
                next
            }
            runCatching { action(controller) }
        }
    }

    private companion object {
        /** Enough for a burst of transport taps, small enough that a dead service cannot grow it. */
        const val MAX_PENDING_ACTIONS = 32
    }
}
