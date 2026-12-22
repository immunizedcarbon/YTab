package de.ytab.youtube

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** All indices are zero-based. The final image can have fewer rows than preceding sheets. */
data class PreviewFrame(
    val url: String,
    val column: Int,
    val row: Int,
    val columns: Int,
    val rows: Int,
    val width: Int,
    val height: Int,
) {
    override fun toString() = "PreviewFrame(column=$column, row=$row)"
}

/** A level of a YouTube storyboard. Generate only the image URL under the seek thumb. */
class Storyboard
private constructor(
    private val url: String,
    private val width: Int,
    private val height: Int,
    private val count: Int,
    private val columns: Int,
    private val rows: Int,
    private val intervalMs: Long,
) {
    fun frame(positionMs: Long): PreviewFrame {
        val index = (positionMs.coerceAtLeast(0) / intervalMs).coerceAtMost(count - 1L).toInt()
        val sheetSize = columns * rows
        val sheet = index / sheetSize
        val cells = minOf(count - sheet * sheetSize, sheetSize)
        return PreviewFrame(
            url.replace("\$M", sheet.toString()),
            index % columns,
            index % sheetSize / columns,
            columns,
            (cells + columns - 1) / columns,
            width,
            height,
        )
    }

    internal companion object {
        fun parse(spec: String, durationMs: Long): Storyboard? {
            if (spec.isEmpty() || spec.length > 16384) return null
            val levels = spec.split('|')
            if (levels.size !in 2..16) return null
            val template = levels.first()
            return levels
                .drop(1)
                .mapIndexedNotNull { level, settings ->
                    val fields = settings.split('#')
                    if (fields.size != 8) return@mapIndexedNotNull null
                    val width = fields[0].toIntOrNull() ?: return@mapIndexedNotNull null
                    val height = fields[1].toIntOrNull() ?: return@mapIndexedNotNull null
                    val count = fields[2].toIntOrNull() ?: return@mapIndexedNotNull null
                    val columns = fields[3].toIntOrNull() ?: return@mapIndexedNotNull null
                    val rows = fields[4].toIntOrNull() ?: return@mapIndexedNotNull null
                    val interval = fields[5].toLongOrNull() ?: return@mapIndexedNotNull null
                    if (
                        width !in 1..640 ||
                            height !in 1..640 ||
                            count !in 1..1_000_000 ||
                            columns !in 1..20 ||
                            rows !in 1..20 ||
                            interval < 0 ||
                            width * columns * height * rows > 4_194_304
                    )
                        return@mapIndexedNotNull null
                    val name = fields[6]
                    if (
                        name.length !in 1..40 ||
                            (count > columns * rows && "\$M" !in name && "\$M" !in template)
                    )
                        return@mapIndexedNotNull null
                    val raw = template.replace("\$L", level.toString()).replace("\$N", name)
                    val image = imageUrl(raw)?.toHttpUrlOrNull() ?: return@mapIndexedNotNull null
                    val url = image.newBuilder().setQueryParameter("sigh", fields[7]).build()
                    val period = if (interval > 0) interval else durationMs / count
                    if (period <= 0) return@mapIndexedNotNull null
                    Storyboard(url.toString(), width, height, count, columns, rows, period)
                }
                .maxByOrNull { it.width * it.height }
        }
    }
}

internal fun imageUrl(raw: String): String? {
    val parsed = (if (raw.startsWith("//")) "https:$raw" else raw).toHttpUrlOrNull() ?: return null
    if (
        !parsed.isHttps ||
            parsed.port != 443 ||
            parsed.username.isNotEmpty() ||
            parsed.password.isNotEmpty()
    )
        return null
    val host = parsed.host
    if (
        !host.endsWith(".ytimg.com") &&
            !host.endsWith(".ggpht.com") &&
            !host.endsWith(".googleusercontent.com") &&
            !host.endsWith(".youtube.com")
    )
        return null
    return parsed.toString()
}

internal fun JSONObject?.image(targetWidth: Int): String {
    val sources = this?.optJSONArray("thumbnails") ?: this?.optJSONArray("sources")
    val ordered = sources.objects().sortedBy { it.optInt("width") }
    val selected = ordered.firstOrNull { it.optInt("width") >= targetWidth } ?: ordered.lastOrNull()
    return imageUrl(selected.str("url")).orEmpty()
}
