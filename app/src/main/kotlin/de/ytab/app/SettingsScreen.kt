package de.ytab.app

import android.app.LocaleManager
import android.os.LocaleList
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ManageSearch
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.ytab.core.AudioPreload
import java.text.Collator
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt

private val AudioPreload.label
    get() =
        when (this) {
            AudioPreload.Off -> R.string.preload_off
            AudioPreload.Unmetered -> R.string.preload_unmetered
            AudioPreload.AllNetworks -> R.string.preload_always
        }

@Composable
internal fun ChoiceDialog(
    title: Int,
    dismiss: () -> Unit,
    footer: (@Composable RowScope.() -> Unit)? = null,
    scroll: Boolean = true,
    maxWidth: Dp = 472.dp,
    choices: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            Modifier.safeDrawingPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .widthIn(max = maxWidth)
                .fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column {
                Row(
                    Modifier.fillMaxWidth()
                        .padding(start = 20.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(title),
                        Modifier.weight(1f),
                        fontSize = 19.sp,
                        lineHeight = 24.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Action(Icons.Default.Close, R.string.close, click = dismiss)
                }
                HorizontalDivider()
                Column(
                    Modifier.weight(1f, fill = false)
                        .fillMaxWidth()
                        .then(
                            if (scroll)
                                Modifier.scrollWithFade(MaterialTheme.colorScheme.surfaceContainer)
                            else Modifier
                        )
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    content = choices,
                )
                if (footer != null) {
                    HorizontalDivider()
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                        content = footer,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ConfirmDeletion(
    title: Int,
    hint: Int,
    name: String,
    dismiss: () -> Unit,
    delete: () -> Unit,
) {
    ChoiceDialog(
        title,
        dismiss,
        footer = {
            TextButton(dismiss) { Text(stringResource(R.string.cancel)) }
            TextButton({
                delete()
                dismiss()
            }) {
                Text(stringResource(title), color = MaterialTheme.colorScheme.error)
            }
        },
    ) {
        Text(name, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        Text(
            stringResource(hint),
            Modifier.padding(top = 8.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun Choice(
    label: String,
    selected: Boolean? = null,
    detail: String? = null,
    onClick: () -> Unit,
) {
    val action =
        if (selected == null) Modifier.clickable(onClick = onClick)
        else Modifier.selectable(selected, onClick = onClick, role = Role.RadioButton)
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 50.dp)
            .then(action)
            .padding(horizontal = 4.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                label,
                fontSize = 16.sp,
                lineHeight = 21.sp,
                fontWeight = if (selected == true) FontWeight.Medium else FontWeight.Normal,
            )
            if (!detail.isNullOrBlank())
                Text(
                    detail,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
        }
        if (selected == true)
            Icon(
                Icons.Default.Check,
                null,
                Modifier.padding(start = 12.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        else if (selected == false) Spacer(Modifier.width(36.dp))
    }
}

@Composable
private fun Section(label: Int) {
    Text(
        stringResource(label),
        Modifier.padding(start = 64.dp, top = 16.dp, bottom = 2.dp),
        color = MaterialTheme.colorScheme.primary,
        fontSize = 14.sp,
        fontWeight = FontWeight.Medium,
    )
}

@Composable
fun SettingsScreen(vm: MainModel) {
    val context = LocalContext.current
    val options by vm.options.collectAsStateWithLifecycle()
    val locale = context.getSystemService(LocaleManager::class.java)
    val display = LocalConfiguration.current.locales[0]
    var panel by remember { mutableIntStateOf(0) }
    val read =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
            vm.backup(it, false)
        }
    val write =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/zip")
        ) {
            vm.backup(it, true)
        }
    val themes =
        mapOf(
            "auto_device_theme" to R.string.auto,
            "light_theme" to R.string.light,
            "dark_theme" to R.string.dark,
            "black_theme" to R.string.black,
        )
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 680.dp).fillMaxWidth().scrollWithFade().padding(bottom = 18.dp)
        ) {
            Section(R.string.appearance)
            SettingRow(
                Icons.Default.Palette,
                R.string.theme,
                stringResource(themes[options.theme] ?: R.string.auto),
                Modifier.clickable { panel = R.string.theme },
            )
            val language =
                locale.applicationLocales[0]?.let {
                    it.getDisplayLanguage(it).replaceFirstChar { c -> c.titlecase(it) }
                }
            SettingRow(
                Icons.Default.Language,
                R.string.language,
                language ?: stringResource(R.string.auto),
                Modifier.clickable { panel = R.string.language },
            )
            Preference(
                vm,
                Icons.Default.Tune,
                R.string.formats,
                "ytab_show_formats",
                options.showFormats,
                R.string.formats_hint,
            )
            HorizontalDivider()
            Section(R.string.playback)
            Preference(
                vm,
                Icons.Default.PlayCircleOutline,
                R.string.autoplay,
                "ytab_autoplay",
                options.autoPlay,
                R.string.autoplay_hint,
            )
            SettingRow(
                Icons.Default.HighQuality,
                R.string.quality,
                if (options.height == 0) stringResource(R.string.auto) else "${options.height}p",
                Modifier.clickable { panel = R.string.quality },
            )
            val tempo =
                if (options.speed == 1f && options.pitch == 1f) stringResource(R.string.standard)
                else
                    stringResource(
                        R.string.tempo_summary,
                        factor(options.speed),
                        (options.pitch * 100).roundToInt(),
                    )
            SettingRow(
                Icons.Default.Speed,
                R.string.speed,
                tempo,
                Modifier.clickable { panel = R.string.speed },
            )
            Preference(
                vm,
                Icons.Default.GraphicEq,
                R.string.silence,
                "playback_skip_silence_key",
                options.skipSilence,
                R.string.silence_hint,
            )
            SettingRow(
                Icons.Default.CloudDownload,
                R.string.preload,
                stringResource(options.preloadAudio.label),
                Modifier.clickable { panel = R.string.preload },
            )
            HorizontalDivider()
            Section(R.string.live_preferences)
            SettingRow(
                Icons.Default.Public,
                R.string.live_country,
                if (options.liveCountry.isBlank()) stringResource(R.string.auto)
                else preferenceName(options.liveCountry, true, display),
                Modifier.clickable { panel = R.string.live_country },
            )
            SettingRow(
                Icons.Default.Translate,
                R.string.live_language,
                if (options.liveLanguage.isBlank()) stringResource(R.string.auto)
                else preferenceName(options.liveLanguage, false, display),
                Modifier.clickable { panel = R.string.live_language },
            )
            Text(
                stringResource(R.string.live_hint),
                Modifier.padding(start = 64.dp, end = 20.dp, bottom = 12.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
            HorizontalDivider()
            Section(R.string.feed)
            Preference(
                vm,
                Icons.Default.LiveTv,
                R.string.feed_events,
                "ytab_feed_events",
                options.feedEvents,
                R.string.feed_events_hint,
            )
            HorizontalDivider()
            Section(R.string.history)
            Preference(
                vm,
                Icons.Default.History,
                R.string.watch,
                "enable_watch_history",
                options.watchHistory,
            )
            Preference(
                vm,
                Icons.Default.Search,
                R.string.queries,
                "enable_search_history",
                options.searchHistory,
            )
            Preference(
                vm,
                Icons.AutoMirrored.Filled.ManageSearch,
                R.string.search_as_you_type,
                "ytab_search_as_you_type",
                options.searchAsYouType,
                R.string.search_as_you_type_hint,
            )
            HorizontalDivider()
            Section(R.string.backup)
            SettingRow(
                Icons.Default.FileOpen,
                R.string.import_zip,
                stringResource(R.string.backup_hint),
                Modifier.clickable {
                    read.launch(arrayOf("application/zip", "application/octet-stream"))
                },
            )
            SettingRow(
                Icons.Default.SaveAlt,
                R.string.export_zip,
                stringResource(R.string.backup_export_hint),
                Modifier.clickable {
                    write.launch("YTab-${LocalDate.now()}.zip")
                },
            )
        }
    }
    if (panel == R.string.speed) TempoDialog(vm) { panel = 0 }
    else if (panel == R.string.live_country || panel == R.string.live_language) {
        val country = panel == R.string.live_country
        LivePreference(
            panel,
            country,
            if (country) options.liveCountry else options.liveLanguage,
            close = { panel = 0 },
        ) { code ->
            vm.setting(if (country) "ytab_live_country" else "ytab_live_language", code)
            panel = 0
        }
    } else if (panel != 0)
        ChoiceDialog(panel, { panel = 0 }) {
            when (panel) {
                R.string.theme ->
                    themes.forEach { (key, title) ->
                        Choice(stringResource(title), options.theme == key) {
                            vm.setting("theme", key)
                            panel = 0
                        }
                    }
                R.string.preload -> {
                    Text(
                        stringResource(R.string.preload_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                    AudioPreload.entries.forEach { mode ->
                        Choice(stringResource(mode.label), mode == options.preloadAudio) {
                            vm.setting("ytab_preload_audio", mode.key)
                            panel = 0
                        }
                    }
                }
                R.string.quality ->
                    listOf(0, 144, 240, 360, 480, 720, 1080, 1440, 2160).forEach {
                        Choice(
                            if (it == 0) stringResource(R.string.auto) else "${it}p",
                            options.height == it,
                        ) {
                            vm.setting(
                                "default_resolution",
                                if (it == 0) "best_resolution" else "${it}p",
                            )
                            panel = 0
                        }
                    }
                R.string.language -> {
                    val supported =
                        remember(context) {
                            android.app.LocaleConfig(context).supportedLocales
                                ?: LocaleList.getEmptyLocaleList()
                        }
                    Choice(stringResource(R.string.auto), locale.applicationLocales.isEmpty) {
                        panel = 0
                        locale.applicationLocales = LocaleList.getEmptyLocaleList()
                    }
                    repeat(supported.size()) { index ->
                        val entry = supported[index]
                        val title =
                            entry.getDisplayLanguage(entry).replaceFirstChar { it.titlecase(entry) }
                        Choice(title, locale.applicationLocales[0] == entry) {
                            panel = 0
                            locale.applicationLocales = LocaleList(entry)
                        }
                    }
                }
            }
        }
}

@Composable
private fun SettingRow(
    icon: ImageVector,
    label: Int,
    info: String?,
    modifier: Modifier,
    checked: Boolean? = null,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val secondary = MaterialTheme.colorScheme.onSurfaceVariant
        Icon(icon, null, Modifier.size(24.dp), tint = secondary)
        Column(Modifier.weight(1f).padding(start = 20.dp, end = 12.dp)) {
            Text(stringResource(label), fontSize = 16.sp, lineHeight = 21.sp)
            if (info != null) Text(info, fontSize = 14.sp, lineHeight = 19.sp, color = secondary)
        }
        if (checked != null) {
            val position by animateFloatAsState(if (checked) 1f else 0f, label = "switch")
            val active = MaterialTheme.colorScheme.primary
            val base = MaterialTheme.colorScheme.surface
            Canvas(Modifier.size(38.dp, 24.dp)) {
                val x =
                    if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Ltr) position
                    else 1 - position
                val center = Offset(10.dp.toPx() + x * 18.dp.toPx(), size.height / 2)
                drawRoundRect(
                    if (checked) active.copy(.5f) else secondary.copy(.46f),
                    Offset(1.dp.toPx(), 5.dp.toPx()),
                    Size(36.dp.toPx(), 14.dp.toPx()),
                    CornerRadius(7.dp.toPx()),
                )
                drawCircle(base, 10.5.dp.toPx(), center)
                drawCircle(if (checked) active else secondary, 9.5.dp.toPx(), center)
            }
        }
    }
}

@Composable
private fun Preference(
    vm: MainModel,
    icon: ImageVector,
    label: Int,
    key: String,
    active: Boolean,
    info: Int? = null,
) {
    SettingRow(
        icon,
        label,
        info?.let { stringResource(it) },
        Modifier.toggleable(active, role = Role.Switch) { vm.setting(key, it) },
        active,
    )
}

private fun preferenceName(code: String, country: Boolean, display: Locale): String {
    val label =
        if (country) Locale.Builder().setRegion(code).build().getDisplayCountry(display)
        else Locale.forLanguageTag(code).getDisplayLanguage(display)
    return label.replaceFirstChar { it.titlecase(display) }
}

@Composable
private fun LivePreference(
    title: Int,
    country: Boolean,
    selected: String,
    close: () -> Unit,
    choose: (String) -> Unit,
) {
    val display = LocalConfiguration.current.locales[0]
    val options =
        remember(country, display) {
            val codes = if (country) Locale.getISOCountries() else Locale.getISOLanguages()
            val collator = Collator.getInstance(display)
            codes
                .map { it to preferenceName(it, country, display) }
                .sortedWith { a, b -> collator.compare(a.second, b.second) }
        }
    val field = rememberTextFieldState()
    val query = field.text.toString().trim()
    val filtered =
        remember(query, options) {
            options.filter { (code, label) ->
                label.contains(query, ignoreCase = true) || code.equals(query, ignoreCase = true)
            }
        }
    ChoiceDialog(title, close, scroll = false) {
        FormField(field, R.string.search_short, icon = Icons.Default.Search)
        FadingColumn(
            Modifier.fillMaxWidth(),
            surface = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            if (query.isBlank())
                item {
                    Choice(stringResource(R.string.auto), selected.isBlank()) { choose("") }
                    HorizontalDivider()
                }
            items(filtered, key = { it.first }) { (code, label) ->
                Choice(label, selected == code) { choose(code) }
            }
            if (filtered.isEmpty())
                item { Text(stringResource(R.string.empty_search), Modifier.padding(14.dp)) }
        }
    }
}
