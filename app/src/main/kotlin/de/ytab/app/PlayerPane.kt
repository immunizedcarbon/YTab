@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.app

import android.content.pm.ActivityInfo
import android.view.WindowInsets as PlatformInsets
import android.view.WindowInsetsController
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.animate
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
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
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withStarted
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
    active: NowPlaying,
    pip: Boolean,
    popup: () -> Unit,
    back: Float,
    insets: MiniPlayerInsets,
) {
    val mini = !vm.expanded && !pip
    val full = vm.full || pip
    val target = if (mini) 1f else 0f
    val motion = remember(full) { PlayerMotion(target) }
    // Keep the inspected cover until the sheet has faded into the actual audio controls.
    var outgoing by remember { mutableStateOf<VideoPreview?>(null) }
    val compact = motion.compact && active.video != null
    val collapsed by remember(motion) { derivedStateOf { motion.progress >= 1f && !motion.dragging } }
    if (!mini || collapsed) SideEffect { outgoing = vm.preview }
    val inspected = if (mini) outgoing else vm.preview
    val preview = inspected.takeUnless { compact }
    val now = preview?.page ?: active
    val raw = now.video ?: return
    // Fullscreen controls use the chapter list. PiP and the mini-player have no chapter controls.
    if (now.local == null && vm.expanded && !pip) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(raw.id, lifecycle) {
            lifecycle.withStarted { vm.loadDetails(raw.id) }
        }
    }
    val details = if (now.local == null) vm.metadata(raw.id) else null
    val restricted = now.phase.restricted
    val video =
        remember(raw, details, restricted, preview) {
            // A shared link can lack both the title and the uploader if playback is denied.
            if (details == null) raw
            else
                raw.copy(
                    title =
                        if (restricted || preview != null) details.title.ifBlank { raw.title }
                        else raw.title,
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
    val activity = LocalActivity.current ?: return
    val window = activity.window
    // Keep Android's previous rotation policy, including user lock and reverse landscape.
    // Multi-window, PiP and large displays may have their own orientation policy.
    val rotate = vm.full && !pip && !activity.isInMultiWindowMode
    val orientation =
        if (now.portrait) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    DisposableEffect(activity, rotate, orientation) {
        val previous = activity.requestedOrientation
        if (rotate) activity.requestedOrientation = orientation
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
        val settling by remember(motion, target) {
            derivedStateOf { !motion.dragging && motion.progress != target }
        }
        LaunchedEffect(motion, target, settling, predictingBack) {
            if (settling && !predictingBack)
                animate(motion.progress, target, animationSpec = navigationTween()) { value, _ ->
                    if (!motion.dragging) motion.progress = value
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
                // Keep both endpoints of the drag fixed when portrait and landscape covers differ.
                inspected?.portrait ?: now.portrait -> portraitHeight(wide, maxHeight, landscape, tablet)
                tablet -> minOf(wide * 9 / 16, maxHeight - 190.dp)
                else -> minOf(wide * 9 / 16, maxHeight * .74f)
            }
        val initialTop = if (landscape && !tablet) (maxHeight - initialHeight) / 2 else 0.dp
        // Keep the gesture on the whole mini bar even as its controls fade away.
        val drag =
            if (full || predictingBack) Modifier
            else Modifier.playerDrag(motion, mini, travel) { vm.expanded = it }
        val divider = MaterialTheme.colorScheme.outlineVariant
        // Keep the viewport fixed. Only the picture changes size while the sheet moves.
        Surface(
            Modifier.fillMaxSize()
                .offset { IntOffset(0, (travel * motion.progress).roundToInt()) }
                .then(if (mini) drag else Modifier)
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
                        .then(if (mini) Modifier else drag)
                ) {
                    val media =
                        if (now.portrait && !full)
                            Modifier.aspectRatio(now.videoAspectRatio).clip(VideoThumbnailShape)
                        else Modifier.fillMaxSize()
                    Box(Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
                        Box(media) {
                            if (preview == null && !now.audioOnly && !remote)
                                VideoSurface(session.player, now.playing)
                            if (remote || now.showCover) {
                                VideoCover(video, now.local != null, now.audioOnly, motion, now.portrait)
                            }
                        }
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
                                if (preview != null) PreviewControls(vm, preview, tablet)
                                else {
                                    if (remote) CastStatus(receiver?.name.orEmpty())
                                    Controls(vm, session, now, activity, chapters, remote, tablet)
                                }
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
                                { at ->
                                    if (preview != null) vm.startPreview(preview, offset = at)
                                    else session.seek(at)
                                },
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

/** The inspected page must never forward a transport gesture to the background player. */
@Composable
private fun PreviewControls(vm: MainModel, preview: VideoPreview, tablet: Boolean) {
    CompositionLocalProvider(LocalContentColor provides Color.White) {
        Box(
            Modifier.fillMaxSize()
                .background(Color.Black.copy(.46f))
                .then(if (vm.full) Modifier.safeDrawingPadding().padding(12.dp) else Modifier)
                .padding(horizontal = 6.dp)
        ) {
            if (!vm.full) {
                PlayerIcon(Icons.Default.KeyboardArrowDown, R.string.minimize_player) {
                    vm.expanded = false
                }
            }
            if (!tablet) {
                Row(Modifier.align(Alignment.TopEnd)) {
                    PlayerIcon(Icons.AutoMirrored.Filled.List, R.string.queue) { vm.go(Page.QUEUE) }
                    PlayerIcon(Icons.Default.Cast, R.string.cast) { vm.castPicker.open() }
                }
            }
            IconButton(
                onClick = { vm.startPreview(preview) },
                modifier = Modifier.align(Alignment.Center).size(64.dp),
            ) {
                Icon(Icons.Default.PlayArrow, stringResource(R.string.play), Modifier.size(54.dp))
            }
            Box(Modifier.align(Alignment.BottomEnd)) {
                PlayerIcon(
                    if (vm.full) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                    R.string.fullscreen,
                ) { vm.full = !vm.full }
            }
        }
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
    portrait: Boolean,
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
                Modifier.aspectRatio(if (portrait) ShortAspect else 16f / 9f),
                contentScale = ContentScale.Crop,
                onError = { if (cover != fallback) failed = true },
            )
        }
    }
}

@Composable
private fun BoxScope.CastStatus(name: String) {
    Text(
        stringResource(R.string.cast_active, name),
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
