package de.ytab.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.ytab.core.Subscription
import de.ytab.core.conflictsWithGroup
import de.ytab.core.hasVisibleName

@Composable
internal fun Subscriptions(vm: MainModel) {
    val channels by vm.channels.collectAsStateWithLifecycle()
    if (channels.isEmpty()) {
        Empty(Page.SUBSCRIPTIONS, R.string.empty_subs)
        return
    }
    val options by vm.options.collectAsStateWithLifecycle()
    val grid = options.grid
    val groups by vm.groups.collectAsStateWithLifecycle()
    var edit by rememberSaveable { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<Subscription?>(null) }
    FadingGrid(GridCells.Adaptive(if (grid) 116.dp else 360.dp), Modifier.fillMaxSize()) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column {
                Text(
                    stringResource(R.string.groups),
                    Modifier.padding(start = 16.dp, top = 14.dp),
                    fontWeight = FontWeight.Medium,
                )
                LazyRow(
                    Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    item {
                        GroupTile(stringResource(R.string.new_group), Icons.Default.Add) {
                            edit = ""
                        }
                    }
                    if (groups.isNotEmpty())
                        item {
                            GroupTile(stringResource(R.string.all_news), Page.FEED.symbol) {
                                vm.go(Page.FEED)
                            }
                        }
                    items(groups.keys.sortedBy { it.lowercase() }, key = { it }) { name ->
                        GroupTile(name, Icons.Default.Folder, { edit = name }) {
                            vm.navigate(Route(Page.GROUP, name, name))
                        }
                    }
                }
                HorizontalDivider()
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.subscriptions) + " (${channels.size})",
                        Modifier.weight(1f),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Action(
                        if (grid) Icons.AutoMirrored.Filled.List else Icons.Default.GridView,
                        if (grid) R.string.list_view else R.string.grid_view,
                    ) {
                        vm.setting("ytab_grid", !grid)
                    }
                }
            }
        }
        items(channels, key = { it.id }) { channel ->
            val tile =
                Modifier.fillMaxWidth()
                    .combinedClickable(
                        onClick = { vm.navigate(Route(Page.CHANNEL, channel.id, channel.name)) },
                        onLongClick = { selected = channel },
                        onLongClickLabel = stringResource(R.string.more),
                    )
            if (grid)
                Column(tile.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    ChannelAvatar(vm, channel, 72.dp)
                    Text(
                        channel.name,
                        Modifier.padding(top = 6.dp),
                        maxLines = 2,
                        fontSize = 14.sp,
                        lineHeight = 18.sp,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
            else
                Row(
                    tile.padding(horizontal = 16.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChannelAvatar(vm, channel, 42.dp)
                    Text(
                        channel.name,
                        Modifier.padding(start = 16.dp),
                        maxLines = 2,
                        fontSize = 15.sp,
                        lineHeight = 20.sp,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
        }
    }
    edit?.let { name -> GroupEditor(vm, name, groups, channels) { edit = null } }
    selected?.let { channel ->
        ChoiceDialog(R.string.more, { selected = null }) {
            Text(channel.name, fontWeight = FontWeight.Medium)
            ChannelLinkActions(vm, channel.id, { selected = null }) { _, label, action ->
                Choice(stringResource(label)) { action() }
            }
            Choice(stringResource(R.string.unsubscribe)) {
                selected = null
                if (channels.any { it.id == channel.id }) vm.unsubscribe(channel.id)
            }
        }
    }
}

@Composable
private fun GroupTile(
    name: String,
    icon: ImageVector,
    hold: (() -> Unit)? = null,
    open: () -> Unit,
) {
    Column(
        Modifier.width(90.dp)
            .combinedClickable(
                onClick = open,
                onLongClick = hold,
                onLongClickLabel = if (hold == null) null else stringResource(R.string.edit_group),
            )
            .padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            icon,
            null,
            Modifier.size(44.dp)
                .background(MaterialTheme.colorScheme.onSurface.copy(.07f), CircleShape)
                .padding(10.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            name,
            Modifier.padding(top = 6.dp),
            fontSize = 13.sp,
            lineHeight = 17.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun GroupEditor(
    vm: MainModel,
    previous: String,
    groups: Map<String, Set<String>>,
    channels: List<Subscription>,
    close: () -> Unit,
) {
    val original = previous.ifEmpty { null }
    val field = rememberTextFieldState(previous)
    val title = field.text.toString().trim()
    val eligible = remember(channels) { channels.mapTo(hashSetOf()) { it.id } }
    val initial =
        remember(original, groups, eligible) { groups[original].orEmpty().intersect(eligible) }
    var selected by rememberSaveable(previous) { mutableStateOf(initial) }
    val members = remember(selected, eligible) { selected.intersect(eligible) }
    val conflict = groups.keys.asSequence().conflictsWithGroup(original, title)
    val valid =
        title.hasVisibleName() &&
            !conflict &&
            members.isNotEmpty() &&
            (title != previous || members != initial)
    var deleting by rememberSaveable { mutableStateOf(false) }
    if (deleting) {
        ConfirmDeletion(
            R.string.delete_group,
            R.string.delete_group_hint,
            previous,
            { deleting = false },
        ) {
            vm.editGroup(original, null, emptySet())
            close()
        }
        return
    }
    ChoiceDialog(
        if (original == null) R.string.create_group else R.string.edit_group,
        close,
        scroll = false,
        footer = {
            if (original != null)
                Action(Icons.Default.DeleteOutline, R.string.delete_group) {
                    deleting = true
                }
            Spacer(Modifier.weight(1f))
            TextButton(close) { Text(stringResource(R.string.cancel)) }
            TextButton(
                {
                    vm.editGroup(original, title, members)
                    close()
                },
                enabled = valid,
            ) {
                Text(
                    stringResource(
                        if (original == null) R.string.create else R.string.apply_options
                    ),
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
    ) {
        FormField(
            field,
            R.string.group_name,
            icon = Icons.Default.Folder,
            errorLabel = if (conflict) R.string.group_name_taken else null,
        )
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 6.dp, top = 14.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.choose_channels),
                Modifier.weight(1f),
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(R.string.selection_count, members.size, channels.size),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        FadingColumn(
            Modifier.fillMaxWidth().heightIn(max = 368.dp),
            surface = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            items(channels, key = { it.id }) { channel ->
                val checked = channel.id in members
                Row(
                    Modifier.fillMaxWidth()
                        .toggleable(checked, role = Role.Checkbox) {
                            selected = if (it) members + channel.id else members - channel.id
                        }
                        .heightIn(min = 52.dp)
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChannelAvatar(vm, channel, 34.dp)
                    Text(
                        channel.name,
                        Modifier.weight(1f).padding(horizontal = 12.dp),
                        fontSize = 15.sp,
                        lineHeight = 20.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Icon(
                        if (checked) Icons.Default.CheckCircle
                        else Icons.Default.RadioButtonUnchecked,
                        null,
                        Modifier.size(22.dp),
                        tint =
                            if (checked) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline,
                    )
                }
            }
        }
    }
}
