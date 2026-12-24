package de.ytab.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import de.ytab.core.*
import de.ytab.youtube.VideoStats
import java.text.DateFormat
import java.util.Date

@Composable
internal fun Browse(vm: MainModel, screen: Screen, page: Page) {
    val singleColumn =
        page == Page.QUEUE ||
            page == Page.DOWNLOADS ||
            page == Page.PLAYLIST && screen.route.remote.isBlank()
    Box(
        Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
            .then(if (singleColumn) Modifier.wrapContentWidth().widthIn(max = 820.dp) else Modifier)
    ) {
        key(page, screen.route.key, screen.route.remote) {
            when (page) {
                Page.CHANNEL -> FeedClock { ChannelScreen(vm, screen) }
                Page.SUBSCRIPTIONS -> Subscriptions(vm)
                Page.LISTS -> Playlists(vm)
                Page.SAVED -> SavedVideos(vm)
                Page.PLAYLIST ->
                    if (screen.route.remote.isBlank()) LocalPlaylist(vm, screen)
                    else RemoteList(vm, screen, page)
                Page.HISTORY -> {
                    val options by vm.options.collectAsStateWithLifecycle()
                    if (!options.watchHistory) Empty(page, R.string.history_disabled)
                    else {
                        val data by
                            vm.visits.collectAsStateWithLifecycle(emptyList<Clip>() to false)
                        val (history, more) = data
                        if (history.isEmpty()) Empty(page, R.string.empty_history)
                        else Videos(vm, history.size, more, page = page) { history[it] }
                    }
                }
                Page.QUEUE -> {
                    val playing by vm.playing.collectAsStateWithLifecycle()
                    QueueVideos(vm, playing) { vm.expanded = true }
                }
                Page.SETTINGS -> SettingsScreen(vm)
                Page.ABOUT -> AboutScreen(vm)
                Page.DONATE -> DonateScreen(vm)
                Page.LICENSES,
                Page.MODULES -> ComponentsScreen(vm, page)
                Page.DOWNLOADS -> Downloads(vm)
                else ->
                    if (page.manual) FeedClock { RemoteList(vm, screen, page) }
                    else RemoteList(vm, screen, page)
            }
        }
    }
}

@Composable
private fun RemoteList(vm: MainModel, screen: Screen, page: Page) {
    if (page == Page.SEARCH && screen.route.key.isEmpty()) {
        val options by vm.options.collectAsStateWithLifecycle()
        if (options.searchHistory) {
            val queries by vm.queries.collectAsStateWithLifecycle(emptyList())
            FadingColumn {
                items(queries) { term ->
                    ListItem(
                        content = { Text(term, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingContent = { Icon(Icons.Default.History, null) },
                        modifier = Modifier.clickable { vm.search(term) },
                    )
                }
            }
        }
        return
    }
    val results = vm.resultsFor(screen, page)
    val pull = remember { mutableStateOf(false) }
    LaunchedEffect(results.loading, pull.value) {
        if (pull.value && !results.loading) {
            // Complete the indicator animation even on an immediate cache hit.
            kotlinx.coroutines.delay(330)
            pull.value = false
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (page.manual) RefreshHeader(vm, results)
        PullToRefreshBox(
            isRefreshing = pull.value || results.refreshing,
            onRefresh = {
                if (page == vm.current.page) {
                    pull.value = true
                    vm.refresh()
                }
            },
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
            if (results.videos.isEmpty() && results.matches.isEmpty()) {
                FadingColumn(Modifier.fillMaxSize()) {
                    item {
                        Box(Modifier.fillParentMaxSize()) {
                            when {
                                results.loading ->
                                    if (!results.refreshing)
                                        CircularProgressIndicator(Modifier.align(Alignment.Center))
                                page.manual ->
                                    Empty(
                                        page,
                                        if (results.updatedMs == 0L) R.string.manual_empty
                                        else R.string.empty_feed,
                                    )
                                results.failed ->
                                    Empty(
                                        page,
                                        if (results.limited) R.string.rate_limit
                                        else R.string.error,
                                    ) {
                                        TextButton({ vm.refresh() }) {
                                            Text(stringResource(R.string.retry))
                                        }
                                    }
                                else ->
                                    Empty(
                                        page,
                                        when (page) {
                                            Page.PLAYLIST -> R.string.empty_playlist
                                            else -> R.string.empty_search
                                        },
                                    ) {
                                        Action(Icons.Default.Refresh, R.string.refresh) {
                                            vm.refresh()
                                        }
                                    }
                            }
                        }
                    }
                }
            } else
                Videos(vm, results.videos.size, results = results, page = page) {
                    Clip(results.videos[it])
                }
            if (results.refreshing && (page == Page.FEED || page == Page.GROUP)) {
                LinearProgressIndicator(
                    progress = { vm.feedProgress },
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                )
            }
        }
    }
}

@Composable
fun Empty(page: Page, label: Int, extra: @Composable () -> Unit = {}) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            page.symbol,
            null,
            Modifier.size(70.dp),
            tint = MaterialTheme.colorScheme.onSurface.copy(.36f),
        )
        Text(
            stringResource(label),
            Modifier.widthIn(max = 320.dp).padding(vertical = 14.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        extra()
    }
}

@Composable
private fun Videos(
    vm: MainModel,
    size: Int,
    moreHistory: Boolean = false,
    results: Results = Results(),
    page: Page,
    at: (Int) -> Clip,
) {
    val stable = page.manual
    val grid = rememberLazyGridState()
    if (stable) {
        val first = results.videos.firstOrNull()?.id
        if (
            remember(first) {
                grid.firstVisibleItemIndex == 0 && grid.firstVisibleItemScrollOffset == 0
            }
        ) {
            LaunchedEffect(first) { grid.requestScrollToItem(0) }
        }
    }
    FadingGrid(
        GridCells.Adaptive(365.dp),
        Modifier.fillMaxSize(),
        state = grid,
    ) {
        if (page == Page.SEARCH) {
            items(results.matches, key = { it.id }) { channel ->
                ChannelRow(
                    channel.name,
                    channel.avatar,
                    channel.subtitle,
                    channel.description,
                    onClick = { vm.navigate(Route(Page.CHANNEL, channel.id, channel.name)) },
                )
            }
        }
        if (page == Page.PLAYLIST)
            item(span = { GridItemSpan(maxLineSpan) }) {
                PlaylistActions(vm, results, linked = true)
            }
        items(size, key = if (stable) { index -> results.videos[index].id } else null) { index ->
            if (stable) {
                val video = results.videos[index]
                val row = remember(video) { Clip(video) }
                VideoRow(vm, row, results.stats[video.id]) { vm.play(video) }
                return@items
            }
            val clip = at(index)
            VideoRow(vm, clip, results.stats[clip.video.id]) { vm.play(clip.video) }
        }
        if (moreHistory)
            item(span = { GridItemSpan(maxLineSpan) }) {
                TextButton(vm::moreHistory) { Text(stringResource(R.string.load_more)) }
            }
        if (results.next != null)
            item(span = { GridItemSpan(maxLineSpan) }) {
                if (results.extending) LinearProgressIndicator(Modifier.fillMaxWidth())
                else TextButton(vm::more) { Text(stringResource(R.string.load_more)) }
            }
    }
}

internal class VideoRemoval(val label: Int, val run: () -> Unit)

@Composable
internal fun VideoRow(
    vm: MainModel,
    clip: Clip,
    stats: VideoStats?,
    removal: VideoRemoval? = null,
    status: String? = null,
    openOffline: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    play: () -> Unit,
) {
    val video = clip.video
    var menu by remember(video.id) { mutableStateOf(false) }
    val start = stats?.scheduledMs
    var showStart by remember(video.id, start) { mutableStateOf(false) }
    if (showStart && start != null) {
        val locale = LocalConfiguration.current.locales[0]
        val context = LocalContext.current
        ChoiceDialog(R.string.scheduled, { showStart = false }) {
            Text(video.title, Modifier.padding(vertical = 8.dp))
            Text(
                DateFormat.getDateTimeInstance(DateFormat.FULL, DateFormat.SHORT, locale)
                    .format(Date(start)),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(Modifier.padding(top = 14.dp))
            Choice(stringResource(R.string.browser)) {
                showStart = false
                openInBrowser(context, "https://www.youtube.com/watch?v=${video.id}", vm)
            }
        }
    }
    Row(
        Modifier.fillMaxWidth()
            .combinedClickable(
                onClick = {
                    if (start != null && start > System.currentTimeMillis()) showStart = true
                    else play()
                },
                onLongClick = { menu = true },
                onLongClickLabel = stringResource(R.string.more),
            )
            .padding(
                start = 12.dp,
                end = if (trailing == null) 12.dp else 2.dp,
                top = 12.dp,
                bottom = 12.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VideoThumbnail(
            vm,
            clip,
            stats,
            if (trailing == null) Modifier.size(124.dp, 70.dp) else Modifier.size(108.dp, 61.dp),
        )
        Column(
            Modifier.weight(1f).heightIn(min = 70.dp).padding(start = 6.dp),
            verticalArrangement = Arrangement.SpaceEvenly,
        ) {
            Text(
                video.title,
                fontSize = 14.sp,
                lineHeight = 17.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                video.channel,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.sp,
                maxLines = 1,
                lineHeight = 16.sp,
                overflow = TextOverflow.Ellipsis,
            )

            val additional = status ?: videoSummary(video, stats)
            if (additional.isNotBlank())
                Text(
                    additional,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
        }
        trailing?.invoke()
        if (menu) VideoMenu(vm, video, removal, openOffline) { menu = false }
    }
}

@Composable
internal fun ShortCard(vm: MainModel, video: Video, stats: VideoStats?) {
    var menu by remember(video.id) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth()
            .combinedClickable(
                onClick = { vm.play(video, portrait = true) },
                onLongClick = { menu = true },
                onLongClickLabel = stringResource(R.string.more),
            )
            .padding(8.dp)
    ) {
        VideoThumbnail(vm, Clip(video), stats, Modifier.fillMaxWidth().aspectRatio(ShortAspect))
        Text(
            video.title,
            Modifier.padding(top = 6.dp),
            fontSize = 14.sp,
            lineHeight = 18.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        val summary = videoSummary(video, stats)
        if (summary.isNotBlank())
            Text(
                summary,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        if (menu) VideoMenu(vm, video, null, null) { menu = false }
    }
}

@Composable
private fun VideoThumbnail(vm: MainModel, clip: Clip, stats: VideoStats?, modifier: Modifier) {
    val video = clip.video
    val start = stats?.scheduledMs
    Box(modifier.clip(VideoThumbnailShape).background(Color.DarkGray)) {
        AsyncImage(
            video.thumbnail.ifBlank {
                "https://i.ytimg.com/vi/${video.id}/mqdefault.jpg"
            },
            null,
            Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
        )
        // This can also mean members get early access. Always ask the player on open.
        if (stats?.membership == true)
            Row(
                Modifier.align(Alignment.TopStart)
                    .padding(4.dp)
                    .background(Color.Black.copy(.82f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Lock, null, Modifier.size(11.dp), tint = Color.White)
                Text(
                    stringResource(R.string.membership_badge),
                    Modifier.padding(start = 3.dp),
                    color = Color.White,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        if (stats?.live == true || start != null || video.durationMs > 0)
            Text(
                if (stats?.live == true) stringResource(R.string.live)
                else if (start != null) stringResource(R.string.scheduled)
                else clock(video.durationMs),
                Modifier.align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .background(
                        if (stats?.live == true) Accent else Color.Black.copy(.8f),
                        RoundedCornerShape(4.dp),
                    )
                    .padding(horizontal = 4.dp),
                color = Color.White,
                fontSize = 11.sp,
                lineHeight = 16.sp,
            )
        if (stats?.live != true && stats?.scheduledMs == null) WatchBar(vm, clip)
    }
}

@Composable
private fun VideoMenu(
    vm: MainModel,
    video: Video,
    removal: VideoRemoval?,
    openOffline: (() -> Unit)?,
    dismiss: () -> Unit,
) {
    Box {
        DropdownMenu(true, dismiss) {
            val saved by vm.savedIds.collectAsStateWithLifecycle()
            val marked = video.id in saved
            val unavailable by vm.unavailableIds.collectAsStateWithLifecycle()
            val gone = video.id in unavailable
            if (openOffline != null)
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.offline_play)) },
                    leadingIcon = { Icon(Icons.Default.OfflinePin, null) },
                    onClick = {
                        dismiss()
                        openOffline()
                    },
                )
            if (!gone) {
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                if (openOffline == null) R.string.background
                                else R.string.online_background
                            )
                        )
                    },
                    leadingIcon = { Icon(Icons.Default.Headphones, null) },
                    onClick = {
                        dismiss()
                        vm.play(video, background = true)
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.add_queue)) },
                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null) },
                    onClick = {
                        dismiss()
                        vm.enqueue(video)
                    },
                )
            }
            if (marked && openOffline == null)
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.check_online)) },
                    leadingIcon = {
                        Icon(if (gone) Icons.Default.CloudOff else Icons.Default.CloudQueue, null)
                    },
                    enabled = vm.checkingOnline == null,
                    onClick = {
                        dismiss()
                        vm.checkOnline(video.id)
                    },
                )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.save)) },
                leadingIcon = { Icon(Icons.AutoMirrored.Filled.PlaylistAdd, null) },
                onClick = {
                    dismiss()
                    vm.saveTo = video
                },
            )
            DropdownMenuItem(
                text = {
                    Text(stringResource(if (marked) R.string.unbookmark else R.string.bookmark))
                },
                leadingIcon = {
                    Icon(if (marked) Icons.Default.Bookmark else Icons.Default.BookmarkBorder, null)
                },
                onClick = {
                    dismiss()
                    vm.changeBookmark(video, !marked)
                },
            )
            if (removal != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(removal.label)) },
                    leadingIcon = { Icon(Icons.Default.RemoveCircleOutline, null) },
                    onClick = {
                        dismiss()
                        removal.run()
                    },
                )
            }
            if (video.channelId.isNotBlank()) {
                val channels by vm.channels.collectAsStateWithLifecycle()
                val author =
                    channels.firstOrNull { it.id == video.channelId }
                        ?: Subscription(
                            video.channelId,
                            video.channel,
                            vm.metadata(video.id)
                                ?.takeIf { it.channelId == video.channelId }
                                ?.avatar
                                .orEmpty(),
                        )
                DropdownMenuItem(
                    text = {
                        Text(
                            author.name.ifBlank { stringResource(R.string.about_channel) },
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = { ChannelAvatar(vm, author, 26.dp) },
                    onClick = {
                        dismiss()
                        vm.channel(video)
                    },
                )
            }
        }
    }
}
