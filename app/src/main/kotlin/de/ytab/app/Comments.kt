package de.ytab.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import de.ytab.youtube.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Keep only the current video's lists in memory while switching tabs, fullscreen or mini player.
 */
private class CommentStore : ViewModel() {
    private var video = ""
    private var initial: String? = null
    private var board: CommentSection? = null

    fun bind(id: String, youtube: Youtube, details: VideoDetails?): CommentSection {
        val token = details?.commentsToken
        val existing = board
        if (existing != null && id == video && token == initial) return existing
        existing?.cancel()
        video = id
        initial = token
        return CommentSection(youtube, viewModelScope, token, details?.commentCount.orEmpty())
            .also { board = it }
    }
}

internal class CommentSection(
    private val youtube: Youtube,
    private val scope: CoroutineScope,
    token: String?,
    val count: String,
) {
    class Request(val token: String, val sort: CommentOrder? = null)

    class Page(val parent: VideoComment?, initial: String?) {
        val scroll = LazyListState()
        var comments by mutableStateOf<List<VideoComment>>(emptyList())
        var sorts by mutableStateOf<Map<CommentOrder, String>>(emptyMap())
        var order by mutableStateOf(CommentOrder.TOP)
        var next by mutableStateOf(initial)
        var pending by mutableStateOf<Request?>(null)
        var retry by mutableStateOf<Request?>(null)
        var error by mutableIntStateOf(R.string.error)
        val visited = mutableSetOf<String>()
        var job: Job? = null
    }

    private val root = Page(null, token)
    private var thread by mutableStateOf<Page?>(null)
    val page
        get() = thread ?: root

    val showingReplies
        get() = thread != null

    val list
        get() = page.scroll

    fun replies(comment: VideoComment) {
        val token = comment.repliesToken ?: return
        if (showingReplies) return
        thread = Page(comment, token)
    }

    fun back() {
        thread?.job?.cancel()
        thread = null
    }

    fun cancel() {
        root.job?.cancel()
        thread?.job?.cancel()
    }

    fun next(page: Page) {
        if (page.retry == null) page.next?.let { load(page, Request(it)) }
    }

    fun sort(order: CommentOrder) {
        if (order != root.order) root.sorts[order]?.let { load(root, Request(it, order)) }
    }

    fun load(page: Page, request: Request) {
        if (page.pending != null || page !== this.page) return
        page.pending = request
        page.retry = null
        page.job = scope.launch {
            try {
                val response =
                    if (page.parent == null) youtube.comments(request.token)
                    else youtube.replies(page.parent.id, request.token)
                ensureActive()
                val sort = request.sort
                val prior = if (sort == null) page.comments else emptyList()
                if (sort != null) page.visited.clear()
                page.visited += request.token
                page.comments = (prior + response.comments).distinctBy { it.id }
                page.next = response.next?.takeUnless(page.visited::contains)
                page.sorts = page.sorts + response.sorts
                page.order = response.selected ?: sort ?: page.order
                if (sort != null) page.scroll.requestScrollToItem(0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                // Keep both the visible list and the exact operation, including a failed sort.
                page.error = if (e is RateLimitedException) R.string.rate_limit else R.string.error
                page.retry = request
            } finally {
                page.pending = null
            }
        }
    }
}

@Composable
internal fun rememberComments(
    vm: MainModel,
    id: String,
    details: VideoDetails?,
    visible: Boolean,
): CommentSection {
    val store = viewModel { CommentStore() }
    val section =
        remember(store, id, details?.commentsToken) {
            store.bind(id, vm.graph.youtube, details)
        }
    val page = section.page
    BackHandler(enabled = visible && section.showingReplies) { section.back() }
    LaunchedEffect(section, page, visible) {
        if (!visible) return@LaunchedEffect
        if (page.comments.isEmpty()) section.next(page)
        snapshotFlow {
            val info = page.scroll.layoutInfo
            page.scroll.isScrollInProgress &&
                info.totalItemsCount > 2 &&
                (info.visibleItemsInfo.lastOrNull()?.index ?: -1) >= info.totalItemsCount - 2
        }
            .distinctUntilChanged()
            .collect { nearEnd ->
                if (nearEnd && page.comments.isNotEmpty()) section.next(page)
            }
    }
    return section
}

@OptIn(ExperimentalFoundationApi::class)
internal fun LazyListScope.commentItems(vm: MainModel, section: CommentSection) {
    val page = section.page
    val parent = page.parent
    val prefix = parent?.id ?: "main"
    stickyHeader(key = "comments:$prefix") { ThreadHeader(section, page) }
    if (parent != null) {
        item("original:$prefix") {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                CommentRow(vm, parent, original = true)
            }
        }
    }
    items(page.comments, key = { "comment:$prefix:${it.id}" }) { comment ->
        CommentRow(vm, comment, onReplies = { section.replies(comment) })
    }
    item("more:$prefix") {
        val retry = page.retry
        when {
            page.pending?.sort != null || retry?.sort != null -> Unit
            page.comments.isEmpty() && (page.pending != null || retry != null) -> Unit
            page.pending != null -> DetailsLoading()
            retry != null -> Failed(page.error) { section.load(page, retry) }
            page.next != null ->
                TextButton({ section.next(page) }, Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.load_more))
                }
            page.comments.isEmpty() ->
                Text(
                    stringResource(
                        if (parent != null) R.string.no_replies else R.string.no_comments
                    ),
                    Modifier.fillMaxWidth().padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
        }
    }
}

@Composable
private fun Failed(message: Int, dismiss: (() -> Unit)? = null, retry: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(message),
            Modifier.weight(1f),
            color = MaterialTheme.colorScheme.error,
            fontSize = 13.sp,
        )
        TextButton(retry) { Text(stringResource(R.string.retry)) }
        if (dismiss != null)
            IconButton(dismiss) {
                Icon(Icons.Default.Close, stringResource(R.string.close))
            }
    }
}

private val CommentOrder.label
    get() = if (this == CommentOrder.NEWEST) R.string.comment_new else R.string.comment_top

@Composable
private fun ThreadHeader(section: CommentSection, page: CommentSection.Page) {
    val parent = page.parent
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column {
            Row(
                Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(start = if (parent == null) 12.dp else 0.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (parent != null)
                    Action(Icons.AutoMirrored.Filled.ArrowBack, R.string.back_to_comments) {
                        section.back()
                    }
                val count = parent?.replyCount ?: section.count
                val label = if (parent == null) R.string.comments else R.string.thread_replies
                Text(
                    stringResource(label) + if (count.isBlank()) "" else " ($count)",
                    Modifier.weight(1f),
                    fontWeight = FontWeight.Medium,
                    fontSize = 14.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (page.sorts.size > 1) {
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        TextButton({ menu = true }, enabled = page.pending == null) {
                            Icon(Icons.AutoMirrored.Filled.Sort, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(page.order.label), fontSize = 13.sp)
                        }
                        DropdownMenu(menu, { menu = false }) {
                            page.sorts.keys.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(option.label)) },
                                    trailingIcon = {
                                        if (option == page.order) Icon(Icons.Default.Check, null)
                                    },
                                    onClick = {
                                        menu = false
                                        section.sort(option)
                                    },
                                )
                            }
                        }
                    }
                }
            }
            val retry = page.retry
            if (page.pending?.sort != null || (page.comments.isEmpty() && page.pending != null))
                DetailsLoading()
            else if (retry?.sort != null)
                Failed(page.error, dismiss = { page.retry = null }) { section.load(page, retry) }
            else if (page.comments.isEmpty() && retry != null)
                Failed(page.error) { section.load(page, retry) }
            HorizontalDivider(thickness = Dp.Hairline)
        }
    }
}

@Composable
private fun CommentRow(
    vm: MainModel,
    item: VideoComment,
    original: Boolean = false,
    onReplies: (() -> Unit)? = null,
) {
    var open by rememberSaveable(item.id) { mutableStateOf(original) }
    var truncated by remember(item.id) { mutableStateOf(false) }
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val channel =
        Modifier.clickable(enabled = item.channelId.isNotBlank()) {
            vm.navigate(Route(Page.CHANNEL, item.channelId, item.author))
        }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
        Avatar(item.avatar, 34.dp, channel)
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            if (item.pinned)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.PushPin, null, Modifier.size(12.dp), tint = secondary)
                    Text(
                        stringResource(R.string.comment_pinned),
                        Modifier.padding(start = 4.dp),
                        fontSize = 11.sp,
                        color = secondary,
                    )
                }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    item.author,
                    Modifier.weight(1f, fill = false).then(channel),
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    color =
                        if (item.byCreator) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.verified)
                    Icon(
                        Icons.Default.Verified,
                        stringResource(R.string.verified_commenter),
                        Modifier.padding(start = 4.dp).size(13.dp),
                        tint = secondary,
                    )
                if (item.published.isNotBlank())
                    Text(
                        " · " + item.published,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
            }
            SelectionContainer {
                Text(
                    item.text,
                    Modifier.padding(vertical = 4.dp),
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                    maxLines = if (open) Int.MAX_VALUE else 5,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { if (!open) truncated = it.hasVisualOverflow },
                )
            }
            if (!original && (truncated || open)) {
                Text(
                    stringResource(if (open) R.string.comment_less else R.string.comment_more),
                    Modifier.clickable(role = Role.Button) { open = !open }
                        .padding(vertical = 6.dp),
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.sp,
                    color = secondary,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (item.likes.isNotBlank()) {
                    val label = stringResource(R.string.likes, item.likes)
                    Icon(Icons.Default.ThumbUp, null, Modifier.size(14.dp), tint = secondary)
                    Text(
                        item.likes,
                        Modifier.padding(start = 5.dp).clearAndSetSemantics {
                            contentDescription = label
                        },
                        fontSize = 12.sp,
                        color = secondary,
                    )
                }
                if (item.hearted)
                    Icon(
                        Icons.Default.Favorite,
                        stringResource(R.string.creator_heart),
                        Modifier.padding(start = 10.dp).size(16.dp),
                        tint = Brand,
                    )
                if (item.repliesToken != null && onReplies != null) {
                    Spacer(Modifier.weight(1f))
                    TextButton(
                        onClick = onReplies,
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) {
                        val label =
                            when (item.replyCount) {
                                "" -> stringResource(R.string.thread_replies)
                                "1" -> stringResource(R.string.one_reply)
                                else -> stringResource(R.string.reply_count, item.replyCount)
                            }
                        Text(label, fontSize = 13.sp)
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            null,
                            Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
    HorizontalDivider(Modifier.padding(start = 56.dp, end = 12.dp), Dp.Hairline)
}
