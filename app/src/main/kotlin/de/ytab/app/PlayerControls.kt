package de.ytab.app

import android.app.Activity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.*
import de.ytab.playback.*
import de.ytab.youtube.Chapter
import kotlinx.coroutines.delay

/** Shared by touch gestures, the timeline and the dialogs for a single playback item. */
internal class PlayerOverlay(latest: State<NowPlaying>, val remote: Boolean) {
    val now by latest
    val live by derivedStateOf(structuralEqualityPolicy()) { now.streams?.live == true }
    val canSeek by
        derivedStateOf(structuralEqualityPolicy()) {
            now.phase.allowsSeeking && now.duration > 0 && (!live || !remote && now.dvr)
        }
    var visible by mutableStateOf(true)
    var panel by mutableIntStateOf(0)
    var seeking by mutableStateOf<Long?>(null)
    val scrubbing by derivedStateOf(structuralEqualityPolicy()) { seeking != null }
    var notice by mutableStateOf("")

    // The native rail consumes every position update. Labels only need whole seconds.
    val elapsedSeconds by
        derivedStateOf(structuralEqualityPolicy()) {
            val time =
                when {
                    !live -> seeking ?: now.position
                    else ->
                        seeking?.let { now.duration - it }
                            ?: now.liveOffsetMs?.takeUnless { now.atLiveEdge }
                }
            (time ?: 0L).coerceAtLeast(0L) / 1000L
        }
}

@Composable
internal fun Controls(
    vm: MainModel,
    session: Playback,
    now: NowPlaying,
    activity: Activity,
    chapters: List<Chapter>,
    remote: Boolean,
    tablet: Boolean,
) {
    val latest = rememberUpdatedState(now)
    val overlay = remember(remote) { PlayerOverlay(latest, remote) }
    val phase = now.phase
    val playing = now.playing
    val wantsPlayback = now.wantsPlayback
    val speedHeld = now.speedHeld
    val aspectRatio = now.videoAspectRatio
    val canAdvance = now.queue.isNotEmpty() && (!remote || vm.castPicker.controller.canReplace)
    LaunchedEffect(phase) {
        if (
            phase == Phase.Paused ||
                phase == Phase.Ended ||
                phase == Phase.WaitingForNetwork ||
                phase is Phase.Failed
        )
            overlay.visible = true
    }
    CompositionLocalProvider(LocalContentColor provides Color.White) {
        val gestures =
            if (phase.restricted) Modifier
            else Modifier.playerGestures(vm, session, activity, overlay)
        Box(Modifier.fillMaxSize().then(gestures)) {
            AnimatedVisibility(
                visible = overlay.visible || overlay.scrubbing,
                enter = fadeIn(tween(160)),
                exit = fadeOut(tween(230)),
            ) {
                // Keep the open menu in place until the entire overlay has faded out.
                var more by remember { mutableStateOf(false) }
                if (
                    overlay.visible &&
                        playing &&
                        !remote &&
                        !overlay.scrubbing &&
                        overlay.panel == 0 &&
                        !vm.castPicker.visible
                ) {
                    LaunchedEffect(more) {
                        delay(3300)
                        overlay.visible = false
                    }
                }
                BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black.copy(.35f))) {
                    // Inset the edge controls only. An asymmetric cutout must not shift Play.
                    val full = vm.full
                    val cutout = WindowInsets.displayCutout.asPaddingValues()
                    val direction = LocalLayoutDirection.current
                    val side =
                        if (!full) 6.dp
                        else
                            maxOf(
                                if (maxWidth > maxHeight) 28.dp else 12.dp,
                                cutout.calculateLeftPadding(direction),
                                cutout.calculateRightPadding(direction),
                            )
                    val top = if (full) maxOf(8.dp, cutout.calculateTopPadding()) else 0.dp
                    val bottom =
                        when {
                            !full -> 0.dp
                            maxHeight > maxWidth -> {
                                // Place the timeline just below a letterboxed picture.
                                val bar = (maxHeight - maxWidth / aspectRatio) / 2
                                maxOf(8.dp, cutout.calculateBottomPadding(), bar - 54.dp)
                            }
                            else -> maxOf(8.dp, cutout.calculateBottomPadding())
                        }
                    if (!overlay.scrubbing) {
                        PlayerMenu(
                            vm,
                            session,
                            overlay,
                            tablet,
                            chapters.isNotEmpty(),
                            (maxWidth - side * 2).value / LocalDensity.current.fontScale,
                            more,
                            { more = !more },
                            Modifier.align(Alignment.TopCenter)
                                .padding(start = side, top = top, end = side),
                        )
                        if (!more)
                            Box(Modifier.align(Alignment.Center)) {
                                TransportControls(
                                    session,
                                    vm.castPicker.connecting,
                                    phase,
                                    wantsPlayback,
                                    canAdvance,
                                    overlay.live,
                                )
                            }
                    }
                    if (!phase.restricted) {
                        PlayerTimeline(vm, session, overlay, chapters, side, bottom)
                    } else if (full) {
                        Box(
                            Modifier.align(Alignment.BottomEnd).padding(end = side, bottom = bottom)
                        ) {
                            PlayerIcon(Icons.Default.FullscreenExit, R.string.fullscreen) {
                                vm.full = false
                            }
                        }
                    }
                }
            }
            GestureNotice(overlay, speedHeld)
        }
    }
    if (overlay.panel != 0) PlayerDialog(vm, session, overlay, chapters)
}

@Composable
private fun TransportControls(
    session: Playback,
    connecting: Boolean,
    phase: Phase,
    wantsPlayback: Boolean,
    canAdvance: Boolean,
    live: Boolean,
) {
    val notice = phase.notice
    when {
        connecting ||
            phase == Phase.Buffering ||
            phase == Phase.Resolving ||
            phase == Phase.Preparing -> CircularProgressIndicator(color = Color.White)
        notice != null -> PlaybackNotice(phase, notice, session, canAdvance)
        else ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (canAdvance && !live)
                    PlayerIcon(Icons.Default.SkipPrevious, R.string.previous) { session.seek(0) }
                else if (canAdvance) Spacer(Modifier.width(44.dp))
                IconButton(onClick = session::toggle, modifier = Modifier.size(64.dp)) {
                    val pause = wantsPlayback && phase != Phase.Ended
                    Icon(
                        when {
                            phase == Phase.Ended -> Icons.Default.Replay
                            pause -> Icons.Default.Pause
                            else -> Icons.Default.PlayArrow
                        },
                        stringResource(if (pause) R.string.pause else R.string.play),
                        Modifier.size(54.dp),
                    )
                }
                if (canAdvance) PlayerIcon(Icons.Default.SkipNext, R.string.next) { session.next() }
            }
    }
}

@Composable
internal fun PlayerIcon(icon: ImageVector, label: Int, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, stringResource(label), Modifier.size(25.dp))
    }
}
