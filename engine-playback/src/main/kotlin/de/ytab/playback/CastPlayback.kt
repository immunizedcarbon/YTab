@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import android.media.AudioManager
import android.media.VolumeProvider
import android.media.session.MediaController
import androidx.media3.session.MediaSession
import de.ytab.cast.QueueStart
import de.ytab.cast.Receiver
import de.ytab.youtube.FormatChangedException
import de.ytab.youtube.Streams
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Owned by the playback service. Dismissing an Activity cannot orphan the receiver or relay. */
class CastPlayback
internal constructor(
    private val playback: Playback,
    private val deps: PlaybackDependencies,
    private val scope: CoroutineScope,
    internal val session: MediaSession,
) {
    private val controller
        get() = deps.casting

    private val now
        get() = playback.state.value

    private val localEndpoint = session.player
    private var output: RemotePlayer? = null
    private var connecting: Job? = null
    private var monitor: Job? = null
    private var transition: Job? = null
    private val errors = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val queueErrors = errors.asSharedFlow()
    val active
        get() = output != null

    private val systemController by lazy(LazyThreadSafetyMode.NONE) {
        MediaController(deps.context, session.platformToken)
    }

    // The platform may still report local playback during a handoff. Never adjust the phone
    // while the picker or the video surface is controlling the receiver.
    private fun remoteOutput() =
        systemController.playbackInfo.takeIf {
            it.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE &&
                it.volumeControl == VolumeProvider.VOLUME_CONTROL_ABSOLUTE && it.maxVolume > 0
        }

    fun stepVolume(raise: Boolean) {
        if (!active || controller.volumeLevel.value == null) return
        if (remoteOutput() == null)
            controller.adjustVolume(if (raise) REMOTE_VOLUME_STEP else -REMOTE_VOLUME_STEP)
        else systemController.adjustVolume(
            if (raise) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI,
        )
    }

    fun setVolume(level: Float) {
        if (!active || controller.volumeLevel.value == null) return
        val output = remoteOutput()
        if (output == null) controller.volume(level)
        else systemController.setVolumeTo(
            (level.coerceIn(0f, 1f) * output.maxVolume).roundToInt(),
            AudioManager.FLAG_SHOW_UI,
        )
    }

    internal val changingItem
        get() = transition?.isActive == true

    suspend fun connect(device: Receiver, videoId: String) {
        val local = playback.player
        val initial = requireNotNull(now.castSource)
        check(!active && initial.video.id == videoId)
        val request = currentCoroutineContext().job
        connecting?.cancel()
        connecting = request
        val resume = local.playWhenReady
        local.pause()
        // The receiver's HLS window has a different origin and extent from local DASH.
        val at = if (initial.live) 0L else now.position
        val selected = now.audio
        try {
            val streams =
                load(initial) {
                    controller.connect(
                        device,
                        it.forCast(selected),
                        selected?.language,
                        at,
                        autoplay = resume,
                    )
                }
            currentCoroutineContext().ensureActive()
            check(
                connecting === request &&
                    deps.session.value === playback &&
                    now.streams === initial &&
                    !local.playWhenReady
            )
            check(controller.receiver.value != null)
            controller.keepForNext(now.keepForNext)
            val remote = RemotePlayer(playback, controller)
            session.setPlayer(remote)
            output = remote
            playback.beginRemote(streams)
            monitor = scope.launch {
                combine(
                        controller.receiver,
                        controller.playing,
                        controller.positionMs,
                        controller.volumeLevel,
                        controller.muted,
                    ) { receiver, _, _, _, _ ->
                        receiver
                    }
                    .takeWhile { it != null }
                    .collect {
                        if (transition?.isActive != true) {
                            playback.remoteProgress()
                            remote.refresh()
                        }
                    }
                if (output === remote) {
                    val finished = controller.finished
                    detach()
                    playback.returnToLocal(finished)
                }
            }
        } catch (e: Exception) {
            if (connecting === request) {
                if (active) detach() else controller.disconnect()
                if (
                    resume &&
                        e !is CancellationException &&
                        deps.session.value === playback &&
                        now.streams === initial
                )
                    local.play()
            }
            throw e
        } finally {
            if (connecting === request) connecting = null
        }
    }

    private suspend fun load(initial: Streams, action: suspend (Streams) -> Unit): Streams {
        try {
            action(initial)
            return initial
        } catch (_: FormatChangedException) {
            val refreshed = deps.youtube.resolve(initial.video.id)
            action(refreshed)
            return refreshed
        }
    }

    internal fun next(index: Int, start: QueueStart = QueueStart.Play) {
        val item = now.queue.getOrNull(index) ?: return
        val remote = output ?: return
        if (changingItem) return
        if (!controller.canReplace) {
            errors.tryEmit(Unit)
            return
        }
        transition = scope.launch {
            val finished = controller.awaitingNext.value
            try {
                val next = deps.youtube.resolve(item.id)
                val selected = next.audio.matchingAudio(now.audio)
                val streams =
                    load(next) {
                        ensureActive()
                        check(
                            output === remote &&
                                controller.replace(
                                    it.forCast(selected),
                                    selected?.language,
                                    start = start,
                                )
                        )
                    }
                val qualities = playback.availableQualities(streams)
                ensureActive()
                check(output === remote)
                playback.changeRemote(streams, index, selected, finished, qualities)
                queueChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                errors.tryEmit(Unit)
                if (finished || controller.awaitingNext.value) controller.disconnect()
                else if (output === remote) remote.refresh()
            }
        }
    }

    internal fun queueChanged() {
        controller.keepForNext(now.keepForNext)
        output?.refresh()
        // FINISHED may have arrived while the following playlist page was still in flight.
        if (controller.awaitingNext.value && now.queue.isNotEmpty()) next(0)
    }

    internal fun detach() {
        val attempt = connecting
        connecting = null
        if (attempt != null) {
            attempt.cancel()
            controller.disconnect()
        }
        val player = output ?: return
        output = null
        monitor?.cancel()
        transition?.cancel()
        controller.keepForNext(false)
        controller.disconnect()
        session.setPlayer(localEndpoint)
        player.release()
    }

    init {
        scope.launch {
            controller.awaitingNext.collect { if (it && active) next(0) }
        }
    }
}
