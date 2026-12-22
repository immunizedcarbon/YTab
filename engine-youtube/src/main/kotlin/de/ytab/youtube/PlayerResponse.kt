package de.ytab.youtube

import de.ytab.core.Video
import de.ytab.youtube.sabr.FormatId
import de.ytab.youtube.sabr.Proto
import de.ytab.youtube.sabr.Rendition
import de.ytab.youtube.sabr.Session
import java.io.IOException
import java.time.OffsetDateTime
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject

internal class Resolution(val streams: Streams, val session: Session?)

internal object PlayerResponse {
    fun parse(
        id: String,
        response: JSONObject,
        client: Client,
        token: ByteArray? = null,
    ): Resolution {
        val info = response.path("videoDetails")
        val data = response.path("streamingData")
        if (info.str("videoId") != id || data == null || info == null) {
            throw IOException(
                response.path("playabilityStatus").str("reason").ifBlank {
                    "YouTube player unavailable"
                }
            )
        }
        val metadata = response.path("microformat", "playerMicroformatRenderer")
        // isLiveContent also marks finished broadcasts that are now regular recordings.
        val live =
            info.optBoolean("isLive") ||
                metadata.path("liveBroadcastDetails")?.optBoolean("isLiveNow") == true
        val published = metadata.str("publishDate")
        val video =
            Video(
                id,
                info.str("title"),
                info.str("author"),
                info.str("channelId"),
                thumbnail(id),
                if (live) 0 else info.optLong("lengthSeconds") * 1000,
                runCatching { OffsetDateTime.parse(published).toInstant().toEpochMilli() }
                    .getOrDefault(0),
            )

        val hls = safeUrl(data.str("hlsManifestUrl"))
        val dash = safeUrl(data.str("dashManifestUrl"))
        if (live && hls == null && dash == null) throw IOException("Missing live manifest")
        val abrUrl = safeUrl(data.str("serverAbrStreamingUrl"))
        val config =
            response
                .path("playerConfig", "mediaCommonConfig", "mediaUstreamerRequestConfig")
                .str("videoPlaybackUstreamerConfig")
                .takeIf { it.isNotBlank() }
                ?.decodeBase64()
                ?.toByteArray()
        val useSabr = config != null && abrUrl != null && video.durationMs > 0
        // Live segments and their sequence numbers must be selected by the manifest loader.
        val rows = if (live) emptyList() else data.optJSONArray("adaptiveFormats").objects()
        val renditions = rows.mapNotNull { track(id, it, useSabr) }
        val session =
            if (useSabr && renditions.any { it.audio } && renditions.any { !it.audio })
                Session(id, video.durationMs, abrUrl, config, client, token, renditions)
            else null
        val tracks =
            if (session != null) session.renditions.map { it.track }
            else rows.mapNotNull { track(id, it, false)?.track }
        val muxed =
            if (live) emptyList()
            else data.optJSONArray("formats").objects().mapNotNull { track(id, it, false)?.track }
        if (tracks.isEmpty() && muxed.isEmpty() && hls == null && dash == null)
            throw IOException("No playable YouTube tracks")
        val subtitles =
            response
                .path("captions", "playerCaptionsTracklistRenderer")
                ?.optJSONArray("captionTracks")
                .objects()
                .mapIndexedNotNull { index, caption ->
                    val url =
                        safeUrl(caption.str("baseUrl"))?.toHttpUrlOrNull()
                            ?: return@mapIndexedNotNull null
                    val language = caption.str("languageCode")
                    val automatic = caption.str("kind") == "asr"
                    Subtitle(
                        url.newBuilder().setQueryParameter("fmt", "vtt").build().toString(),
                        language,
                        caption.path("name").caption(),
                        caption.str("vssId").ifBlank { "$language:$automatic:$index" },
                        automatic,
                    )
                }
                .distinctBy { it.id }
        return Resolution(
            Streams(
                video,
                tracks.filter { it.mimeType.startsWith("audio/") }.originalFirst(),
                tracks.filter { it.mimeType.startsWith("video/") }.sortedByDescending { it.height },
                muxed,
                hls,
                dash,
                subtitles,
                chapters(info.str("shortDescription"), video.durationMs),
                Storyboard.parse(
                    response.path("storyboards", "playerStoryboardSpecRenderer").str("spec"),
                    video.durationMs,
                ),
                info.optLong("viewCount", -1L),
                info.str("shortDescription"),
                live = live,
                facts = videoFacts(info, metadata),
            ),
            session,
        )
    }

    private fun track(videoId: String, row: JSONObject, sabr: Boolean): Rendition? {
        val mime = row.str("mimeType")
        if (row.optBoolean("isDrc") || row.has("drmFamilies") || row.has("targetDurationSec"))
            return null
        val audio = row.path("audioTrack")
        val audioId = audio.str("id")
        val language = audioId.substringBefore('.').ifBlank { null }
        val label = audio.str("displayName")
        val tags = row.str("xtags")
        val kind =
            tags
                .takeIf { it.isNotBlank() }
                ?.decodeBase64()
                ?.let { bytes ->
                    runCatching {
                        Proto(bytes.toByteArray())
                            .messages(1)
                            .find { it.text(1) == "acont" }
                            ?.text(2)
                    }
                        .getOrNull()
                }
        val original =
            when {
                audio == null -> true
                kind != null -> kind == "original"
                else -> label.contains("original", ignoreCase = true)
            }
        val format = FormatId(row.optInt("itag"), row.optLong("lastModified"), tags)
        val length = row.optLong("contentLength", -1L)
        // Different language and audio-description tracks can share an itag and have no xtags.
        val suffix = if (audioId.isEmpty()) "" else "/audio-" + audioId.encodeUtf8().base64Url()
        val key = "$videoId/${format.itag}/${format.modified}/$tags$suffix"
        val url =
            if (sabr) {
                if (length <= 0) return null
                val ext = if (mime.contains("webm")) "webm" else "mp4"
                "sabr://youtube/$key/media.$ext"
            } else safeUrl(row.str("url")) ?: return null
        val track =
            Track(
                url,
                mime.substringBefore(';'),
                mime.substringAfter("codecs=\"", "").substringBefore('"'),
                row.optInt("bitrate"),
                row.optInt("height"),
                row.optInt("fps"),
                language,
                original,
                format.itag,
                length,
                key,
                label.ifEmpty { row.str("qualityLabel") },
                range(row.path("indexRange")),
                range(row.path("initRange")),
                row.optInt("width"),
                row.optInt("audioChannels"),
                audioId,
            )
        return Rendition(track, format, audioId)
    }

    private fun range(row: JSONObject?): LongRange? {
        val start = row?.optLong("start", -1) ?: return null
        val end = row.optLong("end", -1)
        return if (start >= 0 && end >= start) start..end else null
    }

    private val timestamp =
        Regex("""^\s*(?:\[)?((?:\d{1,3}:)?\d{1,2}:\d{2})\]?\s*(?:[-–—:·|]\s*)?(.+)$""")

    internal fun chapters(description: String, duration: Long): List<Pair<Long, String>> =
        description
            .lineSequence()
            .mapNotNull { line ->
                val match = timestamp.matchEntire(line) ?: return@mapNotNull null
                val ms =
                    match.groupValues[1].split(':').fold(0L) { total, part ->
                        total * 60 + part.toInt()
                    } * 1000
                if (ms < duration) ms to match.groupValues[2].trim() else null
            }
            .distinctBy { it.first }
            .sortedBy { it.first }
            .toList()
}

internal fun safeUrl(input: String): String? {
    val parsed = input.toHttpUrlOrNull() ?: return null
    if (!parsed.isHttps || parsed.port != 443 || parsed.username != "" || parsed.password != "")
        return null
    if (
        parsed.host != "youtube.com" &&
            !parsed.host.endsWith(".youtube.com") &&
            !parsed.host.endsWith(".googlevideo.com")
    )
        return null
    return parsed.toString()
}
