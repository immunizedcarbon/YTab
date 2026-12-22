package de.ytab.app

import android.app.Application
import androidx.lifecycle.viewModelScope
import de.ytab.core.*
import java.util.UUID
import kotlinx.coroutines.*

/** Only copy after fetching a complete list. Playback uses a separate, incremental cursor. */
internal fun MainModel.copyPlaylist(name: String) {
    if (current.remote.isEmpty() || !name.hasVisibleName()) return
    val owner = screen
    withPlaylist { initial ->
        initial.next?.let {
            owner.remote = initial.copy(extending = true)
            try {
                val more = graph.youtube.remainingPlaylist(it)
                currentCoroutineContext().ensureActive()
                owner.remote = initial.extend(more, playlist = true)
            } finally {
                if (owner.remote.extending) owner.remote = initial
            }
        }
        val copy = newShelf(name)
        graph.library.copyPlaylist(copy, owner.remote.videos)
        message = getApplication<Application>().getString(R.string.list_copied)
        navigate(Route(Page.PLAYLIST, copy.key, copy.name))
    }
}

internal fun MainModel.saveShelf(shelf: Shelf?, name: String) = viewModelScope.launch {
    val title = name.trim()
    if (!title.hasVisibleName()) return@launch
    if (shelf == null) graph.library.addLists(listOf(newShelf(title)))
    else {
        graph.library.renameShelf(shelf.key, title)
        if (current.page == Page.PLAYLIST && current.key == shelf.key && current.remote.isEmpty())
            screen.route = current.copy(title = title)
    }
}

internal fun MainModel.deleteShelf(shelf: Shelf) = viewModelScope.launch {
    graph.library.deleteShelf(shelf.key)
}

internal fun MainModel.moveEntry(owner: Screen, item: PlaylistItem, to: Int): Boolean {
    if (screen !== owner || owner.route.remote.isNotEmpty()) return false
    viewModelScope.launch {
        graph.library.moveEntry(owner.route.key, item.ordinal, item.clip.video.id, to)
    }
    return true
}

internal fun MainModel.append(video: Video, shelf: Shelf) = viewModelScope.launch {
    if (saveTo?.id != video.id || shelf.remoteId.isNotBlank()) return@launch
    saveTo = null
    val resolved = session.value?.state?.value?.streams?.video?.takeIf { it.id == video.id }
    graph.library.append(shelf, resolved ?: video)
    message = getApplication<Application>().getString(R.string.saved)
}

internal fun MainModel.removeFromList(index: Int, video: Video) {
    val route = current
    val row = results.localItems.getOrNull(index) ?: return
    if (route.page != Page.PLAYLIST || route.remote.isNotEmpty() || row.clip.video.id != video.id)
        return
    viewModelScope.launch {
        graph.library.removeEntry(route.key, row.ordinal, video.id)
    }
}

internal fun newShelf(name: String): Shelf {
    require(name.hasVisibleName())
    return Shelf(UUID.randomUUID().toString(), name.trim())
}
