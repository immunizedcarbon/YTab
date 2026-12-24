package de.ytab.youtube

import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import kotlin.math.roundToLong

/** Exclude player state, tracking commands, menus, thumbnails and older recording descriptions. */
internal const val SCHEDULE_FIELDS =
    "metadata/channelMetadataRenderer(title,externalId)," +
        "contents/twoColumnBrowseResultsRenderer/tabs/tabRenderer/content/richGridRenderer/contents/" +
        "richItemRenderer/content(lockupViewModel(contentId,contentType,metadata/lockupMetadataViewModel(" +
        "title/content,metadata/contentMetadataViewModel/metadataRows/metadataParts/text/content)," +
        "contentImage/thumbnailViewModel/overlays/thumbnailBottomOverlayViewModel/badges/" +
        "thumbnailBadgeViewModel(text,badgeStyle)),videoRenderer(videoId,title,viewCountText," +
        "shortViewCountText,upcomingEventData,thumbnailOverlays))"

private val announced =
    Regex(
        """(?:Scheduled for|Premieres|Geplant für|Premiere am|Für den|Programado para el|Estreno el|Prévu le|Diffusion programmée le)\s+""" +
            """(\d{1,2}/\d{1,2}/\d{4}|\d{1,2}\.\d{1,2}\.\d{4}|\d{4}-\d{2}-\d{2}),?\s+""" +
            """(?:(?:à|a las)\s+)?(\d{1,2}:\d{2})(?:\s+Uhr)?(?:\s+geplant)?""",
        RegexOption.IGNORE_CASE,
    )
private val dateTime =
    DateTimeFormatter.ofPattern("[d/M/uuuu][uuuu-MM-dd] H:mm", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)

internal fun scheduledStart(label: String): Long? {
    val match = announced.matchEntire(label.replace(' ', ' ').trim()) ?: return null
    val date = match.groupValues[1].replace('.', '/')
    return try {
        LocalDateTime.parse("$date ${match.groupValues[2]}", dateTime)
            .toInstant(ZoneOffset.UTC)
            .toEpochMilli()
    } catch (_: java.time.format.DateTimeParseException) {
        null
    }
}

internal fun VideoPage.savedBroadcasts(): VideoPage? {
    val events = stats.filterValues { it.live || it.scheduledMs != null }
    if (events.isEmpty()) return null
    return VideoPage(videos.filter { it.id in events }, stats = events)
}

internal fun VideoPage.withBroadcasts(events: VideoPage): VideoPage {
    val current = events.videos.mapTo(mutableSetOf()) { it.id }
    val uploads = videos.filterNot {
        it.id in current || stats[it.id]?.live == true || stats[it.id]?.scheduledMs != null
    }
    val retained = uploads.mapTo(mutableSetOf()) { it.id }
    return VideoPage(
        events.videos + uploads,
        stats = stats.filterKeys { it in retained } + events.stats,
    )
}

/** Live first, then the earliest announced starts, then newest uploads. */
internal fun feedPage(pages: Collection<VideoPage>): VideoPage {
    val stats = buildMap { pages.forEach { putAll(it.stats) } }
    val videos =
        pages
            .asSequence()
            .flatMap { it.videos }
            .distinctBy { it.id }
            .sortedWith(
                compareByDescending<de.ytab.core.Video> { stats[it.id]?.live == true }
                    .thenBy { stats[it.id]?.scheduledMs ?: Long.MAX_VALUE }
                    .thenByDescending { it.publishedMs }
            )
            .toList()
    return VideoPage(videos, stats = stats)
}

/**
 * The live catalogue language may differ from the interface language. Normalize the provider's
 * compact counts before applying localized Android number and label formatting.
 */
private val audience =
    Regex(
        """([0-9][0-9., ]*)(?:(Tsd|Mio|Mrd|тыс|млн|млрд|тис|mil(?:lones)?|Mds?|[KMB])(?![\p{L}\p{M}\p{N}_]))?""",
        RegexOption.IGNORE_CASE,
    )

fun audienceCount(text: String): Long? {
    val result = audience.find(text.replace('\u00a0', ' ').replace('\u202f', ' ')) ?: return null
    val unit =
        when (result.groupValues[2].lowercase()) {
            "tsd",
            "тыс",
            "тис",
            "mil",
            "k" -> 1_000L
            "mio",
            "млн",
            "millones",
            "m" -> 1_000_000L
            "mrd",
            "млрд",
            "md",
            "mds",
            "b" -> 1_000_000_000L
            else -> 1L
        }
    val raw = result.groupValues[1]
    if (unit == 1L) return raw.filter(Char::isDigit).toLongOrNull()
    val value = raw.trim().replace(',', '.').toDoubleOrNull() ?: return null
    return (value * unit).takeIf { it.isFinite() && it <= Long.MAX_VALUE }?.roundToLong()
}
