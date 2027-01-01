package de.ytab.youtube.sabr

import java.io.IOException

/**
 * One selected elementary stream per Media3 DataSource. The other format is declared fully buffered
 * so an audio-only request does not download and discard a second video payload.
 */
internal class RequestState(var session: Session, var selected: Rendition) {
    var url = session.url
    var requestNumber = 0
    var positionMs = 0L
    var initialized = false
    var waitMs = 0L
    var protection = 0
    var reload: String? = null
    var ended = false
    private var first: Segment? = null
    private var last: Segment? = null
    private var cookie: ByteArray? = null
    private val contexts = mutableMapOf<Int, ByteArray>()
    private val active = mutableSetOf<Int>()

    fun resetClient() {
        cookie = null
        contexts.clear()
        active.clear()
        requestNumber = 0
    }

    fun reposition(ms: Long) {
        // A byte correction starts a new range. The old one may cover the requested time.
        first = null
        last = null
        positionMs = ms
    }

    fun append(segment: Segment) {
        if (segment.init) {
            initialized = true
            return
        }
        if (last == null || last!!.sequence + 1 != segment.sequence) first = segment
        last = segment
        positionMs = segment.startMs + segment.durationMs
    }

    fun observe(control: Control) {
        when (control) {
            is Control.Reload -> reload = control.token
            is Control.Selectable -> {
                if (control.videoId.isNotBlank() && control.videoId != session.videoId) return
                val formats = if (selected.audio) control.audio else control.video
                // Never splice a different codec or language into the current media resource.
                if (formats.isNotEmpty() && formats.none(selected.format::matches)) reload = ""
            }
            is Control.Redirect -> url = control.url
            is Control.Policy -> {
                cookie = control.cookie ?: cookie
                if (control.waitMs !in 0..15_000) throw IOException("SABR backoff exceeds limit")
                waitMs = control.waitMs
            }
            is Control.Context -> {
                if (!control.replace && contexts.containsKey(control.id)) return
                contexts[control.id] = control.bytes
                if (control.send) active.add(control.id)
                if (contexts.size > 64 || contexts.values.sumOf { it.size } > 256 * 1024)
                    throw IOException("SABR context limit")
            }
            is Control.Sending -> {
                active.addAll(control.start)
                active.removeAll(control.stop)
                active.removeAll(control.remove)
                contexts.keys.removeAll(control.remove)
                if (active.size > 256) throw IOException("SABR policy limit")
            }
            is Control.Protection -> protection = control.status
            is Control.Seek -> positionMs = control.ms.coerceAtLeast(0)
            Control.End -> ended = true
        }
    }

    fun body(): ByteArray {
        val other =
            session.renditions
                .filter { it.audio != selected.audio }
                .minByOrNull { it.track.bitrate }
                ?: throw IOException("Missing SABR companion format")
        val audio = if (selected.audio) selected else other
        val video = if (selected.audio) other else selected
        return encode {
            message(1) {
                int(21, video.track.height.toLong())
                int(28, positionMs)
                int(34, 1)
                float(35, 1f)
                int(40, if (selected.audio) 1 else 2)
                text(69, audio.audioId)
            }
            if (initialized) bytes(2, selected.format.wire)
            bytes(2, other.format.wire)
            val start = first
            val end = last
            if (start != null && end != null) {
                range(
                    selected,
                    start.startMs,
                    end.startMs + end.durationMs - start.startMs,
                    start.sequence,
                    end.sequence,
                )
            }
            val full = Int.MAX_VALUE.toLong()
            range(other, 0, full, full, full)
            bytes(5, session.config)
            bytes(16, audio.format.wire)
            bytes(17, video.format.wire)
            message(19) {
                message(1) {
                    int(16, session.client.id.toLong())
                    text(17, session.client.version)
                }
                bytes(2, session.token)
                bytes(3, cookie)
                for ((type, value) in contexts) {
                    if (type in active)
                        message(5) {
                            int(1, type.toLong())
                            bytes(2, value)
                        }
                    else int(6, type.toLong())
                }
            }
        }
    }

    private fun ProtoWriter.range(
        track: Rendition,
        start: Long,
        length: Long,
        from: Long,
        to: Long,
    ) {
        message(3) {
            bytes(1, track.format.wire)
            int(2, start)
            int(3, length)
            int(4, from)
            int(5, to)
            message(6) {
                int(1, start)
                int(2, length)
                int(3, 1000)
            }
        }
    }
}
