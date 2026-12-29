package de.ytab.youtube

import de.ytab.core.Video
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONObject.continuation(): String? {
    val command =
        path("continuationItemRenderer", "continuationEndpoint", "continuationCommand")
            ?: path(
                "continuationItemViewModel",
                "continuationCommand",
                "innertubeCommand",
                "continuationCommand",
            )
    return command.str("token").takeIf { it.length in 1..8192 }
}

/** Only top-level continuations belong to the live grid. Never follow a shelf of replays. */
internal fun liveVideos(response: JSONObject, selection: LiveSelection): VideoPage =
    videos(response, "browse", owner = null, live = selection)

/** Narrow traversal of YouTube's public search, channel and playlist renderers. */
internal fun videos(
    response: JSONObject,
    endpoint: String,
    owner: JSONObject? = response.path("metadata", "channelMetadataRenderer"),
    live: LiveSelection? = null,
): VideoPage {
    var next: PageToken? = null
    val rows = linkedMapOf<String, Video>()
    val stats = mutableMapOf<String, VideoStats>()
    val playlists = linkedMapOf<String, ChannelPlaylist>()
    val channels = linkedMapOf<String, ChannelMatch>()

    fun walk(node: Any?, depth: Int, gridRow: Boolean = false) {
        if (depth > 32) return
        when (node) {
            is JSONArray -> for (i in 0 until node.length()) walk(node.opt(i), depth + 1)
            is JSONObject ->
                for (key in node.keys()) {
                    val child = node.opt(key)
                    val value = child as? JSONObject
                    val item =
                        when (key) {
                            "richGridRenderer",
                            "appendContinuationItemsAction" -> {
                                if (live == null) walk(child, depth + 1)
                                else {
                                    val field =
                                        if (key == "richGridRenderer") "contents"
                                        else "continuationItems"
                                    value?.optJSONArray(field).eachObject {
                                        walk(it, depth + 2, gridRow = true)
                                    }
                                }
                                null
                            }
                            "channelRenderer" -> {
                                if (endpoint == "search") {
                                    val id = value.str("channelId")
                                    val name = value.path("title").caption()
                                    if (name.isNotBlank() && Catalog.channelPattern.matches(id)) {
                                        val summary =
                                            listOf(
                                                    value.path("subscriberCountText").caption(),
                                                    value.path("videoCountText").caption(),
                                                )
                                                .filter(String::isNotBlank)
                                                .joinToString(" • ")
                                        channels[id] =
                                            ChannelMatch(
                                                id,
                                                name,
                                                value.path("thumbnail").image(192),
                                                summary,
                                                value.path("descriptionSnippet").caption(),
                                            )
                                    }
                                }
                                null
                            }
                            "gridShowRenderer",
                            "playlistRenderer" -> {
                                if (live == null)
                                    (if (key == "gridShowRenderer") showRenderer(value)
                                        else playlistRenderer(value))
                                        ?.let {
                                            playlists.putIfAbsent(it.id, it)
                                        }
                                null
                            }
                            "lockupViewModel" -> {
                                val type = value.str("contentType")
                                if (
                                    type == "LOCKUP_CONTENT_TYPE_PLAYLIST" ||
                                        type == "LOCKUP_CONTENT_TYPE_PODCAST"
                                ) {
                                    if (live == null)
                                        channelPlaylist(value)?.let {
                                            playlists.putIfAbsent(it.id, it)
                                        }
                                    null
                                } else lockup(value, owner)
                            }
                            "shortsLockupViewModel" ->
                                if (owner != null) short(value, owner) else null
                            "gridVideoRenderer",
                            "videoRenderer",
                            "playlistVideoRenderer",
                            "compactVideoRenderer",
                            "reelItemRenderer" -> renderer(value, owner)
                            "continuationItemRenderer",
                            "continuationItemViewModel" -> {
                                if (next == null && (live == null || gridRow))
                                    next =
                                        node.continuation()?.let {
                                            PageToken(endpoint, it, owner, live)
                                        }
                                null
                            }
                            "trackingParams",
                            "adSlotRenderer",
                            "promotedVideoRenderer",
                            "shelfRendererAd" -> null
                            else -> {
                                walk(child, depth + 1)
                                null
                            }
                        }
                    if (
                        item != null &&
                            (live == null || item.second.live) &&
                            rows.putIfAbsent(item.first.id, item.first) == null
                    )
                        stats[item.first.id] = item.second
                }
        }
    }
    walk(response.opt("contents"), 0)
    walk(response.opt("onResponseReceivedCommands"), 0)
    walk(response.opt("onResponseReceivedActions"), 0)
    return VideoPage(
        rows.values.toList(),
        next,
        stats,
        playlists.values.toList(),
        channels.values.toList(),
    )
}

internal fun renderer(row: JSONObject?, owner: JSONObject?): Pair<Video, VideoStats>? {
    val id = row.str("videoId").takeIf(YoutubeLinks.videoPattern::matches) ?: return null
    val title = row.path("title").caption().ifBlank { row.path("headline").caption() }
    if (title.isBlank()) return null
    val author = row.path("ownerText") ?: row.path("shortBylineText") ?: row.path("longBylineText")
    val browse =
        author?.optJSONArray("runs")?.optJSONObject(0).path("navigationEndpoint", "browseEndpoint")
    return Video(
        id,
        title,
        author.caption().ifEmpty { owner.str("title") },
        browse.str("browseId").ifEmpty { owner.str("externalId") },
        thumbnail(id),
        duration(row.path("lengthText").caption()),
    ) to
        VideoStats(
            row.path("shortViewCountText").caption().ifEmpty {
                row.path("viewCountText").caption()
            },
            row.path("publishedTimeText").caption(),
            live =
                row?.has("upcomingEventData") != true &&
                    (row.path("viewCountText")?.optBoolean("isLive") == true ||
                        row?.optJSONArray("thumbnailOverlays").anyObject {
                            it.path("thumbnailOverlayTimeStatusRenderer").str("style") == "LIVE"
                        } ||
                        row?.optJSONArray("badges").anyObject {
                            it.path("metadataBadgeRenderer").str("style") ==
                                "BADGE_STYLE_TYPE_LIVE_NOW"
                        }),
            scheduledMs =
                row.path("upcomingEventData")
                    ?.optLong("startTime")
                    ?.takeIf { it in 1..253402300799L }
                    ?.times(1000L),
            membership =
                row?.optJSONArray("badges").anyObject {
                    it.path("metadataBadgeRenderer").str("style") == "BADGE_STYLE_TYPE_MEMBERS_ONLY"
                },
        )
}

private fun short(row: JSONObject?, owner: JSONObject): Pair<Video, VideoStats>? {
    val id =
        row.path("onTap", "innertubeCommand", "reelWatchEndpoint")
            .str("videoId")
            .takeIf(YoutubeLinks.videoPattern::matches) ?: return null
    val overlay = row.path("overlayMetadata")
    val title = overlay.path("primaryText").caption().takeIf(String::isNotBlank) ?: return null
    val label =
        overlay
            .path("secondRow")
            ?.optJSONArray("metadataParts")
            ?.optJSONObject(0)
            .path("text")
            .caption()
            .ifBlank { overlay.path("secondaryText").caption() }
    // Shorts can replace the view count with a members-only or early access label.
    val membership = '✪' in label
    val image = row.path("thumbnailViewModel", "thumbnailViewModel", "image").image(320)
    return Video(
        id,
        title,
        owner.str("title"),
        owner.str("externalId"),
        image.ifBlank { thumbnail(id) },
    ) to VideoStats(if (membership) "" else label, "", membership = membership)
}

// A section label or the channel itself can follow the statistics. Prefer the actual
// audience label in ambiguous rows, while keeping the positional fallback for other locales.
private val audienceLabel =
    Regex(
        """(?iu)(?:^|\s)(?:views?|watching|waiting|aufrufe?|zuschauer|warten|vues?|spectateurs?|visualizaciones?|visualizzazioni|просмотр\p{L}*|перегляд\p{L}*|смотрят|дивляться)(?:$|\s|[.,])"""
    )

private fun String.isAudienceCount() = any(Char::isDigit) && audienceLabel.containsMatchIn(this)

private fun List<List<String>>.statistics(author: String): List<String> {
    val candidates = map { row -> row.filter { it.isNotBlank() && it != author } }
        .filter { it.isNotEmpty() }
    return candidates.firstOrNull { it.first().isAudienceCount() }
        ?: candidates.lastOrNull { row -> row.first().any(Char::isDigit) }
        ?: candidates.firstOrNull { audienceLabel.containsMatchIn(it.first()) }.orEmpty()
}

internal fun lockup(row: JSONObject?, owner: JSONObject?): Pair<Video, VideoStats>? {
    if (row.str("contentType") != "LOCKUP_CONTENT_TYPE_VIDEO") return null
    val id = row.str("contentId").takeIf(YoutubeLinks.videoPattern::matches) ?: return null
    val meta = row.path("metadata", "lockupMetadataViewModel")
    val title = meta.path("title").caption().takeIf(String::isNotBlank) ?: return null
    var byline = ""
    var linkedId: String? = null
    val metadata = meta.metadataRows { text ->
        if (linkedId == null) text.optJSONArray("commandRuns").eachObject { run ->
            val endpoint = run.path("onTap", "innertubeCommand", "browseEndpoint")
            val channel = endpoint.str("browseId")
            if (linkedId == null && Catalog.channelPattern.matches(channel)) {
                linkedId = channel
                byline = text.caption()
            }
        }
    }
    val author = linkedId ?: meta.path(
        "image", "decoratedAvatarViewModel", "rendererContext", "commandContext",
        "onTap", "innertubeCommand", "browseEndpoint",
    ).str("browseId").takeIf(Catalog.channelPattern::matches)
    val authorName =
        byline.ifBlank {
            owner.str("title").ifBlank {
                val first = metadata.firstOrNull()?.firstOrNull().orEmpty()
                if ((author != null || metadata.size > 1) &&
                    !first.isAudienceCount() && scheduledStart(first) == null
                ) first else ""
            }
        }
    val counts = metadata.statistics(authorName)
    var time = 0L
    var live = false
    row.path("contentImage", "thumbnailViewModel")?.optJSONArray("overlays").eachObject { overlay ->
        overlay.path("thumbnailBottomOverlayViewModel")?.optJSONArray("badges").eachObject { badge
            ->
            val info = badge.path("thumbnailBadgeViewModel")
            if (time == 0L) time = duration(info.str("text"))
            if (info.str("badgeStyle") == "THUMBNAIL_OVERLAY_BADGE_STYLE_LIVE") live = true
        }
    }
    val scheduled =
        if (live || time > 0) null
        else metadata.firstNotNullOfOrNull { it.firstNotNullOfOrNull(::scheduledStart) }
    val audience =
        counts
            .firstOrNull()
            .orEmpty()
            .takeUnless { scheduled != null && scheduledStart(it) != null }
            .orEmpty()
    return Video(
        id,
        title,
        authorName,
        author ?: owner.str("externalId"),
        thumbnail(id),
        time,
    ) to
        VideoStats(
            audience,
            counts.getOrNull(1).orEmpty(),
            live,
            scheduled,
            membership =
                meta
                    .path("metadata", "contentMetadataViewModel")
                    ?.optJSONArray("metadataRows")
                    .anyObject { line ->
                        line.optJSONArray("badges").anyObject { badge ->
                            badge.path("badgeViewModel").str("badgeStyle") == "BADGE_MEMBERS_ONLY"
                        }
                    },
        )
}

private val groupedDurationPart = Regex("""[0-9]{1,3}(?:,[0-9]{3}){1,3}""")

private fun duration(label: String): Long {
    if (':' !in label) return 0L
    val fields = label.split(':')
    if (fields.size !in 2..3) return 0L
    val seconds =
        fields.foldIndexed(0L) { index, total, part ->
            val value = part.trim()
            val digits =
                if (index == 0 && ',' in value && groupedDurationPart.matches(value))
                    value.replace(",", "")
                else value
            if (!digits.all(Char::isDigit)) return 0L
            val number = digits.toIntOrNull() ?: return 0L
            if (index > 0 && (digits.length != 2 || number > 59)) return 0L
            total * 60 + number
        }
    return seconds * 1000
}
