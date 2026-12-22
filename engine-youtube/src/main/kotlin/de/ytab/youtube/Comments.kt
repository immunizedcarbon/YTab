package de.ytab.youtube

import java.io.IOException
import org.json.JSONObject

data class VideoComment(
    val id: String,
    val author: String,
    val channelId: String,
    val avatar: String,
    val text: String,
    val published: String,
    val likes: String,
    val pinned: Boolean = false,
    val byCreator: Boolean = false,
    val replyCount: String = "",
    val repliesToken: String? = null,
    val hearted: Boolean = false,
    val verified: Boolean = false,
) {
    override fun toString() = "VideoComment(replies=${repliesToken != null})"
}

enum class CommentOrder {
    TOP,
    NEWEST,
}

data class CommentPage(
    val comments: List<VideoComment>,
    val next: String? = null,
    val sorts: Map<CommentOrder, String> = emptyMap(),
    val selected: CommentOrder? = null,
) {
    override fun toString() = "CommentPage(count=${comments.size})"
}

private fun String.token() = takeIf { it.length in 1..8192 }

internal fun JSONObject.commentToken(): String? {
    val item = path("continuationItemRenderer")
    return item.path("continuationEndpoint", "continuationCommand").str("token").token()
        ?: item
            .path("button", "buttonRenderer", "command", "continuationCommand")
            .str("token")
            .token()
}

private fun JSONObject.likes(): String {
    val toolbar = path("toolbar")
    val count = toolbar.str("likeCountNotliked").ifBlank { toolbar.str("likeCountNotLiked") }
    if (count.length <= 24 && count.any(Char::isDigit)) return count
    val exact = toolbar.str("likeCountA11y").filter(Char::isDigit).takeIf { it.length in 1..12 }
    return exact
        ?.toLongOrNull()
        ?.let { java.text.NumberFormat.getIntegerInstance().format(it) }
        .orEmpty()
}

internal val commentIdPattern = Regex("[A-Za-z0-9_-]{1,128}")

private val rootTargets = setOf("comments-section", "engagement-panel-comments-section")

/** Read replies only from their own renderer. A thread token must never advance the main list. */
private fun JSONObject.repliesToken(parent: String): String? {
    val renderer = path("replies", "commentRepliesRenderer") ?: return null
    val target = renderer.str("targetId")
    if (target.isNotEmpty() && target != "comment-replies-item-$parent") return null
    return renderer.optJSONArray("contents").objects().firstNotNullOfOrNull { it.commentToken() }
        ?: renderer
            .path("viewReplies", "buttonRenderer", "command", "continuationCommand")
            .str("token")
            .token()
}

private fun JSONObject.count(key: String) =
    str(key).trim().takeIf { it.length in 1..24 && it.any(Char::isDigit) && it != "0" }.orEmpty()

private class CommentEntities(response: JSONObject) {
    private val payloads = mutableMapOf<String, JSONObject>()
    private val hearts = mutableSetOf<String>()

    init {
        response
            .path("frameworkUpdates", "entityBatchUpdate")
            ?.optJSONArray("mutations")
            .objects()
            .forEach { mutation ->
                val payload = mutation.path("payload")
                payload.path("commentEntityPayload")?.let { row ->
                    row.str("key").takeIf(String::isNotBlank)?.let { payloads[it] = row }
                }
                payload.path("engagementToolbarStateEntityPayload")?.let { toolbar ->
                    if (toolbar.str("heartState") == "TOOLBAR_HEART_STATE_HEARTED")
                        toolbar.str("key").takeIf(String::isNotBlank)?.let(hearts::add)
                }
            }
    }

    fun comment(row: JSONObject, parentId: String?): VideoComment? {
        val thread = row.path("commentThreadRenderer")
        val model =
            if (parentId == null) thread.path("commentViewModel", "commentViewModel")
            else row.path("commentViewModel")
        val payload = payloads[model.str("commentKey")] ?: return null
        val properties = payload.path("properties") ?: return null
        val id = properties.str("commentId")
        if (id.isBlank() || id != model.str("commentId")) return null
        val reply = parentId != null
        if (properties.has("replyLevel") && (properties.optInt("replyLevel") > 0) != reply)
            return null
        if (parentId != null && (id == parentId || ('.' in id && !id.startsWith("$parentId."))))
            return null
        val text = properties.path("content").caption().takeIf(String::isNotBlank) ?: return null
        val author = payload.path("author")
        val replies = if (!reply && commentIdPattern.matches(id)) thread?.repliesToken(id) else null
        return VideoComment(
            id,
            author.str("displayName"),
            author.str("channelId").takeIf(Catalog.channelPattern::matches).orEmpty(),
            imageUrl(author.str("avatarThumbnailUrl")).orEmpty(),
            text.take(10_000),
            properties.str("publishedTime"),
            payload.likes(),
            pinned = model.str("pinnedText").isNotBlank(),
            byCreator = author?.optBoolean("isCreator") == true,
            replyCount =
                if (replies != null) payload.path("toolbar")?.count("replyCount").orEmpty() else "",
            repliesToken = replies,
            hearted =
                model.str("toolbarStateKey") in hearts ||
                    properties.str("toolbarStateKey") in hearts,
            verified =
                author?.optBoolean("isVerified") == true || author?.optBoolean("isArtist") == true,
        )
    }
}

internal fun commentPage(response: JSONObject, parentId: String? = null): CommentPage {
    val commands =
        listOf("onResponseReceivedEndpoints", "onResponseReceivedActions")
            .flatMap { response.optJSONArray(it).objects() }
            .mapNotNull {
                it.path("reloadContinuationItemsCommand")
                    ?: it.path("appendContinuationItemsAction")
            }
    val sections = commands.filter {
        val target = it.str("targetId")
        if (parentId == null) target in rootTargets else target == "comment-replies-item-$parentId"
    }
    if (sections.isEmpty()) throw IOException("Missing YouTube comment section")
    val entries = sections.flatMap { it.optJSONArray("continuationItems").objects() }
    val entities = CommentEntities(response)
    val comments = entries.mapNotNull { entities.comment(it, parentId) }.distinctBy { it.id }
    if (
        comments.isEmpty() &&
            entries.any { it.has("commentThreadRenderer") || it.has("commentViewModel") }
    )
        throw IOException("Unreadable YouTube comment data")

    // Reply pages can contain 50 items. Keep the whole page, and only its direct continuation.
    val next = entries.firstNotNullOfOrNull { it.commentToken() }
    if (parentId != null) return CommentPage(comments, next)
    val sortItems =
        commands
            .filter {
                it.str("targetId") in rootTargets || it.str("targetId") == "comments-section-header"
            }
            .flatMap { it.optJSONArray("continuationItems").objects() }
            .firstNotNullOfOrNull {
                it.path("commentsHeaderRenderer", "sortMenu", "sortFilterSubMenuRenderer")
            }
            ?.optJSONArray("subMenuItems")
            .objects()
    val sorts = buildMap {
        for ((index, item) in sortItems.withIndex()) {
            val order = CommentOrder.entries.getOrNull(index) ?: break
            val token =
                item.path("serviceEndpoint", "continuationCommand").str("token").token()
                    ?: item
                        .path("continuation", "reloadContinuationData")
                        .str("continuation")
                        .token()
            if (token != null) put(order, token)
        }
    }
    val selected =
        CommentOrder.entries.getOrNull(sortItems.indexOfFirst { it.optBoolean("selected") })
    return CommentPage(comments, next, sorts, selected)
}
