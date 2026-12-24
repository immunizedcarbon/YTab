package de.ytab.app

import de.ytab.core.Video
import de.ytab.playback.NowPlaying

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
