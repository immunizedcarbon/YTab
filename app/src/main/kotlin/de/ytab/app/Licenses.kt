package de.ytab.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Description
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class Notice(val name: String, val terms: String, vararg val files: String)

private val notices =
    listOf(
        Notice("YTab · NewPipe", "GPL-3.0", "NewPipe-NOTICE", "GPL-3.0"),
        Notice("Castwire", "AGPL-3.0", "Castwire-AGPL-3.0"),
        Notice(
            "AndroidX · Compose · Media3 · Room · DataStore · Coil · Guava · Okio",
            "Apache-2.0",
            "Apache-2.0",
        ),
        Notice("Protocol Buffers (DataStore)", "BSD-3-Clause", "Protobuf-LICENSE"),
        Notice(
            "Kotlin · ThreeTen · Boost",
            "Apache-2.0 · BSD-3-Clause · BSL-1.0",
            "Kotlin-COPYRIGHT",
            "Kotlin-threetenbp_license",
            "Kotlin-boost_LICENSE",
        ),
        Notice(
            "Coroutines · Serialization · AtomicFU",
            "Apache-2.0",
            "kotlinx.coroutines-NOTICE",
            "kotlinx.serialization-NOTICE",
            "kotlinx-atomicfu-NOTICE",
        ),
        Notice("Conscrypt · Netty · Harmony", "Apache-2.0", "Conscrypt-NOTICE", "LICENSE.netty"),
        Notice(
            "BoringSSL · fiat-crypto",
            "Apache-2.0",
            "BoringSSL-fiat-LICENSE",
            "BoringSSL-LICENSE",
        ),
        Notice(
            "OkHttp · Public Suffix List",
            "Apache-2.0 · MPL-2.0",
            "OkHttp-PSL-NOTICE",
            "MPL-2.0",
        ),
        Notice("Unicode", "Unicode-3.0", "Unicode-LICENSE"),
        Notice(
            "QuickJS-KT · QuickJS · c-vector",
            "Apache-2.0 · MIT",
            "QuickJS-LICENSE",
            "QuickJS-quickjs.c-NOTICE",
            "c-vector-LICENSE",
        ),
        Notice("googlevideo · BgUtils", "MIT", "/LuanRT-LICENSE.txt"),
        Notice(
            "yt-dlp-ejs · astring · meriyah",
            "Unlicense · MIT · ISC",
            "/ejs/LICENSE",
            "EJS-NOTICE",
        ),
    )

@Composable
internal fun Licenses(vm: MainModel, modifier: Modifier) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val source by assetText("about/psl-source.txt")
    FadingColumn(modifier) {
        items(notices, key = { it.name }) { notice ->
            Row(
                Modifier.fillMaxWidth()
                    .clickable(onClickLabel = stringResource(R.string.license_read)) {
                        selected = notice.name
                    }
                    .padding(horizontal = 20.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Default.Description,
                    null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(Modifier.weight(1f).padding(start = 16.dp)) {
                    Text(notice.name, fontSize = 16.sp, lineHeight = 21.sp)
                    Text(
                        notice.terms,
                        fontSize = 14.sp,
                        lineHeight = 19.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            HorizontalDivider()
        }
        source?.let { url ->
            item {
                TextButton(
                    onClick = { openInBrowser(context, url, vm) },
                    modifier = Modifier.padding(10.dp),
                ) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, null)
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.component_source))
                }
            }
        }
    }
    notices
        .firstOrNull { it.name == selected }
        ?.let { notice ->
            LicenseReader(notice) { selected = null }
        }
}

@Composable
private fun LicenseReader(notice: Notice, close: () -> Unit) {
    val assets = LocalContext.current.assets
    val documents by
        produceState<List<List<LicenseParagraph>>>(emptyList(), notice, assets) {
            value =
                withContext(Dispatchers.IO) {
                    notice.files.map { file ->
                        val path = if (file.startsWith("/")) file.drop(1) else "about/$file.txt"
                        assets.open(path).bufferedReader().use { licenseParagraphs(it.readText()) }
                    }
                }
        }
    if (documents.isEmpty()) return
    ChoiceDialog(R.string.licenses, close, maxWidth = 608.dp) {
        val body =
            MaterialTheme.typography.bodyLarge.copy(
                fontSize = 15.sp,
                lineHeight = 22.sp,
                letterSpacing = 0.sp,
                lineBreak = LineBreak.Paragraph,
            )
        val headingStyle = body.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        val address = body.copy(fontSize = 13.sp, lineHeight = 19.sp)
        val listItem = body.copy(textIndent = TextIndent(restLine = 1.4.em))
        // Keep the entire document selectable, including paragraphs outside the viewport.
        SelectionContainer {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    notice.name,
                    Modifier.semantics { heading() },
                    color = MaterialTheme.colorScheme.primary,
                    fontSize = 17.sp,
                    lineHeight = 23.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                documents.forEachIndexed { index, paragraphs ->
                    if (index > 0) HorizontalDivider(Modifier.padding(top = 8.dp))
                    paragraphs.forEach { paragraph ->
                        Text(
                            paragraph.text,
                            if (paragraph.part == LicensePart.Heading)
                                Modifier.semantics { heading() }
                            else Modifier,
                            style =
                                when (paragraph.part) {
                                    LicensePart.Heading -> headingStyle
                                    LicensePart.Address -> address
                                    LicensePart.Item -> listItem
                                    LicensePart.Body -> body
                                },
                        )
                    }
                }
            }
        }
    }
}
