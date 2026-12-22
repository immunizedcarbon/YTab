package de.ytab.core

internal val VIDEO_ID = Regex("[a-zA-Z0-9_-]{11}")

@JvmInline
value class VideoId(val value: String) {
    init {
        require(VIDEO_ID.matches(value))
    }
}

@JvmInline
value class PositionMs(val value: Long) {
    init {
        require(value >= 0)
    }
}

data class Video(
    val id: String,
    val title: String,
    val channel: String = "",
    val channelId: String = "",
    val thumbnail: String = "",
    val durationMs: Long = 0,
    val publishedMs: Long = 0,
)

/** A feed or playlist may omit fields that were available on the player page. */
internal fun Video.withMissingDetailsFrom(other: Video) =
    copy(
        title = title.ifBlank { other.title },
        channel = channel.ifBlank { other.channel },
        channelId = channelId.ifBlank { other.channelId },
        thumbnail = thumbnail.ifBlank { other.thumbnail },
        durationMs = durationMs.takeIf { it > 0 } ?: other.durationMs,
        publishedMs = publishedMs.takeIf { it > 0 } ?: other.publishedMs,
    )
