package de.ytab.cast

import java.io.OutputStream

/** One range, including open ends and suffix requests from older receivers. */
internal class RelayRange private constructor(private val left: Long?, private val right: Long?) {
    val header: String
        get() = "bytes=${left ?: ""}-${right ?: ""}"

    fun resolve(total: Long): LongRange {
        val start = left ?: (total - requireNotNull(right)).coerceAtLeast(0)
        val end = if (left == null || right == null) total - 1 else minOf(right, total - 1)
        return start..end
    }

    companion object {
        private val single = Regex("bytes=([0-9]*)-([0-9]*)", RegexOption.IGNORE_CASE)

        fun parse(input: String): RelayRange? {
            val (first, last) = single.matchEntire(input)?.destructured ?: return null
            val left = if (first.isEmpty()) null else first.toLongOrNull() ?: return null
            val right = if (last.isEmpty()) null else last.toLongOrNull() ?: return null
            if (left == null && (right == null || right == 0L)) return null
            if (right != null && left != null && left > right) return null
            return RelayRange(left, right)
        }
    }
}

internal fun OutputStream.rejectRange(common: String, total: Long?) {
    val length = if (total == null) "" else "Content-Range: bytes */$total\r\n"
    write(
        ("HTTP/1.1 416 Range Not Satisfiable\r\n$common${length}Content-Length: 0\r\n\r\n")
            .toByteArray()
    )
    flush()
}

internal inline fun OutputStream.serveBytes(
    method: String,
    common: String,
    range: RelayRange?,
    total: Long,
    type: String,
    writeBody: (start: Long, length: Long) -> Unit,
) {
    val bytes = range?.resolve(total) ?: (0L until total)
    if (bytes.isEmpty()) return rejectRange(common, total)
    val length = bytes.last - bytes.first + 1
    val status =
        if (range == null) "200 OK"
        else "206 Partial Content\r\nContent-Range: bytes ${bytes.first}-${bytes.last}/$total"
    write(
        ("HTTP/1.1 $status\r\n${common}Content-Type: $type\r\nContent-Length: $length\r\n\r\n")
            .toByteArray()
    )
    if (method == "GET") writeBody(bytes.first, length)
    flush()
}
