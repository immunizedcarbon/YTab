package de.ytab.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import de.ytab.youtube.YoutubeLinks

internal fun openInBrowser(context: Context, url: String, vm: MainModel) {
    val page =
        Intent(Intent.ACTION_VIEW, url.toUri()).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            // Resolve as a generic HTTPS page so an associated YouTube link cannot loop to YTab.
            selector =
                Intent(Intent.ACTION_VIEW, "https:".toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
        }
    openExternal(context, page, vm)
}

internal fun youtubeIntent(id: String, position: Long = 0): Intent {
    val uri = "https://www.youtube.com/watch".toUri().buildUpon().appendQueryParameter("v", id)
    if (position >= 1000) uri.appendQueryParameter("t", "${position / 1000}s")
    return youtubeIntent(uri.build())
}

private fun youtubeIntent(uri: Uri) =
    Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.youtube")

@Composable
internal fun canOpenYoutube(id: String): Boolean =
    canOpenYoutube(remember(id) { youtubeIntent(id) })

@Composable
private fun canOpenYoutube(intent: Intent): Boolean {
    val context = LocalContext.current
    var available by remember(intent) { mutableStateOf(false) }
    LifecycleResumeEffect(intent) {
        available = intent.resolveActivity(context.packageManager) != null
        onPauseOrDispose {}
    }
    return available
}

internal fun openExternal(context: Context, page: Intent, vm: MainModel) {
    try {
        context.startActivity(page)
        vm.session.value?.takeUnless { it.cast.active }?.pauseLocal()
    } catch (_: android.content.ActivityNotFoundException) {
        vm.message = context.getString(R.string.open_failed)
    } catch (_: SecurityException) {
        vm.message = context.getString(R.string.open_failed)
    }
}

internal fun share(context: Context, url: String) {
    context.startActivity(
        Intent.createChooser(
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, url)
            },
            null,
        )
    )
}

@Composable
internal fun ChannelLinkActions(
    vm: MainModel,
    id: String,
    dismiss: () -> Unit,
    item: @Composable (ImageVector, Int, () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val url = remember(id) { YoutubeLinks.channelUrl(id) } ?: return
    val youtube = remember(url) { youtubeIntent(url.toUri()) }
    item(Icons.Default.Share, R.string.share) {
        dismiss()
        share(context, url)
    }
    item(Icons.Default.OpenInBrowser, R.string.browser) {
        dismiss()
        openInBrowser(context, url, vm)
    }
    if (canOpenYoutube(youtube))
        item(Icons.Default.SmartDisplay, R.string.open_youtube) {
            dismiss()
            openExternal(context, youtube, vm)
        }
}
