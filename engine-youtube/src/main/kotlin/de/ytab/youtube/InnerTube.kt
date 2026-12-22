package de.ytab.youtube

import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal const val WEB_ORIGIN = "https://www.youtube.com"
internal const val WEB_UA =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/145.0.0.0 Safari/537.36"

internal data class Client(
    val id: Int,
    val name: String,
    val version: String,
    val userAgent: String,
) {
    companion object {
        val Web = Client(1, "WEB", "2.20261221.00.00", WEB_UA)
        val Android =
            Client(
                3,
                "ANDROID",
                "21.03.36",
                "com.google.android.youtube/21.03.36 (Linux; U; Android 15; en_US) gzip",
            )
        val Ios =
            Client(
                5,
                "IOS",
                "21.03.2",
                "com.google.ios.youtube/21.03.2 (iPhone16,2; U; CPU iOS 18_0 like Mac OS X;) gzip",
            )
    }
}

internal fun json(vararg entries: Pair<String, Any?>): JSONObject =
    JSONObject().apply { for ((key, value) in entries) put(key, value) }

internal fun JSONObject?.path(vararg names: String): JSONObject? =
    names.fold(this) { current, key -> current?.optJSONObject(key) }

internal fun JSONObject?.str(key: String) = if (this == null || isNull(key)) "" else optString(key)

internal inline fun JSONArray?.eachObject(visit: (JSONObject) -> Unit) {
    if (this != null) for (i in 0 until length()) optJSONObject(i)?.let(visit)
}

internal inline fun JSONArray?.anyObject(test: (JSONObject) -> Boolean): Boolean {
    eachObject { if (test(it)) return true }
    return false
}

internal fun JSONArray?.objects(): List<JSONObject> =
    if (this == null || length() == 0) emptyList() else buildList(length()) { eachObject { add(it) } }

internal fun JSONObject?.caption(): String =
    str("content").ifEmpty {
        str("simpleText").ifEmpty {
            this?.optJSONArray("runs").objects().joinToString("") { it.str("text") }
        }
    }

internal fun thumbnail(id: String) = "https://i.ytimg.com/vi/$id/hqdefault.jpg"

internal class InnerTube(val http: Transport) {
    suspend fun post(
        endpoint: String,
        body: JSONObject,
        client: Client = Client.Web,
        visitor: String? = null,
        fields: String? = null,
        live: LiveSelection? = null,
        language: String? = null,
    ): JSONObject {
        val locale = Locale.getDefault()
        val info =
            json(
                "clientName" to client.name,
                "clientVersion" to client.version,
                "userAgent" to client.userAgent,
                "hl" to (language ?: live?.language ?: locale.language).ifBlank { "en" },
                "gl" to (live?.country ?: locale.country).ifBlank { "DE" },
                "visitorData" to visitor,
            )
        info.put("utcOffsetMinutes", 0)
        body.put("context", json("client" to info))
        val request =
            Request.Builder()
                .url(
                    "$WEB_ORIGIN/youtubei/v1/$endpoint?prettyPrint=false"
                        .toHttpUrl()
                        .newBuilder()
                        .apply { if (fields != null) addQueryParameter("fields", fields) }
                        .build()
                )
                .header("User-Agent", client.userAgent)
                .header("Origin", WEB_ORIGIN)
                .header("Referer", "$WEB_ORIGIN/")
                .header("X-YouTube-Client-Name", client.id.toString())
                .header("X-YouTube-Client-Version", client.version)
                .apply { visitor?.let { header("X-Goog-Visitor-Id", it) } }
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
        val reply =
            if (fields == null) http.fetch(request)
            else http.fetch(request, limit = 384 * 1024, attempts = 1)
        return JSONObject(reply.text)
    }
}
