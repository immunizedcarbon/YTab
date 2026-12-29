package de.ytab.youtube

import de.ytab.core.Video
import java.time.Instant
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class BroadcastsTest {
    private val id = "UC" + "A".repeat(22)
    private val early = Instant.parse("2026-12-24T11:25:00Z").toEpochMilli()

    @Test
    fun aChannelLinkAndAudienceCanAppearOutsideTheirUsualRows() {
        val owner = id
        val row = JSONObject(
            """{"contentType":"LOCKUP_CONTENT_TYPE_VIDEO","contentId":"abcdefghijk",
             "metadata":{"lockupMetadataViewModel":{"title":{"content":"Title"},
              "metadata":{"contentMetadataViewModel":{"metadataRows":[
                {"metadataParts":[{"text":{"content":"42 Aufrufe"}},{"text":{"content":"vor 2 Stunden"}}]},
                {"metadataParts":[{"text":{"content":"Chapter","commandRuns":[{"onTap":{}}]}}]},
                {"metadataParts":[{"text":{"content":"Channel 4","commandRuns":[
                    {"onTap":{"innertubeCommand":{"browseEndpoint":{"browseId":"$owner"}}}}
                ]}}]}
              ]}}}}}"""
        )
        val (video, stats) = requireNotNull(lockup(row, null))
        assertEquals(owner, video.channelId)
        assertEquals("Channel 4", video.channel)
        assertEquals(VideoStats("42 Aufrufe", "vor 2 Stunden"), stats)
        val rows = row.path("metadata", "lockupMetadataViewModel", "metadata",
            "contentMetadataViewModel")!!.getJSONArray("metadataRows")
        rows.remove(0)
        val withoutStats = requireNotNull(lockup(row, null))
        assertEquals("Channel 4", withoutStats.first.channel)
        assertTrue(withoutStats.second.views.isEmpty())

        rows.remove(1)
        rows.getJSONObject(0).getJSONArray("metadataParts").getJSONObject(0)
            .getJSONObject("text").put("content", "The View")
        rows.put(JSONObject("""{"metadataParts":[{"text":{"content":"27 visualizzazioni"}}]}"""))
        val (unlinked, counts) = requireNotNull(lockup(row, null))
        assertEquals("The View", unlinked.channel)
        assertEquals("27 visualizzazioni", counts.views)
    }

    @Test
    fun scheduleUsesExplicitEpochOrAnUnambiguousDate() {
        val page =
            videos(
                JSONObject(
                    """{"contents":{
            "videoRenderer":{"videoId":"aaaaaaaaaaa","title":{"simpleText":"Soon"},
                "upcomingEventData":{"startTime":"${early / 1000}"},
                "viewCountText":{"simpleText":"15 waiting","isLive":true}},
            "lockupViewModel":{"contentId":"bbbbbbbbbbb","contentType":"LOCKUP_CONTENT_TYPE_VIDEO",
                "metadata":{"lockupMetadataViewModel":{"title":{"content":"Next"},
                  "metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[
                    {"text":{"content":"7 waiting"}},{"text":{"content":"Scheduled for 24/12/2026, 11:25"}}
                  ]}]}}}}}
        }}"""
                ),
                "browse",
            )
        assertEquals(2, page.videos.size)
        assertTrue(page.stats.values.all { it.scheduledMs == early && !it.live })
        assertEquals("7 waiting", page.stats.getValue("bbbbbbbbbbb").views)
        assertEquals(early, scheduledStart("Premiere am 24.12.2026, 11:25 Uhr"))
        assertNull(scheduledStart("Premieres 30/02/2026, 11:25"))
        assertNull(scheduledStart("Streamed 4 days ago"))
    }

    @Test
    fun yearFirstScheduleRequiresAnAnnouncementAndAValidUtcTime() {
        assertEquals(early, scheduledStart("Scheduled for 2026-12-24, 11:25"))
        assertEquals(
            Instant.parse("2026-12-24T09:05:00Z").toEpochMilli(),
            scheduledStart("Premieres 2026-12-24 9:05"),
        )
        assertNull(scheduledStart("2026-12-24 9:05"))
        assertNull(scheduledStart("Scheduled for 2026-02-30 9:05"))
        assertNull(scheduledStart("Scheduled for 2026-12-24 24:00"))
        assertNull(scheduledStart("Scheduled for 2026-12-24 9:05 PST"))
    }

    @Test
    fun longVideoDurationsAllowGroupingOnlyInTheLeadingField() {
        val badge = json()
        val metadata = json("title" to json("content" to "Example"))
        val overlay =
            json(
                "thumbnailBottomOverlayViewModel" to
                    json("badges" to JSONArray().put(json("thumbnailBadgeViewModel" to badge)))
            )
        val item =
            json(
                "contentId" to "abcdefghijk",
                "contentType" to "LOCKUP_CONTENT_TYPE_VIDEO",
                "metadata" to json("lockupMetadataViewModel" to metadata),
                "contentImage" to
                    json("thumbnailViewModel" to json("overlays" to JSONArray().put(overlay))),
            )
        fun duration(label: String): Long {
            badge.put("text", label)
            return requireNotNull(lockup(item, null)).first.durationMs
        }

        assertEquals(4_445_767_000L, duration("1,234:56:07"))
        assertEquals(4_445_767_000L, duration("1234:56:07"))
        assertEquals(67_000L, duration("1:07"))
        for (invalid in listOf("1,23:56:07", "1:2,345:07", "1:60:07", "1:23:60", "LIVE"))
            assertEquals(0L, duration(invalid), invalid)
    }

    @Test
    fun oneRowPerIdLiveBeforeEarliestEventThenLatestUpload() {
        val (a, b, c, d, e) =
            ('a'..'e').map { Video(it.toString().repeat(11), "Test", channelId = id) }
        val rss = VideoPage(listOf(a.copy(publishedMs = 100), b, c.copy(publishedMs = 200)))
        val events =
            VideoPage(
                listOf(d, e, b),
                stats =
                    mapOf(
                        d.id to VideoStats("", "", scheduledMs = early + 60000),
                        b.id to VideoStats("7 watching", "", live = true),
                        e.id to VideoStats("", "", scheduledMs = early),
                    ),
            )
        val merged = feedPage(listOf(rss.withBroadcasts(events)))
        assertEquals(listOf(b, e, d, c, a).map { it.id }, merged.videos.map { it.id })
        assertEquals(
            listOf(c.id, a.id),
            merged.withBroadcasts(VideoPage(emptyList())).videos.map { it.id },
        )
    }

    @Test
    fun optionalScheduleMayFailWithoutLosingUploadsAndDisabledMeansNoExtraCall() = runBlocking {
        var requests = 0
        val feed =
            Feed(
                request = {
                    Reply(
                        200,
                        Headers.Builder().build(),
                        """<feed xmlns:yt="urn:youtube"><entry>
                <yt:videoId>abcdefghijk</yt:videoId><title>Clip</title>
                <published>2026-12-20T10:00:00Z</published></entry></feed>""",
                    )
                },
                fallback = { error("Unexpected fallback") },
                broadcasts = {
                    requests++
                    throw java.io.IOException()
                },
            )
        val scheduled = Video("qwertyuiopa", "Scheduled", channelId = id)
        val snapshot =
            VideoPage(
                listOf(scheduled),
                stats = mapOf(scheduled.id to VideoStats("", "", scheduledMs = 123L)),
            )
        val cold = feed.updates(listOf(id), previous = snapshot).last()
        assertEquals(scheduled, cold.page.videos.first())
        requests = 0
        val result = feed.updates(listOf(id), includeEvents = false).last()
        assertEquals(0, requests)
        assertEquals("abcdefghijk", result.page.videos.single().id)
        val refreshed = feed.updates(listOf(id), force = true).last()
        assertEquals(1, requests)
        assertEquals(0, refreshed.failed)
        assertEquals(cold.page, refreshed.page)
    }

    @Test
    fun failedChannelKeepsItsSnapshotAndNeverRestoresAnUnsubscribedChannel() = runBlocking {
        val snapshot =
            VideoPage(
                listOf(
                    Video("abcdefghijk", "Valid", channelId = id),
                    Video("zyxwvutsrqp", "Removed", channelId = "UC" + "B".repeat(22)),
                )
            )
        val feed =
            Feed(request = { throw HttpFailure(403) }, fallback = { error("Unexpected fallback") })
        val result =
            feed
                .updates(
                    listOf(id),
                    force = true,
                    allSubscriptions = setOf(id),
                    previous = snapshot,
                )
                .last()
        assertEquals(1, result.failed)
        assertEquals(listOf(snapshot.videos.first()), result.page.videos)
    }
}
