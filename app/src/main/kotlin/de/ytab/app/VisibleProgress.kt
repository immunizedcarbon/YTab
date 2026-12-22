package de.ytab.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.ytab.core.*
import de.ytab.playback.NowPlaying
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*

/** One indexed Room query for the composed rows, even if an ID appears in several lists. */
internal class VisibleProgress(library: Library) {
    private val visible = mutableStateMapOf<String, Int>()
    private var saved by mutableStateOf<Map<String, WatchPosition>>(emptyMap())
    private var active by mutableStateOf<WatchPosition?>(null)
    private var enabled by mutableStateOf(true)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val updates = snapshotFlow {
        if (enabled) visible.keys.toList() else emptyList()
    }
        .flatMapLatest { ids ->
            if (ids.isEmpty()) flowOf(emptyMap())
            else
                flow {
                    // Coalesce composition and cancel obsolete work while scrolling fast.
                    delay(65)
                    emitAll(library.positions(ids).map { rows -> rows.associateBy { it.id } })
                }
        }

    @Composable
    fun Observe(vm: MainModel, now: NowPlaying) {
        val history = vm.options.collectAsStateWithLifecycle().value.watchHistory
        val rows = updates.collectAsStateWithLifecycle(emptyMap()).value
        SideEffect {
            enabled = history
            saved = rows
            active =
                now.video
                    ?.takeIf { (now.local != null || now.streams?.live == false) && now.duration > 0 }
                    ?.let {
                        WatchPosition(it.id, now.position, now.duration)
                    }
        }
    }

    @Composable
    fun fraction(clip: Clip): Float {
        val video = clip.video
        val id = video.id
        DisposableEffect(id) {
            visible[id] = (visible[id] ?: 0) + 1
            onDispose {
                val count = visible.getValue(id)
                if (count == 1) visible.remove(id) else visible[id] = count - 1
            }
        }
        val value by
            remember(clip) {
                derivedStateOf {
                    if (!enabled) 0f
                    else {
                        val row =
                            active?.takeIf { it.id == id }
                                ?: saved[id]
                                ?: WatchPosition(id, clip.position, video.durationMs)
                        row.fraction(video.durationMs)
                    }
                }
            }
        return value
    }
}

@Composable
internal fun BoxScope.WatchBar(vm: MainModel, clip: Clip) {
    val progress = vm.progress.fraction(clip)
    if (progress <= 0f) return
    Box(
        Modifier.align(Alignment.BottomStart)
            .fillMaxWidth()
            .height(3.dp)
            .background(Color.Black.copy(.56f))
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f) }
            .drawBehind {
                drawRect(
                    Color(0xfff44336),
                    size = size.copy(width = maxOf(2.dp.toPx(), size.width * progress)),
                )
            }
    )
}
