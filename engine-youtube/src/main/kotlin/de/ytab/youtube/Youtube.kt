package de.ytab.youtube

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

class Youtube(context: Context, private val client: OkHttpClient = YoutubeHttp.client) {
    private val api = InnerTube(Transport(client))
    private val catalog = Catalog(api)
    private val subscriptions =
        Feed(
            request = { api.http.fetch(it, limit = 1024 * 1024, attempts = 1) },
            fallback = { catalog.channel(it) },
            broadcasts = catalog::broadcasts,
        )
    private val resolver = StreamResolver(context.applicationContext, api)

    // The local HLS relay validates every redirect before opening its next connection.
    val relayClient: OkHttpClient by lazy {
        client.newBuilder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val request = chain.request().newBuilder().header("User-Agent", Client.Ios.userAgent)
                chain.proceed(request.build())
            }
            .build()
    }

    suspend fun livePage(selection: LiveSelection): VideoPage =
        withContext(Dispatchers.IO) {
            nextLiveBatch(catalog.livePage(selection), emptySet(), null, catalog::more)
        }

    suspend fun avatar(id: String): String = withContext(Dispatchers.IO) { catalog.avatar(id) }

    suspend fun videoFacts(id: String): VideoFacts =
        withContext(Dispatchers.IO) { api.videoFacts(id) }

    suspend fun details(id: String): VideoDetails =
        withContext(Dispatchers.IO) { catalog.details(id) }

    suspend fun replies(parentId: String, token: String): CommentPage =
        withContext(Dispatchers.IO) { catalog.replies(parentId, token) }

    suspend fun comments(token: String): CommentPage =
        withContext(Dispatchers.IO) { catalog.comments(token) }

    suspend fun channelInfo(
        id: String,
        tab: ChannelTab = ChannelTab.VIDEOS,
        source: ChannelInfo? = null,
    ): ChannelInfo = withContext(Dispatchers.IO) { catalog.channelInfo(id, tab, source) }

    suspend fun about(channel: ChannelInfo): ChannelAbout =
        withContext(Dispatchers.IO) { catalog.about(channel) }

    suspend fun suggestions(query: String): List<String> =
        withContext(Dispatchers.IO) { api.http.suggestions(query) }

    suspend fun search(
        query: String,
        duration: SearchDuration = SearchDuration.ANY,
    ): VideoPage = withContext(Dispatchers.IO) { catalog.search(query, duration) }

    suspend fun playlist(id: String): VideoPage =
        withContext(Dispatchers.IO) { catalog.playlist(id) }

    suspend fun more(token: PageToken, seen: Set<String> = emptySet()): VideoPage =
        withContext(Dispatchers.IO) {
            val first = catalog.more(token)
            if (token.live == null) first
            else nextLiveBatch(first, seen, token.value, catalog::more)
        }

    suspend fun remainingPlaylist(token: PageToken): VideoPage =
        withContext(Dispatchers.IO) {
            collectPlaylist(token, catalog::more)
        }

    fun playlistPages(token: PageToken) = PlaylistPages(token) { more(it) }

    /** Explicit availability check. Avoid playing media or trusting cached player responses. */
    suspend fun available(id: String): Boolean? =
        withContext(Dispatchers.IO) {
            require(YoutubeLinks.videoPattern.matches(id))
            val response =
                api.post(
                    "player",
                    json("videoId" to id),
                    Client.Android,
                    fields = "playabilityStatus,videoDetails(videoId,isUpcoming)",
                    language = "en",
                )
            try {
                checkVideoAccess(response)
            } catch (_: VideoUnavailableException) {
                return@withContext false
            }
            when {
                response.path("playabilityStatus").str("status") == "OK" &&
                    response.path("videoDetails").str("videoId") == id -> true
                else -> null
            }
        }

    fun feedUpdates(
        channelIds: List<String>,
        force: Boolean = false,
        allSubscriptions: Set<String>? = null,
        previous: VideoPage? = null,
        includeEvents: Boolean = true,
    ): Flow<FeedUpdate> =
        subscriptions
            .updates(channelIds, force, allSubscriptions, previous, includeEvents)
            .flowOn(Dispatchers.IO)

    suspend fun resolve(id: String): Streams = withContext(Dispatchers.IO) { resolver.resolve(id) }

    @UnstableApi
    fun dataSourceFactory(): DataSource.Factory = DataSource.Factory {
        YoutubeSource(client, resolver)
    }
}
