package de.ytab.youtube

import android.content.Context
import com.dokar.quickjs.quickJs
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okio.ByteString.Companion.decodeBase64
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Player, visitor, origin proof and SABR client must all belong to the same web session. */
internal class WebPlayer(context: Context, private val api: InnerTube) {
    private val proof = OriginProof(context, api.http)
    private val playerJs = PlayerJs(context)
    private val lock = Mutex()
    private var config: Config? = null

    private class Config(
        val client: Client,
        val visitor: String,
        val script: String,
        val timestamp: Long,
        val at: Long = System.nanoTime(),
    )

    suspend fun load(id: String, reload: String): Resolution = lock.withLock {
        coroutineScope {
            YoutubeHttp.lastWebStatus = "Challenge"
            val profile =
                config?.takeIf { System.nanoTime() - it.at < 900_000_000_000L }
                    ?: configure().also {
                        config = it
                        playerJs.prepared = null
                    }
            val token = proof.forVideo(id, profile.visitor)
            YoutubeHttp.lastWebStatus = "Player"
            val playback = if (reload.isNotEmpty()) reloadContext(reload) else JSONObject()
            playback.put(
                "contentPlaybackContext",
                json(
                    "html5Preference" to "HTML5_PREF_WANTS",
                    "signatureTimestamp" to profile.timestamp,
                ),
            )
            val cpn =
                Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(ByteArray(12).also(SecureRandom()::nextBytes))
            val body =
                json(
                    "videoId" to id,
                    "cpn" to cpn,
                    "playbackContext" to playback,
                    "serviceIntegrityDimensions" to json("poToken" to token),
                )
            val response = api.post("player", body, profile.client, profile.visitor)
            checkVideoAccess(response)
            val data =
                response.optJSONObject("streamingData")
                    ?: throw IOException("Web player unavailable")
            YoutubeHttp.lastWebStatus = "QuickJS"
            playerJs.resolve(data, profile.script, cpn)
            YoutubeHttp.lastWebStatus = "Resolved"
            PlayerResponse.parse(id, response, profile.client, token.decodeBase64()?.toByteArray())
        }
    }

    private suspend fun configure(): Config {
        suspend fun get(url: String): String =
            api.http.fetch(Request.Builder().url(url).header("User-Agent", MOBILE_UA).build()).text
        val html = get("https://m.youtube.com/")
        fun setting(name: String): String {
            val start = html.indexOf("\"$name\":")
            if (start < 0) throw IOException("Missing player setting $name")
            val value = start + name.length + 3
            return JSONTokener(html.substring(value, minOf(html.length, value + 4096))).nextValue()
                as? String ?: throw IOException("Invalid player setting $name")
        }
        val path = setting("PLAYER_JS_URL")
        if (!path.matches(Regex("/s/player/[a-zA-Z0-9._/-]+/base\\.js")) || ".." in path)
            throw IOException("Invalid YouTube player script URL")
        val script = get("$WEB_ORIGIN$path")
        val timestamp =
            Regex("""signatureTimestamp\s*:\s*(\d+)""")
                .find(script)
                ?.groupValues
                ?.get(1)
                ?.toLongOrNull() ?: throw IOException("Player timestamp unavailable")
        return Config(
            Client(2, "MWEB", setting("INNERTUBE_CLIENT_VERSION"), MOBILE_UA),
            setting("VISITOR_DATA"),
            script,
            timestamp,
        )
    }
}

/**
 * Local, pinned yt-dlp EJS library. The QuickJS instance is isolated, has no host bindings or
 * module loader, and is destroyed after the batch. Keep only the latest prepared player in RAM.
 */
private class PlayerJs(context: Context) {
    private val libraries by lazy {
        fun asset(name: String) =
            context.assets.open("ejs/$name.min.js").bufferedReader().use { it.readText() }
        """
            ${asset("lib")}
            function require(name) { return (lib.lib || lib)[name]; }
            function structuredClone(value) { return JSON.parse(JSON.stringify(value)); }
            ${asset("core")}
        """
            .trimIndent()
    }
    var prepared: String? = null

    private class Target(
        val parent: JSONObject,
        val field: String,
        val url: HttpUrl,
        val cipher: HttpUrl?,
    ) {
        val n = url.queryParameter("n")
        val signature = cipher?.queryParameter("s")
    }

    suspend fun resolve(data: JSONObject, script: String, cpn: String) {
        val targets = buildList {
            fun register(parent: JSONObject, field: String) {
                val cipher =
                    parent
                        .str("signatureCipher")
                        .ifBlank { parent.str("cipher") }
                        .takeIf { it.isNotBlank() }
                        ?.let { "$WEB_ORIGIN/?$it".toHttpUrlOrNull() }
                val raw = parent.str(field).ifBlank { cipher?.queryParameter("url").orEmpty() }
                val url = safeUrl(raw)?.toHttpUrlOrNull() ?: return
                add(Target(parent, field, url, cipher))
            }
            register(data, "serverAbrStreamingUrl")
            for (list in listOf("formats", "adaptiveFormats")) for (format in
                data.optJSONArray(list).objects()) register(format, "url")
        }
        val requests = JSONArray()
        val types = mutableListOf<String>()
        fun addBatch(type: String, values: List<String>) {
            if (values.isEmpty()) return
            types.add(type)
            requests.put(json("type" to type, "challenges" to JSONArray(values.distinct())))
        }
        addBatch("n", targets.mapNotNull { it.n })
        addBatch("sig", targets.mapNotNull { it.signature })
        val answers =
            if (types.isEmpty()) emptyMap()
            else
                withContext(Dispatchers.Default) {
                    val input = json("requests" to requests)
                    if (prepared == null) {
                        input
                            .put("type", "player")
                            .put("player", script)
                            .put("output_preprocessed", true)
                    } else input.put("type", "preprocessed").put("preprocessed_player", prepared)
                    val result = quickJs {
                        memoryLimit = 224L * 1024 * 1024
                        evaluationTimeoutMillis = 15_000
                        evaluate<String>(
                            "$libraries\nJSON.stringify(jsc.default($input))",
                            asModule = false,
                        )
                    }
                    val output = JSONObject(result)
                    if (output.has("preprocessed_player"))
                        prepared = output.getString("preprocessed_player")
                    val responses = output.getJSONArray("responses")
                    types.withIndex().associate { (index, key) ->
                        key to responses.getJSONObject(index).optJSONObject("data")
                    }
                }
        for (target in targets) {
            val url = target.url.newBuilder()
            if (target.n != null) {
                val value = answers["n"].str(target.n)
                if (value.isBlank()) throw IOException("Player did not resolve media URL")
                url.setQueryParameter("n", value)
            }
            if (target.signature != null) {
                val value = answers["sig"].str(target.signature)
                if (value.isBlank()) continue
                url.setQueryParameter(target.cipher?.queryParameter("sp") ?: "signature", value)
            }
            url.setQueryParameter("cpn", cpn)
            target.parent.put(target.field, url.build().toString())
        }
    }
}
