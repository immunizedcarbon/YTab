package de.ytab.youtube

import java.math.BigDecimal
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class YoutubeLink(
    val videoId: String?,
    val playlistId: String?,
    val startMs: Long,
    val channelId: String? = null,
    val short: Boolean = false,
)

object YoutubeLinks {
    val videoPattern = Regex("[A-Za-z0-9_-]{11}")
    internal val playlistPattern = Regex("[A-Za-z0-9_-]{2,100}")
    private val hosts =
        setOf(
            "www.youtube.com",
            "youtube.com",
            "m.youtube.com",
            "music.youtube.com",
            "www.youtube-nocookie.com",
            "youtube-nocookie.com",
        )
    private val units =
        Regex("(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+(?:\\.\\d+)?)s?)?", RegexOption.IGNORE_CASE)

    fun channelUrl(id: String): String? =
        id.takeIf(Catalog.channelPattern::matches)?.let { "https://www.youtube.com/channel/$it" }

    fun parse(url: String): YoutubeLink? {
        val raw = url.trim()
        if (raw.length > 8192) return null
        val parsed = (if ("://" in raw) raw else "https://$raw").toHttpUrlOrNull() ?: return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        val path = parsed.pathSegments.filter(String::isNotEmpty)
        val video =
            when (parsed.host) {
                "youtu.be",
                "www.youtu.be" -> path.singleOrNull()
                in hosts ->
                    when (path.firstOrNull()) {
                        "watch" -> parsed.queryParameter("v")
                        "live",
                        "shorts",
                        "embed",
                        "v" -> path.getOrNull(1)
                        "playlist" -> null
                        "channel" ->
                            return path.getOrNull(1)?.takeIf(Catalog.channelPattern::matches)?.let {
                                YoutubeLink(null, null, 0L, it)
                            }
                        else -> return null
                    }
                else -> return null
            }?.takeIf(videoPattern::matches)
        val playlist = parsed.queryParameter("list")?.takeIf(playlistPattern::matches)
        if (video == null && playlist == null) return null
        val offset =
            parsed.queryParameter("t")
                ?: parsed.queryParameter("start")
                ?: parsed.queryParameter("time_continue")
                ?: parsed.fragment?.removePrefix("t=")
        return YoutubeLink(
            video,
            playlist,
            offset?.let(::timestamp) ?: 0L,
            short = video != null && path.firstOrNull() == "shorts",
        )
    }

    private fun timestamp(input: String): Long {
        if (input.length !in 1..30) return 0L
        val parts =
            if (':' in input) {
                val clock = input.split(':')
                if (clock.size !in 2..3 || clock.any { !it.matches(Regex("[0-9]+")) }) return 0L
                clock
            } else {
                units.matchEntire(input)?.groupValues?.drop(1) ?: return 0L
            }
        val seconds =
            parts.fold(BigDecimal.ZERO) { acc, part ->
                acc * BigDecimal(60) + (part.toBigDecimalOrNull() ?: BigDecimal.ZERO)
            }
        return runCatching { seconds.movePointRight(3).toBigInteger().longValueExact() }
            .getOrDefault(0L)
    }
}
