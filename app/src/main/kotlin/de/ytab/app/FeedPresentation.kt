package de.ytab.app

import android.icu.text.RelativeDateTimeFormatter
import android.icu.text.RelativeDateTimeFormatter.Direction
import android.icu.text.RelativeDateTimeFormatter.RelativeUnit
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import de.ytab.core.Video
import de.ytab.youtube.VideoStats
import de.ytab.youtube.audienceCount
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private val LocalClock = compositionLocalOf { 0L }

/** One purely local minute tick for every visible date. It does not refresh the data. */
@Composable
internal fun FeedClock(content: @Composable () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val time by
        produceState(System.currentTimeMillis(), lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    value = System.currentTimeMillis()
                    delay(60000 - value % 60000)
                }
            }
        }
    CompositionLocalProvider(LocalClock provides time, content = content)
}

@Composable
private fun relative(time: Long, upcoming: Boolean = false): String {
    val now = LocalClock.current.takeIf { it > 0 } ?: System.currentTimeMillis()
    val minutes = (if (upcoming) time - now else now - time) / 60000
    if (minutes < 1)
        return stringResource(if (upcoming) R.string.starting_soon else R.string.just_now)
    val locale = LocalConfiguration.current.locales[0]
    return remember(time, minutes, locale, upcoming) {
        val (unit, size) =
            when {
                minutes < 60 -> RelativeUnit.MINUTES to 1
                minutes < 1440 -> RelativeUnit.HOURS to 60
                minutes < 10080 -> RelativeUnit.DAYS to 1440
                minutes < 43200 -> RelativeUnit.WEEKS to 10080
                minutes < 525600 -> RelativeUnit.MONTHS to 43200
                else -> RelativeUnit.YEARS to 525600
            }
        RelativeDateTimeFormatter.getInstance(locale)
            .format(
                (minutes / size).toDouble(),
                if (upcoming) Direction.NEXT else Direction.LAST,
                unit,
            )
    }
}

@Composable
internal fun RefreshHeader(vm: MainModel, results: Results) {
    val coverage = results.coverage
    val label =
        when {
            results.refreshing -> stringResource(R.string.updating)
            results.limited -> stringResource(R.string.rate_limit)
            results.failed -> stringResource(R.string.no_update)
            results.updatedMs > 0 && coverage != null && coverage.refreshed.size < coverage.total ->
                stringResource(
                    R.string.partial_update,
                    coverage.refreshed.size,
                    coverage.total,
                    relative(results.updatedMs),
                )
            results.updatedMs > 0 ->
                stringResource(R.string.last_update, relative(results.updatedMs))
            else -> stringResource(R.string.refresh_now)
        }
    Row(
        Modifier.fillMaxWidth()
            .clickable(
                enabled = !results.refreshing,
                onClickLabel = stringResource(R.string.refresh),
            ) {
                vm.refresh()
            }
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.Default.Refresh,
            null,
            Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(10.dp))
        Text(
            label,
            fontSize = 14.sp,
            lineHeight = 19.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    HorizontalDivider()
}

@Composable
internal fun videoSummary(video: Video, stats: VideoStats?): String {
    val start = stats?.scheduledMs
    val date =
        when {
            start != null -> relative(start, upcoming = true)
            stats?.live == true -> ""
            video.publishedMs > 0 -> relative(video.publishedMs)
            else -> stats?.published.orEmpty()
        }
    val raw = stats?.views.orEmpty().replace('\u00a0', ' ').replace('\u202f', ' ').trim()
    val count =
        if (stats?.live == true || start != null) {
            val locale = LocalConfiguration.current.locales[0]
            remember(raw, locale) {
                val count = audienceCount(raw) ?: return@remember ""
                android.icu.number.NumberFormatter.withLocale(locale)
                    .notation(android.icu.number.Notation.compactShort())
                    .format(count)
                    .toString()
            }
        } else raw
    val views =
        when {
            count.none(Char::isDigit) -> ""
            stats?.live == true -> stringResource(R.string.active_viewers, count)
            start != null -> stringResource(R.string.waiting_count, count)
            raw.none(Char::isLetter) ||
                raw.endsWith("Mio.") ||
                raw.endsWith("Mrd.") ||
                raw.endsWith("Tsd.") -> stringResource(R.string.views, raw)
            else -> raw
        }
    val parts = if (start != null) listOf(date, views) else listOf(views, date)
    return parts.filter(String::isNotBlank).joinToString(" • ")
}
