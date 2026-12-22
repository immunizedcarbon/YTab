package de.ytab.playback

import android.content.Context
import android.net.Uri
import android.provider.MediaStore.MediaColumns
import de.ytab.core.Transfer
import de.ytab.youtube.Track
import java.io.IOException

/** Multiple audio editions may share both the itag and the language tag. */
data class DownloadVariant(
    val videoId: String,
    val audioItag: Int,
    val edition: String?,
    val videoItag: Int?,
) {
    constructor(
        videoId: String,
        audio: Track,
        video: Track?,
    ) : this(videoId, audio.itag, audio.edition, video?.itag)

    fun matches(file: Transfer, tracks: List<Track>): Boolean =
        file.videoId == videoId &&
            file.audioItag == audioItag &&
            file.videoItag == videoItag &&
            (file.language == edition ||
                (edition != null &&
                    tracks.transferAudio(audioItag, file.language)?.edition == edition))
}

val Transfer.variant
    get() = DownloadVariant(videoId, audioItag, language, videoItag)

/** Keep existing files, including older copies if a more recent one was removed. */
fun List<Transfer>.preferredDownload(readable: (Transfer) -> Boolean): Transfer? =
    firstOrNull { it.state == "done" && readable(it) }
        ?: firstOrNull { it.state == "running" }
        ?: firstOrNull { it.state == "queued" }
        ?: filter { it.state != "done" }.maxByOrNull { it.bytes }
        ?: firstOrNull()

data class DownloadFile(val uri: Uri, val size: Long)

private val downloadRow = Regex("content://media/(external|external_primary)/downloads/[0-9]+")

/** Check a single known MediaStore row on an IO thread. Never enumerate other downloads. */
fun Transfer.localFile(context: Context): DownloadFile? {
    if (state != "done") return null
    val source = Uri.parse(uri?.takeIf(downloadRow::matches) ?: return null)
    val resolver = context.contentResolver
    return try {
        val fields = arrayOf(MediaColumns.OWNER_PACKAGE_NAME, MediaColumns.IS_PENDING)
        val owned =
            resolver.query(source, fields, null, null, null)?.use {
                it.moveToFirst() && it.getString(0) == context.packageName && it.getInt(1) == 0
            }
        if (owned != true) return null
        resolver.openFileDescriptor(source, "r")?.use {
            val size = it.statSize
            if (size > 0) DownloadFile(source, size) else null
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}
