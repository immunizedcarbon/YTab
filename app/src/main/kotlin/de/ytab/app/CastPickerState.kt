package de.ytab.app

import android.view.KeyEvent
import androidx.compose.runtime.*
import de.ytab.cast.Receiver
import de.ytab.playback.NowPlaying
import de.ytab.playback.Phase
import de.ytab.playback.PlaybackDependencies
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.*

/** A picker is bound to the displayed video. A connected remote can also be opened from mini. */
internal class CastPickerState(
    private val playback: PlaybackDependencies,
    private val scope: CoroutineScope,
    private val expanded: () -> Boolean,
    private val preview: () -> VideoPreview?,
    private val prepare: (VideoPreview) -> Unit,
) {
    private sealed interface Target {
        data class Video(val id: String) : Target

        data object Remote : Target
    }

    private var target by mutableStateOf<Target?>(null)
    private var connection by mutableStateOf<Job?>(null)
    var failed by mutableStateOf(false)
    val controller
        get() = playback.casting

    val visible
        get() = target != null

    val controls
        get() = target == Target.Remote

    val connecting
        get() = connection != null

    fun canCast(now: NowPlaying) =
        expanded() && (now.castSource != null || preview()?.page === now)

    fun open() {
        val player = playback.session.value ?: return
        val now = preview()?.page ?: player.state.value
        if (connecting) return
        failed = false
        target =
            when {
                player.cast.active && controller.receiver.value != null -> Target.Remote
                canCast(now) -> Target.Video(requireNotNull(now.video).id)
                else -> null
            }
    }

    fun valid(now: NowPlaying) =
        when (val item = target) {
            Target.Remote -> controller.receiver.value != null
            is Target.Video -> item.id == now.video?.id && (connecting || canCast(now))
            null -> false
        }

    fun close() {
        target = null
        connection?.cancel()
        connection = null
    }

    fun connect(receiver: Receiver) {
        val video = target as? Target.Video ?: return
        val player = playback.session.value ?: return
        val selection = preview()
        if (connecting || controller.receiver.value != null || !valid(selection?.page ?: player.state.value))
            return
        failed = false
        connection =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    // Discovery and dismissing the picker leave audio alone. Only a confirmed
                    // receiver may take over. Never fall back to casting the previous title.
                    if (selection != null) {
                        prepare(selection)
                        val ready = withTimeoutOrNull(20_000) {
                            player.state.first {
                                it.video?.id != video.id || it.castSource != null ||
                                    it.phase is Phase.Failed || it.phase == Phase.WaitingForNetwork ||
                                    it.streams?.let { streams -> streams.live && streams.hls == null } == true
                            }
                        }
                        check(ready?.castSource?.video?.id == video.id && playback.session.value === player)
                    }
                    player.cast.connect(receiver, video.id)
                    ensureActive()
                    target = null
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ensureActive()
                    failed = true
                } finally {
                    if (connection === coroutineContext.job) connection = null
                }
            }
        connection?.start()
    }

    fun disconnect() {
        close()
        controller.disconnect()
    }

    fun volumeKey(event: KeyEvent): Boolean {
        val cast = playback.session.value?.cast ?: return false
        if (!cast.active || controller.receiver.value == null) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN ->
                if (down && event.repeatCount % 4 == 0)
                    cast.stepVolume(event.keyCode == KeyEvent.KEYCODE_VOLUME_UP)
            KeyEvent.KEYCODE_VOLUME_MUTE ->
                if (down && event.repeatCount == 0) controller.muted.value?.let { controller.mute(!it) }
            else -> return false
        }
        return true
    }
}
