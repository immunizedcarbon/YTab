package de.ytab.core

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LibraryTest {
    @Test
    fun invisibleNamesCannotHideActions() {
        for (name in listOf("", "   ", "\u200B\u00A0", "\u2800", "a\u0000", "x".repeat(4097))) {
            assertFalse(name.hasVisibleName())
        }
        assertTrue("🎻".hasVisibleName())
        assertTrue("Дорога".hasVisibleName())
    }

    @Test
    fun groupNameMayChangeCaseButNeverOverwriteAnotherGroup() {
        val names = sequenceOf("Medien", "Подкасти")
        assertFalse(names.conflictsWithGroup("Medien", "MEDIEN"))
        assertTrue(names.conflictsWithGroup(null, "medien"))
        assertTrue(names.conflictsWithGroup("Medien", "ПОДКАСТИ"))
        assertFalse(names.conflictsWithGroup("Medien", "Musik"))
    }

    private val a = Resume(1, 150)
    private val b = Resume(2, 15)
    private val c = Resume(2, 75)

    @Test
    fun mergeOrderIsIrrelevant() {
        assertEquals(a join b, b join a)
        assertEquals(b join c, c join b)
    }

    @Test
    fun mergingBatchesIsAssociative() {
        assertEquals((a join b) join c, a join (b join c))
    }

    @Test
    fun reimportIsIdempotent() {
        val all = a join b join c
        assertEquals(all, all join all)
        assertEquals(all, all join b)
    }

    @Test
    fun laterSeekCanMoveBackwards() {
        assertEquals(15L, (a join b).position)
        assertEquals(75L, (b join c).position)
    }

    @Test
    fun thumbnailUsesPlayerDurationForRssAndBoundsImportedPositions() {
        assertEquals(.25f, WatchPosition("a", 5000, 20000).fraction(0), .0001f)
        assertEquals(.5f, WatchPosition("a", 5000, 0).fraction(10000), .0001f)
        assertEquals(1f, WatchPosition("a", 50000, 20000).fraction(0), .0001f)
        assertEquals(0f, WatchPosition("a", 100, 0).fraction(0), .0001f)
        assertEquals(0f, WatchPosition("a", -1, 20000).fraction(0), .0001f)
    }

    @Test
    fun movingOneOccurrencePreservesTheOtherCopiesAndSparseOrdinals() {
        val ids = listOf("a", "b", "a", "c", "a")
        val rows = ids.mapIndexed { i, id -> Entry("local", 2 * i + 1, id) }
        for ((source, row) in rows.withIndex()) {
            for (target in rows.indices) {
                val changed = movedEntries(rows, row.ordinal, row.videoId, target)
                val expected = ids.toMutableList()
                expected.add(target, expected.removeAt(source))
                val updates = changed.associateBy { it.ordinal }
                assertEquals(
                    rows.mapIndexed { i, slot -> slot.copy(videoId = expected[i]) },
                    rows.map { updates[it.ordinal] ?: it },
                )
            }
        }
    }

    @Test
    fun invalidTargetOrStaleSelectionDoesNotMoveAnotherVideo() {
        val rows = listOf(Entry("list", 1, "a"), Entry("list", 3, "b"))
        assertTrue(movedEntries(rows, 1, "b", 1).isEmpty())
        assertTrue(movedEntries(rows, 0, "a", 1).isEmpty())
        assertTrue(movedEntries(rows, 1, "a", -1).isEmpty())
        assertTrue(movedEntries(rows, 1, "a", 2).isEmpty())
    }

    @Test
    fun partialMetadataRetainsKnownDetailsAndFillsBlankFields() {
        val item = Video("abcdefghijk", "Title", durationMs = 12_345)
        val detail = Video(item.id, "Old", "Channel", thumbnail = "image", publishedMs = 18)
        assertEquals(
            detail.copy(title = "Title", durationMs = 12_345),
            item.withMissingDetailsFrom(detail),
        )
    }

    @Test
    fun avatarUpdatesAndArchiveImagesAcceptOnlyTrustedHttpsUrls() {
        val valid = "https://yt3.ggpht.com/picture=s240"
        assertEquals(valid, valid.safeImageUrl())
        for (invalid in
            listOf(
                "http://yt3.ggpht.com/image",
                "https://yt3.ggpht.com:8080/image",
                "https://example.org@yt3.ggpht.com/image",
                "https://yt3.ggpht.com.example.org/image",
                "https://example.org\\@yt3.ggpht.com/image",
                "file:///image",
                valid + "a".repeat(4096),
                "",
            )) assertEquals("", invalid.safeImageUrl())
    }
}
