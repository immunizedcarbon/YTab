package de.ytab.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import de.ytab.core.Video
import de.ytab.playback.*
import de.ytab.youtube.Chapter

// Changes to the playhead alone must not rebuild the menu. Share and open read the time on click.
private data class MenuItems(
    val video: Video?,
    val local: Boolean,
    val restricted: Boolean,
    val audioOnly: Boolean,
    val cached: Boolean,
    val audio: Boolean,
    val subtitles: Boolean,
    val quality: Int?,
    val cast: Boolean,
)

@Composable
internal fun PlayerMenu(
    vm: MainModel,
    session: Playback,
    overlay: PlayerOverlay,
    tablet: Boolean,
    hasChapters: Boolean,
    scaledWidth: Float,
    more: Boolean,
    toggleMore: () -> Unit,
    modifier: Modifier,
) {
    val items by
        remember(vm, overlay) {
            derivedStateOf(structuralEqualityPolicy()) {
                val now = overlay.now
                MenuItems(
                    video = now.video,
                    local = now.local != null,
                    restricted = now.phase.restricted,
                    audioOnly = now.audioOnly,
                    cached = now.local == null && now.audioOnly && now.filled,
                    audio = now.audioChoices.isNotEmpty(),
                    subtitles = !now.audioOnly && now.subtitleChoices.isNotEmpty(),
                    quality =
                        now.picture?.height?.takeIf { !now.audioOnly && now.qualities.isNotEmpty() },
                    cast = overlay.remote || vm.castPicker.canCast(now),
                )
            }
        }
    val narrow = scaledWidth < 385f
    val queueButtons: @Composable () -> Unit = {
        if (!tablet)
            PlayerIcon(Icons.AutoMirrored.Filled.List, R.string.queue) {
                overlay.panel = R.string.queue
            }
        if (hasChapters && overlay.canSeek)
            PlayerIcon(Icons.AutoMirrored.Filled.MenuBook, R.string.chapters) {
                overlay.panel = R.string.chapters
            }
    }
    Column(modifier, horizontalAlignment = Alignment.End) {
        Row(
            Modifier.fillMaxWidth().height(46.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val offline =
                if (items.local)
                    stringResource(
                        if (items.audioOnly) R.string.playing_local_audio
                        else R.string.playing_local_video
                    )
                else null
            if (vm.full) {
                Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
                    Text(
                        items.video?.title.orEmpty(),
                        fontSize = 15.sp,
                        lineHeight = 18.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        offline ?: items.video?.channel.orEmpty(),
                        fontSize = 12.sp,
                        lineHeight = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                PlayerIcon(Icons.Default.KeyboardArrowDown, R.string.minimize_player) {
                    vm.expanded = false
                }
                if (offline != null) Icon(Icons.Default.OfflinePin, offline, Modifier.size(20.dp))
                Spacer(Modifier.weight(1f))
            }
            if (!overlay.remote && !items.restricted) {
                val options by vm.options.collectAsStateWithLifecycle()
                val compact = scaledWidth < 250f
                if (items.audioOnly && items.audio)
                    PlayerIcon(Icons.Default.Audiotrack, R.string.audio_track) {
                        overlay.panel = R.string.audio
                    }
                else
                    items.quality?.let { height ->
                        PlayerOption(
                            compact,
                            Icons.Default.HighQuality,
                            "${height}p",
                            R.string.quality,
                        ) {
                            overlay.panel = R.string.quality
                        }
                    }
                PlayerOption(compact, Icons.Default.Speed, factor(options.speed), R.string.speed) {
                    overlay.panel = R.string.speed
                }
            }
            if (!narrow) queueButtons()
            PlayerIcon(
                if (more) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                R.string.more,
                toggleMore,
            )
            if (!tablet && items.cast)
                PlayerIcon(
                    if (overlay.remote) Icons.Default.CastConnected else Icons.Default.Cast,
                    R.string.cast,
                ) {
                    vm.castPicker.open()
                }
        }
        if (more) MoreActions(vm, session, overlay, items, if (narrow) queueButtons else null)
    }
}

@Composable
private fun MoreActions(
    vm: MainModel,
    session: Playback,
    overlay: PlayerOverlay,
    items: MenuItems,
    queueButtons: (@Composable () -> Unit)?,
) {
    val context = LocalContext.current
    Row(
        Modifier.background(Color.Black.copy(.54f), RoundedCornerShape(12.dp))
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!overlay.remote && items.cached)
            Icon(Icons.Default.Cached, stringResource(R.string.cached), Modifier.padding(8.dp))
        queueButtons?.invoke()
        if (!overlay.remote && !items.audioOnly && items.audio)
            PlayerIcon(Icons.Default.Audiotrack, R.string.audio_track) {
                overlay.panel = R.string.audio
            }
        if (!overlay.remote && items.subtitles)
            PlayerIcon(Icons.Default.ClosedCaption, R.string.subtitles) {
                overlay.panel = R.string.subtitles
            }
        val video = items.video
        if (video != null) {
            PlayerIcon(Icons.Default.Language, R.string.browser) {
                openInBrowser(context, "https://youtu.be/${video.id}", vm)
            }
            if (canOpenYoutube(video.id))
                PlayerIcon(Icons.Default.SmartDisplay, R.string.open_youtube) {
                    val time = if (overlay.live) 0L else overlay.now.position
                    openExternal(context, youtubeIntent(video.id, time), vm)
                }
        }
        PlayerIcon(Icons.Default.Share, R.string.share) { shareVideo(context, vm, overlay.now) }
        if (!overlay.remote && !items.restricted) {
            val muted by session.muted.collectAsStateWithLifecycle()
            PlayerIcon(
                if (muted) Icons.AutoMirrored.Filled.VolumeOff
                else Icons.AutoMirrored.Filled.VolumeUp,
                if (muted) R.string.unmute else R.string.mute,
            ) {
                session.toggleMute()
            }
        }
    }
}

@Composable
private fun PlayerOption(
    compact: Boolean,
    icon: ImageVector,
    text: String,
    label: Int,
    onClick: () -> Unit,
) {
    if (compact) return PlayerIcon(icon, label, onClick)
    val title = stringResource(label)
    Box(
        Modifier.height(44.dp)
            .widthIn(min = 46.dp)
            .semantics { contentDescription = "$title, $text" }
            .clickable(onClick = onClick)
            .padding(horizontal = 3.dp, vertical = 7.dp)
            .background(Color.Black.copy(.56f), RoundedCornerShape(6.dp))
            .padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
internal fun PlayerDialog(
    vm: MainModel,
    session: Playback,
    overlay: PlayerOverlay,
    chapters: List<Chapter>,
) {
    val panel = overlay.panel
    val close = { overlay.panel = 0 }
    when (panel) {
        R.string.chapters ->
            ChoiceDialog(panel, close) {
                chapters.forEach { item ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable(enabled = overlay.canSeek) {
                                session.seek(item.startMs)
                                close()
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (item.thumbnail.isNotBlank())
                            AsyncImage(
                                item.thumbnail,
                                null,
                                Modifier.size(78.dp, 44.dp),
                                contentScale = ContentScale.Crop,
                            )
                        Column(Modifier.weight(1f).padding(start = 10.dp)) {
                            Text(item.title, fontSize = 14.sp, lineHeight = 18.sp)
                            Text(
                                clock(item.startMs),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        R.string.queue ->
            ChoiceDialog(panel, close, scroll = false) {
                val now = overlay.now
                Text(
                    now.video?.title.orEmpty(),
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                HorizontalDivider()
                if (now.queue.isEmpty() && now.queueLoad == null)
                    Text(
                        stringResource(R.string.empty_queue),
                        Modifier.padding(vertical = 14.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                else
                    Box(Modifier.heightIn(max = 440.dp)) {
                        QueueVideos(vm, now, close)
                    }
            }
        else -> SelectionDialog(panel, vm, overlay.now, session, close)
    }
}
