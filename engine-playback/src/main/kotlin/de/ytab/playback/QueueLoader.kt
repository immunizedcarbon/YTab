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
    class Cursor(val read: suspend () -> VideoPage, var status: QueueLoad = QueueLoad.More)

    private var request: Job? = null
    var cursor: Cursor? = null
        private set

    val status
        get() = cursor?.status

    fun reset(next: (suspend () -> VideoPage)? = null) = restore(next?.let { Cursor(it) })

    fun restore(next: Cursor?) {
        if (cursor === next) return
        request?.cancel()
        request = null
        // Resume an interrupted page later, but preserve explicit failures and rate limits.
        cursor?.takeIf { it.status == QueueLoad.Loading }?.status = QueueLoad.More
        cursor = next
    }

    private val needsPage
        get() =
            status == QueueLoad.More &&
                playing.value.phase != Phase.Resolving &&
                playing.value.queue.size <= 2

    fun load(manual: Boolean = false) {
        val next = cursor ?: return
        if (request?.isActive == true || !manual && !needsPage) return
        request =
            scope.launch(start = CoroutineStart.LAZY) {
                do {
                    next.status = QueueLoad.Loading
                    update(playing.value.queue)
                    val page =
                        try {
                            next.read()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ensureActive()
                            next.status =
                                if (e is RateLimitedException) QueueLoad.Limited
                                else QueueLoad.Failed
                            update(playing.value.queue)
                            return@launch
                        }
                    ensureActive()
                    if (page.next == null) cursor = null else next.status = QueueLoad.More
                    // The listener may have skipped, removed, added or moved entries during I/O.
                    update(playing.value.queue + page.videos)
                } while (isActive && needsPage)
            }
        request?.start()
    }
}
