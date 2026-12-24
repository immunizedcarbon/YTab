package de.ytab.playback

import de.ytab.core.Video
import de.ytab.youtube.RateLimitedException
import de.ytab.youtube.VideoPage
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class QueueLoaderTest {
    private val first = Video("aaaaaaaaaaa", "A")
    private val second = Video("bbbbbbbbbbb", "B")
    private val third = Video("ccccccccccc", "C")
    private val playing =
        NowPlaying(first, Phase.Playing, audioOnly = true, playing = true, wantsPlayback = true)

    private class Session(scope: CoroutineScope, initial: NowPlaying) {
        val state = MutableStateFlow(initial)
        val loader = QueueLoader(scope, state, ::update)

        private fun update(queue: List<Video>) {
            state.value = state.value.copy(queue = queue, queueLoad = loader.status)
        }
    }

    @Test
    fun readsOnlyNearTheEndAndAppendsToTheEditedQueueWithoutLosingOccurrences() = runBlocking {
        val session = Session(this, playing.copy(queue = listOf(second, third, second)))
        val response = CompletableDeferred<VideoPage>()
        var reads = 0
        session.loader.reset {
            reads++
            response.await()
        }
        session.loader.load()
        yield()
        assertEquals(0, reads)
        session.state.value =
            playing.copy(video = second, queue = listOf(third, second), phase = Phase.Resolving)
        session.loader.load()
        yield()
        assertEquals(0, reads)
        session.state.value = session.state.value.copy(phase = Phase.Playing)
        session.loader.load()
        yield()
        assertEquals(QueueLoad.Loading, session.state.value.queueLoad)
        session.loader.load(manual = true)
        val edited = session.state.value.copy(queue = listOf(second, first, third))
        session.state.value = edited
        response.complete(VideoPage(listOf(first, first)))
        yield()
        assertEquals(1, reads)
        assertEquals(
            edited.copy(queue = edited.queue + listOf(first, first), queueLoad = null),
            session.state.value,
        )
    }

    @Test
    fun ordinaryErrorsAndRateLimitsWaitForExplicitRetry() = runBlocking {
        for ((failure, status) in
            listOf(
                IOException() to QueueLoad.Failed,
                RateLimitedException() to QueueLoad.Limited,
            )) {
            val session = Session(this, playing)
            var reads = 0
            session.loader.reset {
                if (++reads == 1) throw failure
                VideoPage(listOf(second))
            }
            session.loader.load()
            yield()
            assertEquals(playing.copy(queueLoad = status), session.state.value)
            assertFalse(session.state.value.keepForNext)
            session.loader.load()
            yield()
            assertEquals(1, reads)
            session.loader.load(manual = true)
            yield()
            assertEquals(playing.copy(queue = listOf(second)), session.state.value)
        }
    }

    @Test
    fun stoppingOrReplacingThePlaylistDiscardsEvenALateNonCancellableReply() = runBlocking {
        val session = Session(this, playing)
        val response = CompletableDeferred<VideoPage>()
        session.loader.reset { nonCancellable { response.await() } }
        session.loader.load()
        yield()
        assertTrue(session.state.value.keepForNext)
        session.loader.reset()
        session.state.value = NowPlaying()
        response.complete(VideoPage(listOf(third)))
        coroutineContext.job.children.toList().joinAll()
        assertEquals(NowPlaying(), session.state.value)
    }

    @Test
    fun aLatePageKeepsCastWaitingButCannotResumeAPausedPlayerOrACastReturn() {
        val waiting =
            playing.copy(phase = Phase.Ended, playing = false, queueLoad = QueueLoad.Loading)
        assertTrue(waiting.keepForNext)
        assertFalse(waiting.canAdvanceAfterEnd)
        val loaded = waiting.copy(queue = listOf(second), queueLoad = null)
        assertTrue(loaded.canAdvanceAfterEnd)
        assertFalse(loaded.copy(phase = Phase.Paused).canAdvanceAfterEnd)
        assertFalse(loaded.copy(wantsPlayback = false).canAdvanceAfterEnd)
    }

    @Test
    fun leavingAPlaylistCancelsItsRequestButReturningDoesNotBypassARateLimit() = runBlocking {
        val session = Session(this, playing)
        var attempts = 0
        session.loader.reset {
            attempts++
            if (attempts == 1) awaitCancellation()
            throw RateLimitedException()
        }
        val original = session.loader.cursor
        session.loader.load()
        yield()
        assertEquals(QueueLoad.Loading, session.loader.status)
        session.loader.reset()
        session.loader.restore(original)
        assertEquals(QueueLoad.More, session.loader.status)
        session.loader.load()
        yield()
        assertEquals(QueueLoad.Limited, session.loader.status)
        session.loader.reset()
        session.loader.restore(original)
        session.loader.load()
        yield()
        assertEquals(2, attempts)
        assertEquals(QueueLoad.Limited, session.loader.status)
    }
}
