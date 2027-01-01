@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import de.ytab.core.Video
import de.ytab.youtube.FormatChangedException
import de.ytab.youtube.RateLimitedException
import de.ytab.youtube.SabrStalledException
import de.ytab.youtube.Streams
import de.ytab.youtube.Track
import de.ytab.youtube.VideoAccessException
import de.ytab.youtube.VideoUnavailableException

/**
 * These responses stay final even when wrapped by a media loader. Never infer removal from text.
 */
internal fun Throwable.terminalMediaError(): ErrorKind? =
    generateSequence(this) { it.cause }
        .firstNotNullOfOrNull { cause ->
            when (cause) {
                is VideoUnavailableException -> ErrorKind.Unavailable
                is VideoAccessException -> ErrorKind.Restricted(cause.reason)
                is RateLimitedException -> ErrorKind.RateLimit
                is HttpDataSource.InvalidResponseCodeException ->
                    if (cause.responseCode == 429) ErrorKind.RateLimit else null
                else -> null
            }
        }

/** Only the player can select a new source. Reopening the same request repeats the work. */
internal fun Throwable.mediaSourceError(): ErrorKind? =
    terminalMediaError()
        ?: generateSequence(this) { it.cause }
            .firstNotNullOfOrNull { cause ->
                when (cause) {
                    is FormatChangedException -> ErrorKind.Expired
                    is SabrStalledException, is UnsupportedLiveWindow -> ErrorKind.Source
                    is HttpDataSource.InvalidResponseCodeException ->
                        if (cause.responseCode == 403 || cause.responseCode == 410) ErrorKind.Expired
                        else null
                    else -> null
                }
            }

internal fun Streams.useDash(preferDash: Boolean) =
    dash != null && (hls == null || live && preferDash)

internal class Sources(
    cache: DataSource.Factory,
    private val network: DataSource.Factory,
    files: DataSource.Factory,
) {
    private val downloads by lazy { mediaSources(files) }

    fun download(video: Video, uri: Uri, audio: Boolean): MediaSource {
        require(uri.scheme == "content" && uri.authority == "media")
        playlists = null
        val type = if (audio) MimeTypes.AUDIO_MP4 else MimeTypes.VIDEO_MP4
        return downloads.createMediaSource(item(video, uri.toString(), type).build())
    }

    private val recorded by lazy { mediaSources(cache) }
    // At 130 kbit/s Media3's default 1 MiB lets a track run ~65 s past the buffer target.
    // Check every ~16 s of audio instead. This neither caps the buffer nor splits HTTP calls.
    private val recordedAudio by lazy {
        ProgressiveMediaSource.Factory(cache)
            .setLoadErrorHandlingPolicy(policy)
            .setContinueLoadingCheckIntervalBytes(256 * 1024)
    }

    // A sliding HLS playlist or DASH manifest changes under the same URL.
    private val live by lazy { mediaSources(network) }
    var playlists: LivePlaylistRefresh? = null
        private set

    private val policy =
        object : DefaultLoadErrorHandlingPolicy(2) {
            override fun getRetryDelayMsFor(
                loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo
            ): Long {
                if (loadErrorInfo.exception.mediaSourceError() != null) return C.TIME_UNSET
                return super.getRetryDelayMsFor(loadErrorInfo)
            }
        }

    private fun mediaSources(factory: DataSource.Factory) =
        DefaultMediaSourceFactory(factory).setLoadErrorHandlingPolicy(policy)

    private fun dvr(video: Video, manifest: String): MediaSource {
        val window = YouTubeDvr()
        val parser = DashManifestParser()
        val source =
            item(video, manifest, MimeTypes.APPLICATION_MPD)
                .setLiveConfiguration(
                    MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(15_000).build()
                )
                .build()
        return DashMediaSource.Factory(network)
            .setLoadErrorHandlingPolicy(policy)
            .setManifestParser { uri, stream ->
                val limit = 6 * 1024 * 1024
                val bytes = stream.readNBytes(limit + 1)
                if (bytes.size > limit) throw UnsupportedLiveWindow()
                val document = DvrDocument()
                val xml = window.normalize(bytes.decodeToString(), document)
                val parsed = parser.parse(uri, document.input(xml))
                document.checkBudget()
                if (!parsed.dynamic || parsed.periodCount != 1) throw UnsupportedLiveWindow()
                val sets = parsed.getPeriod(0).adaptationSets
                if (sets.isEmpty()) throw UnsupportedLiveWindow()
                for (set in sets) {
                    if (set.representations.isEmpty()) throw UnsupportedLiveWindow()
                    for (representation in set.representations) {
                        val index = representation.index ?: throw UnsupportedLiveWindow()
                        window.checkIndex(
                            index.firstSegmentNum,
                            index.getSegmentCount(C.TIME_UNSET),
                            representation.presentationTimeOffsetUs,
                        )
                    }
                }
                parsed
            }
            .createMediaSource(source)
    }

    private fun item(video: Video, url: String, mime: String) =
        MediaItem.Builder()
            .setMediaId(video.id)
            .setUri(url)
            .setMimeType(mime)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(video.title)
                    .setArtist(video.channel)
                    .setDurationMs(video.durationMs.takeIf { it > 0 })
                    .setMediaType(
                        if (mime.startsWith("audio/")) MediaMetadata.MEDIA_TYPE_MUSIC
                        else MediaMetadata.MEDIA_TYPE_VIDEO
                    )
                    .build()
            )

    private fun track(video: Video, track: Track) =
        item(video, track.url, track.mimeType).setCustomCacheKey(track.cacheKey).build()

    fun create(
        streams: Streams,
        audio: Track?,
        video: Track?,
        audioOnly: Boolean,
        subtitle: String?,
        preferDash: Boolean = false,
    ): MediaSource {
        playlists = null
        val sources = if (streams.live) live else recorded
        val metadata = streams.video
        val captions =
            streams.subtitles
                .filter { it.id == subtitle }
                .take(1)
                .map {
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(it.url))
                        .setMimeType(MimeTypes.TEXT_VTT)
                        .setLanguage(it.language)
                        .setLabel(it.label)
                        .setSelectionFlags(androidx.media3.common.C.SELECTION_FLAG_DEFAULT)
                        .build()
                }
        fun primary(item: MediaItem) =
            sources.createMediaSource(item.buildUpon().setSubtitleConfigurations(captions).build())
        fun audioSource(selected: Track): MediaSource {
            val item = track(metadata, selected)
            return if (streams.live) live.createMediaSource(item)
            else recordedAudio.createMediaSource(item)
        }
        return when {
            streams.live && streams.hls != null && streams.useDash(preferDash) ->
                dvr(metadata, requireNotNull(streams.dash))
            !streams.live && audioOnly && audio != null -> audioSource(audio)
            !streams.live && video != null && audio != null ->
                // Align period offsets and stop at the shorter track. Sample timestamps still
                // come from the individual containers and are rendered against one player clock.
                MergingMediaSource(
                    true,
                    true,
                    primary(track(metadata, video)),
                    audioSource(audio),
                )
            streams.useDash(preferDash) ->
                primary(
                    item(metadata, requireNotNull(streams.dash), MimeTypes.APPLICATION_MPD).build()
                )
            streams.hls != null -> {
                val hls = item(metadata, requireNotNull(streams.hls), MimeTypes.APPLICATION_M3U8).build()
                if (!streams.live) return primary(hls)
                val refresh = LivePlaylistRefresh()
                playlists = refresh
                HlsMediaSource.Factory(network)
                    .setLoadErrorHandlingPolicy(policy)
                    .setPlaylistTrackerFactory(refresh.tracker())
                    .createMediaSource(hls)
            }
            streams.muxed.isNotEmpty() -> primary(track(metadata, streams.muxed.first()))
            audio != null -> audioSource(audio)
            else -> error("No compatible streams")
        }
    }
}
