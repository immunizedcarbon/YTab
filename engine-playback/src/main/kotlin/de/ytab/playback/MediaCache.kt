@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import android.content.Context
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.*
import de.ytab.youtube.Track
import kotlinx.coroutines.*

private data class Segment(val key: String, val start: Long)

private val CacheSpan.id
    get() = Segment(key, position)

private class SegmentedEvictor(maxBytes: Long) : CacheEvictor {
    private val policy = S3Fifo<Segment>(maxBytes)
    private val spans = HashMap<Segment, CacheSpan>()

    override fun onCacheInitialized() = Unit

    override fun requiresCacheSpanTouches() = true

    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        spans[span.id] = span
        evict(cache, policy.add(span.id, span.length))
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        spans.remove(span.id)
        policy.remove(span.id)
    }

    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        spans[newSpan.id] = newSpan
        policy.touch(newSpan.id)
    }

    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        if (length > 0) evict(cache, policy.trim(length.coerceAtMost(5L shl 20)))
    }

    private fun evict(cache: Cache, list: List<Segment>) {
        list.forEach { id -> spans[id]?.let(cache::removeSpan) }
    }
}

class MediaCache(context: Context, upstream: DataSource.Factory) {
    val cache =
        SimpleCache(
            context.cacheDir.resolve("media"),
            SegmentedEvictor(MEDIA_CACHE_BYTES),
            StandaloneDatabaseProvider(context),
        )
    val factory =
        CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    internal suspend fun preload(track: Track, bytes: Long): Boolean {
        require(bytes in 1..minOf(track.length, MEDIA_CACHE_BYTES))
        val job = currentCoroutineContext()
        // The download reader may wait on a span owned by playback. Interrupt that wait on
        // cancellation. The player itself always uses the non-blocking factory above.
        return runInterruptible(Dispatchers.IO) {
            if (cache.isCached(track.cacheKey, 0, bytes)) return@runInterruptible true
            val reader = factory.createDataSourceForDownloading()
            if (bytes <= AUDIO_PREFIX_LIMIT) {
                // CacheWriter can retry a rejected range with an open-ended request.
                val range = track.dataSpec().buildUpon().setLength(bytes).build()
                DataSourceInputStream(reader, range).use { it.readNBytes(bytes.toInt()) }
            } else {
                require(bytes == track.length)
                CacheWriter(reader, track.dataSpec(), null) { _, _, _ -> job.ensureActive() }
                    .cache()
            }
            job.ensureActive()
            cache.isCached(track.cacheKey, 0, bytes)
        }
    }
}

internal fun Track.dataSpec(start: Long = 0) =
    DataSpec.Builder()
        .setUri(url)
        .setKey(cacheKey)
        .setPosition(start)
        .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
        .build()
