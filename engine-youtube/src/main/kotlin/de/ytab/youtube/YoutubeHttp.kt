package de.ytab.youtube

import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CipherSuite
import okhttp3.ConnectionSpec
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.TlsVersion
import org.conscrypt.Conscrypt

object YoutubeHttp {
    @Volatile
    var lastHandshake: String? = null
        private set

    @Volatile
    var lastSabrStatus: String? = null
        internal set

    @Volatile
    var lastWebStatus: String? = null
        internal set

    val client: OkHttpClient by lazy {
        // Keep Android's trust manager (Network Security Config, user trust policy).
        // Install nothing process-wide, especially for Cast and local connections.
        val trust =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply {
                    init(null as KeyStore?)
                }
                .trustManagers
                .filterIsInstance<X509TrustManager>()
                .single()
        val factory =
            SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider())
                .apply {
                    init(null, arrayOf(trust), null)
                }
                .socketFactory
        Conscrypt.setNamedGroups(factory, arrayOf("X25519MLKEM768", "X25519"))
        val tls =
            ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS)
                .tlsVersions(TlsVersion.TLS_1_3)
                // Conscrypt exposes a fixed TLS 1.3 list. The effective suite is recorded below.
                .cipherSuites(
                    CipherSuite.TLS_AES_256_GCM_SHA384,
                    CipherSuite.TLS_CHACHA20_POLY1305_SHA256,
                    CipherSuite.TLS_AES_128_GCM_SHA256,
                )
                .build()
        OkHttpClient.Builder()
            .sslSocketFactory(factory, trust)
            .connectionSpecs(listOf(tls))
            .followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .addInterceptor(RequestLimits())
            .addNetworkInterceptor { chain ->
                val socket = chain.connection()?.socket() as? SSLSocket
                if (socket != null && Conscrypt.isConscrypt(socket)) {
                    lastHandshake =
                        "${socket.session.protocol} ${socket.session.cipherSuite} ${Conscrypt.getGroupName(socket)}"
                }
                chain.proceed(chain.request())
            }
            .build()
    }
}

internal class HttpFailure(val status: Int) : IOException("YouTube HTTP $status")

internal data class Reply(val status: Int, val headers: Headers, val text: String)

internal class Transport(private val client: OkHttpClient) {
    // All callers submit idempotent lookups. Media responses use a separate streaming reader.
    suspend fun fetch(request: Request, limit: Long = 8L * 1024 * 1024, attempts: Int = 2): Reply {
        var backoff = 200L
        repeat(attempts) { attempt ->
            try {
                return once(request, limit)
            } catch (e: IOException) {
                if (
                    attempt + 1 == attempts ||
                        e is SSLException ||
                        e is RateLimitedException ||
                        (e is HttpFailure && e.status !in listOf(408, 500, 502, 503, 504))
                )
                    throw e
                delay(backoff + Random.nextLong(100))
                backoff *= 2
            }
        }
        error("No request attempts")
    }

    private suspend fun once(request: Request, limit: Long): Reply =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            call.timeout().timeout(20, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) =
                        continuation.resumeWithException(e)

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val reply = response.use {
                                if (!it.isSuccessful && it.code != 304) throw HttpFailure(it.code)
                                // Never evaluate redirected scripts, including other HTTPS origins.
                                if (
                                    request.url.encodedPath.endsWith(".js") &&
                                        it.request.url != request.url
                                )
                                    throw IOException("Unexpected script redirect")
                                val source = it.body.source()
                                if (it.body.contentLength() > limit || source.request(limit + 1)) {
                                    throw IOException("YouTube response too large")
                                }
                                Reply(it.code, it.headers, source.readUtf8())
                            }
                            continuation.resume(reply)
                        } catch (e: Exception) {
                            continuation.resumeWithException(e)
                        }
                    }
                }
            )
        }
}
