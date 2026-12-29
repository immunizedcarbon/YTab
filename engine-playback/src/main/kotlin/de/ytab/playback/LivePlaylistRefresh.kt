@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import androidx.media3.common.util.Util
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistTracker
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.util.ReleasableExecutor

internal fun NowPlaying.deferLiveUpdates(visible: Boolean) =
    !visible && !playing && !wantsPlayback && phase == Phase.Paused && !dvr &&
        local == null && streams?.live == true && streams.hls != null

/**
 * One HLS source. Defer only the tracker's next refresh, never a segment or an in-flight call.
 * The player retains its timeline, buffered media, last frame and Android media session.
 */
internal class LivePlaylistRefresh {
    private val pending = mutableMapOf<ReleasableExecutor, MutableList<Runnable>>()
    private var deferred = false

    fun tracker() = HlsPlaylistTracker.Factory { data, policy, parser, cmcd, workers ->
        DefaultHlsPlaylistTracker.FACTORY.createTracker(data, policy, parser, cmcd) {
            val worker = workers?.get() ?: ReleasableExecutor.from(
                Util.newSingleThreadExecutor("ExoPlayer:Loader:HlsPlaylist")
            ) { it.shutdown() }
            wrap(worker)
        }
    }

    @Synchronized
    fun defer(value: Boolean) {
        if (value == deferred) return
        deferred = value
        if (!value) {
            pending.forEach { (worker, tasks) -> tasks.forEach(worker::execute) }
            pending.clear()
        }
    }

    internal fun wrap(worker: ReleasableExecutor) = object : ReleasableExecutor {
        override fun execute(command: Runnable) = synchronized(this@LivePlaylistRefresh) {
            if (deferred) pending.getOrPut(worker) { mutableListOf() } += command
            else worker.execute(command)
        }

        override fun release() = synchronized(this@LivePlaylistRefresh) {
            // Media3 cancels its load before release. Preserve ordered cleanup on its executor.
            pending.remove(worker)?.forEach(worker::execute)
            worker.release()
        }
    }
}
