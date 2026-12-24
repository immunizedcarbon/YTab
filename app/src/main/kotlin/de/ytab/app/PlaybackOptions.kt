package de.ytab.app

import android.content.res.ColorStateList
import android.widget.SeekBar
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.ytab.playback.NowPlaying
import de.ytab.playback.Playback
import de.ytab.playback.SubtitleChoice
import de.ytab.playback.TempoPreview
import de.ytab.youtube.Track
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun factor(value: Float): String {
    val locale = LocalConfiguration.current.locales[0]
    val format =
        remember(locale) {
            NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 }
        }
    return format.format(value) + "×"
}

private val Track.codecName: String
    get() =
        when (val type = codecs.substringBefore('.').lowercase()) {
            "mp4a" -> "AAC"
            "opus" -> "Opus"
            "avc1" -> "H.264"
            "av01" -> "AV1"
            "vp09",
            "vp9" -> "VP9"
            "hev1",
            "hvc1" -> "HEVC"
            else -> type.uppercase()
        }

internal fun Track.videoDetail() =
    listOfNotNull(
            codecName.takeIf { it.isNotBlank() },
            fps.takeIf { it > 0 }?.let { "$it fps" },
        )
        .joinToString(" · ")

internal val Track.audioKey
    get() = audioId to Triple(language, label, original)

@Composable internal fun Track.audioName() = trackLabel(language, label, R.string.audio)

@Composable
private fun trackLabel(language: String?, label: String, fallback: Int): String {
    val locale = LocalConfiguration.current.locales[0]
    val display = language?.let { Locale.forLanguageTag(it).getDisplayName(locale) }.orEmpty()
    return label.takeUnless { it.isBlank() || it == language }
        ?: display.ifBlank { stringResource(fallback) }
}

internal fun Track.audioDetail() =
    listOfNotNull(codecName, bitrate.takeIf { it > 0 }?.let { "${it/1000} kb/s" })
        .joinToString(" · ")

// YouTube may already label an ASR track in a language different from the app's.
private val automaticCaptionLabel =
    Regex(
        """\b(?:auto[- ‑]?generated|automatic(?:ally)?|automatisch|automatiquement|automáticamente)\b""",
        RegexOption.IGNORE_CASE,
    )

internal fun SubtitleChoice.needsAutomaticNote(name: String) =
    automatic && !automaticCaptionLabel.containsMatchIn(name)

@Composable
internal fun SelectionDialog(
    panel: Int,
    vm: MainModel,
    now: NowPlaying,
    player: Playback,
    close: () -> Unit,
) {
    if (panel == R.string.speed) {
        TempoDialog(vm, close)
        return
    }
    if (panel == R.string.seek_target) {
        SeekDialog(now, player, close)
        return
    }
    val options by vm.options.collectAsStateWithLifecycle()
    val advanced = options.showFormats
    ChoiceDialog(if (panel == R.string.audio) R.string.audio_track else panel, close) {
        when (panel) {
            R.string.quality -> {
                Choice(
                    stringResource(R.string.auto),
                    now.automatic,
                    if (now.automatic)
                        now.picture?.let {
                            if (advanced) "${it.height}p · ${it.codecName}" else "${it.height}p"
                        }
                    else null,
                ) {
                    player.select(height = 0)
                    close()
                }
                HorizontalDivider()
                now.qualities.forEach { track ->
                    Choice(
                        "${track.height}p",
                        !now.automatic && now.picture?.height == track.height,
                        if (advanced) track.videoDetail() else null,
                    ) {
                        player.select(height = track.height)
                        close()
                    }
                }
            }
            R.string.audio -> {
                val choices =
                    remember(advanced, now.audioChoices) {
                        if (advanced) now.audioChoices
                        else
                            now.audioChoices
                                .groupBy {
                                    it.track?.audioKey
                                        ?: (it.id to Triple(it.language, it.label, it.original))
                                }
                                .values
                                .map { group -> group.firstOrNull { it.selected } ?: group.first() }
                    }
                choices.forEach { choice ->
                    val name = trackLabel(choice.language, choice.label, R.string.audio)
                    val notes =
                        listOfNotNull(
                                if (choice.original && !name.contains("original", true))
                                    stringResource(R.string.original_audio)
                                else null,
                                if (advanced) choice.track?.audioDetail() else null,
                            )
                            .joinToString(" · ")
                    Choice(name, choice.selected, notes) {
                        if (!choice.selected) player.selectAudio(choice.id)
                        close()
                    }
                }
            }
            R.string.subtitles -> {
                Choice(stringResource(R.string.off), now.subtitleChoices.none { it.selected }) {
                    player.selectSubtitle(null)
                    close()
                }
                now.subtitleChoices.forEach { choice ->
                    val name = trackLabel(choice.language, choice.label, R.string.subtitles)
                    val note =
                        if (choice.needsAutomaticNote(name))
                            stringResource(R.string.automatic_caption)
                        else null
                    Choice(name, choice.selected, note) {
                        if (!choice.selected) player.selectSubtitle(choice.id)
                        close()
                    }
                }
            }
        }
    }
}

@Composable
internal fun TempoDialog(vm: MainModel, close: () -> Unit) {
    val options by vm.options.collectAsStateWithLifecycle()
    val player by vm.session.collectAsStateWithLifecycle()
    var draft by remember { mutableStateOf(TempoPreview(options.speed, options.pitch)) }
    val session = player
    var submitted by remember { mutableStateOf(false) }
    LaunchedEffect(session) {
        if (session == null) return@LaunchedEffect
        var last: TempoPreview? = null
        try {
            // Cancel the last audible preview even when dismissed between two slider events.
            snapshotFlow { draft }.collect { value ->
                if (!submitted) {
                    session.previewTempo(value)
                    last = value
                }
            }
        } finally {
            if (!submitted) last?.let { session.finishTempo(it) }
        }
    }
    ChoiceDialog(
        R.string.speed,
        close,
        footer = {
            TextButton({ draft = TempoPreview(1f, 1f) }) { Text(stringResource(R.string.reset)) }
            Spacer(Modifier.weight(1f))
            TextButton({
                submitted = true
                vm.setTempo(draft, session)
                close()
            }) {
                Text(stringResource(R.string.apply_options))
            }
        },
    ) {
        Adjustment(R.string.tempo, draft.speed, 5..60) { draft = TempoPreview(it, draft.pitch) }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Adjustment(R.string.pitch, draft.pitch, 10..40) { draft = TempoPreview(draft.speed, it) }
    }
}

@Composable
private fun Adjustment(label: Int, value: Float, ticks: IntRange, update: (Float) -> Unit) {
    val title = stringResource(label)
    val tick = (value * 20).roundToInt()
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp)) {
        Text(title, Modifier.weight(1f), fontSize = 16.sp)
        Text(
            if (label == R.string.pitch) "${(value * 100).roundToInt()} %" else factor(value),
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton({ update((tick - 1) / 20f) }, enabled = tick > ticks.first) {
            Icon(Icons.Default.Remove, "$title, ${stringResource(R.string.decrease)}")
        }
        ClassicBar(title, ticks, tick, Modifier.weight(1f)) { update(it / 20f) }
        IconButton({ update((tick + 1) / 20f) }, enabled = tick < ticks.last) {
            Icon(Icons.Default.Add, "$title, ${stringResource(R.string.increase)}")
        }
    }
}

@Composable
internal fun ClassicBar(
    title: String,
    ticks: IntRange,
    tick: Int,
    modifier: Modifier,
    commit: ((Int) -> Unit)? = null,
    update: (Int) -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary.toArgb()
    val track = MaterialTheme.colorScheme.onSurface.toArgb()
    val change by rememberUpdatedState(update)
    val finish by rememberUpdatedState(commit)
    AndroidView(
        modifier = modifier.height(48.dp),
        factory = { context ->
            SeekBar(context).apply {
                splitTrack = false
                setOnSeekBarChangeListener(
                    object : SeekBar.OnSeekBarChangeListener {
                        private var touching = false

                        override fun onProgressChanged(
                            view: SeekBar,
                            progress: Int,
                            fromUser: Boolean,
                        ) {
                            if (fromUser) {
                                change(progress)
                                // Keyboard and accessibility changes arrive without a touch
                                // gesture.
                                if (!touching) finish?.invoke(progress)
                            }
                        }

                        override fun onStartTrackingTouch(view: SeekBar) {
                            touching = true
                        }

                        override fun onStopTrackingTouch(view: SeekBar) {
                            touching = false
                            finish?.invoke(view.progress)
                        }
                    }
                )
            }
        },
        update = {
            it.contentDescription = title
            it.max = ticks.last
            it.min = ticks.first
            it.progressTintList = ColorStateList.valueOf(accent)
            it.thumbTintList = ColorStateList.valueOf(accent)
            it.progressBackgroundTintList = ColorStateList.valueOf(track)
            if (it.progress != tick) it.progress = tick
        },
    )
}

@Composable
private fun SeekDialog(now: NowPlaying, player: Playback, close: () -> Unit) {
    val seconds = remember { now.position / 1000 }
    val h = rememberTextFieldState((seconds / 3600).toString())
    val m = rememberTextFieldState((seconds / 60 % 60).toString())
    val s = rememberTextFieldState((seconds % 60).toString())
    val target =
        ((h.text.toString().toLongOrNull() ?: 0) * 3600 +
            (m.text.toString().toLongOrNull() ?: 0) * 60 +
            (s.text.toString().toLongOrNull() ?: 0)) * 1000
    val enabled = now.phase.allowsSeeking && target <= now.duration
    val commit = {
        if (enabled) {
            player.seek(target)
            close()
        }
    }
    ChoiceDialog(
        R.string.seek_target,
        close,
        footer = {
            Text(
                "${clock(target)} / ${clock(now.duration)}",
                Modifier.weight(1f).padding(start = 8.dp),
                fontSize = 14.sp,
            )
            TextButton(commit, enabled = enabled) {
                Text(stringResource(R.string.seek_go))
            }
        },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (now.duration >= 3600000)
                FormField(
                    h,
                    R.string.hours,
                    Modifier.weight(1f),
                    numberLimit = 999,
                    imeAction = ImeAction.Next,
                )
            FormField(
                m,
                R.string.minutes,
                Modifier.weight(1f),
                numberLimit = 59,
                imeAction = ImeAction.Next,
            )
            FormField(s, R.string.seconds, Modifier.weight(1f), numberLimit = 59, onDone = commit)
        }
    }
}
