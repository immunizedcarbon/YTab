package de.ytab.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.ytab.core.Shelf
import de.ytab.core.Video
import de.ytab.core.hasVisibleName

@Composable
internal fun Playlists(vm: MainModel) {
    val lists by vm.lists.collectAsStateWithLifecycle()
    var edit by remember { mutableStateOf<Shelf?>(null) }
    var create by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf<Shelf?>(null) }
    Column(Modifier.fillMaxSize()) {
        TextButton({ create = true }, Modifier.padding(horizontal = 10.dp)) {
            Icon(Icons.Default.Add, null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.create_list))
        }
        HorizontalDivider()
        if (lists.isEmpty()) Empty(Page.LISTS, R.string.empty_lists)
        else
            FadingGrid(GridCells.Adaptive(360.dp), Modifier.fillMaxSize()) {
                items(lists, key = { it.key }) { list ->
                    val local = list.remoteId.isBlank()
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable {
                                vm.navigate(
                                    Route(Page.PLAYLIST, list.key, list.name, list.remoteId)
                                )
                            }
                            .padding(start = 20.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            if (local) Icons.AutoMirrored.Filled.PlaylistPlay
                            else Icons.Default.Public,
                            null,
                            Modifier.size(30.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                            Text(list.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                stringResource(
                                    if (local) R.string.local else R.string.linked_playlist
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 13.sp,
                            )
                        }
                        if (local)
                            Box {
                                var menu by remember { mutableStateOf(false) }
                                Action(Icons.Default.MoreVert, R.string.more) { menu = true }
                                DropdownMenu(menu, { menu = false }) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.rename_list)) },
                                        leadingIcon = { Icon(Icons.Default.Edit, null) },
                                        onClick = {
                                            menu = false
                                            edit = list
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.delete_list)) },
                                        leadingIcon = { Icon(Icons.Default.DeleteOutline, null) },
                                        onClick = {
                                            menu = false
                                            remove = list
                                        },
                                    )
                                }
                            }
                    }
                }
            }
    }
    if (edit != null || create) {
        val shelf = edit
        PlaylistEditor(
            if (create) R.string.create_list else R.string.rename_list,
            shelf?.name.orEmpty(),
            {
                create = false
                edit = null
            },
        ) {
            vm.saveShelf(shelf, it)
        }
    }
    remove?.let { shelf ->
        ConfirmDeletion(
            R.string.delete_list,
            R.string.delete_list_hint,
            shelf.name,
            { remove = null },
        ) {
            vm.deleteShelf(shelf)
        }
    }
}

@Composable
internal fun PlaylistEditor(
    title: Int,
    initial: String,
    dismiss: () -> Unit,
    save: (String) -> Unit,
) {
    val field = rememberTextFieldState(initial)
    val name = field.text.toString()
    val valid = name.hasVisibleName() && (title != R.string.rename_list || name.trim() != initial)
    val commit = {
        if (valid) {
            save(name.trim())
            dismiss()
        }
    }
    ChoiceDialog(
        title,
        dismiss,
        footer = {
            TextButton(dismiss) { Text(stringResource(R.string.cancel)) }
            TextButton(commit, enabled = valid) {
                Text(
                    stringResource(
                        if (title == R.string.rename_list) R.string.apply_options
                        else R.string.create
                    ),
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
    ) {
        FormField(
            field,
            R.string.list_name,
            Modifier.padding(bottom = 6.dp),
            icon = Icons.AutoMirrored.Filled.PlaylistPlay,
            onDone = commit,
        )
        if (title == R.string.copy_playlist)
            Text(
                stringResource(R.string.copy_playlist_hint),
                Modifier.padding(start = 4.dp, top = 4.dp, bottom = 8.dp),
                fontSize = 14.sp,
                lineHeight = 19.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
    }
}

@Composable
internal fun PlaylistDialog(vm: MainModel, video: Video) {
    val lists by vm.lists.collectAsStateWithLifecycle()
    val local = remember(lists) { lists.filter { it.remoteId.isBlank() } }
    var creating by rememberSaveable(video.id) { mutableStateOf(false) }
    if (creating) {
        PlaylistEditor(R.string.create_list, "", { creating = false }) { name ->
            vm.append(video, newShelf(name))
        }
        return
    }
    ChoiceDialog(R.string.save, { vm.saveTo = null }, scroll = false) {
        Text(
            video.title,
            Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
            fontSize = 14.sp,
            lineHeight = 19.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            Modifier.fillMaxWidth()
                .clickable { creating = true }
                .heightIn(min = 52.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Add, null, tint = MaterialTheme.colorScheme.primary)
            Text(
                stringResource(R.string.create_list),
                Modifier.padding(start = 14.dp),
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
            )
        }
        if (local.isNotEmpty()) {
            HorizontalDivider()
            FadingColumn(
                Modifier.heightIn(max = 400.dp),
                surface = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                items(local, key = { it.key }) { shelf ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { vm.append(video, shelf) }
                            .heightIn(min = 54.dp)
                            .padding(horizontal = 4.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.PlaylistPlay,
                            null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            shelf.name,
                            Modifier.weight(1f).padding(start = 14.dp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun PlaylistActions(vm: MainModel, results: Results, linked: Boolean) {
    var copy by remember { mutableStateOf(false) }
    val enabled = !results.extending && !results.loading
    if (copy)
        PlaylistEditor(
            R.string.copy_playlist,
            vm.current.title.ifBlank {
                stringResource(R.string.create_list)
            },
            { copy = false },
            vm::copyPlaylist,
        )
    Column {
        if (linked) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Default.Public,
                    null,
                    Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.linked_playlist),
                    Modifier.weight(1f).padding(horizontal = 8.dp),
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton({ copy = true }, enabled = enabled) {
                    Icon(Icons.Default.ContentCopy, null, Modifier.size(19.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.copy_playlist))
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            listOf(false, true).forEach { background ->
                TextButton(
                    { vm.playPlaylist(background) },
                    Modifier.weight(1f),
                    enabled = enabled,
                ) {
                    Icon(
                        if (background) Icons.Default.Headphones else Icons.Default.PlayArrow,
                        null,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        stringResource(
                            if (background) R.string.play_background else R.string.play_all
                        ),
                        lineHeight = 18.sp,
                    )
                }
            }
        }
        if (results.extending) LinearProgressIndicator(Modifier.fillMaxWidth())
        else HorizontalDivider()
    }
}

@Composable
internal fun LocalPlaylist(vm: MainModel, screen: Screen) {
    val state = screen.remote
    if (state.loading) return
    if (state.localItems.isEmpty()) {
        Empty(Page.PLAYLIST, R.string.empty_local_list)
        return
    }
    Column {
        PlaylistActions(vm, state, linked = false)
        ReorderVideos(
            vm,
            state.videos,
            removal = { index ->
                VideoRemoval(R.string.remove_list) {
                    if (vm.screen === screen) vm.removeFromList(index, state.videos[index])
                }
            },
            move = { from, to ->
                vm.moveEntry(screen, state.localItems[from], to)
            },
        ) { index ->
            vm.play(state.videos[index])
        }
    }
}
