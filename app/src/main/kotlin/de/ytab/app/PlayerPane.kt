@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.app

import android.content.pm.ActivityInfo
import android.view.WindowInsets as PlatformInsets
import android.view.WindowInsetsController
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.animate
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import androidx.media3.ui.SubtitleView
import androidx.media3.ui.compose.ContentFrame
import androidx.media3.ui.compose.SURFACE_TYPE_SURFACE_VIEW
import androidx.media3.ui.compose.state.rememberCuesState
import coil3.compose.AsyncImage
import de.ytab.core.Video
import de.ytab.playback.*
import de.ytab.youtube.Chapter
import kotlin.math.*

@Composable
internal fun BoxScope.PlayerPane(
    vm: MainModel,
    session: Playback,
    now: NowPlaying,
    pip: Boolean,
    popup: () -> Unit,
    back: Float,
    insets: MiniPlayerInsets,
) {
    val raw = now.video ?: return
    LaunchedEffect(raw.id, now.local, vm.expanded) {
        if (now.local == null && vm.expanded) vm.loadDetails(raw.id)
    }
    val details = if (now.local == null) vm.metadata(raw.id) else null
    val restricted = now.phase.restricted
    val video =
        remember(raw, details, restricted) {
            // A shared link can lack both the title and the uploader if playback is denied.
            if (details == null) raw
            else
                raw.copy(
                    title = if (restricted) details.title.ifBlank { raw.title } else raw.title,
                    channel = raw.channel.ifBlank { details.channel },
                    channelId = raw.channelId.ifBlank { details.channelId },
                )
        }
    val pages = key(video.id, now.local) { rememberSaveableStateHolder() }
    val chapters =
        remember(now.streams, details) {
            details?.chapters?.takeIf { it.isNotEmpty() }
                ?: now.streams?.chapters.orEmpty().map { Chapter(it.first, it.second) }
        }
    val receiver by vm.castPicker.controller.receiver.collectAsStateWithLifecycle()
    val remote = receiver != null
    val canPause =
        now.wantsPlayback &&
            now.phase != Phase.Ended &&
            now.phase !is Phase.Failed &&
            now.phase != Phase.WaitingForNetwork
    val mini = !vm.expanded && !pip
    val full = vm.full || pip
    val activity = LocalActivity.current ?: return
    val window = activity.window
    // Keep Android's previous rotation policy, including user lock and reverse landscape.
    // Multi-window, PiP and large displays may have their own orientation policy.
    val rotate = vm.full && !pip && !activity.isInMultiWindowMode
    DisposableEffect(activity, rotate) {
        val previous = activity.requestedOrientation
        if (rotate) activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose { if (rotate) activity.requestedOrientation = previous }
    }
    DisposableEffect(full, mini) {
        if (full) {
            window.insetsController?.systemBarsBehavior =
                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            window.insetsController?.hide(PlatformInsets.Type.systemBars())
        }
        onDispose {
            if (full) window.insetsController?.show(PlatformInsets.Type.systemBars())
            window.attributes = window.attributes.apply { screenBrightness = -1f }
        }
    }
    val target = if (mini) 1f else 0f
    // A selected video can replace a minimized item. Keep its actual starting position.
    val motion = remember(full) { PlayerMotion(target) }
    val predictingBack = !full && back > 0f
    // Settle from the last preview, including when a predictive back gesture is cancelled.
    if (predictingBack) SideEffect { motion.progress = back }
    // Fade the status bar and the header underneath together, including a cancelled back gesture.
    if (!full)
        Spacer(
            Modifier.matchParentSize().drawBehind {
                val opacity = motion.headerShade
                if (opacity > 0f) drawRect(Color.Black, alpha = opacity)
            }
        )
    val surface = MaterialTheme.colorScheme.surface
    val bar = MaterialTheme.colorScheme.surfaceContainerLow
    BoxWithConstraints(
        Modifier.fillMaxSize()
            .then(if (full) Modifier else Modifier.safeDrawingPadding().clipToBounds())
    ) {
        val density = LocalDensity.current
        val miniHeight = minOf(MiniPlayerHeight, maxHeight)
        val travel = with(density) { (maxHeight - miniHeight).toPx().coerceAtLeast(1f) }
        var dragging by remember(video.id, full) { mutableStateOf(false) }
        LaunchedEffect(target, dragging, predictingBack, full, video.id) {
            if (!dragging && !predictingBack && motion.progress != target)
                animate(motion.progress, target, animationSpec = navigationTween()) { value, _ ->
                    motion.progress = value
                }
        }
        val landscape = !full && maxWidth >= 640.dp && maxWidth > maxHeight
        // A wide but short phone window needs the details beside the player.
        val tablet = landscape && maxWidth >= 840.dp && maxHeight >= 520.dp
        val wide =
            when {
                tablet -> minOf(maxWidth * 5 / 8, maxWidth - 320.dp)
                landscape -> maxWidth - (maxWidth * .4f).coerceIn(320.dp, 520.dp)
                else -> maxWidth
            }
        val miniWidth = (maxWidth - insets.thumbnailStart - insets.controlsEnd).coerceAtLeast(0.dp)
        val bottomWidth = minOf(88.dp, miniWidth * .30f, miniHeight * 16 / 9)
        val bottomHeight = bottomWidth * 9 / 16
        val titleStart = insets.thumbnailStart + bottomWidth
        val bottomTop = (miniHeight - bottomHeight) / 2
        val initialHeight =
            when {
                full -> maxHeight
                tablet -> minOf(wide * 9 / 16, maxHeight - 190.dp)
                else -> minOf(wide * 9 / 16, maxHeight * .74f)
            }
        val initialTop = if (landscape && !tablet) (maxHeight - initialHeight) / 2 else 0.dp
        fun dragBy(dy: Float) {
            motion.progress = (motion.progress + dy / travel).coerceIn(0f, 1f)
        }

        fun settle(velocity: Float) {
            val fling = with(density) { 650.dp.toPx() }
            val threshold = minOf(.32f, with(density) { 148.dp.toPx() } / travel)
            vm.expanded =
                when {
                    velocity > fling -> false
                    velocity < -fling -> true
                    mini -> motion.progress < 1f - threshold
                    else -> motion.progress < threshold
                }
            dragging = false
        }

        // Own both axes on the mini bar. A diagonal upward drag must not move the
        // drawer underneath. Keep the gesture attached while the compact row disappears.
        val miniDrag =
            if (mini)
                Modifier.draggable2D(
                    state = rememberDraggable2DState { dragBy(it.y) },
                    onDragStarted = { dragging = true },
                    onDragStopped = { settle(it.y) },
                )
            else Modifier
        val videoDrag =
            if (!mini && !full)
                Modifier.draggable(
                    state = rememberDraggableState { dragBy(it) },
                    orientation = Orientation.Vertical,
                    onDragStarted = { dragging = true },
                    onDragStopped = { settle(it) },
                )
            else Modifier
        val divider = MaterialTheme.colorScheme.outlineVariant
        // Keep the viewport fixed. Only the picture changes size while the sheet moves.
        Surface(
            Modifier.fillMaxSize()
                .offset { IntOffset(0, (travel * motion.progress).roundToInt()) }
                .then(miniDrag)
                .drawBehind {
                    if (motion.sheetAlpha > 0f) drawRect(surface, alpha = motion.sheetAlpha)
                    if (motion.barAlpha > 0f) {
                        drawRect(bar, alpha = motion.barAlpha)
                        drawRect(divider, size = size.copy(height = 1f), alpha = motion.barAlpha)
                    }
                },
            color = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Box(
                Modifier.fillMaxSize()
                    .then(
                        if (motion.compact) Modifier.clickable { vm.expanded = true } else Modifier
                    )
            ) {
                Box(
                    Modifier.layout { measurable, _ ->
                            // Interpolate both edges from the same drag position. A centered
                            // scale followed by a horizontal slide makes a visible detour.
                            val p = motion.progress
                            val width = lerp(wide, bottomWidth, p)
                            val height = lerp(initialHeight, bottomHeight, p)
                            val x = (insets.thumbnailStart * p).roundToPx()
                            val y = lerp(initialTop, bottomTop, p).roundToPx()
                            val image =
                                measurable.measure(
                                    Constraints.fixed(width.roundToPx(), height.roundToPx())
                                )
                            layout(x + image.width, y + image.height) { image.placeRelative(x, y) }
                        }
                        .graphicsLayer {
                            if (!full) {
                                val corner = VideoCorner * motion.progress
                                shape = RoundedCornerShape(corner, corner, VideoCorner, VideoCorner)
                                clip = true
                            }
                        }
                        .background(Color.Black)
                        .then(videoDrag)
                ) {
                    if (!now.audioOnly && !remote) VideoSurface(session.player, now.playing)
                    if (remote || now.showCover) {
                        VideoCover(video, now.local != null, now.audioOnly, motion)
                    }
                    if (!pip && motion.showControls)
                        key(video.id, remote, now.local) {
                            Box(
                                // Let the controls fade as a unit. Reflowing the menus at each
                                // width breakpoint while the video is moving is distracting.
                                Modifier.matchParentSize()
                                    .requiredSize(wide, initialHeight)
                                    .graphicsLayer {
                                        alpha = motion.controlsAlpha
                                        if (wide > 0.dp && initialHeight > 0.dp) {
                                            scaleX = lerp(wide, bottomWidth, motion.progress) / wide
                                            scaleY =
                                                lerp(initialHeight, bottomHeight, motion.progress) /
                                                    initialHeight
                                        }
                                    }
                            ) {
                                if (remote) CastStatus(vm, receiver?.name.orEmpty())
                                Controls(vm, session, now, activity, chapters, remote, tablet)
                            }
                        }
                }
                if (motion.compact)
                    MiniPlayerControls(
                        vm,
                        session,
                        video.title,
                        now.phase.notice?.let { stringResource(it) }
                            ?: if (now.local != null) now.localPlaybackLabel() else video.channel,
                        if (restricted) null else canPause,
                        remote,
                        (now.queue.isNotEmpty() || now.queueLoad != null) &&
                            miniWidth - bottomWidth >= 230.dp,
                        Modifier.fillMaxWidth()
                            .height(miniHeight)
                            .graphicsLayer { alpha = motion.barAlpha }
                            .padding(start = titleStart, end = insets.controlsEnd),
                        // Keep both text lines at their final width while the buttons stay put.
                        Modifier.clipToBounds().offset {
                            IntOffset(((wide - titleStart) * (1f - motion.progress)).roundToPx(), 0)
                        },
                    )
                else if (!full) {
                    val pane =
                        Modifier.fillMaxSize()
                            .graphicsLayer {
                                alpha = motion.detailsAlpha
                                if (!landscape)
                                    translationY =
                                        (bottomTop + bottomHeight - initialHeight).toPx() *
                                            motion.progress
                            }
                            .padding(
                                start = if (landscape && !tablet) wide else 0.dp,
                                top = if (landscape) 0.dp else initialHeight,
                            )
                    Box(pane) {
                        pages.SaveableStateProvider(video.id) {
                            Details(
                                vm,
                                session,
                                now,
                                video,
                                details,
                                chapters,
                                remote,
                                session::seek,
                                popup,
                                tabletVideo = if (tablet) DpSize(wide, initialHeight) else null,
                            )
                        }
                    }
                }
            }
        }
    }
    if (!full) {
        val local = now.local != null
        Spacer(
            Modifier.align(Alignment.BottomCenter)
                .fillMaxWidth()
                .windowInsetsBottomHeight(WindowInsets.navigationBars)
                .drawBehind {
                    drawRect(if (local) lerpColor(surface, bar, motion.barAlpha) else bar)
                }
        )
    }
}

@Composable
private fun MiniPlayerControls(
    vm: MainModel,
    session: Playback,
    title: String,
    subtitle: String,
    canPause: Boolean?,
    remote: Boolean,
    showQueue: Boolean,
    modifier: Modifier,
    titleMotion: Modifier,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).then(titleMotion).padding(horizontal = 10.dp)) {
            Text(
                title,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (remote) Action(Icons.Default.CastConnected, R.string.cast) { vm.castPicker.open() }
        else if (showQueue)
            Action(Icons.AutoMirrored.Filled.QueueMusic, R.string.queue) {
                vm.go(Page.QUEUE)
            }
        if (canPause != null)
            Action(
                if (canPause) Icons.Default.Pause else Icons.Default.PlayArrow,
                if (canPause) R.string.pause else R.string.play,
                click = session::toggle,
            )
        Action(Icons.Default.Close, R.string.close) {
            vm.castPicker.disconnect()
            session.close()
        }
    }
}

@Composable
private fun VideoSurface(player: Player, playing: Boolean) {
    val modifier = Modifier.fillMaxSize()
    ContentFrame(
        player = player,
        modifier = if (playing) modifier.keepScreenOn() else modifier,
        surfaceType = SURFACE_TYPE_SURFACE_VIEW,
        contentScale = ContentScale.Fit,
        keepContentOnReset = true,
        artwork = null,
        subtitles = {
            val state = rememberCuesState(player)
            AndroidView(
                factory = { context ->
                    SubtitleView(context).apply {
                        setUserDefaultStyle()
                        setUserDefaultTextSize()
                    }
                },
                modifier = Modifier.fillMaxSize(),
                update = { it.setCues(state.cues) },
            )
        },
    )
}

@Composable
private fun BoxScope.VideoCover(
    video: Video,
    local: Boolean,
    audioOnly: Boolean,
    motion: PlayerMotion,
) {
    // Keep the surface attached and opaque behind the cover, including on
    // a change of video while the next thumbnail is still loading.
    Box(Modifier.matchParentSize().background(Color.Black), Alignment.Center) {
        if (local) {
            Icon(
                if (audioOnly) Icons.Default.Headphones else Icons.Default.OfflinePin,
                null,
                Modifier.fillMaxSize(.48f).graphicsLayer { alpha = .25f + .55f * motion.progress },
                tint = Color.White,
            )
        } else {
            val fallback = "https://i.ytimg.com/vi/${video.id}/hqdefault.jpg"
            var failed by remember(video.id, video.thumbnail) { mutableStateOf(false) }
            val cover = video.thumbnail.takeUnless { failed || it.isBlank() } ?: fallback
            AsyncImage(
                cover,
                null,
                Modifier.aspectRatio(16f / 9f),
                contentScale = ContentScale.Crop,
                onError = { if (cover != fallback) failed = true },
            )
        }
    }
}

@Composable
private fun BoxScope.CastStatus(vm: MainModel, name: String) {
    val level by vm.castPicker.controller.volumeLevel.collectAsStateWithLifecycle()
    val muted by vm.castPicker.controller.muted.collectAsStateWithLifecycle()
    val sound =
        when {
            muted == true -> " · " + stringResource(R.string.muted)
            else -> level?.let { " · ${(it * 100).roundToInt()}%" }.orEmpty()
        }
    Text(
        stringResource(R.string.cast_active, name) + sound,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier =
            Modifier.align(Alignment.TopCenter)
                .padding(top = 44.dp, start = 6.dp, end = 6.dp)
                .background(Color.Black.copy(.7f))
                .padding(horizontal = 8.dp),
        fontSize = 13.sp,
        color = Color.White,
    )
}
