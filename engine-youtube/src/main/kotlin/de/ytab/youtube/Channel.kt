package de.ytab.youtube

import org.json.JSONObject

enum class ChannelTab(internal val path: String, internal val params: String) {
    VIDEOS("videos", "EgZ2aWRlb3PyBgQKAjoA"),
    SHORTS("shorts", "EgZzaG9ydHPyBgUKA5oBAA%3D%3D"),
    LIVE("streams", "EgdzdHJlYW1z8gYECgJ6AA%3D%3D"),
    SHOWS("shows", "EgVzaG93c_IGBAoCYgA%3D"),
    PODCASTS("podcasts", "Eghwb2RjYXN0c_IGBQoDugEA"),
    COURSES("courses", "Egdjb3Vyc2Vz8gYFCgPCAQA%3D"),
    PLAYLISTS("playlists", "EglwbGF5bGlzdHPyBgoKCEIGCgIQaCIA"),
}

data class ChannelPlaylist(
    val id: String,
    val title: String,
    val thumbnail: String,
    val count: String,
)

data class ChannelInfo(
    val id: String,
    val name: String,
    val handle: String,
    val avatar: String,
    val banner: String,
    val subscribers: String,
    val description: String,
    val keywords: List<String>,
    internal val tabParams: Map<ChannelTab, String>,
    internal val aboutToken: String?,
    val page: VideoPage,
) {
    val tabs = tabParams.keys.toList()
    val hasAboutPage
        get() = aboutToken != null

    override fun toString() = "ChannelInfo(tabs=$tabs)"
}

internal fun String.channelNameOrNull() =
    trim().takeIf { it.isNotBlank() && it.length <= 4096 && '\u0000' !in it }

internal fun channelInfo(
    id: String,
    response: JSONObject,
    requested: ChannelTab? = null,
): ChannelInfo {
    val meta = response.path("metadata", "channelMetadataRenderer")
    // YouTube localizes the header and metadata.title independently of the profile name.
    val original =
        if (meta.str("externalId") == id)
            (response
                    .path(
                        "microformat",
                        "microformatDataRenderer",
                        "channelProfileMicroformatDetails",
                        "profilePage",
                        "mainEntity",
                    )
                    ?.opt("name") as? String)
                ?.channelNameOrNull()
        else null
    val owner = if (original == null) meta else json("externalId" to id, "title" to original)
    val header = response.path("header", "pageHeaderRenderer", "content", "pageHeaderViewModel")
    val legacy = response.path("header", "c4TabbedHeaderRenderer")
    val rows = header.metadataRows()
    val handle =
        rows.flatten().firstOrNull { it.startsWith('@') }
            ?: legacy.path("channelHandleText").caption().ifBlank {
                meta
                    .str("vanityChannelUrl")
                    .substringAfterLast('/')
                    .takeIf { it.startsWith('@') }
                    .orEmpty()
            }
    val subscribers =
        rows.firstOrNull { it.size >= 2 && !it.first().startsWith('@') }?.firstOrNull()
            ?: legacy.path("subscriberCountText").caption()
    val tabs = linkedMapOf<ChannelTab, String>()
    var matches = true
    val renderers =
        response.path("contents", "twoColumnBrowseResultsRenderer")?.optJSONArray("tabs")
    renderers.eachObject { item ->
        val renderer = item.path("tabRenderer")
        val endpoint = renderer.path("endpoint")
        val browse = endpoint.path("browseEndpoint")
        val path =
            endpoint
                .path("commandMetadata", "webCommandMetadata")
                .str("url")
                .substringBefore('?')
                .trimEnd('/')
                .substringAfterLast('/')
        val params = browse.str("params")
        val tab =
            ChannelTab.entries.firstOrNull { it.path == path }
                ?: ChannelTab.entries.firstOrNull { it.params == params }
        val sameChannel = browse.str("browseId").let { it.isEmpty() || it == id }
        if (tab != null && sameChannel)
            tabs[tab] = params.takeIf { it.length in 1..1024 } ?: tab.params
        // A channel without uploads sometimes sends its featured page for a Videos request.
        if (
            requested != null &&
                renderer?.optBoolean("selected") == true &&
                (tab != null || path.isNotBlank())
        )
            matches = sameChannel && tab == requested
    }
    return ChannelInfo(
        meta.str("externalId").ifBlank { id },
        original
            ?: meta.str("title").ifBlank {
                header.path("title", "dynamicTextViewModel", "text").caption().ifBlank {
                    legacy.str("title")
                }
            },
        handle,
        header
            .path("image", "decoratedAvatarViewModel", "avatar", "avatarViewModel", "image")
            .image(240)
            .ifBlank { meta.path("avatar").image(240) }
            .ifBlank { legacy.path("avatar").image(240) },
        header.path("banner", "imageBannerViewModel", "image").image(1200).ifBlank {
            legacy.path("banner").image(1200)
        },
        subscribers,
        meta.str("description").trim(),
        channelKeywords(response, meta),
        tabs,
        aboutToken(header),
        (if (matches) videos(response, "browse", owner) else VideoPage(emptyList())).copy(
            originalChannelName = original
        ),
    )
}

internal fun channelPlaylist(row: JSONObject?): ChannelPlaylist? {
    val id = row.str("contentId").takeIf(YoutubeLinks.playlistPattern::matches) ?: return null
    val title = row.path("metadata", "lockupMetadataViewModel", "title").caption()
    if (title.isBlank()) return null
    val thumbnail =
        row.path(
            "contentImage",
            "collectionThumbnailViewModel",
            "primaryThumbnail",
            "thumbnailViewModel",
        )
    val count =
        thumbnail
            ?.optJSONArray("overlays")
            .objects()
            .flatMap {
                it.path("thumbnailOverlayBadgeViewModel")?.optJSONArray("thumbnailBadges").objects()
            }
            .map { it.path("thumbnailBadgeViewModel").str("text") }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
    return ChannelPlaylist(id, title, thumbnail.path("image").image(360), count)
}

/** Only shows with a playlist endpoint are playable as an episode list. */
internal fun showRenderer(row: JSONObject?): ChannelPlaylist? {
    val browseId = row.path("navigationEndpoint", "browseEndpoint").str("browseId")
    if (!browseId.startsWith("VL")) return null
    val id = browseId.drop(2).takeIf(YoutubeLinks.playlistPattern::matches) ?: return null
    val title = row.path("title").caption().takeIf(String::isNotBlank) ?: return null
    val thumbnail =
        row.path("thumbnailRenderer", "showCustomThumbnailRenderer", "thumbnail").image(360)
    val count =
        row?.optJSONArray("thumbnailOverlays")
            .objects()
            .firstNotNullOfOrNull { it.path("thumbnailOverlayBottomPanelRenderer", "text") }
            .caption()
    return ChannelPlaylist(id, title, thumbnail, count)
}

/** Course grids publish playlistRenderer rather than the playlist tab's lockupViewModel. */
internal fun playlistRenderer(row: JSONObject?): ChannelPlaylist? {
    val id = row.str("playlistId").takeIf(YoutubeLinks.playlistPattern::matches) ?: return null
    val title = row.path("title").caption().takeIf(String::isNotBlank) ?: return null
    val thumbnail =
        row?.optJSONArray("thumbnails")?.optJSONObject(0).image(360).ifBlank {
            row.path("thumbnailRenderer", "playlistVideoThumbnailRenderer", "thumbnail").image(360)
        }
    val count = row.path("videoCountText").caption().ifBlank { row.str("videoCount") }
    return ChannelPlaylist(id, title, thumbnail, count)
}

/** Read labels and their optional author links together, preserving metadata row boundaries. */
internal inline fun JSONObject?.metadataRows(
    onText: (JSONObject) -> Unit = {}
): List<List<String>> = buildList {
    path("metadata", "contentMetadataViewModel")?.optJSONArray("metadataRows").eachObject { row ->
        val labels = buildList {
            row.optJSONArray("metadataParts").eachObject { part ->
                val text = part.path("text")
                if (text != null) onText(text)
                add(text.caption())
            }
        }
        if (labels.isNotEmpty()) add(labels)
    }
}
