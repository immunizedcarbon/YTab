package de.ytab.youtube

import de.ytab.core.Video
import org.json.JSONArray
import org.json.JSONObject

/**
 * Unlike search results, a playlist is an ordered list of occurrences. Only read its own contents,
 * never recommendations from a neighboring shelf or a nested autoplay panel.
 */
internal fun playlistPage(response: JSONObject): VideoPage {
    val videos = mutableListOf<Video>()
    val stats = mutableMapOf<String, VideoStats>()
    var next: PageToken? = null

    fun read(items: JSONArray?) {
        for (i in 0 until (items?.length() ?: 0)) {
            val row = items?.optJSONObject(i) ?: continue
            if (row.has("continuationItemRenderer") || row.has("continuationItemViewModel")) {
                val value = checkNotNull(row.continuation())
                next = PageToken("browse", value, null, playlist = true)
                continue
            }
            val content = row.path("richItemRenderer", "content") ?: row
            val entry = content.path("playlistVideoRenderer")
            if (entry?.optBoolean("isPlayable", true) == false) continue
            val item =
                if (entry != null) renderer(entry, null)
                else lockup(content.path("lockupViewModel"), null)
            if (item != null) {
                videos += item.first
                stats[item.first.id] = item.second
            }
        }
    }

    fun findList(node: Any?, depth: Int) {
        if (depth > 32) return
        when (node) {
            is JSONArray -> for (i in 0 until node.length()) findList(node.opt(i), depth + 1)
            is JSONObject ->
                for (key in node.keys()) {
                    when (key) {
                        "playlistVideoListRenderer",
                        "playlistVideoListContinuation",
                        "richGridRenderer" -> read(node.path(key)?.optJSONArray("contents"))
                        "itemSectionRenderer" -> {
                            val items = node.path(key)?.optJSONArray("contents")
                            if (items.anyObject { it.has("playlistVideoListRenderer") })
                                findList(items, depth + 1)
                            else read(items)
                        }
                        "secondaryContents",
                        "shelfRenderer" -> Unit
                        "appendContinuationItemsAction" ->
                            read(node.path(key)?.optJSONArray("continuationItems"))
                        else -> findList(node.opt(key), depth + 1)
                    }
                }
        }
    }
    for (field in
        listOf(
            "contents",
            "onResponseReceivedActions",
            "onResponseReceivedCommands",
            "continuationContents",
        )) findList(response.opt(field), 0)
    val title = response.path("metadata", "playlistMetadataRenderer").str("title")
    return VideoPage(videos, next, stats, playlistTitle = title)
}

/** A single reader advances only after a valid response. A retry uses the same continuation. */
class PlaylistPages
internal constructor(
    first: PageToken,
    private val fetch: suspend (PageToken) -> VideoPage,
) {
    private val seen = hashSetOf<String>()
    private var cursor: PageToken? = first

    suspend fun next(): VideoPage {
        val token = checkNotNull(cursor)
        check(token.playlist)
        val page = fetch(token)
        check(page.videos.isNotEmpty())
        page.next?.let {
            // Page 100 must be final. Keep its cursor available if the response is invalid.
            check(
                seen.size + 1 < 100 && it.playlist && it.value != token.value && it.value !in seen
            )
        }
        seen += token.value
        cursor = page.next
        return page
    }
}

/** A local copy must never present a partial playlist as complete. */
internal suspend fun collectPlaylist(
    first: PageToken,
    fetch: suspend (PageToken) -> VideoPage,
): VideoPage {
    val pages = PlaylistPages(first, fetch)
    val videos = mutableListOf<Video>()
    val stats = mutableMapOf<String, VideoStats>()
    do {
        val page = pages.next()
        videos += page.videos
        stats += page.stats
    } while (page.next != null)
    return VideoPage(videos, stats = stats)
}
