package de.ytab.app

import de.ytab.core.Video
import de.ytab.playback.LocalMedia
import de.ytab.playback.NowPlaying
import de.ytab.playback.Phase
import de.ytab.youtube.VideoDetails
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class VideoPreviewTest {
    private val first = Video("a".repeat(11), "First")
    private val second = Video("b".repeat(11), "Second", durationMs = 80_000L)
    private val listening = NowPlaying(
        video = first,
        audioOnly = true,
        phase = Phase.Playing,
        wantsPlayback = true,
        playing = true,
        position = 24_000L,
        queue = listOf(second),
    )

    @Test
    fun browsingNeverOpensAnotherSourceDuringLocalAudio() {
        for (phase in listOf(Phase.Resolving, Phase.Buffering, Phase.Playing, Phase.Paused,
            Phase.WaitingForNetwork, Phase.Recovering(de.ytab.playback.ErrorKind.Network, 1))) {
            for (file in listOf(null, LocalMedia.Audio, LocalMedia.Video)) {
                val active = listening.copy(phase = phase, local = file)
                assertEquals(VideoSelection.Inspect, active.selectVideo(second, null, false, false))
                assertEquals(VideoSelection.Open, active.selectVideo(second, null, true, false))
            }
        }
    }

    @Test
    fun openingThePlayingTitleKeepsItsPositionAndQueue() {
        assertEquals(VideoSelection.ShowCurrent, listening.selectVideo(first, null, false, false))
        assertEquals(VideoSelection.ShowCurrent, listening.selectVideo(first, null, true, false))
        // An online page for an offline copy is a distinct source, even with the same ID.
        val offline = listening.copy(local = LocalMedia.Audio)
        assertEquals(VideoSelection.Inspect, offline.selectVideo(first, null, false, false))
        assertEquals(VideoSelection.Inspect, listening.selectVideo(first, 9_000, false, false))
    }

    @Test
    fun explicitBackgroundAndOrdinaryVideoKeepTheirOwnBehavior() {
        assertEquals(VideoSelection.Open, NowPlaying().selectVideo(second, null, false, false))
        val watching = listening.copy(audioOnly = false)
        assertEquals(VideoSelection.Open, watching.selectVideo(second, null, false, false))
        assertEquals(VideoSelection.Open, listening.selectVideo(second, null, false, true))
        assertEquals(VideoSelection.Open, listening.selectVideo(second, null, true, false))
    }

    @Test
    fun previewKeepsThePlayingPageAndOnlyTheCurrentSelection() {
        val pages = WatchPages()
        val active = pages.select(first.id, first.id)
        val details = VideoDetails("First", "", "", "", "", "", "", "", "", emptyList(), emptyList())
        active.details = details
        val preview = pages.select(second.id, first.id)
        assertNull(preview.details)
        assertSame(details, pages[first.id]?.details)
        pages.retain(first.id, null)
        assertNull(pages[second.id])
        assertSame(details, pages.select(first.id, first.id).details)

        val next = pages.select(second.id, first.id)
        next.details = details.copy(title = "Second")
        pages.retain(second.id, null)
        assertNull(pages[first.id])
        assertSame(next, pages.select(second.id, second.id))
        pages.retain(null, null)
        assertNull(pages.current)
        assertNull(pages[second.id])
    }

    @Test
    fun queueAdvanceCannotOverwriteAnInspectedPageOrReviveExpiredDetails() {
        val pages = WatchPages()
        val old = pages.select(first.id, first.id)
        val preview = pages.select(second.id, first.id)
        pages.retain("c".repeat(11), second.id)
        old.details = VideoDetails("Late", "", "", "", "", "", "", "", "", emptyList(), emptyList())
        assertNull(pages[first.id])
        assertSame(preview, pages.current)
        assertNull(pages.select(second.id, null).details)
    }

    @Test
    fun theDisplayedPageCannotInheritThePlayersSourceOrPlayhead() {
        val page = VideoPreview(second, 9_000, true).page
        assertEquals(second, page.video)
        assertEquals(9_000L, page.position)
        assertTrue(page.portrait && page.showCover && page.queue.isEmpty())
        assertNull(page.castSource)
        assertFalse(page.playing || page.wantsPlayback || page.phase.allowsSeeking)
        assertEquals(0L, VideoPreview(second, null, false).page.position)
    }

    @Test
    fun onlyAMissingOnlineCoverCanTryTheOtherSize() {
        val id = "abcdefghijk"
        val high = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        val medium = "https://i.ytimg.com/vi/$id/mqdefault.jpg"
        assertEquals(medium, missingCover(id, high, 404))
        assertEquals(high, missingCover(id, medium, 410))
        for (code in listOf(null, 401, 403, 429, 503)) assertNull(missingCover(id, high, code))
        assertNull(missingCover("invalid", high, 404))
    }
}
