package de.ytab.app

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaRouter2
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.ytab.cast.Protocol
import de.ytab.cast.Receiver
import de.ytab.playback.NowPlaying
import kotlin.math.roundToInt
import kotlinx.coroutines.*

@Composable
fun CastPicker(vm: MainModel, now: NowPlaying) {
    val context = LocalContext.current
    val noDevices = stringResource(R.string.no_devices)
    val controller = vm.castPicker.controller
    val receiver by controller.receiver.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var devices by remember { mutableStateOf(emptyList<Receiver>()) }
    var scanning by remember { mutableStateOf(false) }
    var error by remember { mutableIntStateOf(0) }
    var pendingDevice by remember { mutableStateOf<Receiver?>(null) }
    fun scan() {
        if (scanning) return
        scanning = true
        devices = emptyList()
        error = 0
        pendingDevice = null
        vm.castPicker.failed = false
        scope.launch {
            try {
                devices = controller.discover { found ->
                    val index = devices.indexOfFirst {
                        it.address == found.address && it.protocol == found.protocol
                    }
                    devices =
                        if (index < 0) devices + found
                        else devices.toMutableList().apply { set(index, found) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                error = R.string.lan_denied
            } catch (_: Exception) {
                error = R.string.no_devices
            } finally {
                scanning = false
            }
        }
    }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            if (allowed) scan() else error = R.string.lan_denied
        }
    fun search() {
        if (
            Build.VERSION.SDK_INT >= 37 &&
                context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) !=
                    PackageManager.PERMISSION_GRANTED
        )
            permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        else scan()
    }
    LaunchedEffect(Unit) {
        if (!vm.castPicker.controls && receiver == null && !vm.castPicker.connecting) search()
    }
    fun close() {
        vm.castPicker.close()
    }
    Dialog(
        onDismissRequest = ::close,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { focus.requestFocus() }
        Surface(
            Modifier.safeDrawingPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .widthIn(max = 472.dp)
                .fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .onPreviewKeyEvent { vm.castPicker.volumeKey(it.nativeKeyEvent) }
                    .focusRequester(focus)
                    .focusable()
                    .scrollWithFade(MaterialTheme.colorScheme.surfaceContainer)
                    .padding(vertical = 8.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        receiver?.name ?: stringResource(R.string.cast),
                        Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    if (receiver == null && !vm.castPicker.connecting) {
                        if (scanning)
                            CircularProgressIndicator(
                                Modifier.padding(14.dp).size(20.dp),
                                strokeWidth = 2.dp,
                            )
                        else Action(Icons.Default.Refresh, R.string.refresh) { search() }
                    }
                    Action(Icons.Default.Close, R.string.close) { close() }
                }
                Text(
                    now.video?.title.orEmpty(),
                    Modifier.padding(horizontal = 20.dp),
                    fontSize = 15.sp,
                    lineHeight = 20.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (now.queue.isNotEmpty() && (receiver == null || controller.canReplace))
                    Text(
                        stringResource(R.string.cast_queue, now.queue.size),
                        Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                if (receiver != null) {
                    val playing by controller.playing.collectAsStateWithLifecycle()
                    val live = now.streams?.live == true
                    val time =
                        if (live) 0L else controller.positionMs.collectAsStateWithLifecycle().value
                    val level by controller.volumeLevel.collectAsStateWithLifecycle()
                    val muted by controller.muted.collectAsStateWithLifecycle()
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (!live)
                            Action(Icons.Default.Replay10, R.string.seek) {
                                controller.seek((time - 10000).coerceAtLeast(0L))
                            }
                        Action(
                            if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                            if (playing) R.string.pause else R.string.play,
                        ) {
                            if (playing) controller.pause() else controller.play()
                        }
                        if (!live)
                            Action(Icons.Default.Forward10, R.string.seek) {
                                controller.seek(
                                    (time + 10000).coerceAtMost(now.duration.coerceAtLeast(time))
                                )
                            }
                        if (controller.canReplace && now.queue.isNotEmpty())
                            Action(Icons.Default.SkipNext, R.string.next) {
                                vm.session.value?.next()
                            }
                        Text(
                            if (live) stringResource(R.string.live) else clock(time),
                            fontSize = 13.sp,
                        )
                    }
                    level?.let { actual ->
                        var pending by remember { mutableStateOf<Int?>(null) }
                        var dragging by remember { mutableStateOf(false) }
                        val value = pending ?: (actual * 100).roundToInt()
                        LaunchedEffect(pending, dragging, actual) {
                            if (!dragging && pending != null) {
                                if (pending != (actual * 100).roundToInt()) delay(400)
                                pending = null
                            }
                        }
                        Row(
                            Modifier.padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (muted != null) {
                                Action(
                                    if (muted == true) Icons.AutoMirrored.Filled.VolumeOff
                                    else Icons.AutoMirrored.Filled.VolumeUp,
                                    if (muted == true) R.string.unmute else R.string.mute,
                                ) {
                                    controller.mute(muted != true)
                                }
                            } else
                                Icon(
                                    Icons.AutoMirrored.Filled.VolumeUp,
                                    stringResource(R.string.volume),
                                    Modifier.padding(12.dp),
                                )
                            ClassicBar(
                                stringResource(R.string.volume),
                                0..100,
                                value,
                                Modifier.weight(1f),
                                commit = { percent ->
                                    if (dragging) controller.volume(percent / 100f)
                                    dragging = false
                                },
                            ) { percent ->
                                dragging = true
                                pending = percent
                            }
                            Text(
                                "$value %",
                                Modifier.widthIn(min = 40.dp),
                                fontSize = 13.sp,
                            )
                        }
                    }
                        ?: Text(
                            stringResource(R.string.cast_fixed_volume),
                            Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    TextButton(
                        {
                            controller.disconnect()
                            close()
                        },
                        Modifier.align(Alignment.End).padding(end = 12.dp),
                    ) {
                        Text(stringResource(R.string.cast_stop))
                    }
                } else {
                    val status =
                        when {
                            vm.castPicker.connecting -> R.string.cast_connect
                            error != 0 -> error
                            vm.castPicker.failed -> R.string.cast_error
                            scanning && devices.isEmpty() -> R.string.cast_search
                            devices.isEmpty() -> R.string.no_devices
                            else -> 0
                        }
                    if (status != 0)
                        Text(
                            stringResource(status),
                            Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                            fontSize = 14.sp,
                            color =
                                if (vm.castPicker.failed) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    if (vm.castPicker.connecting)
                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp))
                    if (error == R.string.lan_denied)
                        TextButton({ search() }, Modifier.padding(start = 10.dp)) {
                            Text(stringResource(R.string.cast_grant))
                        }
                    if (status == R.string.no_devices && !scanning)
                        Text(
                            stringResource(R.string.cast_isolation),
                            Modifier.padding(horizontal = 20.dp),
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    devices.forEach { device ->
                        val selected = pendingDevice == device
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable(
                                    enabled = vm.castPicker.canCast(now) && !vm.castPicker.connecting
                                ) {
                                    pendingDevice = if (selected) null else device
                                }
                                .padding(horizontal = 20.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (device.protocol == Protocol.Cast) Icons.Default.Cast
                                else Icons.Default.Tv,
                                null,
                            )
                            Column(Modifier.weight(1f).padding(start = 16.dp)) {
                                Text(
                                    device.name,
                                    fontSize = 16.sp,
                                    lineHeight = 20.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    listOfNotNull(
                                            device.protocol.name,
                                            device.address.hostAddress,
                                            device.model.takeIf { it.isNotBlank() },
                                        )
                                        .distinct()
                                        .joinToString(" · "),
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (device.idle == false)
                                    Text(
                                        stringResource(R.string.cast_busy),
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                            }
                            Icon(
                                if (selected) Icons.Default.ExpandLess
                                else Icons.Default.ExpandMore,
                                null,
                            )
                        }
                        if (selected && !vm.castPicker.connecting)
                            Button(
                                {
                                    pendingDevice = null
                                    vm.castPicker.connect(device)
                                },
                                Modifier.align(Alignment.End).padding(end = 16.dp),
                            ) {
                                Text(
                                    stringResource(
                                        if (device.idle == false) R.string.cast_takeover
                                        else R.string.cast
                                    )
                                )
                            }
                    }
                    HorizontalDivider(Modifier.padding(top = 10.dp))
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable {
                                close()
                                if (
                                    !runCatching {
                                            MediaRouter2.getInstance(context)
                                                .showSystemOutputSwitcher()
                                        }
                                        .getOrDefault(false)
                                )
                                    vm.message = noDevices
                            }
                            .padding(start = 20.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Default.SpeakerGroup, null)
                        Text(
                            stringResource(R.string.output),
                            Modifier.weight(1f).padding(start = 18.dp),
                            fontSize = 15.sp,
                        )
                        Icon(Icons.Default.ChevronRight, null)
                    }
                }
            }
        }
    }
}
