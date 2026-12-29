package de.ytab.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import de.ytab.core.Video
import de.ytab.playback.NowPlaying
import de.ytab.youtube.VideoDetails
import de.ytab.youtube.VideoFacts

/** An inspected watch page has no player, media source, queue or watch-history visit of its own. */
internal class VideoPreview(val video: Video, val offset: Long?, val portrait: Boolean) {
    val page =
        NowPlaying(
            video = video,
            position = offset ?: 0L,
            duration = video.durationMs,
            videoAspectRatio = if (portrait) ShortAspect else 16f / 9f,
        )
}

/** Keep at most the playing online title and the page currently being inspected in RAM. */
internal class WatchPages {
    class Entry(val id: String) {
        var details by mutableStateOf<VideoDetails?>(null)
        var facts: VideoFacts? = null
    }

    private var active by mutableStateOf<Entry?>(null)
    var current by mutableStateOf<Entry?>(null)
        private set

    operator fun get(id: String): Entry? =
        current?.takeIf { it.id == id } ?: active?.takeIf { it.id == id }

    fun select(id: String, playing: String?): Entry {
        val selected = get(id) ?: Entry(id)
        active = if (id == playing) selected else playing?.let(::get)
        current = selected
        return selected
    }

    fun retain(playing: String?, preview: String?) {
        if (active?.id != playing) active = playing?.let(::get)
        val selected = current ?: return
        if (selected.id != playing && selected.id != preview) current = null
    }
}

internal enum class VideoSelection {
    Open,
    Inspect,
    ShowCurrent,
}

internal fun NowPlaying.selectVideo(
    selected: Video,
    offset: Long?,
    background: Boolean,
    casting: Boolean,
): VideoSelection =
    when {
        !audioOnly || video == null || casting -> VideoSelection.Open
        local == null && video?.id == selected.id && offset == null -> VideoSelection.ShowCurrent
        background -> VideoSelection.Open
        else -> VideoSelection.Inspect
    }
