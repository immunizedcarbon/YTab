package de.ytab.youtube

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import de.ytab.youtube.sabr.SabrReader
import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient

/**
 * Media3's synchronous loader threads own the opened source. No network work on the main thread.
 */
@UnstableApi
internal class YoutubeSource(
    client: OkHttpClient,
    resolver: StreamResolver,
) : DataSource {
    private val http =
        OkHttpDataSource.Factory(client).setUserAgent(Client.Ios.userAgent).createDataSource()
    private val sabr = SabrSource(client, resolver)
    private var current: DataSource? = null

    override fun addTransferListener(listener: TransferListener) {
        http.addTransferListener(listener)
        sabr.addTransferListener(listener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val source = if (dataSpec.uri.scheme == "sabr") sabr else http
        current = source
        return source.open(dataSpec)
    }

    override fun getUri(): Uri? = current?.uri

    override fun getResponseHeaders() = current?.responseHeaders.orEmpty()

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        checkNotNull(current).read(buffer, offset, length)

    override fun close() {
        val source = current
        current = null
        source?.close()
    }
}

@UnstableApi
private class SabrSource(
    private val client: OkHttpClient,
    private val resolver: StreamResolver,
) : BaseDataSource(true) {
    private var resource: Uri? = null
    private var reader: SabrReader? = null
    private var remaining = 0L

    override fun getUri(): Uri? = resource

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val uri = dataSpec.uri
        val id = uri.pathSegments.firstOrNull() ?: throw IOException("Missing SABR resource")
        val session = blocking { resolver.session(id) }
        val rendition =
            session.renditions.firstOrNull { it.track.url == uri.toString() }
                ?: throw FormatChangedException()
        reader =
            SabrReader({ client.newCall(it).execute() }, session, rendition, dataSpec.position) {
                old,
                token ->
                blocking { resolver.refresh(old, token) }
            }
        remaining = rendition.track.length - dataSpec.position
        if (dataSpec.length != C.LENGTH_UNSET.toLong())
            remaining = minOf(dataSpec.length, remaining)
        resource = uri
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val count =
            checkNotNull(reader).read(buffer, offset, minOf(remaining, length.toLong()).toInt())
        if (count > 0) {
            remaining -= count
            bytesTransferred(count)
        }
        return count
    }

    override fun close() {
        if (reader == null) return
        try {
            reader?.close()
        } finally {
            reader = null
            resource = null
            transferEnded()
        }
    }

    private fun <T> blocking(fetch: suspend () -> T): T =
        try {
            runBlocking { fetch() }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        } catch (e: Exception) {
            throw IOException("SABR player refresh failed", e)
        }
}
