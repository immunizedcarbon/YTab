package de.ytab.app

import de.ytab.core.Video

enum class SearchOrder(val label: Int) {
    RELEVANCE(R.string.relevance),
    NEWEST(R.string.comment_new),
    SHORTEST(R.string.shortest_first),
    LONGEST(R.string.longest_first),
}

// Keep YouTube's order for ties and for returning to relevance after loading more pages.
internal fun Results.orderedVideos(order: SearchOrder): List<Video> {
    if (order == SearchOrder.RELEVANCE) return videos
    return videos
        .map { video ->
            val duration = video.durationMs.takeIf { it > 0 }
            val rank =
                when (order) {
                    SearchOrder.NEWEST -> stats[video.id]?.publicationAgeSeconds
                    SearchOrder.LONGEST -> duration?.let { -it }
                    else -> duration
                }
            video to (rank ?: Long.MAX_VALUE)
        }
        .sortedBy { it.second }
        .map { it.first }
}

// Reject links before they are complete enough to open, including links inside shared text.
private val linkPattern =
    Regex(
        """(?i)://|(?:^|\s)//[\p{L}\d_-]|\S@\S""" +
            """|\b(?:www\.|(?:https?|content|file|intent):)""" +
            """|(?<![\p{L}\d_-])[\p{L}\d_-]+\.\p{L}{2,}(?![\p{L}\d_])""" +
            """|\b(?:localhost:\d{1,5}\b|\p{L}[\p{L}\d_-]*:\d{1,5}[/#?])""" +
            """|\b(?:\d{1,3}\.){3}\d{1,3}\b|\[[0-9a-f:]*:[0-9a-f:]+]"""
    )

internal fun looksLikeLink(text: CharSequence) = linkPattern.containsMatchIn(text)

internal fun Screen.canPreview(term: String, enabled: Boolean) =
    enabled && term != restoredDraft && term != route.key && term.length in 2..256 &&
        term.none { it.isISOControl() } && !looksLikeLink(term)

// Once edited, even a previously submitted term must wait for the next typing pause.
internal fun Screen.editDraft(term: String) {
    if (term != restoredDraft) restoredDraft = null
    if (route.key.isNotEmpty() && term != route.key) route = route.copy(key = "")
}

internal fun Screen.needsSearch(term: String) = searchTerm != term || remote.failed

internal data class Suggestion(val term: String, val recent: Boolean)

internal fun suggestions(term: String, recent: List<String>, online: List<String>): List<Suggestion> {
    if (term.isEmpty()) return recent.map { Suggestion(it, true) }
    val local = recent.filter { it.contains(term, ignoreCase = true) }
        .sortedByDescending { it.startsWith(term, ignoreCase = true) }
    return buildList {
        fun addTerm(text: String, history: Boolean) {
            if (text.isBlank() || term.equals(text, true) || any { it.term.equals(text, true) }) return
            add(Suggestion(text, history))
        }
        for (text in local) {
            addTerm(text, true)
            if (size == 3) break
        }
        for (text in online) {
            addTerm(text, false)
            if (size == 5) break
        }
    }
}
