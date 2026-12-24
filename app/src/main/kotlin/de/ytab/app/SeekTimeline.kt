// SPDX-License-Identifier: GPL-3.0-or-later
// Chapter gaps and preview placement follow NewPipe 0.29.3, ChaptersSeekBar and player.xml.
package de.ytab.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.view.MotionEvent
import android.widget.SeekBar
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.withSave
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.size.Size
import coil3.toBitmap
import de.ytab.playback.Playback
import de.ytab.youtube.Chapter
import de.ytab.youtube.PreviewFrame
import de.ytab.youtube.Storyboard
import kotlin.math.roundToInt

/** Keep Android's native thumb, pressed state, secondary progress, focus and accessibility. */
private class ChapterBar(context: Context) : SeekBar(context), SeekBar.OnSeekBarChangeListener {
    var chapters: List<Chapter> = emptyList()
        set(value) {
            if (value != field) {
                field = value
                invalidate()
            }
        }

    var scrub: (Long?) -> Unit = {}
    var commit: (Long) -> Unit = {}
    private var tracking = false
    private var releasing = false
    private var beforeDrag = 0
    private val gap = resources.displayMetrics.density

    init {
        setOnSeekBarChangeListener(this)
        splitTrack = false
        progressBackgroundTintList = ColorStateList.valueOf(0x55ffffff)
        secondaryProgressTintList = ColorStateList.valueOf(0x99ffffff.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        if (chapters.isEmpty() || max <= 0) return super.onDraw(canvas)
        // Clip the native rail and keep the thumb whole even exactly at a boundary.
        canvas.withSave {
            val rail = (this@ChapterBar.width - paddingLeft - paddingRight).toFloat()
            val thumbX = paddingLeft + progress.toFloat() / max * rail
            val radius = (thumb?.intrinsicWidth ?: 0) / 2f
            for (chapter in chapters) {
                if (chapter.startMs <= 0 || chapter.startMs >= max) continue
                val x = paddingLeft + chapter.startMs.toFloat() / max * rail
                if (kotlin.math.abs(thumbX - x) > radius)
                    canvas.clipOutRect(x - gap, 0f, x + gap, this@ChapterBar.height.toFloat())
            }
            super.onDraw(canvas)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // Android calls onStopTrackingTouch both on release and on interception by the player.
        releasing = event.actionMasked == MotionEvent.ACTION_UP
        return super.dispatchTouchEvent(event)
    }

    override fun onStartTrackingTouch(bar: SeekBar) {
        tracking = true
        beforeDrag = progress
        scrub(progress.toLong())
    }

    override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
        if (user) {
            if (tracking) scrub(value.toLong()) else commit(value.toLong())
        }
    }

    override fun onStopTrackingTouch(bar: SeekBar) {
        tracking = false
        if (releasing) commit(progress.toLong()) else progress = beforeDrag
        scrub(null)
    }
}

@Composable
internal fun BoxScope.PlayerTimeline(
    vm: MainModel,
    session: Playback,
    overlay: PlayerOverlay,
    chapters: List<Chapter>,
    side: Dp,
    bottom: Dp,
) {
    val live = overlay.live
    val canSeek = overlay.canSeek
    val duration by
        remember(overlay) { derivedStateOf(structuralEqualityPolicy()) { overlay.now.duration } }
    Row(
        Modifier.align(Alignment.BottomCenter)
            .fillMaxWidth()
            .padding(start = maxOf(16.dp, side), end = maxOf(8.dp, side), bottom = bottom),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (canSeek || !live) ElapsedTime(overlay)
        if (canSeek) {
            SeekTimeline(Modifier.weight(1f), overlay, chapters, session::seek)
            if (!live) Text(rememberClock(duration / 1000L), fontSize = 14.sp, maxLines = 1)
        } else Spacer(Modifier.weight(1f))
        if (live) LiveEdge(session, canSeek, overlay.now.atLiveEdge || !canSeek)
        PlayerIcon(
            if (vm.full) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
            R.string.fullscreen,
        ) {
            vm.full = !vm.full
        }
    }
    if (overlay.scrubbing) {
        Box(Modifier.matchParentSize().padding(horizontal = side).padding(bottom = bottom)) {
            SeekPreview(
                overlay,
                duration,
                overlay.now.streams?.storyboard?.takeUnless { live },
                chapters,
                live,
            )
        }
    }
}

@Composable private fun rememberClock(seconds: Long) = remember(seconds) { clock(seconds * 1000L) }

@Composable
private fun ElapsedTime(overlay: PlayerOverlay) {
    val seconds = overlay.elapsedSeconds
    if (overlay.live) {
        // Keep the rail still when dragging back from the live edge.
        Text(
            if (seconds > 0) "−${rememberClock(seconds)}" else "",
            Modifier.width(64.dp),
            fontSize = 14.sp,
            maxLines = 1,
        )
    } else
        Text(
            rememberClock(seconds),
            Modifier.clickable(
                    enabled = overlay.canSeek,
                    onClickLabel = stringResource(R.string.seek_target),
                ) {
                    overlay.panel = R.string.seek_target
                }
                .padding(vertical = 10.dp),
            fontSize = 14.sp,
            maxLines = 1,
        )
}

@Composable
private fun LiveEdge(session: Playback, canSeek: Boolean, edge: Boolean) {
    Row(
        Modifier.clickable(
                enabled = canSeek && !edge,
                onClickLabel = stringResource(R.string.live_edge),
            ) {
                session.seekToLive()
            }
            .heightIn(min = 48.dp)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(9.dp).background(if (edge) Color.Red else Color.LightGray, CircleShape))
        Spacer(Modifier.width(5.dp))
        Text(stringResource(R.string.live), fontSize = 14.sp, maxLines = 1)
    }
}

@Composable
private fun SeekTimeline(
    modifier: Modifier,
    overlay: PlayerOverlay,
    chapters: List<Chapter>,
    commit: (Long) -> Unit,
) {
    val label = stringResource(R.string.seek)
    val color = Brand.toArgb()
    val scrub: (Long?) -> Unit = { overlay.seeking = it }
    AndroidView(
        factory = { ChapterBar(it) },
        modifier = modifier.height(44.dp),
        update = { bar ->
            if (bar.contentDescription != label) bar.contentDescription = label
            if (bar.thumbTintList?.defaultColor != color) {
                bar.thumbTintList = ColorStateList.valueOf(color)
                bar.progressTintList = bar.thumbTintList
            }
            bar.scrub = scrub
            bar.commit = commit
            bar.chapters = chapters
            val now = overlay.now
            val max = now.duration.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
            if (bar.max != max) bar.max = max
            if (!bar.isPressed)
                bar.progress = (overlay.seeking ?: now.position).coerceIn(0, max.toLong()).toInt()
            bar.secondaryProgress = now.buffered.coerceIn(0, max.toLong()).toInt()
        },
    )
}

private data class Preview(val chapter: Chapter?, val seconds: Long, val frame: PreviewFrame?)

@Composable
private fun BoxScope.SeekPreview(
    overlay: PlayerOverlay,
    duration: Long,
    storyboard: Storyboard?,
    chapters: List<Chapter>,
    live: Boolean,
) {
    // Redraw the labels and image only when their content changes. Placement tracks every move.
    val content by
        remember(overlay, duration, storyboard, chapters, live) {
            derivedStateOf(structuralEqualityPolicy()) {
                overlay.seeking?.let { at ->
                    val time = if (live) (duration - at).coerceAtLeast(0) else at
                    Preview(
                        chapters.lastOrNull { it.startMs <= at },
                        time / 1000L,
                        storyboard?.frame(at),
                    )
                }
            }
        }
    val (chapter, seconds, frame) = content ?: return
    BoxWithConstraints(
        Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 50.dp)
    ) {
        val width = minOf(164.dp, maxWidth * .56f)
        val maxX = maxWidth - width
        val rail = (maxWidth - 166.dp).coerceAtLeast(0.dp)
        Column(
            Modifier.width(width)
                .offset {
                    val fraction = (overlay.seeking ?: 0L).toFloat() / duration.coerceAtLeast(1L)
                    val center = 66.dp + rail * fraction.coerceIn(0f, 1f)
                    val x = (center - width / 2).coerceIn(0.dp, maxX)
                    IntOffset(x.roundToPx(), 0)
                }
                .align(Alignment.BottomStart),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val label = Modifier.background(Color.Black.copy(.66f)).padding(horizontal = 5.dp)
            if (chapter != null)
                Text(
                    chapter.title,
                    label,
                    fontSize = 12.sp,
                    lineHeight = 14.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            Text(
                if (live) "−${rememberClock(seconds)}" else rememberClock(seconds),
                label,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
                lineHeight = 21.sp,
            )
            if (frame != null)
                key(frame.url) {
                    PreviewImage(
                        frame,
                        Modifier.padding(top = 2.dp)
                            .heightIn(
                                max =
                                    (this@BoxWithConstraints.maxHeight - 54.dp).coerceIn(
                                        32.dp,
                                        92.dp,
                                    )
                            )
                            .aspectRatio(
                                frame.width.toFloat() / frame.height,
                                matchHeightConstraintsFirst = true,
                            ),
                    )
                }
        }
    }
}

@Composable
private fun PreviewImage(frame: PreviewFrame, modifier: Modifier) {
    val context = LocalContext.current
    // A single shared sheet per scrubbing interval. Drawing from a source rectangle avoids
    // a cropped bitmap allocation on every movement, including a partial final sheet.
    val sheet by
        produceState<ImageBitmap?>(null, frame.url) {
            val request =
                ImageRequest.Builder(context)
                    .data(frame.url)
                    .size(Size.ORIGINAL)
                    .allowHardware(false)
                    .build()
            val result = SingletonImageLoader.get(context).execute(request)
            value = result.image?.toBitmap()?.asImageBitmap()
        }
    val bitmap = sheet ?: return
    Canvas(modifier) {
        val width = minOf(frame.width, bitmap.width / frame.columns)
        val height = minOf(frame.height, bitmap.height / frame.rows)
        if (width > 0 && height > 0)
            drawImage(
                bitmap,
                srcOffset = IntOffset(width * frame.column, height * frame.row),
                srcSize = IntSize(width, height),
                dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
            )
    }
}
