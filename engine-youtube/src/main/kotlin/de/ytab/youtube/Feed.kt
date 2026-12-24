package de.ytab.youtube

import de.ytab.core.Video
import java.io.IOException
import java.io.StringReader
import java.text.NumberFormat
import java.time.Instant
import javax.xml.parsers.SAXParserFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CacheControl
import okhttp3.Request
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

/** Checked includes fresh cache hits. On HTTP 429 the last update can have checked < total. */
data class FeedUpdate(
    val page: VideoPage,
    val checked: Int,
    val total: Int,
    val failed: Int,
    val rateLimited: Boolean,
    val done: Boolean,
    val channelNames: Map<String, String>,
    /** Final round only. Previously visible rows do not count as successful channel checks. */
    val refreshed: Set<String>,
) {
    override fun toString() =
        "FeedUpdate(checked=$checked, total=$total, failed=$failed, done=$done)"
}

internal class Feed(
    private val request: suspend (Request) -> Reply,
    private val fallback: suspend (String) -> VideoPage,
    private val clock: () -> Long = System::nanoTime,
    private val broadcasts: (suspend (String) -> VideoPage)? = null,
) {
    private data class Cached(
        val etag: String?,
        val modified: String?,
        // Validators apply only to RSS. A live badge may temporarily replace the same upload.
        val uploads: VideoPage,
        val checked: Long,
        val forced: Boolean,
        val schedule: VideoPage? = null,
        val page: VideoPage = uploads,
    )

    private class Work(
        val id: String,
        val old: Cached?,
        val previous: VideoPage?,
        val reuseUploads: Boolean = false,
    ) {
        fun withSchedule(response: Cached, events: VideoPage?): Cached {
            // A saved schedule can still be displayed, but only a successful check is fresh.
            val visible = events ?: old?.schedule ?: previous?.savedBroadcasts() ?: return response
            return response.copy(page = response.uploads.withBroadcasts(visible), schedule = events)
        }
    }

    private class ScheduleLimit(val id: String, val result: Cached, cause: RateLimitedException) :
        IOException(cause)

    private val cache = LinkedHashMap<String, Cached>(64, 0.75f, true)
    private val rounds = Mutex()

    /** One collector owns the cache. Cancellation also cancels all network calls in this round. */
    fun updates(
        ids: List<String>,
        force: Boolean = false,
        allSubscriptions: Set<String>? = null,
        previous: VideoPage? = null,
        includeEvents: Boolean = true,
    ): Flow<FeedUpdate> = flow {
        rounds.withLock {
            // Only the complete subscription set can identify channels removed from every group.
            if (allSubscriptions != null) cache.keys.retainAll(allSubscriptions)
            val channels =
                ids.filter {
                        Catalog.channelPattern.matches(it) &&
                            (allSubscriptions == null || it in allSubscriptions)
                    }
                    .toSet()
            val pages = linkedMapOf<String, VideoPage>()
            val names = mutableMapOf<String, String>()
            val refreshed = mutableSetOf<String>()
            previous
                ?.videos
                ?.filter { it.channelId in channels }
                ?.groupBy { it.channelId }
                ?.forEach { (id, videos) ->
                    val ids = videos.mapTo(mutableSetOf()) { it.id }
                    pages[id] =
                        VideoPage(
                            videos,
                            stats =
                                ids.mapNotNull { key -> previous.stats[key]?.let { key to it } }
                                    .toMap(),
                        )
                }
            val start = clock()
            val pending =
                channels
                    .mapNotNull { id ->
                        val old = cache[id]
                        if (old != null) {
                            pages[id] = if (includeEvents) old.page else old.uploads
                            val age = start - old.checked
                            // A first swipe always revalidates an automatic hit, even during the
                            // TTL.
                            val reuse =
                                if (force) old.forced && age < 10_000_000_000L
                                else age < 120_000_000_000L
                            if (reuse) {
                                if (includeEvents && broadcasts != null && old.schedule == null)
                                    return@mapNotNull Work(id, old, pages[id], reuseUploads = true)
                                refreshed += id
                                old.uploads.originalChannelName?.let { names[id] = it }
                                return@mapNotNull null
                            }
                        }
                        Work(id, old, pages[id])
                    }
                    .sortedBy { it.old?.checked ?: Long.MIN_VALUE }
            var checked = refreshed.size
            var limited = false

            fun sortedPage(): VideoPage {
                val page = feedPage(pages.values)
                return if (includeEvents) page else page.withBroadcasts(VideoPage(emptyList()))
            }
            // A progress update is cheap. Moving thumbnails on every reply is not. Publish the
            // first usable list immediately and grow in batches until the final sorted result.
            var visible = sortedPage()
            var visibleChannels = pages.size
            var dirty = false
            var lastRender = start
            var lastUpdate = start
            fun snapshot(done: Boolean, now: Long): FeedUpdate {
                if (
                    dirty &&
                        (done ||
                            visibleChannels == 0 ||
                            pages.size >= visibleChannels * 4 ||
                            (pages.size > visibleChannels && now - lastRender >= 3_000_000_000L))
                ) {
                    visible = sortedPage()
                    visibleChannels = pages.size
                    lastRender = now
                    dirty = false
                }
                lastUpdate = now
                return FeedUpdate(
                    visible,
                    checked,
                    channels.size,
                    checked - refreshed.size,
                    limited,
                    done,
                    if (done) names else emptyMap(),
                    if (done) refreshed else emptySet(),
                )
            }
            emit(snapshot(pending.isEmpty(), start))
            if (pending.isEmpty()) return@withLock
            val pacing = Mutex()
            var index = 0
            val workers =
                List(minOf(4, pending.size)) {
                    flow worker@{
                        while (true) {
                            val work = pacing.withLock {
                                if (index >= pending.size) return@worker
                                // Start four lanes immediately. Pace subsequent requests across
                                // lanes.
                                if (index >= 4)
                                    delay(if (broadcasts != null && includeEvents) 250 else 125)
                                pending[index++]
                            }
                            val response =
                                if (work.reuseUploads) work.old
                                else withTimeoutOrNull(12_000) { channel(work, force) }
                            val result =
                                if (response != null && broadcasts != null && includeEvents) {
                                    val events =
                                        try {
                                            withTimeoutOrNull(6000) { broadcasts.invoke(work.id) }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: RateLimitedException) {
                                            throw ScheduleLimit(
                                                work.id,
                                                work.withSchedule(response, null),
                                                e,
                                            )
                                        } catch (_: Exception) {
                                            null
                                        }
                                    work.withSchedule(response, events)
                                } else response

                            emit(work.id to result)
                        }
                    }
                }
            workers
                .merge()
                .catch { e ->
                    // merge cancels the remaining workers before forwarding a terminal error.
                    when (e) {
                        is ScheduleLimit -> {
                            limited = true
                            emit(e.id to e.result)
                        }
                        is RateLimitedException -> limited = true
                        is java.net.UnknownHostException,
                        is java.net.NoRouteToHostException -> {
                            checked = channels.size
                        }
                        else -> throw e
                    }
                }
                .collect { (id, result) ->
                    checked++
                    if (result != null) {
                        refreshed += id
                        result.uploads.originalChannelName?.let { names[id] = it }
                        cache[id] = result
                        if (cache.size > 512) cache.remove(cache.keys.first())
                        if (pages.put(id, result.page) != result.page) dirty = true
                    }
                    val now = clock()
                    if (
                        !limited && checked < channels.size &&
                            (visibleChannels == 0 && dirty || now - lastUpdate >= 400_000_000L)
                    ) {
                        emit(snapshot(false, now))
                    }
                }
            emit(snapshot(true, clock()))
        }
    }

    private suspend fun channel(work: Work, force: Boolean): Cached? {
        val id = work.id
        val old = work.old
        val query =
            Request.Builder()
                .url("$WEB_ORIGIN/feeds/videos.xml?channel_id=$id")
                .header("User-Agent", WEB_UA)
                .apply {
                    if (force) cacheControl(CacheControl.FORCE_NETWORK)
                    old?.etag?.let { header("If-None-Match", it) }
                    old?.modified?.let { header("If-Modified-Since", it) }
                }
                .build()
        return try {
            val reply = request(query)
            val etag = reply.headers["ETag"]
            val modified = reply.headers["Last-Modified"]
            if (reply.status == 304 && old != null)
                return Cached(
                    etag ?: old.etag,
                    modified ?: old.modified,
                    old.uploads,
                    clock(),
                    force,
                )
            if (reply.status != 200) throw HttpFailure(reply.status)
            val page = parse(reply.text, id)
            Cached(etag, modified, page, clock(), force)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RateLimitedException) {
            throw e
        } catch (e: Exception) {
            if (e is HttpFailure && e.status == 429) throw RateLimitedException()
            if (e is java.net.UnknownHostException || e is java.net.NoRouteToHostException) throw e
            if (e is HttpFailure && e.status in setOf(401, 403)) return null
            if (
                e is java.net.SocketException ||
                    e is java.io.InterruptedIOException ||
                    e is javax.net.ssl.SSLException
            )
                return null
            try {
                fallback(id)
                    .takeIf { it.videos.isNotEmpty() }
                    ?.let {
                        val page =
                            it.copy(videos = it.videos.map { video -> video.copy(channelId = id) })
                        Cached(null, null, page, clock(), force)
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RateLimitedException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun parse(xml: String, channelId: String): VideoPage {
        if ("<!DOCTYPE" in xml || "<!ENTITY" in xml) throw IOException("Unsupported feed")
        var ownerMatches = false
        var title: String? = null
        val results = mutableListOf<Video>()
        val stats = mutableMapOf<String, VideoStats>()
        val numbers = NumberFormat.getIntegerInstance()
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
        parser.parse(
            InputSource(StringReader(xml)),
            object : DefaultHandler() {
                private var entry: MutableMap<String, String>? = null
                private val text = StringBuilder()
                private var depth = 0

                override fun startElement(
                    uri: String,
                    name: String,
                    qName: String,
                    attributes: Attributes,
                ) {
                    depth++
                    if (name == "entry") entry = mutableMapOf()
                    if (name == "statistics") {
                        attributes.getValue("views")?.let { entry?.put("views", it) }
                    }
                    text.clear()
                }

                override fun characters(ch: CharArray, start: Int, length: Int) {
                    text.append(ch, start, length)
                }

                override fun endElement(uri: String, name: String, qName: String) {
                    depth--
                    if (entry == null && depth == 1) {
                        when (name) {
                            "channelId" -> {
                                // Feed-level IDs may omit UC. Entry authors can be guests.
                                val id = text.toString().trim()
                                if (id != channelId && id != channelId.drop(2))
                                    throw IOException("Unexpected feed owner")
                                ownerMatches = true
                            }
                            "title" -> title = text.toString().channelNameOrNull()
                        }
                    }
                    val values = entry ?: return
                    when (name) {
                        "videoId",
                        "title",
                        "name",
                        "published" -> values[name] = text.toString().trim()
                        "entry" -> {
                            entry = null
                            val id =
                                values["videoId"]?.takeIf(YoutubeLinks.videoPattern::matches)
                                    ?: return
                            val published =
                                values["published"]?.let {
                                    runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
                                } ?: return
                            results +=
                                Video(
                                    id,
                                    values["title"]?.takeIf(String::isNotBlank) ?: return,
                                    values["name"].orEmpty(),
                                    channelId,
                                    thumbnail(id),
                                    publishedMs = published,
                                )
                            values["views"]
                                ?.toLongOrNull()
                                ?.takeIf { it >= 0 }
                                ?.let {
                                    stats[id] = VideoStats(numbers.format(it), "")
                                }
                        }
                    }
                }
            },
        )
        if (results.isEmpty()) throw IOException("No entries in feed")
        return VideoPage(
            results,
            stats = stats,
            originalChannelName = title.takeIf { ownerMatches },
        )
    }
}
