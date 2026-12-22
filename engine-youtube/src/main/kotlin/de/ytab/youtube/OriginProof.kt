package de.ytab.youtube

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.decodeBase64
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Runs YouTube's own attestation challenge in a short-lived system WebView. No JavascriptInterface,
 * file/content access, storage, navigation or network access from JavaScript. The watch page,
 * Google interpreter and integrity RPC use the app transport. The proof and visitor data never go
 * to disk.
 */
internal class OriginProof(private val context: Context, private val http: Transport) {
    private val userAgent by lazy { WebSettings.getDefaultUserAgent(context) }

    suspend fun forVideo(videoId: String, visitor: String): String =
        withTimeoutOrNull(12_000) {
            // The current watch page pairs an event ID and a challenge. Standalone challenges
            // can produce a valid-looking token that stays pending after the first minute.
            val request =
                Request.Builder()
                    .url("$WEB_ORIGIN/watch?v=$videoId&app=desktop")
                    .header("User-Agent", userAgent)
                    .header("Accept", "text/html")
                    .header("X-Goog-Visitor-Id", visitor)
                    .build()
            val html = http.fetch(request, 4L * 1024 * 1024).text
            val event =
                Regex(""""EVENT_ID"\s*:\s*"([^"]{1,1024})"""").find(html)?.groupValues?.get(1)
                    ?: throw IOException("Missing page event")
            val key = html.indexOf("bgChallenge")
            if (key < 0) throw IOException("Missing page attestation")
            val raw = html.substring(key, minOf(html.length, key + 512 * 1024))
            val decoded =
                Regex("""\\\\|\\x([a-fA-F0-9]{2})""").replace(raw) { match ->
                    match.groups[1]?.value?.toInt(16)?.toChar()?.toString() ?: "\\"
                }
            val start = decoded.indexOf('{')
            if (start !in 0..64) throw IOException("Invalid page challenge")
            val challenge =
                JSONTokener(decoded.substring(start)).nextValue() as? JSONObject
                    ?: throw IOException("Invalid attestation challenge")
            val location =
                challenge
                    .getJSONObject("interpreterUrl")
                    .getString("privateDoNotAccessOrElseTrustedResourceUrlWrappedValue")
            val url =
                (if (location.startsWith("//")) "https:$location" else location).toHttpUrlOrNull()
            if (
                url == null ||
                    !url.isHttps ||
                    url.port != 443 ||
                    url.username != "" ||
                    url.password != "" ||
                    url.host != "www.google.com" ||
                    !url.encodedPath.matches(Regex("""/js/th/[A-Za-z0-9_-]{20,256}\.js"""))
            )
                throw IOException("Unexpected attestation interpreter URL")
            val interpreter = Request.Builder().url(url).header("User-Agent", userAgent).build()
            val script = http.fetch(interpreter, 2L * 1024 * 1024).text
            val params =
                json(
                    "script" to script,
                    "global" to challenge.getString("globalName"),
                    "program" to challenge.getString("program"),
                    "event" to event,
                )
            withContext(Dispatchers.Main.immediate) { run(params, videoId) }
        } ?: throw IOException("YouTube attestation timeout")

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun run(parameters: JSONObject, videoId: String): String {
        val web = WebView(context)
        try {
            web.settings.apply {
                blockNetworkLoads = true
                allowFileAccess = false
                allowContentAccess = false
                domStorageEnabled = false
                javaScriptEnabled = true
            }
            suspendCancellableCoroutine { continuation ->
                web.webViewClient =
                    object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            if (continuation.isActive) continuation.resume(Unit)
                        }

                        override fun onRenderProcessGone(
                            view: WebView,
                            detail: RenderProcessGoneDetail,
                        ): Boolean {
                            // This detached view belongs only to the current proof request. The
                            // enclosing timeout also bounds a lost callback after page
                            // initialization.
                            if (continuation.isActive)
                                continuation.resumeWithException(IOException("WebView exited"))
                            return true
                        }
                    }
                val html =
                    """<!doctype html><meta http-equiv="Content-Security-Policy"
                    content="default-src 'none'; script-src 'unsafe-inline' 'unsafe-eval'"><body></body>"""
                web.loadDataWithBaseURL("$WEB_ORIGIN/", html, "text/html", "UTF-8", null)
            }
            web.js(
                """
                (function(input){
                    window.yt = {config_: {EVENT_ID: input.event}};
                    window.signal = [];
                    window.answer = null;
                    try {
                        new Function(input.script)();
                        window[input.global].a(input.program, function(snapshot){
                            setTimeout(() => snapshot(value => { window.answer = value; },
                                [undefined, undefined, window.signal, undefined]), 1);
                        }, true, undefined, function(){}, [[],[]], undefined, false, Array(5).fill(() => {}));
                    } catch (_) { window.answer = false; }
                })($parameters);
            """
                    .trimIndent()
            )
            var answer: String
            while (true) {
                val value = web.js("window.answer")
                if (value is String) {
                    answer = value
                    break
                }
                if (value == false) throw IOException("Attestation runtime unavailable")
                delay(35)
            }
            val integrity =
                withContext(Dispatchers.IO) {
                    decode(rpc("GenerateIT", JSONArray().put(REQUEST_ID).put(answer)).getString(0))
                }
            val bytes = integrity.joinToString(",") { (it.toInt() and 255).toString() }
            val proof =
                web.js(
                    """
                (function(){
                    const mint = window.signal[0](new Uint8Array([$bytes]));
                    const result = mint(new TextEncoder().encode(${JSONObject.quote(videoId)}));
                    if (!(result instanceof Uint8Array)) return null;
                    return btoa(String.fromCharCode(...result));
                })()
            """
                        .trimIndent()
                ) as? String ?: throw IOException("Attestation failed")
            return proof.replace('+', '-').replace('/', '_')
        } finally {
            web.stopLoading()
            web.destroy()
        }
    }

    private fun decode(input: String) =
        input.replace('.', '=').decodeBase64()?.toByteArray()
            ?: throw IOException("Invalid attestation reply")

    private suspend fun WebView.js(source: String): Any? =
        suspendCancellableCoroutine { continuation ->
            evaluateJavascript(source) { json ->
                if (continuation.isActive)
                    continuation.resume(runCatching { JSONTokener(json).nextValue() }.getOrNull())
            }
        }

    private suspend fun rpc(method: String, data: JSONArray): JSONArray {
        val request =
            Request.Builder()
                .url("$WEB_ORIGIN/api/jnn/v1/$method")
                .header("User-Agent", userAgent)
                .header("Origin", WEB_ORIGIN)
                .header("X-User-Agent", "grpc-web-javascript/0.1")
                .header("X-Goog-Api-Key", BuildConfig.WEB_CLIENT_KEY)
                .post(data.toString().toRequestBody("application/json+protobuf".toMediaType()))
                .build()
        return JSONArray(http.fetch(request, limit = 1024 * 1024, attempts = 1).text)
    }

    private companion object {
        // Request identifier used by the YouTube web client.
        const val REQUEST_ID = "O43z0dpjhgX20SCx4KAo"
    }
}

internal const val MOBILE_UA =
    "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/145.0.0.0 Mobile Safari/537.36"
