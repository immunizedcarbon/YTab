package de.ytab.youtube

import de.ytab.core.Video
import org.json.JSONObject

data class ChannelMatch(
    val id: String,
    val name: String,
    val avatar: String,
    val subtitle: String,
    val description: String,
)

data class VideoStats(
    val views: String,
    val published: String,
    val live: Boolean = false,
    val scheduledMs: Long? = null,
    val membership: Boolean = false,
) {
    /** Approximate relative age for sorting loaded search results only. */
    val publicationAgeSeconds: Long?
        get() = if (live || scheduledMs != null) null else relativeAgeSeconds(published)
}

data class VideoPage(
    val videos: List<Video>,
    val next: PageToken? = null,
    val stats: Map<String, VideoStats> = emptyMap(),
    val playlists: List<ChannelPlaylist> = emptyList(),
    val channels: List<ChannelMatch> = emptyList(),
    val playlistTitle: String = "",
    // Present only on a single channel's page with a matching owner ID.
    internal val originalChannelName: String? = null,
)

data class LiveSelection(val language: String, val country: String)

class PageToken
internal constructor(
    internal val endpoint: String,
    internal val value: String,
    internal val owner: JSONObject?,
    internal val live: LiveSelection? = null,
    internal val playlist: Boolean = false,
)

internal class Catalog(private val api: InnerTube) {
    suspend fun search(query: String, duration: SearchDuration): VideoPage {
        if (query.isBlank()) return VideoPage(emptyList())
        val body = json("query" to query.trim(), "params" to duration.params)
        return videos(api.post("search", body), "search")
    }

    suspend fun channel(id: String): VideoPage = channelInfo(id, ChannelTab.VIDEOS).page

    suspend fun channelInfo(id: String, tab: ChannelTab, source: ChannelInfo? = null): ChannelInfo {
        require(channelPattern.matches(id))
        val params = source?.takeIf { it.id == id }?.tabParams?.get(tab) ?: tab.params
        val raw = api.post("browse", json("browseId" to id, "params" to params))
        val data = channelInfo(id, raw, tab)
        if (data.id != id) throw java.io.IOException("Unexpected channel")
        if (data.name.isNotBlank() || data.tabs.isNotEmpty() || data.page.videos.isNotEmpty())
            return data
        // A missing tab is common for live-only channels. Confirm against the channel itself.
        val root = api.post("browse", json("browseId" to id), language = "en")
        if (removedChannel(root)) throw ChannelUnavailableException()
        val info = channelInfo(id, root)
        if (info.id != id || info.name.isBlank() && info.tabs.isEmpty())
            throw java.io.IOException("No channel metadata")
        return info.copy(page = VideoPage(emptyList()))
    }

    suspend fun about(channel: ChannelInfo): ChannelAbout {
        require(channelPattern.matches(channel.id))
        val token = requireNotNull(channel.aboutToken)
        val response = api.post("browse", json("continuation" to token))
        return channelAbout(channel.id, response)
    }

    suspend fun avatar(id: String): String {
        require(channelPattern.matches(id))
        val response =
            api.post(
                "browse",
                json("browseId" to id),
                fields =
                    "metadata/channelMetadataRenderer(avatar,externalId),header/pageHeaderRenderer/content/pageHeaderViewModel/image,header/c4TabbedHeaderRenderer/avatar",
            )
        val info = channelInfo(id, response)
        return info.avatar.takeIf { info.id == id }.orEmpty()
    }

    suspend fun broadcasts(id: String): VideoPage {
        require(channelPattern.matches(id))
        val response =
            api.post(
                "browse",
                json("browseId" to id, "params" to ChannelTab.LIVE.params),
                fields = SCHEDULE_FIELDS,
                language = "en-GB",
            )
        val page = videos(response, "browse")
        val selected =
            page.videos.filter { v ->
                val info = page.stats[v.id]
                info?.live == true || info?.scheduledMs != null
            }
        return VideoPage(
            selected.map { it.copy(channelId = id) },
            stats = selected.associate { it.id to page.stats.getValue(it.id) },
        )
    }

    suspend fun details(id: String): VideoDetails {
        require(YoutubeLinks.videoPattern.matches(id))
        return videoDetails(id, api.post("next", json("videoId" to id)))
    }

    suspend fun comments(token: String): CommentPage {
        require(token.length in 1..8192)
        return commentPage(api.post("next", json("continuation" to token)))
    }

    suspend fun replies(parentId: String, token: String): CommentPage {
        require(commentIdPattern.matches(parentId) && token.length in 1..8192)
        return commentPage(api.post("next", json("continuation" to token)), parentId)
    }

    suspend fun playlist(id: String): VideoPage {
        require(YoutubeLinks.playlistPattern.matches(id))
        return playlistPage(api.post("browse", json("browseId" to "VL$id")))
    }

    suspend fun more(token: PageToken): VideoPage {
        val response =
            api.post(token.endpoint, json("continuation" to token.value), live = token.live)
        return when {
            token.live != null -> liveVideos(response, token.live)
            token.playlist ->
                playlistPage(response).also {
                    check(it.videos.isNotEmpty() && it.next?.value != token.value)
                }
            else -> videos(response, token.endpoint, token.owner)
        }
    }

    // navigation/resolve_url for https://www.youtube.com/live. Shelves include VOD and premieres.
    suspend fun livePage(selection: LiveSelection): VideoPage =
        liveVideos(
            api.post(
                "browse",
                json(
                    "browseId" to "UC4R8DWoMoI7CAwX8_LjQHig",
                    "params" to "EgC4AQCSAwDyBgQKAjIA",
                ),
                live = selection,
            ),
            selection,
        )

    companion object {
        val channelPattern = Regex("UC[A-Za-z0-9_-]{22}")
    }
}

/** A grid page can contain nothing but replays or repeats. Bound work per explicit action. */
internal suspend fun nextLiveBatch(
    first: VideoPage,
    seen: Set<String>,
    previous: String?,
    fetch: suspend (PageToken) -> VideoPage,
): VideoPage {
    var page = first
    val tokens = mutableSetOf<String>()
    if (previous != null) tokens.add(previous)
    repeat(3) { index ->
        val next = page.next ?: return page
        if (!tokens.add(next.value)) return page.copy(next = null)
        if (page.videos.any { it.id !in seen }) return page
        if (index < 2) page = fetch(next)
    }
    return page.copy(next = null)
}
