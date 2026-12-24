package de.ytab.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import de.ytab.core.Clip
import de.ytab.core.Video
import de.ytab.playback.LocalMedia
import de.ytab.playback.NowPlaying
import de.ytab.playback.Phase
import de.ytab.playback.Playback
import de.ytab.youtube.*
import java.text.NumberFormat
import kotlinx.coroutines.delay

internal data class ShareTarget(val id: String, val seconds: Long) {
    val url
        get() = "https://youtu.be/$id"

    val timedUrl
        get() = "$url?t=$seconds"
}

internal fun shareVideo(context: Context, vm: MainModel, now: NowPlaying) {
    val video = now.video ?: return
    val session =
        vm.session.value?.takeIf { vm.preview?.page !== now && it.state.value.video?.id == video.id }
    val position =
        when {
            now.streams?.live == true -> 0L
            session == null -> now.position
            session.cast.active -> vm.castPicker.controller.position
            else -> session.player.currentPosition
        }
    val target = ShareTarget(video.id, position.coerceAtLeast(0L) / 1000)
    if (target.seconds == 0L) share(context, target.url) else vm.shareTarget = target
}

@Composable
internal fun ShareDialog(vm: MainModel, target: ShareTarget) {
    val context = LocalContext.current
    ChoiceDialog(R.string.share, { vm.shareTarget = null }) {
        Choice(stringResource(R.string.share_beginning)) {
            vm.shareTarget = null
            share(context, target.url)
        }
        Choice(stringResource(R.string.share_at, clock(target.seconds * 1000))) {
            vm.shareTarget = null
            share(context, target.timedUrl)
        }
    }
}

@Composable
internal fun Avatar(url: String, size: Dp, modifier: Modifier = Modifier) {
    val bounds = modifier.size(size).clip(CircleShape)
    if (url.isNotBlank()) AsyncImage(url, null, bounds, contentScale = ContentScale.Crop)
    else
        Icon(
            Icons.Default.AccountCircle,
            null,
            bounds,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
}

private enum class WatchTab(val label: Int, val icon: ImageVector) {
    Comments(R.string.comments, Icons.AutoMirrored.Filled.Comment),
    Related(R.string.related, Icons.Default.ArtTrack),
    Description(R.string.description, Icons.Default.Description),
}

private val sideTabs = listOf(WatchTab.Comments, WatchTab.Related)

@Composable
internal fun Details(
    vm: MainModel,
    session: Playback,
    now: NowPlaying,
    video: Video,
    details: VideoDetails?,
    chapters: List<Chapter>,
    remote: Boolean,
    seek: (Long) -> Unit,
    popup: () -> Unit,
    tabletVideo: DpSize?,
) {
    var expanded by rememberSaveable(video.id) { mutableStateOf(false) }
    val header: @Composable () -> Unit = {
        VideoHeader(
            vm,
            session,
            video,
            details,
            now,
            remote,
            popup,
            expanded,
            tabletVideo != null,
        ) {
            expanded = !expanded
        }
    }
    val description: @Composable () -> Unit = { Description(vm, details, now, chapters, seek) }
    Row(Modifier.fillMaxSize()) {
        if (tabletVideo != null) {
            // Only the space below the video scrolls. Leave the video itself free for gestures.
            FadingColumn(
                Modifier.width(tabletVideo.width).fillMaxHeight().padding(top = tabletVideo.height)
            ) {
                item("header") { header() }
                if (now.local == null) item("description") { description() }
            }
            VerticalDivider(thickness = Dp.Hairline)
        }
        if (now.local == null)
            WatchPages(vm, now, details, if (tabletVideo == null) header else null, description)
        else if (tabletVideo == null)
            FadingColumn(Modifier.fillMaxSize()) { item("header") { header() } }
        else OfflineInfo(vm, video, now)
    }
}

@Composable
private fun OfflineInfo(vm: MainModel, video: Video, now: NowPlaying) {
    val missing by vm.unavailableIds.collectAsStateWithLifecycle()
    val gone = video.id in missing
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        val compact = maxWidth.value / LocalDensity.current.fontScale < 320f
        Row(
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLow, VideoThumbnailShape)
                .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f)
                    .clickable(
                        enabled = video.channelId.isNotBlank() && video.channel.isNotBlank()
                    ) {
                        vm.channel(video)
                    }
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    if (now.audioOnly) Icons.Default.Headphones else Icons.Default.Movie,
                    null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(Modifier.padding(start = 10.dp)) {
                    if (video.channel.isNotBlank())
                        Text(
                            video.channel,
                            fontSize = 14.sp,
                            lineHeight = 18.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    Text(
                        if (gone) stringResource(R.string.offline_only)
                        else now.localPlaybackLabel(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp,
                        lineHeight = 17.sp,
                    )
                }
            }
            OnlineCheck(vm, video.id, compact = compact, gone = gone)
        }
    }
}

@Composable
internal fun DetailsLoading() {
    // Drop the pending indicator entirely if the result arrives during the transition.
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(320)
        visible = true
    }
    Box(Modifier.fillMaxWidth().height(52.dp), contentAlignment = Alignment.Center) {
        if (visible) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
    }
}

@Composable
private fun WatchPages(
    vm: MainModel,
    now: NowPlaying,
    details: VideoDetails?,
    header: (@Composable () -> Unit)?,
    description: @Composable () -> Unit,
) {
    val video = now.video ?: return
    val tabs = if (header == null) sideTabs else WatchTab.entries
    val pager = rememberPagerState(initialPage = WatchTab.Related.ordinal) { tabs.size }
    val comments =
        rememberComments(vm, video.id, details, pager.currentPage == WatchTab.Comments.ordinal)
    Column(Modifier.fillMaxSize()) {
        HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth(), key = { tabs[it].name }) { index
            ->
            val current = tabs[index]
            val list = if (current == WatchTab.Comments) comments.list else rememberLazyListState()
            FadingColumn(Modifier.fillMaxSize(), state = list) {
                if (header != null && (current != WatchTab.Comments || !comments.showingReplies))
                    item("header") { header() }
                when (current) {
                    WatchTab.Related -> {
                        if (details?.related.isNullOrEmpty()) {
                            item {
                                if (
                                    details == null &&
                                        (vm.detailsLoading || now.phase == Phase.Resolving)
                                )
                                    DetailsLoading()
                                else
                                    Text(
                                        stringResource(
                                            if (details == null) R.string.error
                                            else R.string.empty_related
                                        ),
                                        Modifier.padding(16.dp),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                            }
                        } else {
                            items(details.related, key = { it.id }) { item ->
                                VideoRow(vm, Clip(item), details.relatedStats[item.id]) {
                                    vm.play(item)
                                }
                            }
                        }
                    }
                    WatchTab.Description -> item { description() }
                    WatchTab.Comments ->
                        if (details?.commentsToken != null) commentItems(vm, comments)
                        else
                            item {
                                if (vm.detailsLoading) DetailsLoading()
                                else
                                    Text(
                                        stringResource(R.string.no_comments),
                                        Modifier.padding(16.dp),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                            }
                }
            }
        }
        HorizontalDivider(thickness = Dp.Hairline)
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
            IconTabs(pager, tabs, { it.label }, { it.icon }, bottom = true)
        }
    }
}

@Composable
private fun VideoHeader(
    vm: MainModel,
    session: Playback,
    video: Video,
    details: VideoDetails?,
    now: NowPlaying,
    remote: Boolean,
    popup: () -> Unit,
    expanded: Boolean,
    tablet: Boolean,
    toggle: () -> Unit,
) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val fallback = now.streams?.views?.takeIf { it >= 0 }
    val views =
        if (!details?.views.isNullOrBlank()) details.views
        else if (fallback != null)
            stringResource(R.string.views, NumberFormat.getIntegerInstance(locale).format(fallback))
        else ""
    val copyTitle = stringResource(R.string.copy_title)
    Row(Modifier.fillMaxWidth().padding(end = 4.dp)) {
        Row(
            Modifier.weight(1f)
                .combinedClickable(
                    onClick = toggle,
                    onLongClickLabel = copyTitle,
                    onLongClick = {
                        context
                            .getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText(copyTitle, video.title))
                    },
                )
                .heightIn(min = 48.dp)
                .padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                video.title,
                Modifier.weight(1f).padding(end = 8.dp),
                fontSize = 15.sp,
                lineHeight = 20.sp,
                maxLines = if (expanded) Int.MAX_VALUE else 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                stringResource(if (expanded) R.string.show_less else R.string.details_expand),
                Modifier.size(20.dp),
            )
        }
        SavedButton(vm, video)
    }
    if (now.local == null && (now.phase is Phase.Failed || now.phase == Phase.WaitingForNetwork))
        OfflineStatus(vm, video)
    if (tablet) VideoActions(vm, session, video, now, remote, popup, expanded, tablet)
    if (now.local != null) {
        if (!tablet) OfflineInfo(vm, video, now)
    } else
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(min = 55.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f)
                    .clickable(enabled = video.channelId.isNotBlank()) { vm.channel(video) }
                    .heightIn(min = 48.dp)
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Avatar(details?.avatar.orEmpty(), 32.dp, Modifier.padding(end = 8.dp))
                Column {
                    Text(
                        video.channel,
                        fontSize = 14.sp,
                        lineHeight = 18.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!details?.subscribers.isNullOrBlank())
                        Text(
                            details.subscribers,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                }
            }
            Column(
                Modifier.widthIn(max = 161.dp).padding(horizontal = 6.dp),
                horizontalAlignment = Alignment.End,
            ) {
                if (views.isNotEmpty())
                    Text(views, fontSize = 13.sp, lineHeight = 17.sp, textAlign = TextAlign.End)
                details?.likes?.takeIf(String::isNotBlank)?.let { likes ->
                    val label = stringResource(R.string.likes, likes)
                    Row(
                        Modifier.padding(top = 6.dp).clearAndSetSemantics {
                            contentDescription = label
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Default.ThumbUp, null, Modifier.size(18.dp))
                        Text(
                            likes,
                            Modifier.padding(start = 5.dp),
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                        )
                    }
                }
            }
        }
    if (!tablet) VideoActions(vm, session, video, now, remote, popup, expanded, tablet)
    HorizontalDivider(Modifier.padding(horizontal = 8.dp), Dp.Hairline)
}

@Composable
private fun VideoActions(
    vm: MainModel,
    session: Playback,
    video: Video,
    now: NowPlaying,
    remote: Boolean,
    popup: () -> Unit,
    expanded: Boolean,
    tablet: Boolean,
) {
    val context = LocalContext.current
    val url = "https://youtu.be/${video.id}"
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth().padding(6.dp)) {
        val scaledWidth = maxWidth.value / fontScale
        val wrap = scaledWidth < 317f
        val restricted = now.phase.restricted
        val preview = vm.preview?.takeIf { it.page === now }
        val youtube = (expanded || restricted) && canOpenYoutube(video.id)
        val links: @Composable RowScope.() -> Unit = {
            DetailAction(Icons.Default.Share, R.string.share) { shareVideo(context, vm, now) }
            DetailAction(Icons.Default.Language, R.string.browser) {
                openInBrowser(context, url, vm)
            }
            if (youtube)
                DetailAction(Icons.Default.SmartDisplay, R.string.open_youtube) {
                    val position = if (now.streams?.live == true) 0 else now.position
                    openExternal(context, youtubeIntent(video.id, position), vm)
                }
        }
        val columns =
            when {
                wrap -> 2
                tablet && now.local != null -> if (scaledWidth < 384f) 2 else 4
                tablet && !remote && scaledWidth < 540f -> 3
                else -> Int.MAX_VALUE
            }
        Column {
            FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = columns) {
                DetailAction(Icons.AutoMirrored.Filled.PlaylistAdd, R.string.quick_add) {
                    vm.saveTo = video
                }
                if (!restricted && (remote || tablet && now.local == null))
                    DetailAction(
                        if (remote) Icons.Default.CastConnected else Icons.Default.Cast,
                        R.string.cast,
                        enabled = remote || vm.castPicker.canCast(now),
                        click = vm.castPicker::open,
                    )
                if (remote || tablet)
                    DetailAction(Icons.AutoMirrored.Filled.QueueMusic, R.string.queue) {
                        vm.go(Page.QUEUE)
                    }
                if (restricted) links()
                if (!restricted && !remote && now.local != LocalMedia.Audio) {
                    DetailAction(
                        if (now.audioOnly) Icons.Default.Videocam else Icons.Default.Headset,
                        if (now.audioOnly) R.string.video else R.string.background,
                    ) {
                        when {
                            preview != null -> vm.startPreview(preview, background = true)
                            now.audioOnly -> session.mode(false)
                            else -> session.playInBackground()
                        }
                    }
                    if (
                        remember(context) {
                            context.packageManager.hasSystemFeature(
                                android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE
                            )
                        }
                    )
                        DetailAction(Icons.Default.PictureInPicture, R.string.popup, click = popup)
                }
                if (now.local == null && !restricted)
                    DetailAction(
                        Icons.Default.FileDownload,
                        R.string.download,
                        enabled = preview != null || now.streams?.live == false,
                    ) {
                        vm.downloadId = video.id
                    }
            }
            if (expanded && !restricted) {
                HorizontalDivider(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), Dp.Hairline)
                FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = if (wrap) 2 else 3) { links() }
            }
        }
    }
}

@Composable
private fun RowScope.DetailAction(
    icon: ImageVector,
    label: Int,
    enabled: Boolean = true,
    click: () -> Unit,
) {
    Column(
        Modifier.weight(1f)
            .heightIn(min = 55.dp)
            .alpha(if (enabled) 1f else .38f)
            .clickable(enabled = enabled, role = Role.Button, onClick = click)
            .padding(vertical = 6.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(24.dp))
        Text(
            stringResource(label),
            Modifier.padding(start = 4.dp, end = 4.dp, top = 2.dp),
            fontSize = 12.sp,
            lineHeight = 15.sp,
            letterSpacing = 0.sp,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun Description(
    vm: MainModel,
    details: VideoDetails?,
    now: NowPlaying,
    chapters: List<Chapter>,
    seek: (Long) -> Unit,
) {
    // The attributed watch text shortens URLs for clickable spans. Keep the full plain text.
    val text = now.streams?.description.orEmpty().ifBlank { details?.description.orEmpty() }
    Column(Modifier.fillMaxWidth().padding(12.dp)) {
        if (!details?.published.isNullOrBlank())
            Text(
                details.published,
                Modifier.padding(bottom = 10.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp,
            )
        if (text.isNotBlank())
            SelectionContainer { Text(text.trim(), fontSize = 14.sp, lineHeight = 21.sp) }
        VideoInformation(vm, now, details)
        if (chapters.isNotEmpty()) {
            InfoHeading(R.string.chapters)
            chapters.forEach { item ->
                Row(
                    Modifier.fillMaxWidth()
                        .clickable(enabled = vm.preview?.page === now || now.phase.allowsSeeking) {
                            seek(item.startMs)
                        }
                        .padding(vertical = 10.dp)
                ) {
                    Text(
                        clock(item.startMs),
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(item.title, Modifier.padding(start = 14.dp), fontSize = 13.sp)
                }
            }
        }
    }
}
