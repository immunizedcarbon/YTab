package de.ytab.youtube

import de.ytab.core.Video
import java.io.IOException
import org.json.JSONObject

data class Chapter(val startMs: Long, val title: String, val thumbnail: String = "")

data class VideoDetails(
    val title: String,
    val views: String,
    val likes: String,
    val subscribers: String,
    val channel: String,
    val channelId: String,
    val avatar: String,
    val description: String,
    val published: String,
    val chapters: List<Chapter>,
    val related: List<Video>,
    val relatedStats: Map<String, VideoStats> = emptyMap(),
    val commentsToken: String? = null,
    val commentCount: String = "",
    val license: VideoLicense? = null,
    val unlisted: Boolean = false,
) {
    override fun toString() = "VideoDetails(chapters=${chapters.size}, related=${related.size})"
}

/** Watch-page information loads independently of the player so it never blocks playback. */
internal fun videoDetails(id: String, response: JSONObject): VideoDetails {
    val current = response.path("currentVideoEndpoint", "watchEndpoint").str("videoId")
    if (current.isNotBlank() && current != id) throw IOException("Unexpected watch endpoint")
    val page = response.path("contents", "twoColumnWatchNextResults")
    val rows = page.path("results", "results")?.optJSONArray("contents").objects()
    val primary = rows.firstNotNullOfOrNull { it.path("videoPrimaryInfoRenderer") }
    val secondary = rows.firstNotNullOfOrNull { it.path("videoSecondaryInfoRenderer") }
    val owner = secondary.path("owner", "videoOwnerRenderer")
    // On collaborations YouTube links the byline to a dialog. Its first entry owns the video.
    val collaborator =
        owner
            .path(
                "navigationEndpoint",
                "showDialogCommand",
                "panelLoadingStrategy",
                "inlineContent",
                "dialogViewModel",
                "customContent",
                "listViewModel",
            )
            ?.optJSONArray("listItems")
            ?.optJSONObject(0)
            .path("listItemViewModel")
    val uploader =
        owner.path("navigationEndpoint", "browseEndpoint")
            ?: collaborator.path(
                "rendererContext",
                "commandContext",
                "onTap",
                "innertubeCommand",
                "browseEndpoint",
            )
    val description =
        secondary.path("attributedDescription").caption().ifBlank {
            secondary.path("description").caption()
        }
    val related =
        videos(json("contents" to page.path("secondaryResults", "secondaryResults")), "next")
    val panels =
        response.optJSONArray("engagementPanels").objects().mapNotNull {
            it.path("engagementPanelSectionListRenderer")
        }
    val comments = panels.firstOrNull { it.str("targetId") == "engagement-panel-comments-section" }
    val commentRows =
        comments.path("content", "sectionListRenderer")?.optJSONArray("contents").objects()
    val token =
        (rows + commentRows)
            .mapNotNull { it.path("itemSectionRenderer") }
            .filter { it.str("sectionIdentifier") == "comment-item-section" }
            .firstNotNullOfOrNull { section ->
                section.optJSONArray("contents").objects().firstNotNullOfOrNull {
                    it.commentToken()
                }
            }
    val count =
        comments
            .path("header", "engagementPanelTitleHeaderRenderer", "contextualInfo")
            .caption()
            .takeIf { it.any(Char::isDigit) }
            .orEmpty()
    return VideoDetails(
        primary.path("title").caption(),
        primary.path("viewCount", "videoViewCountRenderer", "viewCount").caption(),
        likes(primary),
        owner.path("subscriberCountText").caption().ifBlank {
            collaborator.path("subtitle").caption().substringAfter('•', "").trim()
        },
        collaborator.path("title").caption().ifBlank { owner.path("title").caption() },
        uploader.str("browseId").takeIf(Catalog.channelPattern::matches).orEmpty(),
        owner.path("thumbnail").image(512).ifBlank {
            owner
                .path("avatarStack", "avatarStackViewModel")
                ?.optJSONArray("avatars")
                ?.optJSONObject(0)
                .path("avatarViewModel", "image")
                .image(512)
        },
        description,
        primary.path("dateText").caption().ifBlank { primary.path("relativeDateText").caption() },
        chapters(response, panels).ifEmpty {
            PlayerResponse.chapters(description, Long.MAX_VALUE).map { (ms, title) ->
                Chapter(ms, title)
            }
        },
        related.videos.filterNot { it.id == id },
        related.stats,
        token,
        count,
        videoLicense(secondary),
        primary?.optJSONArray("badges").anyObject {
            it.path("metadataBadgeRenderer", "icon").str("iconType") == "PRIVACY_UNLISTED"
        },
    )
}

private fun likes(primary: JSONObject?): String {
    val buttons =
        primary.path("videoActions", "menuRenderer")?.optJSONArray("topLevelButtons").objects()
    for (button in buttons) {
        val compact =
            button
                .path(
                    "segmentedLikeDislikeButtonViewModel",
                    "likeButtonViewModel",
                    "likeButtonViewModel",
                    "toggleButtonViewModel",
                    "toggleButtonViewModel",
                    "defaultButtonViewModel",
                    "buttonViewModel",
                )
                .str("title")
                .ifBlank {
                    button
                        .path(
                            "segmentedLikeDislikeButtonRenderer",
                            "likeButton",
                            "toggleButtonRenderer",
                            "defaultText",
                        )
                        .caption()
                }
        // A hidden count may be replaced with a label such as "Like".
        if (compact.any(Char::isDigit)) return compact
    }
    return ""
}

private fun chapters(response: JSONObject, panels: List<JSONObject>): List<Chapter> {
    val markers =
        response
            .path(
                "playerOverlays",
                "playerOverlayRenderer",
                "decoratedPlayerBarRenderer",
                "decoratedPlayerBarRenderer",
                "playerBar",
                "multiMarkersPlayerBarRenderer",
            )
            ?.optJSONArray("markersMap")
            .objects()
    for (kind in listOf("description", "auto")) {
        val key = if (kind == "description") "DESCRIPTION_CHAPTERS" else "AUTO_CHAPTERS"
        val panelId = "engagement-panel-macro-markers-$kind-chapters"
        val items =
            markers
                .firstOrNull { it.str("key") == key }
                .path("value")
                ?.optJSONArray("chapters")
                .objects()
        val panel = panels.firstOrNull {
            it.str("panelIdentifier") == panelId || it.str("targetId") == panelId
        }
        val fallback =
            panel.path("content", "macroMarkersListRenderer")?.optJSONArray("contents").objects()
        val chapters =
            (items + fallback)
                .mapNotNull { entry ->
                    val chapter =
                        entry.path("chapterRenderer")
                            ?: entry.path("macroMarkersListItemRenderer")
                            ?: return@mapNotNull null
                    val start =
                        chapter.optLong("timeRangeStartMillis", -1L).takeIf { it >= 0 }
                            ?: chapter
                                .path("onTap", "watchEndpoint")
                                ?.optInt("startTimeSeconds", -1)
                                ?.takeIf { it >= 0 }
                                ?.times(1000L)
                            ?: return@mapNotNull null
                    val title =
                        chapter.path("title").caption().trim().takeIf(String::isNotBlank)
                            ?: return@mapNotNull null
                    Chapter(start, title, chapter.path("thumbnail").image(320))
                }
                // The fallback panel rounds the same marker to full seconds.
                .distinctBy { it.startMs / 1000 }
                .sortedBy { it.startMs }
        if (chapters.isNotEmpty()) return chapters
    }
    return emptyList()
}
