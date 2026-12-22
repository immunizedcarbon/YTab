package de.ytab.youtube

import de.ytab.core.Video

data class Track(
    val url: String,
    val mimeType: String,
    val codecs: String,
    val bitrate: Int,
    val height: Int,
    val fps: Int,
    val language: String?,
    val original: Boolean,
    val itag: Int,
    val length: Long,
    val cacheKey: String,
    val label: String,
    val indexRange: LongRange? = null,
    val initRange: LongRange? = null,
    val width: Int = 0,
    val channels: Int = 0,
    val audioId: String = "",
) {
    // Network URLs can contain access tokens and IP addresses.
    override fun toString() = "Track(itag=$itag, language=$language, height=$height)"
}

data class Subtitle(
    val url: String,
    val language: String,
    val label: String,
    val id: String = language,
    val automatic: Boolean = false,
) {
    override fun toString() = "Subtitle(language=$language)"
}

data class Streams(
    val video: Video,
    val audio: List<Track>,
    val videoOnly: List<Track>,
    val muxed: List<Track>,
    val hls: String?,
    val dash: String?,
    val subtitles: List<Subtitle>,
    val chapters: List<Pair<Long, String>> = emptyList(),
    val storyboard: Storyboard? = null,
    val views: Long = -1,
    val description: String = "",
    val live: Boolean = false,
    val facts: VideoFacts = VideoFacts(),
) {
    override fun toString() =
        "Streams(audio=${audio.size}, videoOnly=${videoOnly.size}, muxed=${muxed.size})"
}

internal fun List<Track>.originalFirst() =
    sortedWith(
        compareByDescending<Track> { it.original }
            .thenByDescending { it.channels <= 2 }
            .thenByDescending { it.codecs == "opus" && it.bitrate in 100_000..200_000 }
            .thenByDescending { it.bitrate }
    )
