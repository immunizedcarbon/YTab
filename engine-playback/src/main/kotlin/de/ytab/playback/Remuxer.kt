@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Base64
import androidx.media3.common.C
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.container.MdtaMetadataEntry
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import de.ytab.youtube.Streams
import de.ytab.youtube.YoutubeHttp
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Request
import org.json.JSONArray

internal object Remuxer {
    suspend fun write(streams: Streams, parts: List<File>, out: FileOutputStream) {
        require(parts.size in 1..2)
        val inputs = parts.map { MediaExtractor() }
        try {
            parts.forEachIndexed { index, file ->
                inputs[index].apply {
                    setDataSource(file.path)
                    require(trackCount == 1)
                    val mime = getTrackFormat(0).getString(MediaFormat.KEY_MIME)
                    require(mime?.startsWith(if (index == 0) "audio/" else "video/") == true)
                    selectTrack(0)
                }
            }
            Mp4Muxer.Builder(androidx.media3.muxer.FileOutputStreamSeekableMuxerOutput(out))
                .build()
                .use { mux ->
                    val ids = inputs.map {
                        mux.addTrack(
                            MediaFormatUtil.createFormatFromMediaFormat(it.getTrackFormat(0))
                        )
                    }
                    fun meta(key: String, value: String) {
                        mux.addMetadataEntry(
                            MdtaMetadataEntry(
                                key,
                                value.toByteArray(),
                                MdtaMetadataEntry.TYPE_INDICATOR_STRING,
                            )
                        )
                    }
                    meta("com.apple.quicktime.title", streams.video.title)
                    meta("com.apple.quicktime.artist", streams.video.channel)
                    if (streams.chapters.isNotEmpty())
                        meta(
                            "org.ytab.chapters",
                            JSONArray(streams.chapters.map { listOf(it.first, it.second) })
                                .toString(),
                        )
                    val cover = runCatching {
                        val request =
                            Request.Builder()
                                .url("https://i.ytimg.com/vi/${streams.video.id}/mqdefault.jpg")
                                .build()
                        YoutubeHttp.client.newCall(request).execute().use {
                            if (it.isSuccessful && it.body.contentLength() in 1..524288)
                                Base64.encodeToString(it.body.bytes(), Base64.NO_WRAP)
                            else null
                        }
                    }
                        .getOrNull()
                    if (cover != null) meta("org.ytab.thumbnail.jpeg", cover)
                    // Reuse one buffer for both inputs. Audio-only exports need very little
                    // memory.
                    var buffer = ByteBuffer.allocateDirect(64 * 1024)
                    val context = currentCoroutineContext()
                    while (true) {
                        context.ensureActive()
                        val audioTime = inputs[0].sampleTime
                        val videoTime = inputs.getOrNull(1)?.sampleTime ?: -1L
                        val i =
                            when {
                                audioTime < 0 && videoTime < 0 -> break
                                audioTime < 0 || videoTime in 0 until audioTime -> 1
                                else -> 0
                            }
                        val input = inputs[i]
                        val length = input.sampleSize
                        check(length in 1..(8L * 1024 * 1024))
                        if (buffer.capacity() < length)
                            buffer =
                                ByteBuffer.allocateDirect(
                                    Integer.highestOneBit(length.toInt() - 1) * 2
                                )
                        buffer.clear()
                        val size = input.readSampleData(buffer, 0)
                        check(size.toLong() == length)
                        val flags =
                            if (input.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                                C.BUFFER_FLAG_KEY_FRAME
                            else 0
                        mux.writeSampleData(
                            ids[i],
                            buffer,
                            BufferInfo(input.sampleTime, size, flags),
                        )
                        input.advance()
                    }
                }
        } finally {
            inputs.forEach { it.release() }
        }
    }

    /** Read the actual destination before publishing, regardless of muxer track order. */
    fun verify(file: FileDescriptor, tracks: Int) {
        val expected = mutableSetOf("audio")
        if (tracks == 2) expected.add("video")
        repeat(tracks) { index ->
            val verify = MediaExtractor()
            try {
                verify.setDataSource(file)
                check(verify.trackCount == tracks)
                val mime =
                    requireNotNull(verify.getTrackFormat(index).getString(MediaFormat.KEY_MIME))
                check(expected.remove(mime.substringBefore('/')))
                verify.selectTrack(index)
                check(verify.sampleTrackIndex == index && verify.sampleSize > 0)
            } finally {
                verify.release()
            }
        }
    }
}
