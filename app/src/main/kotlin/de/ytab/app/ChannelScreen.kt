package de.ytab.app

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.DraggableState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import coil3.compose.AsyncImage
import de.ytab.core.Clip
import de.ytab.youtube.*
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

private val ChannelTab.label: Int
    get() =
        when (this) {
            ChannelTab.VIDEOS -> R.string.videos
            ChannelTab.SHORTS -> R.string.shorts
            ChannelTab.LIVE -> R.string.live
            ChannelTab.PODCASTS -> R.string.podcasts
            ChannelTab.SHOWS -> R.string.shows
            ChannelTab.COURSES -> R.string.courses
            ChannelTab.PLAYLISTS -> R.string.playlists
        }

@Composable
internal fun ChannelScreen(vm: MainModel, screen: Screen) {
    val channel = requireNotNull(screen.channel)
    val info = channel.info
    if (info == null) {
        val result = channel[screen.route.tab]
        val error =
            when {
                channel.unavailable -> R.string.channel_unavailable
                result.limited -> R.string.rate_limit
                result.failed -> R.string.error
                else -> null
            }
        Box(Modifier.fillMaxSize().scrollWithFade(), contentAlignment = Alignment.Center) {
            if (error == null) CircularProgressIndicator()
            else
                Empty(Page.CHANNEL, error) {
                    val id = screen.route.key
                    if (channel.unavailable) {
                        val channels by vm.channels.collectAsStateWithLifecycle()
                        if (channels.any { it.id == id })
                            TextButton({ vm.unsubscribe(id) }) {
                                Text(stringResource(R.string.unsubscribe))
                            }
                    }
                    TextButton({ vm.refresh() }) { Text(stringResource(R.string.retry)) }
                    ChannelLinks(vm, id)
                }
        }
        return
    }
    val tabs =
        info.tabs.ifEmpty {
            if (info.page.videos.isNotEmpty() || info.page.playlists.isNotEmpty())
                listOf(screen.route.tab)
            else emptyList()
        }
    val labels = tabs.map { it.label } + R.string.about_channel
    val pager =
        rememberPagerState(initialPage = tabs.indexOf(screen.route.tab).coerceAtLeast(0)) {
            labels.size
        }
    val scope = rememberCoroutineScope()
    LaunchedEffect(pager, info) {
        snapshotFlow { pager.settledPage }
            .collect { index ->
                if (vm.screen === screen) {
                    val tab = tabs.getOrNull(index)
                    if (tab == null) channel.loadAbout() else vm.channelTab(tab)
                }
            }
    }
    // Give the first swipe a head start on unmetered connections, never walk the entire tab list.
    if (!vm.expanded && tabs.size >= 2 && !channel.hasRequested(tabs[1])) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(info.id, tabs, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                kotlinx.coroutines.delay(600)
                if (
                    vm.screen === screen &&
                        pager.settledPage == 0 &&
                        !pager.isScrollInProgress &&
                        vm.session.value?.mayPrefetch() == true
                )
                    channel.load(tabs[1])
            }
        }
    }
    val header = remember { CollapsingHeader() }
    Column(Modifier.fillMaxSize()) {
        ChannelHeader(vm, info, header)
        ChannelTabs(labels, pager) { index ->
            scope.launch { pager.animateScrollToPage(index, animationSpec = navigationTween()) }
        }
        HorizontalPager(
            state = pager,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            key = { labels[it] },
            verticalAlignment = Alignment.Top,
        ) { index ->
            val tab = tabs.getOrNull(index)
            if (tab == null) {
                ChannelInformation(vm, channel, info, Modifier.fillMaxSize().nestedScroll(header))
            } else {
                // A long animated jump can briefly compose an unrelated intermediate tab.
                if (index == pager.targetPage) LaunchedEffect(tab) { channel.load(tab) }
                ChannelPage(vm, channel, info, tab, header)
            }
        }
    }
}

private class CollapsingHeader : NestedScrollConnection {
    val drag = DraggableState { consume(it) }

    var limit = 0f
        set(value) {
            field = value
            if (hidden > value) hidden = value
        }

    var hidden by mutableFloatStateOf(0f)
        private set

    private fun consume(dy: Float): Offset {
        val old = hidden
        hidden = (old - dy).coerceIn(0f, limit)
        return Offset(0f, old - hidden)
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource) =
        if (available.y < 0f) consume(available.y) else Offset.Zero

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) =
        if (available.y > 0f) consume(available.y) else Offset.Zero
}

@Composable
private fun ChannelTabs(labels: List<Int>, pager: PagerState, onClick: (Int) -> Unit) {
    val bounds = remember(labels) { mutableStateMapOf<Int, Rect>() }
    Row(
        Modifier.fillMaxWidth()
            .background(Brand)
            .horizontalScroll(rememberScrollState())
            .height(48.dp)
            .drawBehind {
                val position =
                    (pager.currentPage + pager.currentPageOffsetFraction).coerceIn(
                        0f,
                        labels.lastIndex.toFloat(),
                    )
                val before = position.toInt()
                val a = bounds[before] ?: return@drawBehind
                val b = bounds[before + 1] ?: a
                val marker = androidx.compose.ui.geometry.lerp(a, b, position - before)
                val h = 2.dp.toPx()
                drawRect(Color.White, Offset(marker.left, size.height - h), Size(marker.width, h))
            }
    ) {
        labels.forEachIndexed { index, label ->
            val request = remember { BringIntoViewRequester() }
            val active = pager.currentPage == index
            LaunchedEffect(active) { if (active) request.bringIntoView() }
            Box(
                Modifier.fillMaxHeight()
                    .widthIn(min = 84.dp)
                    .onPlaced { bounds[index] = it.boundsInParent() }
                    .bringIntoViewRequester(request)
                    .semantics { selected = active }
                    .clickable(role = Role.Tab) { onClick(index) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(label).uppercase(),
                    Modifier.padding(horizontal = 16.dp),
                    maxLines = 1,
                    fontSize = 14.sp,
                    lineHeight = 18.sp,
                    color = Color.White.copy(alpha = if (active) 1f else .75f),
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun ChannelPage(
    vm: MainModel,
    channel: ChannelPages,
    info: ChannelInfo,
    tab: ChannelTab,
    header: CollapsingHeader,
) {
    val result = channel[tab]
    val shorts = tab == ChannelTab.SHORTS
    val empty = result.videos.isEmpty() && result.playlists.isEmpty()
    val all = { scope: LazyGridItemSpanScope -> GridItemSpan(scope.maxLineSpan) }
    PullToRefreshBox(
        isRefreshing = result.loading && !empty,
        onRefresh = { channel.load(tab, refresh = true) },
    ) {
        // The list consumes downward motion first, the header second. Only the remainder
        // reaches the outer refresh indicator, including during a fling.
        val grid = rememberLazyGridState()
        FadingGrid(
            GridCells.Adaptive(if (shorts) 154.dp else 365.dp),
            Modifier.fillMaxSize()
                .nestedScroll(header)
                .then(if (result.loading && empty) Modifier.progressSemantics() else Modifier),
            state = grid,
        ) {
            when {
                result.failed ->
                    item(span = all) {
                        Column(
                            Modifier.fillMaxWidth().padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                stringResource(
                                    if (result.limited) R.string.rate_limit else R.string.error
                                )
                            )
                            TextButton({ channel.load(tab, refresh = true) }) {
                                Text(stringResource(R.string.retry))
                            }
                        }
                    }
                result.loading && empty -> {
                    items(if (shorts) 6 else 4) {
                        val color = MaterialTheme.colorScheme.onSurface.copy(alpha = .09f)
                        if (shorts) {
                            Column(Modifier.padding(8.dp)) {
                                Spacer(
                                    Modifier.fillMaxWidth()
                                        .aspectRatio(ShortAspect)
                                        .background(color, VideoThumbnailShape)
                                )
                                Spacer(
                                    Modifier.padding(top = 6.dp)
                                        .fillMaxWidth(.8f)
                                        .height(14.dp)
                                        .background(color)
                                )
                            }
                            return@items
                        }
                        Row(Modifier.padding(12.dp)) {
                            Spacer(
                                Modifier.size(124.dp, 70.dp).background(color, VideoThumbnailShape)
                            )
                            Column(Modifier.weight(1f).padding(start = 10.dp, top = 3.dp)) {
                                Spacer(Modifier.fillMaxWidth(.9f).height(14.dp).background(color))
                                Spacer(
                                    Modifier.padding(top = 8.dp)
                                        .fillMaxWidth(.55f)
                                        .height(12.dp)
                                        .background(color)
                                )
                            }
                        }
                    }
                }
                empty ->
                    item(span = all) {
                        Text(
                            stringResource(R.string.empty_channel_tab),
                            Modifier.fillMaxWidth().padding(28.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                else -> {
                    items(result.playlists, key = { "list/" + it.id }) { entry ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable {
                                    vm.navigate(
                                        Route(Page.PLAYLIST, entry.id, entry.title, entry.id)
                                    )
                                }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(124.dp, 70.dp).clip(VideoThumbnailShape)) {
                                AsyncImage(
                                    entry.thumbnail,
                                    null,
                                    Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Crop,
                                )
                                Icon(
                                    Icons.AutoMirrored.Filled.PlaylistPlay,
                                    null,
                                    Modifier.align(Alignment.CenterEnd)
                                        .fillMaxHeight()
                                        .width(38.dp)
                                        .background(Color.Black.copy(.7f))
                                        .padding(4.dp),
                                    tint = Color.White,
                                )
                            }
                            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                                Text(
                                    entry.title,
                                    maxLines = 2,
                                    fontSize = 14.sp,
                                    lineHeight = 18.sp,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (entry.count.isNotBlank())
                                    Text(
                                        entry.count,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                            }
                        }
                    }
                    items(result.videos, key = { it.id }) { video ->
                        val item =
                            video.copy(
                                channel = video.channel.ifBlank { info.name },
                                channelId = video.channelId.ifBlank { info.id },
                            )
                        if (shorts) ShortCard(vm, item, result.stats[video.id])
                        else VideoRow(vm, Clip(item), result.stats[video.id]) { vm.play(item) }
                    }
                }
            }
            if (result.next != null)
                item(span = all) {
                    TextButton(
                        onClick = { channel.load(tab, more = true) },
                        enabled = !result.extending && !result.loading,
                        modifier = if (result.extending) Modifier.progressSemantics() else Modifier,
                    ) {
                        Text(stringResource(R.string.load_more))
                    }
                }
        }
    }
}

@Composable
private fun ChannelHeader(vm: MainModel, info: ChannelInfo, header: CollapsingHeader) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Reserve room for the avatar, three touch targets, the name and a scaled subscribe label.
        val inline = maxWidth >= 280.dp + 240.dp * LocalDensity.current.fontScale
        val banner = if (info.banner.isNotBlank() && maxHeight >= 280.dp) 70.dp else 0.dp
        // A short split window can fit less than the header. Let the header itself scroll away.
        Column(
            Modifier.clipToBounds()
                .draggable(header.drag, Orientation.Vertical)
                .layout { measurable, constraints ->
                    val child = measurable.measure(constraints.copy(maxHeight = Constraints.Infinity))
                    header.limit = child.height.toFloat()
                    val offset = header.hidden.roundToInt().coerceIn(0, child.height)
                    layout(child.width, constraints.constrainHeight(child.height - offset)) {
                        child.placeRelative(0, -offset)
                    }
                }
        ) {
            ChannelProfile(vm, info, banner, inline)
            if (!inline)
                ChannelActions(
                    vm,
                    info,
                    Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, bottom = 4.dp),
                )
        }
    }
}

@Composable
private fun ChannelProfile(vm: MainModel, info: ChannelInfo, banner: Dp, inline: Boolean) {
    Box(Modifier.fillMaxWidth()) {
        if (banner > 0.dp)
            AsyncImage(
                info.banner,
                null,
                Modifier.fillMaxWidth().height(banner),
                contentScale = ContentScale.Crop,
            )
        Row(
            Modifier.fillMaxWidth()
                .padding(top = banner, start = 86.dp, end = 8.dp)
                .heightIn(min = if (banner > 0.dp) 62.dp else 86.dp)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 4.dp)) {
                Text(
                    info.name,
                    fontSize = 16.sp,
                    lineHeight = 20.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (info.subscribers.isNotEmpty() || info.handle.isNotEmpty())
                    Text(
                        info.subscribers.ifBlank { info.handle },
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
            }
            if (inline) ChannelActions(vm, info)
        }
        Avatar(
            info.avatar,
            70.dp,
            Modifier.align(Alignment.BottomStart)
                .padding(8.dp)
                .border(2.dp, Color.White, CircleShape),
        )
    }
}

@Composable
private fun ChannelActions(vm: MainModel, info: ChannelInfo, modifier: Modifier = Modifier) {
    val subscriptions by vm.channels.collectAsStateWithLifecycle()
    val followed = subscriptions.any { it.id == info.id }
    FlowRow(modifier, horizontalArrangement = Arrangement.SpaceBetween) {
        ChannelLinks(vm, info.id, Modifier.align(Alignment.CenterVertically).padding(end = 8.dp))
        Surface(
            onClick = { vm.toggleSubscription(info.id, info.name, info.avatar) },
            modifier = Modifier.align(Alignment.CenterVertically).semantics { role = Role.Button },
            color = if (followed) Color(0xffd6d6d6) else Brand,
            shape = RoundedCornerShape(2.dp),
            shadowElevation = 2.dp,
        ) {
            Text(
                stringResource(if (followed) R.string.subscribed else R.string.subscribe).uppercase(),
                Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
                color = if (followed) Color.Black else Color.White,
            )
        }
    }
}

@Composable
private fun ChannelLinks(vm: MainModel, id: String, modifier: Modifier = Modifier) {
    Row(modifier) {
        ChannelLinkActions(vm, id, dismiss = {}) { icon, label, action ->
            Action(icon, label, click = action)
        }
    }
}

@Composable
internal fun ChannelRow(
    name: String,
    avatar: String,
    subtitle: String = "",
    description: String = "",
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(124.dp), contentAlignment = Alignment.Center) { Avatar(avatar, 70.dp) }
        Column(Modifier.weight(1f).padding(start = 6.dp)) {
            Text(
                name,
                fontSize = 14.sp,
                maxLines = 2,
                lineHeight = 18.sp,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank())
                Text(
                    subtitle,
                    fontSize = 12.sp,
                    maxLines = 2,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    overflow = TextOverflow.Ellipsis,
                )
            if (description.isNotBlank())
                Text(
                    description,
                    fontSize = 11.sp,
                    maxLines = 2,
                    lineHeight = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    overflow = TextOverflow.Ellipsis,
                )
        }
    }
}
