package de.ytab.app

import android.util.AtomicFile
import de.ytab.core.Video
import de.ytab.youtube.VideoStats
import de.ytab.youtube.YoutubeLinks
import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Cache display data only. Media URLs, credentials, continuations and watch history never enter it.
 */
internal class FeedSnapshots(private val directory: File) {
    private fun file(live: Boolean) =
        AtomicFile(directory.resolve(if (live) "live.json" else "news.json"))

    @Synchronized
    fun read(live: Boolean, ids: Set<String>, filter: String): Results {
        val source = file(live)
        return try {
            val value =
                source.openRead().use {
                    if (it.channel.size() > MAX_BYTES) return Results()
                    JSONObject(it.bufferedReader().readText())
                }
            if (value.optString("filter") != filter) return Results()
            val items = value.getJSONArray("items")
            val videos = mutableListOf<Video>()
            val stats = mutableMapOf<String, VideoStats>()
            for (index in 0 until items.length()) {
                val row = items.getJSONArray(index)
                val id = row.getString(0)
                val channel = row.getString(3)
                if (
                    !YoutubeLinks.videoPattern.matches(id) ||
                        (!live && channel !in ids) ||
                        id in stats
                )
                    continue
                videos +=
                    Video(
                        id,
                        row.getString(1),
                        row.getString(2),
                        channel,
                        durationMs = row.getLong(4),
                        publishedMs = row.getLong(5),
                    )
                stats[id] =
                    VideoStats(
                        row.getString(6),
                        row.getString(7),
                        row.getBoolean(8),
                        row.optLong(9).takeIf { it > 0 },
                        row.optBoolean(10),
                    )
            }
            // Project the last round onto the current subscriptions or the selected group.
            val coverage =
                value.optJSONArray("refreshed")?.let { rows ->
                    val refreshed = buildSet {
                        for (i in 0 until rows.length()) {
                            val id = rows.getString(i)
                            if (id in ids) add(id)
                        }
                    }
                    FeedCoverage(refreshed, ids.size)
                }
            val time =
                if (live || coverage?.refreshed?.isNotEmpty() == true) value.getLong("time") else 0L
            Results(videos, stats = stats, updatedMs = time, coverage = coverage)
        } catch (_: IOException) {
            Results()
        } catch (_: org.json.JSONException) {
            Results()
        }
    }

    @Synchronized
    fun write(live: Boolean, result: Results, filter: String) {
        val items = JSONArray()
        result.videos.take(10000).forEach { video ->
            val info = result.stats[video.id]
            items.put(
                JSONArray()
                    .put(video.id)
                    .put(video.title)
                    .put(video.channel)
                    .put(video.channelId)
                    .put(video.durationMs)
                    .put(video.publishedMs)
                    .put(info?.views.orEmpty())
                    .put(info?.published.orEmpty())
                    .put(info?.live == true)
                    .put(info?.scheduledMs ?: 0L)
                    .put(info?.membership == true)
            )
        }
        val bytes =
            JSONObject()
                .put("filter", filter)
                .put("time", result.updatedMs)
                .put("items", items)
                .put("refreshed", result.coverage?.let { JSONArray(it.refreshed) })
                .toString()
                .toByteArray()
        if (bytes.size > MAX_BYTES) return
        val target = file(live)
        try {
            val stream = target.startWrite()
            try {
                stream.write(bytes)
                target.finishWrite(stream)
            } catch (e: IOException) {
                target.failWrite(stream)
            }
        } catch (_: IOException) {
            /* A missing cache must not invalidate live UI results. */
        }
    }

    private companion object {
        const val MAX_BYTES = 8 * 1024 * 1024
    }
}
