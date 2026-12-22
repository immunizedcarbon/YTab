package de.ytab.playback

import de.ytab.core.Video
import de.ytab.core.WatchHistory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Player callbacks run on main. Pending writes and their order survive a service restart. */
internal class WatchProgress(
    private val history: WatchHistory,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var pending: Job? = null
    private var lastTime = 0L

    // Equal timestamps would give a longer position precedence over a later backward seek.
    private fun timestamp(): Long {
        lastTime = maxOf(clock(), lastTime + 1)
        return lastTime
    }

    suspend fun resume(id: String): Long? {
        pending?.join()
        val saved = history.watchPosition(id) ?: return null
        return saved.position.takeIf {
            it > 0 && (saved.durationMs <= 0 || it < saved.durationMs - 2000)
        }
    }

    fun newVisit() = Visit(timestamp())

    inner class Visit internal constructor(private val at: Long) {
        private var lastVideo: Video? = null
        private var lastDuration = 0L
        private var lastPosition = 0L

        fun save(state: NowPlaying, enabled: Boolean) {
            if (!enabled || !state.started || (state.streams == null && state.local == null)) return
            val video = state.video ?: return
            val duration =
                if (state.local != null && state.duration > 0) state.duration else video.durationMs
            val position = if (state.streams?.live == true) 0L else state.position.coerceAtLeast(0)
            val detailsChanged = video != lastVideo || duration != lastDuration
            if (!detailsChanged && position == lastPosition) return

            val visit = if (lastVideo == null) at else null
            lastVideo = video
            lastDuration = duration
            lastPosition = position
            val time = timestamp()
            val previous = pending
            pending = scope.launch {
                // A position-only update must never overtake the initial clip and visit.
                previous?.join()
                if (detailsChanged) {
                    val details =
                        if (duration == video.durationMs) video else video.copy(durationMs = duration)
                    history.save(details, position, time, visit)
                } else history.savePosition(video.id, position, time)
            }
        }
    }
}
