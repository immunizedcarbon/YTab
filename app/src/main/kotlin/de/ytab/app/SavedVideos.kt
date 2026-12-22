package de.ytab.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import de.ytab.core.Transfer
import de.ytab.core.Video
import de.ytab.playback.NowPlaying
import de.ytab.playback.variant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun SavedButton(vm: MainModel, video: Video) {
    val ids by vm.savedIds.collectAsStateWithLifecycle()
    Bookmark(vm, video, video.id in ids)
}

@Composable
private fun Bookmark(vm: MainModel, video: Video, saved: Boolean) {
    IconToggleButton(checked = saved, onCheckedChange = { vm.changeBookmark(video, it) }) {
        Icon(
            if (saved) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
            stringResource(if (saved) R.string.unbookmark else R.string.bookmark),
        )
    }
}

@Composable
internal fun RemoveBookmark(vm: MainModel, video: Video) {
    val dismiss = { vm.removeSaved = null }
    ChoiceDialog(
        R.string.confirm_unbookmark,
        dismiss,
        footer = {
            TextButton(dismiss) { Text(stringResource(R.string.cancel)) }
            TextButton({
                dismiss()
                vm.setSaved(video, false)
            }) {
                Text(stringResource(R.string.remove))
            }
        },
    ) {
        Text(
            video.title,
            Modifier.padding(vertical = 8.dp),
            maxLines = 3,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun SavedVideos(vm: MainModel) {
    val saved by vm.saved.collectAsStateWithLifecycle()
    if (saved.isEmpty()) {
        Empty(Page.SAVED, R.string.empty_saved)
        return
    }
    val transfers by vm.transfers.collectAsStateWithLifecycle()
    val byVideo = remember(transfers) { transfers.groupBy { it.videoId } }
    val missing by vm.unavailableIds.collectAsStateWithLifecycle()
    FadingGrid(GridCells.Adaptive(365.dp), Modifier.fillMaxSize()) {
        items(saved, key = { it.clip.video.id }) { row ->
            val video = row.clip.video
            val jobs = byVideo[video.id].orEmpty()
            val files = availableFiles(jobs)
            val gone = video.id in missing
            var choose by remember { mutableStateOf(false) }
            val openOffline = { choose = true }.takeUnless { files.isNullOrEmpty() }
            VideoRow(
                vm,
                row.clip,
                null,
                status =
                    if (gone && files != null)
                        stringResource(
                            if (files.isEmpty()) R.string.video_unavailable
                            else R.string.offline_only
                        )
                    else null,
                openOffline = openOffline,
                trailing = {
                    Bookmark(vm, video, true)
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        when {
                            files == null ->
                                Unit // Never offer a second download while checking a local file.
                            openOffline != null ->
                                Action(
                                    Icons.Default.OfflinePin,
                                    R.string.offline_play,
                                    click = openOffline,
                                )
                            gone -> OnlineCheck(vm, video.id, compact = true, gone = true)
                            jobs.any { it.active } ->
                                Action(Icons.Default.Downloading, R.string.downloads) {
                                    vm.go(Page.DOWNLOADS)
                                }
                            else ->
                                Action(Icons.Default.FileDownload, R.string.download) {
                                    vm.downloadId = video.id
                                }
                        }
                    }
                },
            ) {
                when {
                    !gone -> vm.play(video)
                    openOffline != null -> openOffline()
                    files != null -> vm.checkOnline(video.id)
                }
            }
            if (choose && files != null) OfflinePicker(vm, video, files, gone) { choose = false }
        }
    }
}

/** Recheck only visible, completed downloads when returning to the foreground. */
@Composable
internal fun availableFiles(jobs: List<Transfer>): List<Transfer>? {
    val files = jobs.filter { it.state == "done" && it.uri != null }
    if (files.isEmpty()) return emptyList()
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var available by remember(files) { mutableStateOf<List<Transfer>?>(null) }
    LaunchedEffect(files, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            available =
                withContext(Dispatchers.IO) {
                    files
                        .filter { it.canOpen(context) }
                        .distinctBy { it.variant }
                        .sortedWith(
                            compareBy<Transfer> { it.videoItag == null }
                                .thenByDescending { it.height }
                                .thenByDescending { it.audioBitrate }
                        )
                }
        }
    }
    return available
}

@Composable
internal fun OfflineStatus(vm: MainModel, video: Video) {
    val transfers by vm.transfers.collectAsStateWithLifecycle()
    val files = availableFiles(transfers.filter { it.videoId == video.id })
    if (files.isNullOrEmpty()) return
    val missing by vm.unavailableIds.collectAsStateWithLifecycle()
    var choose by remember(video.id) { mutableStateOf(false) }
    TextButton({ choose = true }, Modifier.padding(horizontal = 8.dp)) {
        Icon(Icons.Default.OfflinePin, null)
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.offline_play))
    }
    if (choose) OfflinePicker(vm, video, files, video.id in missing) { choose = false }
}

@Composable
private fun OfflinePicker(
    vm: MainModel,
    video: Video,
    files: List<Transfer>,
    gone: Boolean,
    close: () -> Unit,
) {
    ChoiceDialog(R.string.offline_play, close) {
        Text(
            video.title,
            Modifier.padding(vertical = 8.dp),
            maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        if (files.isEmpty()) Text(stringResource(R.string.missing_download))
        files.forEach { file ->
            HorizontalDivider()
            Text(
                file.downloadLabel(),
                Modifier.padding(top = 12.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 18.sp,
                fontSize = 14.sp,
            )
            OfflineActions(vm, file, close)
        }
        HorizontalDivider()
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            OnlineCheck(vm, video.id, gone = gone, onCheck = close)
            if (!gone)
                TextButton({
                    close()
                    vm.downloadId = video.id
                }) {
                    Icon(Icons.Default.FileDownload, null)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        stringResource(
                            if (files.isEmpty()) R.string.download_again
                            else R.string.another_download
                        )
                    )
                }
        }
    }
}

@Composable
internal fun OfflineActions(vm: MainModel, file: Transfer, close: () -> Unit = {}) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton({
            close()
            vm.playDownload(file, false)
        }) {
            Icon(Icons.Default.PlayArrow, null)
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.play))
        }
        TextButton({
            close()
            vm.playDownload(file, true)
        }) {
            Icon(Icons.Default.Headphones, null)
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.background))
        }
    }
}

@Composable
internal fun NowPlaying.localPlaybackLabel() =
    stringResource(if (audioOnly) R.string.playing_local_audio else R.string.playing_local_video)

@Composable
internal fun OnlineCheck(
    vm: MainModel,
    id: String,
    compact: Boolean = false,
    gone: Boolean = false,
    onCheck: () -> Unit = {},
) {
    val enabled = vm.checkingOnline == null
    val label = stringResource(R.string.check_online)
    val symbol: @Composable () -> Unit = {
        if (vm.checkingOnline == id)
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        else
            Icon(
                if (gone) Icons.Default.CloudOff else Icons.Default.CloudQueue,
                if (compact) label else null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
    }
    if (compact) IconButton({ vm.checkOnline(id) }, enabled = enabled, content = symbol)
    else
        TextButton(
            {
                onCheck()
                vm.checkOnline(id)
            },
            enabled = enabled,
        ) {
            symbol()
            Spacer(Modifier.width(8.dp))
            Text(label)
        }
}
