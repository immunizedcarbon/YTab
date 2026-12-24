package de.ytab.playback

import de.ytab.core.AudioPreload
import de.ytab.youtube.Streams
import de.ytab.youtube.Track
import kotlinx.coroutines.*

internal const val MEDIA_CACHE_BYTES = 1L shl 30
internal const val AUDIO_PREFIX_LIMIT = 128L shl 10

internal enum class PreloadAccess {
    Blocked,
    Metered,
    Unmetered,
}

internal sealed interface Preload {
    data class Full(val audio: Track) : Preload

    data class Next(val id: String) : Preload
}

// Stop optional work independently of the player's own buffer and track selection.
internal fun NowPlaying.preloadPlan(
    visible: Boolean,
    mode: AudioPreload,
    access: PreloadAccess,
): Preload? {
    if (
        access == PreloadAccess.Blocked ||
            !wantsPlayback ||
            !canReopenSource ||
            local != null ||
            streams?.live != false
    )
        return null
    if (audioOnly) {
        if (filled || audio == null || audio.length !in 1..MEDIA_CACHE_BYTES) return null
        if (
            mode == AudioPreload.Off ||
                access == PreloadAccess.Metered && mode != AudioPreload.AllNetworks
        )
            return null
        return Preload.Full(audio)
    }
    if (!playing || !visible || access != PreloadAccess.Unmetered) return null
    val next = queue.firstOrNull() ?: return null
    return if (next.id == video?.id) null else Preload.Next(next.id)
}

// About three seconds plus container headers. Bound cache reads even for inaccurate bitrates.
internal fun Track.prefixBytes(): Long =
    minOf(length.coerceAtLeast(0), (bitrate * 3L / 8 + 8192).coerceIn(32L shl 10, AUDIO_PREFIX_LIMIT))

/** One optional cache reader per player. All decisions and callbacks run on the main thread. */
internal class PlaybackPreload(
    private val scope: CoroutineScope,
    private val resolve: suspend (String) -> Streams,
    private val fill: suspend (Track, Long) -> Boolean,
    private val onFilled: (Track) -> Unit,
) {
    private var plan: Preload? = null
    private var request: Job? = null
    private var prepared: Streams? = null

    fun forVideo(id: String): Streams? = prepared?.takeIf { it.video.id == id }

    fun update(next: Preload?) {
        if (plan == next) return
        request?.cancel()
        request = null
        plan = next
        if (next == null) return
        request = scope.launch {
            try {
                when (next) {
                    is Preload.Full -> {
                        if (fill(next.audio, next.audio.length)) {
                            ensureActive()
                            onFilled(next.audio)
                        }
                    }
                    is Preload.Next -> {
                        delay(4000)
                        val streams = forVideo(next.id) ?: resolve(next.id)
                        ensureActive()
                        if (streams.live || streams.video.id != next.id) return@launch
                        prepared = streams
                        val audio = streams.audio.firstOrNull() ?: return@launch
                        val bytes = audio.prefixBytes()
                        if (bytes <= 0) return@launch
                        val _ = fill(audio, bytes)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Optional work must never fail playback or initiate its own retry loop.
            }
        }
    }

    fun reset() {
        update(null)
        prepared = null
    }
}
