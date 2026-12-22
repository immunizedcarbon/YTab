package de.ytab.playback

import de.ytab.core.Video
import de.ytab.youtube.Streams
import de.ytab.youtube.Track
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PlaybackStateTest {
    @Test
    fun automaticSelectionSamplesDeviceOnceEvenWhenSkippingSeveralQualities() {
        val levels =
            listOf(2160, 1440, 1080, 720, 480).map { height ->
                Track("", "video/mp4", "", 0, height, 30, null, false, 1, 0, "", "")
            }
        var probes = 0
        val selected =
            levels.initialPicture(0) {
                probes++
                false
            }
        assertEquals(720, selected?.height)
        assertEquals(1, probes)
        assertEquals(1080, levels.initialPicture(0) { true }?.height)
        assertEquals(1440, levels.initialPicture(1440) { error("manual selection") }?.height)
        assertEquals(480, levels.initialPicture(240) { error("below lowest level") }?.height)
        assertNull(emptyList<Track>().initialPicture(0) { error("no video tracks") })
    }

    @Test
    fun selectionCannotReopenAnExpiredOrFailedSource() {
        val video = Video("abcdefghijk", "Example")
        val streams = Streams(video, emptyList(), emptyList(), emptyList(), null, null, emptyList())
        val current = NowPlaying(video, streams = streams)
        for (phase in
            listOf(
                Phase.Resolving,
                Phase.WaitingForNetwork,
                Phase.Recovering(ErrorKind.Expired, 1),
                Phase.Failed(ErrorKind.RateLimit),
                Phase.Ended,
            )) assertFalse(current.copy(phase = phase).canReopenSource)
        assertTrue(current.copy(phase = Phase.Playing).canReopenSource)
        assertTrue(current.copy(phase = Phase.Paused).canReopenSource)
        assertFalse(current.copy(phase = Phase.Playing, streams = null).canReopenSource)
    }

    @Test
    fun castRequiresTheCurrentOnlineVideoAndALiveManifestForBroadcasts() {
        val video = Video("abcdefghijk", "Clip")
        val media = Streams(video, emptyList(), emptyList(), emptyList(), null, null, emptyList())
        val current = NowPlaying(video, Phase.Paused, streams = media)
        assertSame(media, current.castSource)
        assertNull(current.copy(video = Video("bcdefghijkl", "Other")).castSource)
        assertNull(current.copy(local = LocalMedia.Video).castSource)
        assertNull(current.copy(phase = Phase.Resolving).castSource)
        val broadcast = media.copy(live = true)
        assertNull(current.copy(streams = broadcast).castSource)
        val live = broadcast.copy(hls = "https://example.org/live.m3u8")
        assertSame(live, current.copy(streams = live).castSource)
    }

    @Test
    fun identicalReceiverNotificationsReuseStateAndPausingPreservesStart() {
        val paused = NowPlaying().withRemoteProgress(false, 500L)
        assertFalse(paused.started)
        assertFalse(paused.playing)
        assertSame(paused, paused.withRemoteProgress(false, 500L))
        val active = paused.withRemoteProgress(true, 550L)
        assertTrue(active.started)
        assertTrue(active.playing)
        assertTrue(active.wantsPlayback)
        assertEquals(Phase.Playing, active.phase)
        assertSame(active, active.withRemoteProgress(true, 550L))
        val stopped = active.withRemoteProgress(false, 640L)
        assertTrue(stopped.started)
        assertFalse(stopped.wantsPlayback)
        assertFalse(stopped.playing)
        assertEquals(Phase.Paused, stopped.phase)
        assertEquals(640L, stopped.position)
    }
}
