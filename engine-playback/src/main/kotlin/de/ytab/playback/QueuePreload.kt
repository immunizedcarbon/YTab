@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import de.ytab.youtube.Streams
import de.ytab.youtube.Youtube
import kotlinx.coroutines.*

/** Only the first queued video can own bandwidth and a prepared stream list. Called on main. */
internal class QueuePreload(
    private val scope: CoroutineScope,
    private val youtube: Youtube,
    private val device: Device,
    private val sources: Sources,
    private val manager: DefaultPreloadManager,
) {
    private var request: Job? = null
    private var prepared: Streams? = null

    fun forVideo(id: String): Streams? = prepared?.takeIf { it.video.id == id }

    fun schedule(id: String, playing: () -> Boolean) {
        if (request != null || !device.mayPreloadVideo()) return
        request = scope.launch {
            delay(4000)
            if (!playing() || !device.mayPreloadVideo()) {
                request = null
                return@launch
            }
            try {
                val streams = youtube.resolve(id)
                ensureActive()
                if (streams.live || streams.video.id != id) return@launch
                prepared = streams
                val audio = streams.audio.firstOrNull() ?: return@launch
                // The network or battery state may have changed during resolution.
                if (!playing() || !device.mayPreloadVideo()) return@launch
                manager.add(sources.track(streams.video, audio), 1)
                manager.invalidate()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed preload must never interrupt the current title or trigger retries.
            }
        }
    }

    fun reset() {
        if (request == null) return
        request?.cancel()
        request = null
        prepared = null
        manager.reset()
    }

    fun release() = manager.release()
}
