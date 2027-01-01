package de.ytab.youtube

import android.content.Context
import de.ytab.youtube.sabr.Session
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class StreamResolver(context: Context, private val api: InnerTube) {
    private val web = WebPlayer(context, api)
    private val sessions = ResolutionCache()
    private val refreshLock = Mutex()

    suspend fun resolve(id: String): Streams {
        require(YoutubeLinks.videoPattern.matches(id))
        return sessions.resolve(id) {
            try {
                player(id, Client.Android)
            } catch (e: CancellationException) {
                throw e
            } catch (e: VideoRestriction) {
                throw e
            } catch (e: RateLimitedException) {
                throw e
            } catch (_: Exception) {
                player(id, Client.Ios)
            }
        }
    }

    suspend fun session(id: String): Session {
        sessions.current(id)?.let {
            return it
        }
        withContext(Dispatchers.IO) { resolve(id) }
        return sessions.current(id) ?: throw IOException("Missing SABR session")
    }

    suspend fun refresh(old: Session, token: String): Session = refreshLock.withLock {
        val current = sessions.current(old.videoId)
        if (current != null && current !== old) return@withLock current
        val updated =
            withContext(Dispatchers.IO) {
                if (old.client.id == 2 || token.isEmpty()) web.load(old.videoId, token)
                else player(old.videoId, old.client, token)
            }
        sessions.remember(updated).session ?: throw IOException("SABR session unavailable")
    }

    private suspend fun player(id: String, client: Client, reload: String = ""): Resolution {
        val body = json("videoId" to id)
        if (reload.isNotEmpty()) body.put("playbackContext", reloadContext(reload))
        val response = api.post("player", body, client)
        checkVideoAccess(response, lastSource = client == Client.Ios)
        val data = response.path("streamingData")
        if (
            client == Client.Android &&
                data.str("serverAbrStreamingUrl").isEmpty() &&
                data.str("hlsManifestUrl").isEmpty() &&
                data.str("dashManifestUrl").isEmpty()
        ) {
            throw IOException("No Android streams")
        }
        return PlayerResponse.parse(id, response, client)
    }
}

internal fun reloadContext(token: String): JSONObject =
    json("reloadPlaybackContext" to json("reloadPlaybackParams" to json("token" to token)))

/**
 * A player refresh can replace the entire representation ladder. Keep it together with its session,
 * so re-resolving after a format change cannot select the obsolete track again.
 */
internal class ResolutionCache(private val clock: () -> Long = System::nanoTime) {
    private class Entry(val resolution: Resolution, val created: Long)

    private val entries = LinkedHashMap<String, Entry>(12, 0.75f, true)

    private val pending = mutableMapOf<String, CompletableDeferred<Streams>>()

    // A transfer, the player and a prefetch can ask for the same video at the same time.
    // Share only the in-flight response. Refresh tokens and subsequent lookups stay independent.
    suspend fun resolve(id: String, load: suspend () -> Resolution): Streams {
        while (true) {
            currentCoroutineContext().ensureActive()
            var owner = false
            val request =
                synchronized(this) {
                    web(id)?.let {
                        return it.streams
                    }
                    pending.getOrPut(id) {
                        owner = true
                        CompletableDeferred()
                    }
                }
            if (owner) {
                val result = runCatching { remember(load()).streams }
                synchronized(this) { pending.remove(id) }
                request.completeWith(result)
                return result.getOrThrow()
            }
            try {
                return request.await()
            } catch (_: CancellationException) {
                // A cancelled prefetch must not cancel an independent playback request.
                currentCoroutineContext().ensureActive()
            }
        }
    }

    @Synchronized fun current(id: String): Session? = entries[id]?.resolution?.session

    @Synchronized
    fun web(id: String): Resolution? {
        val entry = entries[id] ?: return null
        val session = entry.resolution.session ?: return null
        return entry.resolution.takeIf {
            session.client.id == 2 &&
                session.token != null &&
                clock() - entry.created < 600_000_000_000L
        }
    }

    @Synchronized
    fun remember(data: Resolution): Resolution {
        val session = data.session ?: return data
        // A slower, concurrent Android lookup must not overwrite an already refreshed web session.
        if (session.client.id != 2)
            web(session.videoId)?.let {
                return it
            }
        entries[session.videoId] = Entry(data, clock())
        if (entries.size > 12) entries.remove(entries.keys.first())
        return data
    }
}

/** Re-resolve the track list instead of retrying an obsolete Media3 resource. */
class FormatChangedException : IOException("YouTube rendition changed")

/** The reader has exhausted its seek budget for this stream. */
class SabrStalledException : IOException("SABR stalled")
