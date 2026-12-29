package de.ytab.youtube

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Headers
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class FeedTest {
    private val first = "UC" + "A".repeat(22)
    private val second = "UC" + "B".repeat(22)
    private val headers = Headers.Builder().add("ETag", "feed-v1").build()

    @Test
    fun liveContinuationOnlySkipsEmptyOrRepeatedItemsAndStopsOnCycles() = runBlocking {
        val locale = LiveSelection("fr", "FR")
        fun page(next: String, vararg ids: String) =
            VideoPage(
                ids.map { de.ytab.core.Video(it, "Live") },
                PageToken("browse", next, null, locale),
            )
        var count = 0
        val new =
            nextLiveBatch(page("one"), setOf("seen"), null) {
                count++
                assertEquals(locale, it.live)
                if (it.value == "one") page("two", "seen") else page("two", "new")
            }
        assertEquals(2, count)
        assertEquals("new", new.videos.single().id)
        assertNull(new.next)
        assertNull(nextLiveBatch(page("one"), emptySet(), "one") { error("Repeated token") }.next)
    }

    @Test
    fun liveCountsAreIndependentOfDisplayLanguage() {
        assertEquals(2700L, audienceCount("2,7 тис. глядачів"))
        assertEquals(9100L, audienceCount("9,1 mil usuarios"))
        assertEquals(14000L, audienceCount("14\u00a0k spectateurs"))
        assertEquals(2100000L, audienceCount("2.1M watching"))
        assertEquals(1745L, audienceCount("1.745 Zuschauer"))
        assertNull(audienceCount("Live"))
    }

    private fun rss(id: String, date: String = "2026-01-02") =
        Reply(
            200,
            headers,
            """<feed xmlns:yt="urn:youtube"><entry><yt:videoId>$id</yt:videoId>
        <title>Clip</title><published>${date}T10:00:00Z</published></entry></feed>""",
        )

    @Test
    fun onlyVerifiedProfileNamesReplaceLocalizedChannelTitles() {
        val response =
            json(
                "metadata" to
                    json(
                        "channelMetadataRenderer" to
                            json("externalId" to first, "title" to "Artist")
                    ),
                "microformat" to
                    json(
                        "microformatDataRenderer" to
                            json(
                                "channelProfileMicroformatDetails" to
                                    json(
                                        "profilePage" to
                                            json("mainEntity" to json("name" to " Митець "))
                                    )
                            )
                    ),
            )
        assertEquals("Митець", channelInfo(first, response).name)
        assertEquals("Митець", channelInfo(first, response).page.originalChannelName)
        assertNull(channelInfo(second, response).page.originalChannelName)
        response.remove("microformat")
        val translated = channelInfo(first, response)
        assertEquals("Artist", translated.name)
        assertNull(translated.page.originalChannelName)
        assertEquals(
            first,
            YoutubeLinks.parse(requireNotNull(YoutubeLinks.channelUrl(first)))?.channelId,
        )
        assertNull(YoutubeLinks.channelUrl("$first?redirect=1"))
    }

    @Test
    fun feedPublishesOwnerNamesTogetherAndReusesVerifiedNamesOn304() = runBlocking {
        val base = rss("abcdefghijk")
        var count = 0
        val feed =
            Feed(
                request = {
                    if (++count == 1)
                        base.copy(
                            text =
                                base.text.replace(
                                    "<entry>",
                                    "<yt:channelId>${first.drop(2)}</yt:channelId><title>Канал</title><entry><author><name>Guest</name></author>",
                                )
                        )
                    else Reply(304, headers, "")
                },
                fallback = { error("Unexpected fallback") },
            )
        val updates = feed.updates(listOf(first)).toList()
        assertTrue(updates.dropLast(1).all { it.channelNames.isEmpty() })
        assertEquals(mapOf(first to "Канал"), updates.last().channelNames)
        assertEquals(
            updates.last().channelNames,
            feed.updates(listOf(first), force = true).last().channelNames,
        )
        assertEquals(2, count)
        val other =
            Feed(
                    request = {
                        base.copy(
                            text =
                                base.text.replace(
                                    "<entry>",
                                    "<yt:channelId>$second</yt:channelId><title>Wrong</title><entry>",
                                )
                        )
                    },
                    fallback = { VideoPage(emptyList()) },
                )
                .updates(listOf(first))
                .last()
        assertTrue(other.channelNames.isEmpty())
        assertEquals(1, other.failed)
    }

    @Test
    fun rssRevalidationRestoresTheUploadWhenItsBroadcastEnds() = runBlocking {
        var requests = 0
        val id = "abcdefghijk"
        val feed =
            Feed(
                request = {
                    if (++requests == 1) rss(id)
                    else {
                        assertEquals("feed-v1", it.header("If-None-Match"))
                        Reply(304, headers, "")
                    }
                },
                fallback = { error("Unexpected fallback") },
                broadcasts = {
                    if (requests == 1)
                        VideoPage(
                            listOf(de.ytab.core.Video(id, "Live", channelId = first)),
                            stats = mapOf(id to VideoStats("", "", live = true)),
                        )
                    else VideoPage(emptyList())
                },
            )
        val channels = listOf(first)
        assertEquals("Live", feed.updates(channels).last().page.videos.single().title)
        assertEquals(
            "Clip",
            feed.updates(channels, includeEvents = false).single().page.videos.single().title,
        )
        assertEquals("Clip", feed.updates(channels, force = true).last().page.videos.single().title)
        assertEquals(2, requests)
    }

    @Test
    fun progressDoesNotRebuildTheWholeGrid() = runBlocking {
        var time = 0L
        val ids = listOf("A", "B", "C", "D").map { "UC" + it.repeat(22) }
        val feed =
            Feed(
                request = { request ->
                    val id = requireNotNull(request.url.queryParameter("channel_id"))
                    rss(id.takeLast(11))
                },
                fallback = { error("Unexpected fallback") },
                clock = { time.also { time += 450_000_000L } },
            )
        val updates = feed.updates(ids).toList()
        assertEquals(listOf(0, 1, 2, 3, 4), updates.map { it.checked })
        assertSame(updates[1].page, updates[3].page)
        assertEquals(4, updates.last().page.videos.size)
    }

    @Test
    fun firstChannelIsVisibleWhileTheNextOneLoadsAndNewSubscriptionsBypassTtl() = runBlocking {
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val feed =
            Feed(
                request = {
                    calls++
                    if (it.url.queryParameter("channel_id") == first) rss("abcdefghijk")
                    else {
                        release.await()
                        rss("zyxwvutsrqp", "2026-01-03")
                    }
                },
                fallback = { error("Unexpected fallback") },
            )
        val updates =
            withTimeout(2000) {
                feed
                    .updates(listOf(first, first, second, "invalid"))
                    .onEach {
                        if (!it.done && it.page.videos.singleOrNull()?.channelId == first)
                            release.complete(Unit)
                    }
                    .toList()
            }
        assertEquals(listOf(0, 1, 2), updates.map { it.checked })
        assertEquals(listOf(second, first), updates.last().page.videos.map { it.channelId })
        assertEquals(first, feed.updates(listOf(first)).single().page.videos.single().channelId)
        val group = feed.updates(listOf(second), allSubscriptions = setOf(first, second)).single()
        assertEquals(second, group.page.videos.single().channelId)
        val removed = feed.updates(listOf(first, second), allSubscriptions = setOf(first)).single()
        assertEquals(first, removed.page.videos.single().channelId)
        assertEquals(2, calls)
        val changed = feed.updates(listOf(second, first)).toList()
        assertEquals(first, changed.first().page.videos.single().channelId)
        assertEquals(2, changed.last().page.videos.size)
        assertEquals(3, calls)
    }

    @Test
    fun manualRefreshRevalidatesFreshResultsAndKeepsLastGoodPageOnError() = runBlocking {
        var time = 0L
        var calls = 0
        val feed =
            Feed(
                request = {
                    when (++calls) {
                        1 -> rss("abcdefghijk")
                        2 -> {
                            assertEquals("feed-v1", it.header("If-None-Match"))
                            assertTrue(it.cacheControl.noCache)
                            rss("zyxwvutsrqp")
                        }
                        3 -> throw HttpFailure(403)
                        else -> throw HttpFailure(500)
                    }
                },
                fallback = { VideoPage(emptyList()) },
                clock = { time },
            )
        val ids = listOf(first)
        assertTrue(feed.updates(ids).last().done)
        val swipe = feed.updates(ids, force = true).toList()
        assertEquals("abcdefghijk", swipe.first().page.videos.single().id)
        assertEquals("zyxwvutsrqp", swipe.last().page.videos.single().id)
        assertTrue(feed.updates(ids, force = true).single().done)
        assertEquals(2, calls)
        time += 11_000_000_000L
        repeat(2) {
            val failed = feed.updates(ids, force = true).last()
            assertEquals(1, failed.failed)
            assertEquals(swipe.last().page, failed.page)
        }
        assertEquals(4, calls)
    }

    @Test
    fun repeatedSwipeUsesCompletionTimeWithoutExtendingOtherChannels() = runBlocking {
        var time = 0L
        val requests = mutableListOf<String>()
        val feed =
            Feed(
                request = { request ->
                    val channel = requireNotNull(request.url.queryParameter("channel_id"))
                    requests.add(channel)
                    if (requests.size == 2) time += 24_000_000_000L
                    rss(if (channel == first) "abcdefghijk" else "zyxwvutsrqp")
                },
                fallback = { error("Unexpected fallback") },
                clock = { time },
            )
        val ids = listOf(first, second)
        assertEquals(ids.toSet(), feed.updates(ids, force = true).last().refreshed)
        time += 7_000_000_000L
        assertEquals(ids.toSet(), feed.updates(ids, force = true).single().refreshed)
        assertEquals(2, requests.size)
        time += 3_000_000_000L
        assertEquals(setOf(first), feed.updates(listOf(first), force = true).last().refreshed)
        assertEquals(ids.toSet(), feed.updates(ids, force = true).last().refreshed)
        assertEquals(listOf(first, second), requests.drop(2))
    }

    @Test
    fun staleVideosDoNotCountAsRefreshedSubscriptions() = runBlocking {
        var failSecond = false
        val feed =
            Feed(
                request = {
                    if (it.url.queryParameter("channel_id") == first) rss("abcdefghijk")
                    else if (failSecond) throw HttpFailure(403) else rss("zyxwvutsrqp")
                },
                fallback = { error("Unexpected fallback") },
            )
        val ids = listOf(first, second)
        assertEquals(ids.toSet(), feed.updates(ids).last().refreshed)
        assertEquals(ids.toSet(), feed.updates(ids).single().refreshed)
        failSecond = true
        val partial = feed.updates(ids, force = true).last()
        assertEquals(2, partial.page.videos.size)
        assertEquals(1, partial.failed)
        assertEquals(setOf(first), partial.refreshed)
        failSecond = false
        assertEquals(ids.toSet(), feed.updates(ids, force = true).last().refreshed)
    }

    @Test
    fun scheduleRateLimitPreservesVerifiedUploadsAndOnlyRetriesEventsOnNextSwipe() = runBlocking {
        var uploads = 0
        var schedules = 0
        val clip = "abcdefghijk"
        val event = de.ytab.core.Video("zyxwvutsrqp", "Event", channelId = first)
        val previous =
            VideoPage(
                listOf(event),
                stats = mapOf(event.id to VideoStats("", "", scheduledMs = 123L)),
            )
        val feed =
            Feed(
                request = {
                    uploads++
                    val reply = rss(clip)
                    reply.copy(
                        text =
                            reply.text.replace(
                                "<entry>",
                                "<yt:channelId>$first</yt:channelId><title>Channel</title><entry>",
                            )
                    )
                },
                fallback = { error("Unexpected fallback") },
                clock = { 0L },
                broadcasts = {
                    if (++schedules == 1) throw RateLimitedException()
                    VideoPage(emptyList())
                },
            )
        val ids = listOf(first)
        val limited = feed.updates(ids, force = true, previous = previous).last()
        assertTrue(limited.done && limited.rateLimited)
        assertEquals(1, limited.checked)
        assertEquals(0, limited.failed)
        assertEquals(setOf(first), limited.refreshed)
        assertEquals(mapOf(first to "Channel"), limited.channelNames)
        assertEquals(listOf(event.id, clip), limited.page.videos.map { it.id })
        assertEquals(1, schedules)

        val next = feed.updates(ids, force = true).last()
        assertFalse(next.rateLimited)
        assertEquals(clip, next.page.videos.single().id)
        assertEquals(2, schedules)
        assertEquals(1, uploads)
    }

    @Test
    fun dnsFailureDuringChannelFallbackStopsTheRound() = runBlocking {
        var started = 0
        var fallbacks = 0
        val feed =
            Feed(
                request = {
                    if (++started == 1) throw HttpFailure(503)
                    awaitCancellation()
                },
                fallback = {
                    fallbacks++
                    throw java.net.UnknownHostException()
                },
            )
        val ids = List(8) { "UC" + it.toString().padStart(22, '0') }
        val result = withTimeout(2000) { feed.updates(ids).last() }
        assertTrue(result.done && !result.rateLimited)
        assertTrue(started in 1..4)
        assertEquals(1, fallbacks)
        assertEquals(ids.size, result.failed)
        assertTrue(result.refreshed.isEmpty())
    }

    @Test
    fun lostRouteDuringScheduleStopsTheRoundButKeepsCheckedUploads() = runBlocking {
        var started = 0
        var schedules = 0
        val feed =
            Feed(
                request = {
                    started++
                    if (it.url.queryParameter("channel_id") == first) rss("abcdefghijk")
                    else awaitCancellation()
                },
                fallback = { error("Unexpected fallback") },
                broadcasts = {
                    if (++schedules == 1) throw java.net.NoRouteToHostException()
                    VideoPage(emptyList())
                },
                clock = { 0L },
            )
        val result = withTimeout(2000) { feed.updates(listOf(first, second), force = true).last() }
        assertTrue(result.done && !result.rateLimited)
        assertEquals(2, result.checked)
        assertEquals(1, result.failed)
        assertEquals(setOf(first), result.refreshed)
        assertEquals("abcdefghijk", result.page.videos.single().id)
        val requests = started
        withTimeout(2000) { feed.updates(listOf(first), force = true).last() }
        assertEquals(requests, started)
        assertEquals(2, schedules)
    }

    @Test
    fun rateLimitCancelsTheRoundWithoutBurstOrFallback() = runBlocking {
        var started = 0
        val feed =
            Feed(
                request = {
                    if (++started == 1) throw RateLimitedException()
                    awaitCancellation()
                },
                fallback = { error("Unexpected fallback") },
            )
        val ids = List(80) { "UC" + it.toString().padStart(22, '0') }
        val result = withTimeout(2000) { feed.updates(ids).last() }
        assertTrue(result.done && result.rateLimited)
        assertTrue(started in 1..4)
        assertEquals(80, result.total)
    }

    @Test
    fun livePlayerUsesManifestsAndDistinguishesACompletedRecording() {
        val metadata =
            JSONObject(
                """{"videoDetails":{"videoId":"abcdefghijk","title":"Broadcast","lengthSeconds":"120",
                "isLive":true,"isLiveContent":true},
              "streamingData":{
                "hlsManifestUrl":"https://manifest.googlevideo.com/live/index.m3u8",
                "dashManifestUrl":"https://manifest.googlevideo.com/live/index.mpd",
                "formats":[{"itag":18,"mimeType":"video/mp4","url":"https://test.googlevideo.com/media"}]
              }}"""
            )
        fun resolve() = PlayerResponse.parse("abcdefghijk", metadata, Client.Android)
        val live = resolve()
        assertTrue(live.streams.live)
        assertTrue(live.streams.muxed.isEmpty())
        assertNull(live.session)
        assertNotNull(live.streams.hls)
        assertNotNull(live.streams.dash)
        assertEquals(0L, live.streams.video.durationMs)
        metadata.getJSONObject("videoDetails").put("isLive", false)
        val replay = resolve().streams
        assertFalse(replay.live)
        assertEquals(120_000L, replay.video.durationMs)
        assertEquals(18, replay.muxed.single().itag)
    }

    @Test
    fun livePaginationKeepsItsRegionAndDoesNotLoseLiveRowsAfterAReplay() {
        val response =
            JSONObject(
                """{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[
                {"videoRenderer":{"videoId":"aaaaaaaaaaa","title":{"simpleText":"Replay"}}},
                {"videoRenderer":{"videoId":"aaaaaaaaaaa","title":{"simpleText":"Live"},
                    "badges":[{"metadataBadgeRenderer":{"style":"BADGE_STYLE_TYPE_LIVE_NOW"}}]}},
                {"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"more"}}}}
            ]}}]}"""
            )
        val selection = LiveSelection("es", "AR")
        val page = liveVideos(response, selection)
        assertEquals("Live", page.videos.single().title)
        assertEquals("more", page.next?.value)
        assertEquals(selection, page.next?.live)
    }

    @Test
    fun livePageSkipsReplaysAndUpcomingStreamsAndUsesOnlyTheGridContinuation() {
        val root =
            JSONObject(
                """{"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[
          {"tabRenderer":{"content":{"richGridRenderer":{"contents":[
            {"richSectionRenderer":{"content":{"richShelfRenderer":{"contents":[
              {"videoRenderer":{"videoId":"aaaaaaaaaaa","title":{"simpleText":"Live"},
                "thumbnailOverlays":[{"thumbnailOverlayTimeStatusRenderer":{"style":"LIVE"}}]}},
              {"videoRenderer":{"videoId":"bbbbbbbbbbb","title":{"simpleText":"Live replay"}}},
              {"videoRenderer":{"videoId":"ccccccccccc","title":{"simpleText":"Soon"},"upcomingEventData":{},
                "badges":[{"metadataBadgeRenderer":{"style":"BADGE_STYLE_TYPE_LIVE_NOW"}}]}},
              {"lockupViewModel":{"contentId":"ddddddddddd","contentType":"LOCKUP_CONTENT_TYPE_VIDEO",
                "metadata":{"lockupMetadataViewModel":{"title":{"content":"Broadcast"}}},
                "contentImage":{"thumbnailViewModel":{"overlays":[{"thumbnailBottomOverlayViewModel":{
                  "badges":[{"thumbnailBadgeViewModel":{"badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_LIVE"}}]
                }}]}}}},
              {"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"shelf"}}}}
            ]}}}},
            {"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"grid"}}}}
          ]}}}}
        ]}}}"""
            )
        val selection = LiveSelection("uk", "UA")
        val page = liveVideos(root, selection)
        assertEquals(listOf("aaaaaaaaaaa", "ddddddddddd"), page.videos.map { it.id })
        assertTrue(page.stats.values.all { it.live })
        assertEquals("grid", page.next?.value)
        assertTrue(page.next?.live == selection)
    }
}
