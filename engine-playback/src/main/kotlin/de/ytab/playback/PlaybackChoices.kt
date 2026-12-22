@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import androidx.media3.common.C
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import de.ytab.youtube.Streams
import de.ytab.youtube.Track

data class AudioChoice(
    val id: String,
    val language: String?,
    val label: String,
    val original: Boolean,
    val track: Track?,
    val selected: Boolean,
)

data class SubtitleChoice(
    val id: String,
    val language: String?,
    val label: String,
    val automatic: Boolean,
    val selected: Boolean,
)

// Length prefixes keep arbitrary localized labels and IDs unambiguous. Transfer.language
// used to contain a plain language tag. The version marker distinguishes new jobs from those.
private const val EDITION = "audio:v1:"

internal val Track.edition: String
    get() =
        "$EDITION${audioId.length}:$audioId${language?.length ?: -1}:${language.orEmpty()}:$original:$label"

internal fun List<Track>.transferAudio(itag: Int, key: String?): Track? = singleOrNull {
    it.itag == itag &&
        if (key?.startsWith(EDITION) == true) it.edition == key else it.language == key
}

/** A muxed file or HLS master cannot guarantee the edition selected from adaptive audio. */
internal fun Streams.forCast(selected: Track?): Streams {
    if (live || selected == null) return this
    val key = selected.edition
    val matching = audio.filter { it.edition == key }
    require(matching.isNotEmpty()) { "Selected audio no longer available" }
    return if (matching.size == audio.size) this
    else copy(audio = matching, muxed = emptyList(), hls = null)
}

/** Multiple dubs and audio-description tracks can share an itag and a language. */
internal fun List<Track>.matchingAudio(wanted: Track?): Track? {
    if (wanted == null) return firstOrNull()
    val key = wanted.edition
    val same = filter { it.edition == key }
    return same.firstOrNull { it.cacheKey == wanted.cacheKey }
        ?: same.firstOrNull { it.itag == wanted.itag }
        ?: same.firstOrNull()
        ?: firstOrNull {
            wanted.audioId.isNotBlank() &&
                it.audioId == wanted.audioId &&
                it.original == wanted.original
        }
        ?: firstOrNull { it.language == wanted.language && it.original == wanted.original }
        ?: firstOrNull { it.language == wanted.language }
        ?: firstOrNull()
}

internal fun Streams.audioChoices(selected: Track?) = audio.mapIndexed { i, t ->
    AudioChoice(
        "audio:$i:${t.itag}:${t.audioId}",
        t.language,
        t.label,
        t.original,
        t,
        t == selected,
    )
}

internal fun Streams.captionChoices(selected: String?) = subtitles.map {
    SubtitleChoice(it.id, it.language, it.label, it.automatic, it.id == selected)
}

/** A Media3 track group combines adaptive renditions belonging to the same language. */
internal class ManifestChoice(
    val id: String,
    private val group: Tracks.Group,
    private val supported: List<Int>,
) {
    private val format = group.getTrackFormat(supported.first())
    val selection
        get() = TrackSelectionOverride(group.mediaTrackGroup, supported)

    val selected
        get() = group.isSelected

    fun audio() =
        AudioChoice(
            id,
            format.language,
            format.label.orEmpty(),
            format.roleFlags and C.ROLE_FLAG_MAIN != 0,
            null,
            selected,
        )

    fun caption() = SubtitleChoice(id, format.language, format.label.orEmpty(), false, selected)
}

internal fun Tracks.manifestChoices(type: Int) = groups.mapIndexedNotNull { i, group ->
    if (group.type != type) return@mapIndexedNotNull null
    val supported = (0 until group.length).filter { group.isTrackSupported(it) }
    if (supported.isEmpty()) return@mapIndexedNotNull null
    val format = group.getTrackFormat(supported.first())
    val id = "manifest:$type:$i:${format.language}:${format.roleFlags}"
    ManifestChoice(id, group, if (group.isAdaptiveSupported) supported else supported.take(1))
}
