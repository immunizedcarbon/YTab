package de.ytab.playback

import de.ytab.core.Video
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class VideoTrailTest {
    private val a = Video("aaaaaaaaaaa", "A")
    private val b = Video("bbbbbbbbbbb", "B")
    private val c = Video("ccccccccccc", "C")
    private val trail = VideoTrail()

    @Test
    fun backFollowsActualPlaybackAndKeepsEditsDuplicatesAndSkippedItems() {
        val first = NowPlaying(a, queue = listOf(b, c, a))
        trail.advance(first, 1)
        val edited = NowPlaying(c, queue = listOf(c, b), wantsPlayback = true)
        val target = requireNotNull(trail.previous(edited, null))
        assertEquals(a, target.video)
        assertEquals(listOf(b, c, c, b), target.queue)
        assertTrue(target.autoplay)
        assertFalse(trail.hasPrevious)
    }

    @Test
    fun returningAcrossListsRestoresTheQueueAndItsReaderWithoutAutoplay() {
        val original = NowPlaying(a, queue = listOf(b))
        val cursor = QueueLoader.Cursor({ error("No request expected") }, QueueLoad.Limited)
        trail.open(original, b, cursor)
        trail.advance(NowPlaying(b, queue = listOf(c)), 0)
        val lastPlayed = requireNotNull(trail.previous(NowPlaying(c), null))
        assertEquals(b, lastPlayed.video)
        assertFalse(lastPlayed.autoplay)
        assertNull(lastPlayed.cursor)
        val target = requireNotNull(trail.previous(NowPlaying(b, wantsPlayback = true), null))
        assertEquals(a, target.video)
        assertEquals(original.queue, target.queue)
        assertSame(cursor, target.cursor)
        assertFalse(target.autoplay)
        assertFalse(trail.hasPrevious)
    }

    @Test
    fun sameTitleInAnotherListKeepsTheOriginalTailAndCursorOnBack() {
        val original = QueueLoader.Cursor({ error("No request expected") }, QueueLoad.Limited)
        val replacement = QueueLoader.Cursor({ error("No request expected") })
        trail.advance(NowPlaying(a, queue = listOf(b, c)), 0)
        trail.open(NowPlaying(b, queue = listOf(c)), b, original)
        val other = NowPlaying(b, queue = listOf(a), wantsPlayback = true)
        val target = requireNotNull(trail.previous(other, replacement))
        assertEquals(a, target.video)
        assertEquals(listOf(b, c), target.queue)
        assertSame(original, target.cursor)
        assertFalse(target.autoplay)
        assertFalse(trail.hasPrevious)
    }

    @Test
    fun reopeningTheSameTitleAddsNoStepAndClosingForgetsTheTrail() {
        trail.open(NowPlaying(a), a.copy(title = "Updated"), null)
        assertFalse(trail.hasPrevious)
        trail.open(NowPlaying(a), b, null)
        assertTrue(trail.hasPrevious)
        trail.clear()
        assertNull(trail.previous(NowPlaying(b), null))
    }
}
