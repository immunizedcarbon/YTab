package de.ytab.app

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import de.ytab.core.Clip
import de.ytab.core.Video
import de.ytab.playback.NowPlaying
import de.ytab.playback.QueueLoad
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * Each occurrence has a stable key during a gesture, even if a song occurs more than once. Only the
 * drop changes the real queue or database. A changed input cancels a stale gesture.
 */
private class VideoOrder(private val ids: List<String>, private val list: LazyListState) {
    val keys = run {
        val counts = mutableMapOf<String, Int>()
        ids.map { id -> id + "/" + counts.merge(id, 1, Int::plus) }
    }
    val order = ids.indices.toList().toMutableStateList()
    var active by mutableIntStateOf(-1)
        private set

    private var top by mutableFloatStateOf(0f)
    private var height = 0

    private fun info() =
        list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == keys.getOrNull(active) }

    fun start(index: Int) {
        active = index
        val row = info()
        if (row == null) {
            active = -1
            return
        }
        height = row.size
        top = row.offset.toFloat()
    }

    fun translation(): Float = info()?.let { top - it.offset } ?: 0f

    fun move(delta: Float) {
        if (active < 0) return
        val viewport = list.layoutInfo
        top =
            (top + delta).coerceIn(
                viewport.viewportStartOffset - height / 2f,
                viewport.viewportEndOffset - height / 2f,
            )
        val current = info() ?: return
        val from = current.index
        if (order.getOrNull(from) != active) return
        val middle = top + height / 2f
        val target =
            viewport.visibleItemsInfo.firstOrNull {
                middle >= it.offset && middle < it.offset + it.size
            } ?: return
        val to = target.index
        if (from == to || to !in order.indices) return
        // Prevent LazyColumn from keeping the previous first key anchored after a swap.
        if (minOf(from, to) == list.firstVisibleItemIndex)
            list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
        order.add(to, order.removeAt(from))
    }

    suspend fun scrollAtEdge(margin: Float) {
        var time = withFrameNanos { it }
        while (active >= 0) {
            val frame = withFrameNanos { it }
            val elapsed = (frame - time).coerceAtMost(40_000_000L) / 1e9f
            time = frame
            val window = list.layoutInfo
            val distance =
                when {
                    top < window.viewportStartOffset + margin ->
                        top - window.viewportStartOffset - margin
                    top + height > window.viewportEndOffset - margin ->
                        top + height - window.viewportEndOffset + margin
                    else -> 0f
                }
            if (
                distance != 0f &&
                    list.scrollBy(distance.coerceIn(-margin, margin) * 16f * elapsed) != 0f
            )
                move(0f)
        }
    }

    fun finish(commit: ((Int, Int) -> Boolean)?) {
        val from = active
        active = -1
        val to = order.indexOf(from)
        if (from < 0 || from == to || to < 0) return
        // Swapping equal consecutive songs leaves the input unchanged. Keep click indices aligned.
        val changed = (minOf(from, to)..maxOf(from, to)).any { ids[it] != ids[from] }
        if (!changed || commit?.invoke(from, to) != true) order.add(from, order.removeAt(to))
    }
}

@Composable
internal fun ReorderVideos(
    vm: MainModel,
    videos: List<Video>,
    removal: (Int) -> VideoRemoval,
    move: (Int, Int) -> Boolean,
    play: (Int) -> Unit,
) {
    val list = rememberLazyListState()
    val ids = remember(videos) { videos.map { it.id } }
    val state = remember(ids) { VideoOrder(ids, list) }
    val commit by rememberUpdatedState(move)
    val margin = with(LocalDensity.current) { 40.dp.toPx() }
    val up = stringResource(R.string.move_up)
    val down = stringResource(R.string.move_down)
    LaunchedEffect(state, state.active) {
        if (state.active >= 0) state.scrollAtEdge(margin)
    }
    FadingColumn(Modifier.fillMaxWidth(), state = list) {
        itemsIndexed(state.order, key = { _, original -> state.keys[original] }) { index, original
            ->
            val video = videos[original]
            val dragging = original == state.active
            val release = remember { Animatable(0f) }
            val scope = rememberCoroutineScope()
            Surface(
                modifier =
                    if (dragging)
                        Modifier.zIndex(1f).graphicsLayer { translationY = state.translation() }
                    else
                        Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null).graphicsLayer {
                            translationY = release.value
                        },
                color =
                    if (dragging) MaterialTheme.colorScheme.surfaceContainerLow
                    else MaterialTheme.colorScheme.surface,
                shadowElevation = if (dragging) 5.dp else 0.dp,
            ) {
                VideoRow(
                    vm,
                    Clip(video),
                    null,
                    removal(original),
                    trailing = {
                        if (videos.size > 1)
                            Box(
                                Modifier.size(48.dp, 70.dp)
                                    .semantics {
                                        customActions = buildList {
                                            if (index > 0)
                                                add(
                                                    CustomAccessibilityAction(up) {
                                                        commit(index, index - 1)
                                                    }
                                                )
                                            if (index < videos.lastIndex)
                                                add(
                                                    CustomAccessibilityAction(down) {
                                                        commit(index, index + 1)
                                                    }
                                                )
                                        }
                                    }
                                    .pointerInput(state, original) {
                                        detectDragGestures(
                                            onDragStart = { state.start(original) },
                                            onDragCancel = { state.finish(null) },
                                            onDragEnd = {
                                                val offset = state.translation()
                                                state.finish(commit)
                                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                    release.snapTo(offset)
                                                    release.animateTo(
                                                        0f,
                                                        spring(dampingRatio = 1f, stiffness = 520f),
                                                    )
                                                }
                                            },
                                        ) { change, amount ->
                                            change.consume()
                                            state.move(amount.y)
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    Icons.Default.Menu,
                                    stringResource(R.string.reorder),
                                    tint =
                                        if (dragging) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                    },
                ) {
                    play(original)
                }
            }
        }
    }
}

@Composable
internal fun QueueVideos(vm: MainModel, now: NowPlaying, selected: () -> Unit) {
    val queue = now.queue
    val more: () -> Unit = { vm.session.value?.moreQueue() }
    Column(Modifier.fillMaxWidth()) {
        when (now.queueLoad) {
            QueueLoad.More ->
                TextButton(more, Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.load_more))
                }
            QueueLoad.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
            QueueLoad.Failed,
            QueueLoad.Limited ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(
                            if (now.queueLoad == QueueLoad.Limited) R.string.rate_limit
                            else R.string.queue_failed
                        ),
                        Modifier.weight(1f).padding(horizontal = 8.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(more) { Text(stringResource(R.string.retry)) }
                }
            null -> if (queue.isEmpty()) Empty(Page.QUEUE, R.string.empty_queue)
        }
        if (queue.isEmpty()) return@Column
        ReorderVideos(
            vm,
            queue,
            removal = { index ->
                VideoRemoval(R.string.remove_queue) {
                    vm.session.value
                        ?.takeIf { it.state.value.queue == queue }
                        ?.removeFromQueue(index, queue[index])
                }
            },
            move = { from, to -> vm.session.value?.moveInQueue(queue, from, to) == true },
        ) { index ->
            val player = vm.session.value ?: return@ReorderVideos
            if (player.state.value.queue == queue) {
                player.next(index)
                selected()
            }
        }
    }
}
