package de.ytab.playback

import de.ytab.core.Video
import de.ytab.youtube.RateLimitedException
import de.ytab.youtube.VideoPage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow

enum class QueueLoad {
    More,
    Loading,
    Failed,
    Limited,
}

internal val NowPlaying.keepForNext
    get() = queue.isNotEmpty() || queueLoad == QueueLoad.Loading || queueLoad == QueueLoad.More

internal val NowPlaying.canAdvanceAfterEnd
    get() = phase == Phase.Ended && wantsPlayback && queue.isNotEmpty()

/** One reader per playlist, independent of the current track, output and Activity. */
internal class QueueLoader(
    private val scope: CoroutineScope,
    private val playing: StateFlow<NowPlaying>,
    private val update: (List<Video>) -> Unit,
) {
    private var read: (suspend () -> VideoPage)? = null
    private var request: Job? = null
    var status: QueueLoad? = null
        private set

    fun reset(next: (suspend () -> VideoPage)? = null) {
        request?.cancel()
        request = null
        read = next
        status = if (next == null) null else QueueLoad.More
    }

    private val needsPage
        get() =
            status == QueueLoad.More &&
                playing.value.phase != Phase.Resolving &&
                playing.value.queue.size <= 2

    fun load(manual: Boolean = false) {
        val next = read ?: return
        if (request?.isActive == true || !manual && !needsPage) return
        request =
            scope.launch(start = CoroutineStart.LAZY) {
                do {
                    status = QueueLoad.Loading
                    update(playing.value.queue)
                    val page =
                        try {
                            next()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ensureActive()
                            status =
                                if (e is RateLimitedException) QueueLoad.Limited
                                else QueueLoad.Failed
                            update(playing.value.queue)
                            return@launch
                        }
                    ensureActive()
                    if (page.next == null) read = null
                    status = if (page.next == null) null else QueueLoad.More
                    // The listener may have skipped, removed, added or moved entries during I/O.
                    update(playing.value.queue + page.videos)
                } while (isActive && needsPage)
            }
        request?.start()
    }
}
