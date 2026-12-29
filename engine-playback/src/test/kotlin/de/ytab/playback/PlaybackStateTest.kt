package de.ytab.playback

import de.ytab.core.Options
import de.ytab.core.Video
import de.ytab.youtube.Streams
import de.ytab.youtube.Track
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PlaybackStateTest {
    private val video = Video("abcdefghijk", "Clip")
    private val audio = Track("", "audio/mp4", "", 0, 0, 0, "de", true, 140, 0, "", "")
    private val picture = Track("", "video/mp4", "", 0, 720, 30, null, false, 136, 0, "", "")
    private val streams =
        Streams(video, listOf(audio), listOf(picture), emptyList(), null, null, emptyList())

    @Test
    fun hiddenVideoCanDropItsSeparatePictureWhileKeepingTheVideoAudioPolicy() {
        val item = NowPlaying(video, Phase.Playing, streams, audio, picture)
        val skip = Options(skipSilence = true)
        assertTrue(item.disableVideo(visible = false, preferDash = true))
        assertFalse(item.skipSilence(skip))
        assertFalse(item.allowAudioOffload(Options()))
        assertFalse(item.disableVideo(visible = true, preferDash = true))

        val retained = item.copy(audioOnly = true)
        assertTrue(retained.separateTracks)
        assertTrue(retained.disableVideo(visible = true, preferDash = true))
        assertFalse(retained.allowAudioOffload(Options()))

        val explicit = item.copy(audioOnly = true, picture = null)
        assertTrue(explicit.disableVideo(visible = true, preferDash = true))
        assertTrue(explicit.skipSilence(skip))
        assertTrue(explicit.allowAudioOffload(Options()))
    }

    @Test
    fun earlyBackgroundRequestCanLeaveAnUnpreparedPictureBehind() {
        val background =
            NowPlaying(video, Phase.Buffering, streams, audio, picture, audioOnly = true)
        assertFalse(background.keepSourceForMode(audioSelected = false))
        assertTrue(background.keepSourceForMode(audioSelected = true))
        assertTrue(background.copy(audioOnly = false).keepSourceForMode(audioSelected = true))
        assertFalse(background.copy(picture = null).keepSourceForMode(audioSelected = true))
        val live = background.copy(streams = streams.copy(live = true), picture = null)
        assertTrue(live.keepSourceForMode(audioSelected = false))
    }

    @Test
    fun hiddenVideoKeepsMuxedStreamsAndFollowsTheActiveLiveProtocol() {
        val muxed = Track("", "video/mp4", "", 0, 360, 30, null, false, 18, 0, "", "")
        val media = Streams(video, emptyList(), emptyList(), listOf(muxed), null, null, emptyList())
        val file = NowPlaying(video, local = LocalMedia.Video)
        val online = NowPlaying(video, streams = media)
        assertFalse(file.disableVideo(visible = false, preferDash = true))
        assertFalse(online.disableVideo(visible = false, preferDash = true))
        val live = media.copy(muxed = emptyList(), dash = "dash", hls = "hls", live = true)
        val broadcast = online.copy(streams = live)
        assertTrue(broadcast.disableVideo(visible = false, preferDash = true))
        assertFalse(broadcast.disableVideo(visible = false, preferDash = false))
        assertFalse(broadcast.disableVideo(visible = true, preferDash = true))
    }

    @Test
    fun automaticAdjustmentLeavesCompletedBuffersAndRetainedAudioAlone() {
        val playing =
            NowPlaying(
                video,
                Phase.Playing,
                streams,
                audio,
                picture,
                position = 16_000,
                buffered = 17_000,
                duration = 20_000,
                renderedFrame = true,
            )
        assertSame(picture, playing.adaptivePicture)
        assertSame(picture, playing.copy(duration = 0).adaptivePicture)
        assertNull(playing.copy(buffered = 20_000).adaptivePicture)
        assertNull(playing.copy(buffered = 20_001).adaptivePicture)
        assertNull(playing.copy(audioOnly = true).adaptivePicture)
        assertNull(playing.copy(renderedFrame = false).adaptivePicture)
        assertNull(playing.copy(streams = streams.copy(live = true)).adaptivePicture)
    }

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
        val preparing = current.copy(phase = Phase.Preparing)
        assertSame(live, preparing.copy(streams = live).castSource)
        assertNull(preparing.copy(streams = broadcast).castSource)
        assertNull(preparing.castSource)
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
