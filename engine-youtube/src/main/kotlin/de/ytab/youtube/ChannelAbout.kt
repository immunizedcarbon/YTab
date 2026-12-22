package de.ytab.youtube

import java.io.IOException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

data class ChannelLink(val title: String, val host: String, val url: String) {
    override fun toString() = "ChannelLink($host)"
}

data class ChannelAbout(
    val description: String,
    val country: String,
    val joined: String,
    val subscribers: String,
    val views: String,
    val videos: String,
    val links: List<ChannelLink>,
)

/** Only the channel header owns this continuation. Grid continuations fetch more videos. */
internal fun aboutToken(header: JSONObject?): String? {
    val description =
        header.path(
            "description",
            "descriptionPreviewViewModel",
            "rendererContext",
            "commandContext",
        )
    val suffix =
        header.path("attribution", "attributionViewModel", "suffix")?.optJSONArray("commandRuns")
    for (action in listOfNotNull(description) + suffix.objects()) {
        val sections =
            action.path(
                "onTap",
                "innertubeCommand",
                "showEngagementPanelEndpoint",
                "engagementPanel",
                "engagementPanelSectionListRenderer",
                "content",
                "sectionListRenderer",
            )
        sections?.optJSONArray("contents").eachObject { section ->
            section.path("itemSectionRenderer")?.optJSONArray("contents").eachObject {
                it.continuation()?.let { token ->
                    return token
                }
            }
        }
    }
    return null
}

internal fun channelAbout(id: String, response: JSONObject): ChannelAbout {
    for (key in listOf("onResponseReceivedEndpoints", "onResponseReceivedActions")) {
        response.optJSONArray(key).eachObject { endpoint ->
            endpoint
                .path("appendContinuationItemsAction")
                ?.optJSONArray("continuationItems")
                .eachObject { item ->
                    val data =
                        item.path("aboutChannelRenderer", "metadata", "aboutChannelViewModel")
                    if (data != null && data.str("channelId") == id) {
                        return ChannelAbout(
                            data.str("description").trim(),
                            data.str("country"),
                            data.path("joinedDateText").caption(),
                            data.str("subscriberCountText"),
                            data.str("viewCountText"),
                            data.str("videoCountText"),
                            data
                                .optJSONArray("links")
                                .objects()
                                .mapNotNull(::channelLink)
                                .distinctBy { it.url },
                        )
                    }
                }
        }
    }
    throw IOException("Missing channel information")
}

/** Display the actual destination. Never follow a creator's link while loading a channel. */
private fun channelLink(row: JSONObject): ChannelLink? {
    val link = row.path("channelExternalLinkViewModel")
    val command =
        link
            .path("link")
            ?.optJSONArray("commandRuns")
            ?.optJSONObject(0)
            .path("onTap", "innertubeCommand")
    val raw =
        command.path("urlEndpoint").str("url").ifBlank {
            command.path("commandMetadata", "webCommandMetadata").str("url")
        }
    if (raw.length !in 1..8192) return null
    val target =
        (if (raw.startsWith('/')) WEB_ORIGIN + raw else raw).toHttpUrlOrNull() ?: return null
    val destination =
        if (
            target.host in setOf("www.youtube.com", "youtube.com") &&
                target.encodedPath == "/redirect"
        )
            target.queryParameter("q")?.toHttpUrlOrNull() ?: return null
        else target
    if (
        !destination.isHttps ||
            destination.username.isNotEmpty() ||
            destination.password.isNotEmpty()
    )
        return null
    return ChannelLink(
        link.path("title").caption().trim().ifBlank { destination.host },
        destination.host,
        destination.toString(),
    )
}
