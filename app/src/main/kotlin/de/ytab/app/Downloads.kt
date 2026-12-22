package de.ytab.app

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import de.ytab.core.Transfer
import de.ytab.playback.DownloadVariant
import de.ytab.playback.Downloads
import de.ytab.playback.NowPlaying
import de.ytab.playback.downloadRate
import de.ytab.playback.localFile
import de.ytab.playback.preferredDownload
import de.ytab.playback.variant
import de.ytab.youtube.RateLimitedException
import de.ytab.youtube.Streams
import de.ytab.youtube.Track
import de.ytab.youtube.VideoAccessException
import de.ytab.youtube.VideoUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun NowPlaying.downloadOptions() =
    DownloadOptions(requireNotNull(streams), qualities, audio, picture)

/** Favor widely playable AVC at equal resolution. The selected audio track is mandatory. */
internal class DownloadOptions(
    val streams: Streams,
    qualities: List<Track>,
    val audio: Track? = null,
    val picture: Track? = null,
) {
    val pictures =
        streams.videoOnly
            .filter { it.codecs.startsWith("avc1") }
            .let { avc ->
                qualities.mapNotNull { track ->
                    avc.firstOrNull { it.height == track.height && it.fps >= track.fps }
                        ?: track.takeIf {
                            it.codecs.substringBefore('.') in
                                setOf("avc1", "av01", "vp9", "vp09", "hev1", "hvc1")
                        }
                }
            }

    val tracks =
        streams.audio
            .filter { it.codecs.startsWith("mp4a") }
            .sortedWith(
                compareByDescending<Track> { it.codecs == "mp4a.40.2" }
                    .thenByDescending { it.bitrate }
            )
            .distinctBy { it.audioKey }
}

@Composable
internal fun DownloadDialog(vm: MainModel, id: String) {
    val close = { vm.downloadId = null }
    var selection by remember { mutableStateOf<DownloadOptions?>(null) }
    var error by remember { mutableIntStateOf(0) }
    LaunchedEffect(id) {
        try {
            val result = vm.downloadOptions(id)
            if (result.streams.live || result.tracks.isEmpty())
                error = R.string.download_unavailable
            else selection = result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error =
                when (e) {
                    is RateLimitedException -> R.string.rate_limit
                    is VideoUnavailableException -> R.string.video_unavailable
                    is VideoAccessException -> e.reason.messageId
                    else -> R.string.error
                }
        }
    }
    val now = selection
    val pictures = now?.pictures.orEmpty()
    val tracks = now?.tracks.orEmpty()
    val options by vm.options.collectAsStateWithLifecycle()
    var selectedAudio by
        remember(now) {
            mutableStateOf(
                tracks.firstOrNull { it.audioKey == now?.audio?.audioKey }
                    ?: tracks.firstOrNull { it.original }
                    ?: tracks.firstOrNull()
            )
        }
    var picture by
        remember(now) {
            mutableStateOf(
                pictures.firstOrNull { it.height == now?.picture?.height }
                    ?: pictures.firstOrNull { it.height <= 1080 }
                    ?: pictures.lastOrNull()
            )
        }
    var video by remember(now) { mutableStateOf(pictures.isNotEmpty()) }
    val output = picture.takeIf { video }
    val audio = selectedAudio
    val footer: (@Composable RowScope.() -> Unit)? =
        if (now == null || audio == null) null
        else {
            { DownloadFooter(vm, now.streams, audio, output) }
        }
    ChoiceDialog(R.string.download, close, footer = footer) {
        if (now == null || audio == null) {
            if (error == 0)
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
            else Text(stringResource(error))
            return@ChoiceDialog
        }
        Text(
            now.streams.video.title,
            Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            fontSize = 15.sp,
            lineHeight = 20.sp,
        )
        if (pictures.isEmpty())
            Text(stringResource(R.string.download_audio), Modifier.padding(4.dp))
        else {
            Row(Modifier.fillMaxWidth().selectableGroup()) {
                listOf(true, false).forEach { mode ->
                    Column(
                        Modifier.weight(1f).selectable(video == mode, role = Role.Tab) {
                            video = mode
                        },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            stringResource(
                                if (mode) R.string.download_video else R.string.download_audio
                            ),
                            Modifier.padding(vertical = 14.dp),
                            fontSize = 14.sp,
                            color =
                                if (video == mode) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        HorizontalDivider(
                            thickness = if (video == mode) 2.dp else 1.dp,
                            color =
                                if (video == mode) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                }
            }
        }
        if (output != null) {
            DownloadChoice(R.string.quality, pictures, output, { picture = it }) {
                "${it.height}p" + if (options.showFormats) " · " + it.videoDetail() else ""
            }
        }
        if (
            tracks.size > 1 ||
                options.showFormats ||
                audio.label.isNotBlank() ||
                !audio.language.isNullOrBlank()
        ) {
            DownloadChoice(R.string.audio_track, tracks, audio, { selectedAudio = it }) {
                it.audioName() + if (options.showFormats) " · " + it.audioDetail() else ""
            }
        }
    }
}

@Composable
private fun RowScope.DownloadFooter(vm: MainModel, streams: Streams, audio: Track, output: Track?) {
    val context = LocalContext.current
    val transfers by vm.transfers.collectAsStateWithLifecycle()
    val matching =
        remember(transfers, streams, audio, output) {
            val wanted = DownloadVariant(streams.video.id, audio, output)
            transfers.filter { wanted.matches(it, streams.audio) }
        }
    val copies = availableFiles(matching)
    val existing = matching.preferredDownload { it in copies.orEmpty() }
    val present = !copies.isNullOrEmpty()
    val showDownloads = present || existing?.active == true
    val label =
        when {
            present -> stringResource(R.string.already_downloaded)
            existing?.state == "queued" -> stringResource(R.string.queued)
            existing?.active == true -> stringResource(R.string.running)
            else -> {
                val bytes =
                    listOfNotNull(audio, output)
                        .takeIf { list -> list.all { it.length > 0 } }
                        ?.sumOf { it.length }
                listOfNotNull(
                        if (output != null) "MP4" else "M4A",
                        formatQuality(output == null, output?.height ?: audio.bitrate),
                        bytes?.let { "≈ " + Formatter.formatShortFileSize(context, it) },
                    )
                    .joinToString(" · ")
            }
        }
    Text(
        label,
        Modifier.weight(1f).padding(start = 8.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 14.sp,
    )
    TextButton(
        enabled = copies != null,
        onClick = {
            if (showDownloads) {
                vm.downloadId = null
                vm.go(Page.DOWNLOADS)
            } else vm.download(streams, audio, output)
        },
    ) {
        Text(
            stringResource(
                when {
                    showDownloads -> R.string.downloads
                    existing?.state == "paused" -> R.string.resume
                    else -> R.string.start
                }
            )
        )
    }
}

@Composable
private fun DownloadChoice(
    title: Int,
    choices: List<Track>,
    current: Track,
    select: (Track) -> Unit,
    label: @Composable (Track) -> String,
) {
    var expanded by remember { mutableStateOf(false) }
    val canChoose = choices.size > 1
    Box {
        Row(
            Modifier.fillMaxWidth()
                .clickable(enabled = canChoose) { expanded = true }
                .heightIn(min = 60.dp)
                .padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(title),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
                Text(label(current), fontSize = 16.sp, lineHeight = 21.sp)
            }
            if (canChoose) Icon(Icons.Default.ArrowDropDown, null)
        }
        DropdownMenu(expanded, { expanded = false }) {
            choices.forEach { track ->
                DropdownMenuItem(
                    text = { Text(label(track)) },
                    onClick = {
                        select(track)
                        expanded = false
                    },
                    trailingIcon = {
                        if (track == current)
                            Icon(
                                Icons.Default.Check,
                                null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                    },
                )
            }
        }
    }
}

@Composable
fun Downloads(vm: MainModel) {
    val context = LocalContext.current
    val jobs = remember(vm) { Downloads(context.applicationContext, vm.graph.library) }
    val transfers by vm.transfers.collectAsStateWithLifecycle()
    if (transfers.isEmpty()) {
        Empty(Page.DOWNLOADS, R.string.empty_downloads)
        return
    }
    val groups =
        remember(transfers) {
            transfers
                .groupBy { it.variant }
                .values
                .sortedByDescending { group ->
                    group.any { it.active }
                }
        }
    FadingColumn(Modifier.fillMaxSize()) {
        items(groups, key = { it.first().jobId }) { group ->
            DownloadRow(vm, jobs, group)
            HorizontalDivider()
        }
    }
}

internal val Transfer.active
    get() = state == "queued" || state == "running"

internal fun Transfer.localUri(context: Context): Uri? = localFile(context)?.uri

internal fun Transfer.canOpen(context: Context) = localUri(context) != null

private data class LocalCopy(val jobId: Int, val size: Long, val quality: String?)

@Composable
internal fun Transfer.downloadLabel(): String {
    val context = LocalContext.current
    val file by
        produceState<LocalCopy?>(null, this) {
            value = withContext(Dispatchers.IO) { inspect(context) }
        }
    return describe(context, file)
}

private fun Transfer.describe(context: Context, file: LocalCopy?): String {
    val audio = videoItag == null
    return listOfNotNull(
            context.getString(if (audio) R.string.download_audio else R.string.download_video),
            file?.quality ?: formatQuality(audio, if (audio) audioBitrate else height),
            audioLabel,
            file?.let { Formatter.formatFileSize(context, it.size) },
        )
        .joinToString(" · ")
}

/** Older downloads predate the quality columns. Inspect just the selected local file. */
private fun Transfer.inspect(context: Context): LocalCopy? {
    val file = localFile(context) ?: return null
    val audio = videoItag == null
    val known = if (audio) audioBitrate else height
    val measured =
        known?.takeIf { it > 0 }
            ?: runCatching {
                MediaMetadataRetriever().use { reader ->
                    reader.setDataSource(context, file.uri)
                    val key =
                        if (audio) MediaMetadataRetriever.METADATA_KEY_BITRATE
                        else MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
                    reader.extractMetadata(key)?.toIntOrNull()
                }
            }
                .getOrNull()
    return LocalCopy(jobId, file.size, formatQuality(audio, measured))
}

private fun formatQuality(audio: Boolean, value: Int?) =
    value?.takeIf { it > 0 }?.let { if (audio) "${it / 1000} kb/s" else "${it}p" }

@Composable
private fun DownloadRow(vm: MainModel, jobs: Downloads, group: List<Transfer>) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val completed = group.filter { it.state == "done" }
    var checking by remember(completed) { mutableStateOf(completed.isNotEmpty()) }
    var copy by remember(completed) { mutableStateOf<LocalCopy?>(null) }
    if (completed.isNotEmpty()) {
        LaunchedEffect(completed, owner) {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                copy =
                    withContext(Dispatchers.IO) {
                        completed.firstNotNullOfOrNull { it.inspect(context) }
                    }
                checking = false
            }
        }
    }
    val job = requireNotNull(group.preferredDownload { it.jobId == copy?.jobId })
    val file = copy
    val audio = job.videoItag == null
    val missing = job.state == "done" && !checking && file == null
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (audio) Icons.Default.Headphones else Icons.Default.Movie,
                stringResource(if (audio) R.string.download_audio else R.string.download_video),
                Modifier.size(26.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(
                    job.title,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    job.describe(context, file),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (file != null)
                Icon(
                    Icons.Default.CheckCircle,
                    stringResource(R.string.done),
                    tint = MaterialTheme.colorScheme.primary,
                )
            else if (job.state != "done")
                Action(
                    if (job.active) Icons.Default.Pause else Icons.Default.PlayArrow,
                    if (job.active) R.string.pause else R.string.resume,
                ) {
                    scope.launch {
                        if (job.active) jobs.pause(job.jobId) else jobs.resume(job.jobId)
                    }
                }
        }
        when {
            file != null -> OfflineActions(vm, job)
            missing -> {
                Text(
                    stringResource(R.string.missing_download),
                    Modifier.padding(top = 8.dp),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton({ scope.launch { jobs.resume(job.jobId) } }) {
                    Text(stringResource(R.string.download_again))
                }
            }
            job.state != "done" -> {
                val removed =
                    job.state == "failed" &&
                        job.videoId in vm.unavailableIds.collectAsStateWithLifecycle().value
                DownloadProgress(job, removed)
            }
        }
    }
}

@Composable
private fun DownloadProgress(job: Transfer, removed: Boolean) {
    val context = LocalContext.current
    val finishing = job.state == "running" && job.total > 0 && job.bytes == job.total
    val label =
        when (job.state) {
            "queued" -> R.string.queued
            "running" -> if (finishing) R.string.download_finishing else R.string.running
            "paused" -> R.string.paused
            else -> if (removed) R.string.video_unavailable else R.string.failed
        }
    val speed =
        if (job.state == "running" && !finishing) {
            val rate by
                remember(job.jobId) { downloadRate(job.jobId) }
                    .collectAsStateWithLifecycle(initialValue = null)
            rate?.let { Formatter.formatShortFileSize(context, it) + "/s" }
        } else null
    val current = Formatter.formatShortFileSize(context, job.bytes)
    val size =
        if (job.total > 0) "$current / " + Formatter.formatShortFileSize(context, job.total)
        else current.takeIf { job.bytes > 0 }
    Text(
        listOfNotNull(stringResource(label), size, speed).joinToString(" · "),
        Modifier.padding(top = 8.dp),
        style = MaterialTheme.typography.bodyMedium,
        color =
            if (job.state == "failed") MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val bar = Modifier.fillMaxWidth().padding(top = 8.dp)
    if (job.total > 0)
        LinearProgressIndicator(
            progress = { (job.bytes.toFloat() / job.total).coerceIn(0f, 1f) },
            modifier = bar,
        )
    else if (job.active) LinearProgressIndicator(modifier = bar)
}
