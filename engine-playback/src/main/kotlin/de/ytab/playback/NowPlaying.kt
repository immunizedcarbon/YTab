package de.ytab.playback

import de.ytab.core.Options
import de.ytab.core.Video
import de.ytab.youtube.Streams
import de.ytab.youtube.Track

enum class LocalMedia {
    Video,
    Audio,
}

data class NowPlaying(
    val video: Video? = null,
    val phase: Phase = Phase.Idle,
    val streams: Streams? = null,
    val audio: Track? = null,
    val picture: Track? = null,
    val audioOnly: Boolean = false,
    val local: LocalMedia? = null,
    val subtitle: String? = null,
    val audioChoices: List<AudioChoice> = emptyList(),
    val subtitleChoices: List<SubtitleChoice> = emptyList(),
    val liveOffsetMs: Long? = null,
    val dvr: Boolean = false,
    val atLiveEdge: Boolean = true,
    val queue: List<Video> = emptyList(),
    val queueLoad: QueueLoad? = null,
    val position: Long = 0,
    val duration: Long = 0,
    val buffered: Long = 0,
    val playing: Boolean = false,
    val wantsPlayback: Boolean = false,
    val speedHeld: Boolean = false,
    val filled: Boolean = false,
    val qualities: List<Track> = emptyList(),
    val automatic: Boolean = true,
    val videoAspectRatio: Float = 16f / 9f,
    internal val started: Boolean = false,
    internal val renderedFrame: Boolean = false,
    internal val explicitStart: Boolean = false,
) {
    val portrait
        get() = videoAspectRatio < 1f

    // Media3 may render a frame while preparing a paused item, or start audio before video.
    val showCover
        get() = audioOnly || !started || !renderedFrame

    internal fun withPlayback(active: Boolean, phase: Phase = this.phase) =
        copy(phase = phase, playing = active, started = started || active)

    internal fun withRemoteProgress(active: Boolean, at: Long): NowPlaying {
        val next = if (active) Phase.Playing else Phase.Paused
        if (phase == next && playing == active && wantsPlayback == active && position == at)
            return this
        return copy(
            phase = next,
            playing = active,
            started = started || active,
            wantsPlayback = active,
            position = at,
        )
    }

    /** Both the picker and the service must agree on the exact playable online source. */
    val castSource: Streams?
        get() {
            val item = streams ?: return null
            if (local != null || item.video.id != video?.id || item.live && item.hls == null)
                return null
            return when (phase) {
                // A local DASH-to-HLS switch leaves the receiver's HLS source unchanged.
                Phase.Preparing -> item.takeIf { it.live }
                Phase.Playing,
                Phase.Paused,
                Phase.Buffering,
                Phase.Seeking -> item
                else -> null
            }
        }

    /** A pending resolution will apply the new selection to fresh streams. */
    internal val canReopenSource: Boolean
        get() =
            streams != null &&
                when (phase) {
                    Phase.Preparing,
                    Phase.Buffering,
                    Phase.Playing,
                    Phase.Paused,
                    Phase.Seeking -> true
                    else -> false
                }

    internal val separateTracks
        get() = streams?.live == false && picture != null && audio != null

    // A shrinking buffer at the end of a fully loaded video is not network starvation.
    internal val adaptivePicture
        get() =
            picture?.takeIf {
                !audioOnly && renderedFrame && streams?.live == false &&
                    (duration <= 0 || buffered < duration)
            }

    // A background request during initial preparation must not wait for video headers.
    internal fun keepSourceForMode(audioSelected: Boolean) =
        streams?.live == true || separateTracks && (!audioOnly || audioSelected)

    // Reselecting a video track in a muxed file can seek its shared audio stream, too.
    // Only the merged pair and DASH can stop loading pictures independently.
    internal fun disableVideo(visible: Boolean, preferDash: Boolean): Boolean {
        if (audioOnly) return true
        if (visible || local != null) return false
        return separateTracks || streams?.useDash(preferDash) == true
    }

    internal fun skipSilence(options: Options) = audioOnly && options.skipSilence

    // ExoPlayer owns one source. Changing offload for a future item restarts the active decoder.
    internal fun allowAudioOffload(options: Options) =
        audioOnly &&
            !separateTracks &&
            !speedHeld &&
            !options.skipSilence &&
            options.speed == 1f &&
            options.pitch == 1f
}
