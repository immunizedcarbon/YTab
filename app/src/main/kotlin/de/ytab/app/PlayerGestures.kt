package de.ytab.app

import android.app.Activity
import android.media.AudioManager
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.dp
import de.ytab.playback.Playback
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlinx.coroutines.delay

/** Return the vertical motion beyond touch slop, or null while the controls may own the drag. */
internal fun playerDragStart(distance: Offset, slop: Float, mini: Boolean): Float? {
    if (mini) {
        // Claim both axes on the mini bar so a diagonal swipe cannot open the drawer.
        val length = distance.getDistance()
        return if (length <= slop) null else distance.y * (1f - slop / length)
    }
    // Reserve seeking for clearly horizontal strokes. Recheck if the finger turns down later.
    val vertical = abs(distance.y)
    if (vertical <= slop || abs(distance.x) > 2f * vertical) return null
    return distance.y - sign(distance.y) * slop
}

/** A cancelled drag always settles back to the last committed player state. */
internal fun Modifier.playerDrag(
    motion: PlayerMotion,
    mini: Boolean,
    travel: Float,
    expand: (Boolean) -> Unit,
) = pointerInput(motion, mini, travel) {
    val tracker = VelocityTracker()
    awaitEachGesture {
        // Intercept before the native SeekBar and the horizontal detector, including on release.
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        tracker.resetTracking()
        tracker.addPosition(down.uptimeMillis, Offset.Zero)
        var distance = Offset.Zero
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.singleOrNull()
                if (change == null || change.id != down.id) {
                    // A second finger cancels the gesture, including any pending seek.
                    event.changes.forEach { it.consume() }
                    while (currentEvent.changes.any { it.pressed })
                        awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                    break
                }
                if (change.isConsumed) break
                // Track deltas because the surface itself moves under the finger.
                val delta = change.positionChange()
                distance += delta
                tracker.addPosition(change.uptimeMillis, distance)
                val dy =
                    if (motion.dragging) delta.y
                    else playerDragStart(distance, viewConfiguration.touchSlop, mini)
                if (dy == null) {
                    if (!change.pressed) break
                    continue
                }
                change.consume()
                motion.dragging = true
                motion.progress = (motion.progress + dy / travel).coerceIn(0f, 1f)
                if (!change.pressed) {
                    val velocity = tracker.calculateVelocity().y
                    expand(motion.expandedOnRelease(mini, travel / density, velocity / density))
                    break
                }
            }
        } finally {
            // A resize or a change of mode can dispose the pointer handler mid-gesture.
            motion.dragging = false
        }
    }
}

/**
 * The pointer handlers keep the same lifetime while the playhead advances or a drag changes the UI.
 */
internal fun Modifier.playerGestures(
    vm: MainModel,
    session: Playback,
    activity: Activity,
    overlay: PlayerOverlay,
): Modifier =
    pointerInput(session, overlay) {
            detectTapGestures(
                onTap = { overlay.visible = !overlay.visible },
                onDoubleTap = { point ->
                    if (point.x in size.width * .35f..size.width * .65f) session.toggle()
                    else if (overlay.canSeek) {
                        val forward = point.x > size.width / 2f
                        session.seek(overlay.now.position + if (forward) 10000 else -10000)
                        overlay.notice = if (forward) "+10 s" else "−10 s"
                    }
                },
                onLongPress = { if (!overlay.remote) session.holdSpeed(true) },
                onPress = {
                    try {
                        tryAwaitRelease()
                    } finally {
                        session.holdSpeed(false)
                    }
                },
            )
        }
        .then(if (vm.full) Modifier.levelGestures(activity, vm, session, overlay) else Modifier)
        .pointerInput(session, overlay) {
            var start = 0L
            var distance = 0f
            detectHorizontalDragGestures(
                onDragStart = {
                    start = overlay.now.position
                    distance = 0f
                },
                onDragEnd = {
                    if (overlay.canSeek) overlay.seeking?.let(session::seek)
                    overlay.seeking = null
                },
                onDragCancel = { overlay.seeking = null },
            ) { change, dx ->
                change.consume()
                if (!overlay.canSeek) return@detectHorizontalDragGestures
                distance += dx
                overlay.seeking =
                    (start + (120000f * distance / size.width).toLong()).coerceIn(
                        0L,
                        overlay.now.duration,
                    )
                overlay.visible = true
            }
        }

private fun Modifier.levelGestures(
    activity: Activity,
    vm: MainModel,
    session: Playback,
    overlay: PlayerOverlay,
) =
    pointerInput(activity, session, overlay) {
        val audio = activity.getSystemService(AudioManager::class.java)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val window = activity.window
        var slider = 0f
        var left = false
        var adjustable = false
        var volume = 0
        detectVerticalDragGestures(
            onDragEnd = { if (!left && overlay.remote && adjustable) session.cast.setVolume(slider) },
            onDragStart = {
                left = it.x < size.width / 2
                val remoteVolume = vm.castPicker.controller.volumeLevel.value
                adjustable = !overlay.remote || remoteVolume != null
                slider =
                    when {
                        left -> window.attributes.screenBrightness.takeIf { b -> b >= 0 } ?: .5f
                        overlay.remote -> remoteVolume ?: 0f
                        else -> {
                            volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                            volume.toFloat() / max
                        }
                    }
            },
        ) { change, amount ->
            change.consume()
            if (!left && !adjustable) return@detectVerticalDragGestures
            slider = (slider - amount / size.height).coerceIn(0f, 1f)
            if (left) {
                val brightness = slider.coerceAtLeast(.02f)
                if (window.attributes.screenBrightness != brightness)
                    window.attributes = window.attributes.apply { screenBrightness = brightness }
            } else if (!overlay.remote) {
                val step = (max * slider).roundToInt()
                if (step != volume) {
                    volume = step
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, step, 0)
                }
            }
            if (left || !overlay.remote)
                overlay.notice = (if (left) "☀ " else "♪ ") + "${(slider * 100).roundToInt()}%"
        }
    }

@Composable
internal fun BoxScope.GestureNotice(overlay: PlayerOverlay, speedHeld: Boolean) {
    val notice = overlay.notice
    if (notice.isNotBlank()) {
        LaunchedEffect(notice) {
            delay(750)
            overlay.notice = ""
        }
    }
    if (speedHeld || notice.isNotBlank())
        Text(
            if (speedHeld) "2×" else notice,
            Modifier.align(Alignment.Center).background(Color.Black.copy(.8f)).padding(12.dp),
        )
}
