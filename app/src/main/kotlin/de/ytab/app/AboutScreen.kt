package de.ytab.app

import android.content.pm.PackageManager
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val DONATION_SITE = "https://newpipe.net/donate/"

@Composable
private fun InfoColumn(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 680.dp)
                .fillMaxWidth()
                .scrollWithFade()
                .padding(vertical = 14.dp),
            content = content,
        )
    }
}

@Composable
private fun Note(id: Int) {
    Text(
        stringResource(id),
        Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    )
}

@Composable
internal fun AboutScreen(vm: MainModel) {
    val context = LocalContext.current
    val version =
        remember(context) {
            context.packageManager
                .getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
                .versionName
                .orEmpty()
        }
    val source by assetText("about/source.txt")
    InfoColumn {
        Row(Modifier.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.mark), null, Modifier.size(78.dp), tint = Accent)
            Column {
                Text(
                    stringResource(R.string.app_name),
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 24.sp,
                )
                Text(
                    stringResource(R.string.app_version, version),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            stringResource(R.string.about_summary),
            Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            lineHeight = 22.sp,
        )
        HorizontalDivider(Modifier.padding(vertical = 10.dp))
        Text(
            stringResource(R.string.about_credits),
            Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
        )
        InfoRow(
            Icons.Default.Widgets,
            stringResource(R.string.modules),
            stringResource(R.string.modules_hint),
        ) {
            vm.go(Page.MODULES)
        }
        InfoRow(
            Icons.Default.Description,
            stringResource(R.string.licenses),
            stringResource(R.string.about_terms),
        ) {
            vm.go(Page.LICENSES)
        }
        if (!source.isNullOrEmpty())
            InfoRow(
                Icons.Default.Code,
                stringResource(R.string.about_source),
                "YTab $version",
                external = true,
            ) {
                source?.let { openInBrowser(context, it, vm) }
            }
        InfoRow(
            Icons.Default.Public,
            "NewPipe",
            stringResource(R.string.about_origin),
            external = true,
        ) {
            openInBrowser(context, "https://newpipe.net/", vm)
        }
        InfoRow(Icons.Default.Favorite, stringResource(R.string.donate_title), "NewPipe e.V.") {
            vm.go(Page.DONATE)
        }
        HorizontalDivider(Modifier.padding(vertical = 10.dp))
        Note(R.string.about_independent)
        Note(R.string.about_notice)
    }
}

@Composable
internal fun DonateScreen(vm: MainModel) {
    val context = LocalContext.current
    InfoColumn {
        Spacer(Modifier.height(16.dp))
        Icon(
            Icons.Default.Favorite,
            null,
            Modifier.padding(horizontal = 20.dp).size(42.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            stringResource(R.string.donate_title),
            Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
            fontSize = 23.sp,
            lineHeight = 29.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            stringResource(R.string.donate_text),
            Modifier.padding(horizontal = 20.dp),
            lineHeight = 23.sp,
        )
        HorizontalDivider(Modifier.padding(vertical = 18.dp))
        InfoRow(
            Icons.Default.Public,
            stringResource(R.string.donate_open),
            stringResource(R.string.donate_site),
            external = true,
        ) {
            openInBrowser(context, DONATION_SITE, vm)
        }
    }
}

@Composable
private fun InfoRow(
    icon: ImageVector,
    title: String,
    description: String,
    external: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            Text(title, fontSize = 16.sp, lineHeight = 21.sp)
            Text(
                description,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 14.sp,
                lineHeight = 19.sp,
            )
        }
        Icon(
            if (external) Icons.AutoMirrored.Filled.OpenInNew
            else Icons.AutoMirrored.Filled.KeyboardArrowRight,
            null,
            Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun assetText(path: String): State<String?> {
    val assets = LocalContext.current.assets
    return produceState<String?>(null, path, assets) {
        value =
            withContext(Dispatchers.IO) { assets.open(path).bufferedReader().use { it.readText() } }
    }
}

private data class Module(
    val group: String,
    val name: String,
    val version: String,
    val license: String,
) {
    val family
        get() =
            when (group) {
                "androidx.media3" -> "Media3"
                "androidx.room3" -> "Room"
                "androidx.datastore" -> "DataStore"
                "io.github.biolend83" -> "Castwire"
                "io.github.dokar3" -> "QuickJS-KT"
                "io.coil-kt.coil3" -> "Coil"
                "com.squareup.okhttp3" -> "OkHttp"
                "com.squareup.okio" -> "Okio"
                "org.conscrypt" -> "Conscrypt"
                "org.jetbrains.kotlin" -> "Kotlin"
                else -> group
            }
}

@Composable
internal fun ComponentsScreen(vm: MainModel, page: Page) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val width = Modifier.widthIn(max = 680.dp).fillMaxWidth()
        if (page == Page.LICENSES) Licenses(vm, width) else RuntimeModules(width)
    }
}

@Composable
private fun RuntimeModules(modifier: Modifier) {
    val input by assetText("about/modules.txt")
    val modules =
        remember(input) {
            input
                .orEmpty()
                .lineSequence()
                .filter(String::isNotBlank)
                .map {
                    val (group, name, version, license) = it.split(':', limit = 4)
                    Module(group, name, version, license)
                }
                .toList()
        }
    ModuleList(modules, modifier)
}

@Composable
private fun ModuleList(modules: List<Module>, modifier: Modifier) {
    val field = rememberTextFieldState()
    val filter = field.text.toString().trim()
    val groups =
        remember(modules, filter) {
            modules
                .filter {
                    it.family.contains(filter, true) ||
                        it.name.contains(filter, true) ||
                        it.group.contains(filter, true)
                }
                .groupBy { it.family }
                .entries
                .sortedWith(compareBy({ it.key.contains('.') }, { it.key.lowercase() }))
        }
    Column(modifier) {
        FormField(
            field,
            R.string.modules_search,
            Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            icon = Icons.Default.Search,
        )
        if (groups.isEmpty()) Note(R.string.empty_search)
        FadingColumn {
            items(groups, key = { it.key }) { (family, variants) ->
                var open by rememberSaveable { mutableStateOf(false) }
                val versions = remember(variants) { variants.map { it.version }.distinct() }
                Column(Modifier.fillMaxWidth().animateContentSize()) {
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { open = !open }
                            .heightIn(min = 54.dp)
                            .padding(horizontal = 18.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            family,
                            Modifier.weight(1f).padding(end = 8.dp),
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            versions.singleOrNull()
                                ?: pluralStringResource(
                                    R.plurals.modules_count,
                                    variants.size,
                                    variants.size,
                                ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 14.sp,
                        )
                        Icon(
                            if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            null,
                            Modifier.padding(start = 8.dp),
                        )
                    }
                    if (open)
                        variants.forEach { module ->
                            Column(Modifier.padding(start = 32.dp, end = 16.dp, bottom = 12.dp)) {
                                Text(
                                    "${module.group}:${module.name}",
                                    fontSize = 14.sp,
                                    lineHeight = 19.sp,
                                )
                                Text(
                                    "${module.version} · ${module.license}",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 13.sp,
                                    lineHeight = 18.sp,
                                )
                            }
                        }
                }
                HorizontalDivider()
            }
        }
    }
}
