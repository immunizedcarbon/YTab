package de.ytab.playback

import de.ytab.core.AudioPreload
import de.ytab.core.Video
import de.ytab.youtube.Streams
import de.ytab.youtube.Track
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PlaybackPreloadTest {
    private val video = Video("abcdefghijk", "Clip")
    private val next = Video("0123456789a", "Second")
    private val audio = Track("", "audio/mp4", "", 128000, 0, 0, null, true, 140, 400000, "a", "")
    private val streams =
        Streams(video, listOf(audio), emptyList(), emptyList(), null, null, emptyList())
    private val current =
        NowPlaying(
            video,
            Phase.Playing,
            streams,
            audio,
            queue = listOf(next),
            playing = true,
            wantsPlayback = true,
        )

    @Test
    fun fullTrackNeedsAudioModeAndMeteredAccessNeedsExplicitPermission() {
        val background = current.copy(audioOnly = true)
        val full = Preload.Full(audio)
        for (access in PreloadAccess.entries) {
            assertNull(background.preloadPlan(false, AudioPreload.Off, access))
            assertEquals(
                full.takeIf { access == PreloadAccess.Unmetered },
                background.preloadPlan(false, AudioPreload.Unmetered, access),
            )
            assertEquals(
                full.takeUnless { access == PreloadAccess.Blocked },
                background.preloadPlan(false, AudioPreload.AllNetworks, access),
            )
            assertNull(current.preloadPlan(false, AudioPreload.AllNetworks, access))
        }
    }

    @Test
    fun queuePrefixNeedsVisiblePlaybackAndUnmeteredAccess() {
        fun plan(item: NowPlaying) =
            item.preloadPlan(true, AudioPreload.Unmetered, PreloadAccess.Unmetered)
        assertEquals(Preload.Next(next.id), plan(current))
        assertNull(current.preloadPlan(true, AudioPreload.AllNetworks, PreloadAccess.Metered))
        assertNull(plan(current.copy(playing = false)))
        assertNull(plan(current.copy(queue = emptyList())))
        assertNull(plan(current.copy(queue = listOf(video))))
        assertEquals(56192L, audio.prefixBytes())
        assertEquals(131072L, audio.copy(bitrate = Int.MAX_VALUE).prefixBytes())
        assertEquals(32768L, audio.copy(bitrate = 0).prefixBytes())
        assertEquals(10L, audio.copy(length = 10).prefixBytes())
        assertEquals(0L, audio.copy(length = -1).prefixBytes())
    }

    @Test
    fun offlineLivePausedAndExpiredSourcesNeverStartAReader() {
        fun plan(item: NowPlaying) =
            item.preloadPlan(true, AudioPreload.AllNetworks, PreloadAccess.Unmetered)
        for (item in listOf(current, current.copy(audioOnly = true))) {
            assertNull(plan(item.copy(local = LocalMedia.Video)))
            assertNull(plan(item.copy(streams = streams.copy(live = true))))
            assertNull(plan(item.copy(wantsPlayback = false)))
            assertNull(plan(item.copy(phase = Phase.Ended)))
            assertNull(plan(item.copy(phase = Phase.WaitingForNetwork)))
        }
        val background = current.copy(audioOnly = true)
        assertNull(plan(background.copy(filled = true)))
        assertNull(plan(background.copy(audio = audio.copy(length = 0))))
        assertNull(plan(background.copy(audio = audio.copy(length = MEDIA_CACHE_BYTES + 1))))
    }

    @Test
    fun obsoleteCompletionCannotMarkAnotherTrackAsCached() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var attempts = 0
        val completed = mutableListOf<Track>()
        val preloader =
            PlaybackPreload(
                this,
                { error("Full tracks never resolve the queue") },
                { track, bytes ->
                    attempts++
                    assertEquals(track.length, bytes)
                    entered.complete(Unit)
                    nonCancellable { finish.await() }
                    true
                },
                { completed.add(it) },
            )
        preloader.update(Preload.Full(audio))
        entered.await()
        preloader.update(Preload.Full(audio))
        yield()
        assertEquals(1, attempts)
        preloader.update(null)
        finish.complete(Unit)
        val replacement = audio.copy(cacheKey = "b")
        preloader.update(Preload.Full(replacement))
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf(replacement), completed)
        assertEquals(2, attempts)
    }
}
