package de.ytab.app

import android.view.KeyEvent
import androidx.compose.runtime.*
import de.ytab.cast.Receiver
import de.ytab.playback.NowPlaying
import de.ytab.playback.PlaybackDependencies
import kotlinx.coroutines.*

/** A picker is bound to the displayed video. A connected remote can also be opened from mini. */
internal class CastPickerState(
    private val playback: PlaybackDependencies,
    private val scope: CoroutineScope,
    private val expanded: () -> Boolean,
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

    fun canCast(now: NowPlaying) = expanded() && now.castSource != null

    fun open() {
        val player = playback.session.value ?: return
        val now = player.state.value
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
        if (connecting || controller.receiver.value != null || !valid(player.state.value)) return
        failed = false
        connection =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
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
        val direction =
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> .05f
                KeyEvent.KEYCODE_VOLUME_DOWN -> -.05f
                KeyEvent.KEYCODE_VOLUME_MUTE -> 0f
                else -> return false
            }
        if (playback.session.value?.cast?.active != true || controller.receiver.value == null)
            return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount % 4 == 0) {
            if (direction != 0f) controller.adjustVolume(direction)
            else if (event.repeatCount == 0) controller.muted.value?.let { controller.mute(!it) }
        }
        return true
    }
}
