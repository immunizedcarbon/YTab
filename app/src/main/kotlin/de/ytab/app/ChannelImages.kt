package de.ytab.app

import android.os.SystemClock
import android.util.LruCache
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil3.compose.AsyncImage
import de.ytab.core.Subscription
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Only the visible row or menu can request a repair. Scroll past it and the job is cancelled. */
internal class ChannelImages(private val graph: AppContainer) {
    private val recent = LruCache<String, String>(128)
    private val checked = LruCache<String, Long>(128)
    private val slots = Semaphore(2)

    suspend fun remember(id: String, url: String) {
        if (id.isBlank() || url.isBlank()) return
        recent.put(id, url)
        graph.library.updateAvatar(id, url)
    }

    suspend fun resolve(id: String, failed: String): String {
        recent
            .get(id)
            ?.takeIf { it != failed }
            ?.let {
                return it
            }
        delay(400)
        return slots.withPermit {
            recent
                .get(id)
                ?.takeIf { it != failed }
                ?.let {
                    return@withPermit it
                }
            val now = SystemClock.elapsedRealtime()
            if (checked.get(id)?.let { now - it < 600_000 } == true) return@withPermit ""
            checked.put(id, now)
            try {
                val url = graph.youtube.avatar(id)
                if (url.isNotBlank()) remember(id, url)
                url
            } catch (e: CancellationException) {
                checked.remove(id)
                throw e
            } catch (_: Exception) {
                ""
            }
        }
    }
}

@Composable
internal fun ChannelAvatar(vm: MainModel, channel: Subscription, size: Dp) {
    var url by remember(channel.id, channel.avatar) { mutableStateOf(channel.avatar) }
    var repair by remember(channel.id, channel.avatar) { mutableStateOf(url.isBlank()) }
    if (repair) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(channel.id, channel.avatar, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.avatars.resolve(channel.id, url).takeIf { it.isNotBlank() }?.let { url = it }
                repair = false
            }
        }
    }
    Box(
        Modifier.size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.onSurface.copy(.09f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            channel.name.take(1).uppercase(),
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (url.isNotBlank())
            AsyncImage(
                url,
                null,
                Modifier.size(size),
                contentScale = ContentScale.Crop,
                onError = { repair = true },
            )
    }
}
