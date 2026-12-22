package de.ytab.youtube

import de.ytab.core.Video
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PlaylistTest {
    private val video = Video("abcdefghijk", "Song")
    private val item =
        json(
            "playlistVideoRenderer" to
                json("videoId" to video.id, "title" to json("simpleText" to video.title))
        )
    private val other =
        json(
            "lockupViewModel" to
                json(
                    "contentType" to "LOCKUP_CONTENT_TYPE_VIDEO",
                    "contentId" to "zyxwvutsrqp",
                    "metadata" to
                        json(
                            "lockupMetadataViewModel" to json("title" to json("content" to "Other"))
                        ),
                )
        )
    private val next =
        json(
            "continuationItemRenderer" to
                json(
                    "continuationEndpoint" to json("continuationCommand" to json("token" to "next"))
                )
        )

    @Test
    fun keepsOccurrencesAndOmitsUnplayableItemsAndRecommendations() {
        val privateItem =
            json(
                "playlistVideoRenderer" to
                    json(
                        "videoId" to "aaaaaaaaaaa",
                        "title" to json("simpleText" to "Private"),
                        "isPlayable" to false,
                    )
            )
        val entries = JSONArray(listOf(item, privateItem, item, next))
        val page =
            playlistPage(
                json(
                    "contents" to
                        JSONArray(
                            listOf(
                                other,
                                json("playlistVideoListRenderer" to json("contents" to entries)),
                            )
                        )
                )
            )
        assertEquals(listOf(video.id, video.id), page.videos.map { it.id })
        assertEquals("next", page.next?.value)
        val more =
            playlistPage(
                json(
                    "onResponseReceivedActions" to
                        JSONArray(
                            listOf(
                                json(
                                    "appendContinuationItemsAction" to
                                        json("continuationItems" to JSONArray(listOf(other, other)))
                                )
                            )
                        )
                )
            )
        assertEquals(listOf("Other", "Other"), more.videos.map { it.title })
        assertTrue(playlistPage(json("contents" to other)).videos.isEmpty())
        val cursor =
            json(
                "continuationItemViewModel" to
                    json(
                        "continuationCommand" to
                            json(
                                "innertubeCommand" to
                                    json("continuationCommand" to json("token" to "modern"))
                            )
                    )
            )
        val section =
            json(
                "itemSectionRenderer" to json("contents" to JSONArray(listOf(other, other, cursor)))
            )
        val modern =
            playlistPage(
                json("contents" to json("main" to section, "secondaryContents" to section))
            )
        assertEquals(2, modern.videos.size)
        assertTrue(modern.next?.playlist == true)
        assertEquals("modern", modern.next?.value)
    }

    @Test
    fun multiPageCopyRetainsDuplicatesAndRejectsBrokenContinuations() {
        val first = PageToken("browse", "one", null, playlist = true)
        val second = PageToken("browse", "two", null, playlist = true)
        val entries = runBlocking {
            collectPlaylist(first) {
                VideoPage(listOf(video), if (it === first) second else null)
            }
        }
        assertEquals(listOf(video, video), entries.videos)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { collectPlaylist(first) { VideoPage(listOf(video), first) } }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { collectPlaylist(first) { VideoPage(emptyList(), second) } }
        }
    }

    @Test
    fun lastPageFailureAllowsPlaybackRetryButNeverProducesAPartialCopy() {
        val tokens = List(4) { PageToken("browse", "page-$it", null, playlist = true) }
        val calls = mutableListOf<Int>()
        var offline = true
        val fetch: suspend (PageToken) -> VideoPage = { token ->
            val index = tokens.indexOf(token)
            calls += index
            if (offline && index == tokens.lastIndex) throw IOException()
            VideoPage(listOf(video), tokens.getOrNull(index + 1))
        }
        val pages = PlaylistPages(tokens.first(), fetch)
        val playable = mutableListOf(video)
        assertThrows(IOException::class.java) {
            runBlocking { repeat(4) { playable += pages.next().videos } }
        }
        assertEquals(List(4) { video }, playable)
        assertThrows(IOException::class.java) {
            runBlocking { collectPlaylist(tokens.first(), fetch) }
        }
        assertEquals(listOf(0, 1, 2, 3, 0, 1, 2, 3), calls)
        offline = false
        val final = runBlocking { pages.next() }
        assertNull(final.next)
        assertEquals(List(5) { video }, playable + final.videos)
        assertEquals(9, calls.size)
        assertEquals(3, calls.last())
    }

    @Test
    fun rejectsLongerLoopsAndBoundsTheNumberOfFetches() {
        fun token(id: Int) = PageToken("browse", "page-$id", null, playlist = true)
        var count = 0
        val cycle = PlaylistPages(token(0)) { VideoPage(listOf(video), token(++count % 3)) }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { repeat(3) { cycle.next() } }
        }
        count = 0
        assertThrows(IllegalStateException::class.java) {
            runBlocking { collectPlaylist(token(0)) { VideoPage(listOf(video), token(++count)) } }
        }
        assertEquals(100, count)
        val tokens = List(101, ::token)
        var index = 0
        val pages =
            PlaylistPages(tokens.first()) {
                if (index == 100) {
                    assertSame(tokens[99], it)
                    VideoPage(listOf(video))
                } else VideoPage(listOf(video), tokens[++index])
            }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { repeat(100) { pages.next() } }
        }
        assertNull(runBlocking { pages.next() }.next)
    }
}
