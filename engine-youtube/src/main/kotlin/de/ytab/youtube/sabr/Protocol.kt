package de.ytab.youtube.sabr

import de.ytab.youtube.Client
import de.ytab.youtube.Track
import de.ytab.youtube.safeUrl
import java.io.IOException

internal data class FormatId(val itag: Int, val modified: Long, val tags: String) {
    constructor(
        p: Proto,
        field: Int = 1,
    ) : this(p.number(field).toInt(), p.number(field + 1), p.text(field + 2))

    fun matches(other: FormatId) =
        itag == other.itag &&
            (modified == other.modified || other.modified == 0L) &&
            (tags == other.tags || other.tags.isEmpty())

    val wire = encode {
        int(1, itag.toLong())
        if (modified > 0) int(2, modified)
        text(3, tags)
    }
}

internal class Rendition(val track: Track, val format: FormatId, val audioId: String) {
    val audio = track.mimeType.startsWith("audio/")
}

internal class Session(
    val videoId: String,
    val durationMs: Long,
    val url: String,
    val config: ByteArray,
    val client: Client,
    val token: ByteArray?,
    val renditions: List<Rendition>,
)

internal sealed interface Control {
    class Reload(val token: String) : Control

    class Selectable(val video: List<FormatId>, val audio: List<FormatId>, val videoId: String) :
        Control

    class Redirect(val url: String) : Control

    class Policy(val cookie: ByteArray?, val waitMs: Long) : Control

    class Context(val id: Int, val bytes: ByteArray, val send: Boolean, val replace: Boolean) :
        Control

    class Sending(val start: Set<Int>, val stop: Set<Int>, val remove: Set<Int>) : Control

    class Protection(val status: Int) : Control

    class Seek(val ms: Long) : Control

    data object End : Control
}

internal fun Part.control(): Control? {
    val payload = readPayload()
    if (type == 62) return Control.End
    if (type !in intArrayOf(35, 43, 44, 45, 46, 51, 57, 58, 59)) return null
    val body = Proto(payload)
    return when (type) {
        35 -> Control.Policy(body.bytes(7), body.number(4))
        43 -> Control.Redirect(safeUrl(body.text(1)) ?: throw IOException("Invalid SABR redirect"))
        44 -> throw IOException("SABR error ${body.number(2)}")
        45 -> Control.Seek(body.number(1) * 1000 / body.number(2, 1000).coerceAtLeast(1))
        46 -> Control.Reload(body.message(1)?.text(1).orEmpty())
        51 -> {
            fun choices(field: Int) =
                (body.messages(field) + body.messages(field + 3).mapNotNull { it.message(1) }).map {
                    FormatId(it)
                }
            Control.Selectable(choices(1), choices(2), body.text(3))
        }
        57 ->
            Control.Context(
                body.number(1).toInt(),
                body.bytes(3) ?: return null,
                body.number(4) == 1L,
                body.number(5) != 2L,
            )
        58 -> Control.Protection(body.number(1).toInt())
        59 -> Control.Sending(body.integers(1), body.integers(2), body.integers(3))
        else -> null
    }
}

internal class Segment(body: Proto) {
    val id = body.number(1).toInt()
    val videoId = body.text(2)
    val format = body.message(13)?.let { FormatId(it) } ?: FormatId(body, 3)
    val init = body.number(8) == 1L
    val offset = body.number(6)
    val sequence = body.number(9)
    val size = body.number(14)
    private val ticks = body.message(15)

    private fun time(key: Int) =
        (ticks?.number(key) ?: 0L) * 1000L / (ticks?.number(3) ?: 1L).coerceAtLeast(1)

    val startMs = body.number(11, time(1))
    val durationMs = body.number(12, time(2))
    var consumed = 0L

    init {
        if (offset < 0 || size < 0 || id !in 0..255 || body.number(7) != 0L)
            throw IOException("Unsupported SABR media header")
    }
}
