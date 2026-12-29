@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import androidx.media3.exoplayer.util.ReleasableExecutor
import de.ytab.core.Video
import de.ytab.youtube.Streams
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LivePlaylistRefreshTest {
    @Test
    fun onlyAHiddenPausedLivePlaylistWithoutDvrMayWait() {
        val video = Video("abcdefghijk", "Live")
        val live = Streams(video, emptyList(), emptyList(), emptyList(), "hls", null, emptyList(), live = true)
        val paused = NowPlaying(video, Phase.Paused, streams = live)
        assertTrue(paused.deferLiveUpdates(visible = false))
        assertFalse(paused.deferLiveUpdates(visible = true))
        for (active in listOf(
            paused.copy(playing = true),
            paused.copy(wantsPlayback = true, audioOnly = true),
            paused.copy(phase = Phase.Buffering),
            paused.copy(phase = Phase.Preparing),
            paused.copy(dvr = true),
            paused.copy(streams = live.copy(live = false)),
            paused.copy(local = LocalMedia.Audio),
        )) assertFalse(active.deferLiveUpdates(visible = false))
    }

    @Test
    fun deferredTasksResumeOnceAndReleaseDoesNotAffectOtherPlaylists() {
        val work = LivePlaylistRefresh()
        val events = mutableListOf<String>()
        fun worker(name: String) = work.wrap(object : ReleasableExecutor {
            override fun execute(command: Runnable) = command.run()
            override fun release() { events += name }
        })
        val first = worker("released")
        val second = worker("closed")
        first.execute { events += "initial" }
        work.defer(true)
        first.execute { events += "cancelled task cleanup" }
        second.execute { events += "refresh" }
        assertEquals(listOf("initial"), events)
        first.release()
        assertEquals(listOf("initial", "cancelled task cleanup", "released"), events)
        work.defer(false)
        work.defer(false)
        second.execute { events += "following" }
        second.release()
        assertEquals(listOf("initial", "cancelled task cleanup", "released", "refresh", "following", "closed"), events)
    }
}
