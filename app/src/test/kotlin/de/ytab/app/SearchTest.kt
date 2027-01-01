package de.ytab.app

import de.ytab.core.Video
import de.ytab.youtube.VideoPage
import de.ytab.youtube.VideoStats
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SearchTest {
    @Test
    fun onlyNewOrdinaryTextIsSentWhileTyping() {
        val page = Screen(Route(Page.SEARCH, "confirmed"))
        page.restoredDraft = "draft"
        assertFalse(page.canPreview("confirmed", true))
        assertFalse(page.canPreview("draft", true))
        assertFalse(page.canPreview("change", false))
        for (text in listOf("", "a", "x".repeat(257), "a\nb", "https://example.org",
            "watch youtu.be/example", "m.youtube.com/watch", "www.", "user@example.org",
            "content://local/file", "file:/local", "192.0.2.1:8080/path", "[2001:db8::1]/path")) {
            assertFalse(page.canPreview(text, true))
        }
        assertTrue(page.canPreview("天気", true))
        assertTrue(page.canPreview("Köln heute", true))
    }

    @Test
    fun recognizesLocalAndInternationalLinksWithoutBlockingOrdinaryPunctuation() {
        val page = Screen(Route(Page.SEARCH))
        for (text in listOf(
            "test //intranet/path", "localhost:8080", "intranet:8080/path",
            "例子.测试/path", "пример.рф",
        )) {
            assertTrue(looksLikeLink(text))
            assertFalse(page.canPreview(text, true))
        }
        for (text in listOf("10:30 Uhr", "Kapitel:2", "Version 2.0", "AC/DC", "Pop // Jazz")) {
            assertTrue(page.canPreview(text, true))
        }
    }

    @Test
    fun retypingAFormerQueryGoesThroughDebounceAgain() {
        val page = Screen(Route(Page.SEARCH, "cat"))
        page.editDraft("cats")
        assertTrue(page.canPreview("cat", true))
        assertEquals("", page.route.key)
        page.restoredDraft = "draft"
        page.editDraft("draft")
        assertFalse(page.canPreview("draft", true))
        page.editDraft("change")
        assertTrue(page.canPreview("draft", true))
    }

    @Test
    fun matchingHistoryComesFirstAndCompletionsAreDistinct() {
        val recent = listOf("all jazz", "Jazz trio", "JAZZ", "blues")
        val online = listOf("jazz trio", "jazz piano", "Jazz Piano", "jazz mix", "a", "b")
        assertEquals(recent, suggestions("", recent, online).map { it.term })
        val result = suggestions("jazz", recent, online)
        assertEquals(listOf("Jazz trio", "all jazz", "jazz piano", "jazz mix", "a"), result.map { it.term })
        assertEquals(listOf(true, true, false, false, false), result.map { it.recent })
        assertEquals(emptyList<Suggestion>(), suggestions("rock", recent, emptyList()))
    }

    @Test
    fun submittingTheCurrentPreviewReusesTheRequestAndRetriesFailure() {
        val page = Screen(Route(Page.SEARCH))
        assertTrue(page.needsSearch("piano"))
        page.searchTerm = "piano"
        page.remote = Results(loading = true)
        assertFalse(page.needsSearch("piano"))
        page.remote = Results()
        assertFalse(page.needsSearch("piano"))
        assertTrue(page.needsSearch("piano live"))
        page.remote = Results(failed = true)
        assertTrue(page.needsSearch("piano"))
    }

    @Test
    fun sortingIncludesLaterPagesPreservesTiesAndKeepsUnknownValuesLast() {
        val a = Video("a", "A", durationMs = 30)
        val b = Video("b", "B")
        val c = Video("c", "C", durationMs = 10)
        val d = Video("d", "D", durationMs = 30)
        val first = Results(listOf(a, b), stats = mapOf("a" to VideoStats("", "vor 2 Tagen")))
        val next = VideoPage(listOf(b, c, d), stats = mapOf(
            "c" to VideoStats("", "1 hour ago"),
            "d" to VideoStats("", "il y a 2 jours"),
        ))
        val all = first.extend(next)
        assertEquals(listOf(c, a, d, b), all.orderedVideos(SearchOrder.NEWEST))
        assertEquals(listOf(a, d, c, b), all.orderedVideos(SearchOrder.LONGEST))
        assertEquals(listOf(c, a, d, b), all.orderedVideos(SearchOrder.SHORTEST))
        assertEquals(listOf(a, b, c, d), all.orderedVideos(SearchOrder.RELEVANCE))
    }
}
