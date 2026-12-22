package de.ytab.youtube

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MediaInfoTest {
    @Test
    fun publicRequiresBothFlagsAndBadArtworkIsDiscarded() {
        val details =
            JSONObject(
                """{"isPrivate":false,"keywords":[" A ","a","Two words",null,3],
            "thumbnail":{"thumbnails":[{"url":"https://not-ytimg.example/image.jpg"}]}}"""
            )
        val facts = videoFacts(details, null)
        assertNull(facts.visibility)
        assertEquals(listOf("A", "Two words"), facts.keywords)
        assertTrue(facts.thumbnail.isEmpty())
        val metadata = json("category" to "Nonprofits & Activism", "isUnlisted" to false)
        val visible = videoFacts(details, metadata)
        assertEquals(Visibility.Public, visible.visibility)
        assertEquals("Nonprofits & Activism", visible.category)
        metadata.put("isUnlisted", true)
        assertEquals(Visibility.Unlisted, videoFacts(details, metadata).visibility)
        details.put("isPrivate", true)
        assertEquals(Visibility.Private, videoFacts(details, metadata).visibility)
    }

    @Test
    fun licenseCanFollowUnrelatedRowsAndIsNotInferredFromFreeText() {
        val section =
            JSONObject(
                """{"metadataRowContainer":{"metadataRowContainerRenderer":{"rows":[
            {"metadataRowRenderer":{"title":{"simpleText":"Track"},"contents":[{"simpleText":"Title"}]}},
            {"metadataRowRenderer":{"title":{"runs":[{"text":"Lizenz"}]},"contents":[{"runs":[{"text":"CC BY"}]}]}}
        ]}}}"""
            )
        assertEquals(VideoLicense.Declared("CC BY"), videoLicense(section))
        section.path("metadataRowContainer", "metadataRowContainerRenderer")?.remove("rows")
        assertEquals(VideoLicense.Default, videoLicense(section))
        assertNull(videoLicense(json("description" to "Creative Commons")))
    }

    @Test
    fun channelUsesServerTabParametersAndKeepsQuotedKeywords() {
        val response =
            JSONObject(
                """{"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[
          {"tabRenderer":{"selected":true,"endpoint":{"browseEndpoint":{"browseId":"owner","params":"updated"},
          "commandMetadata":{"webCommandMetadata":{"url":"/@owner/podcasts"}}},"content":{
              "lockupViewModel":{"contentId":"PLtest","contentType":"LOCKUP_CONTENT_TYPE_PODCAST",
              "metadata":{"lockupMetadataViewModel":{"title":{"content":"Podcast"}}}}}}},
          {"tabRenderer":{"endpoint":{"browseEndpoint":{"browseId":"other","params":"EgZ2aWRlb3PyBgQKAjoA"}}}}
        ]}}}"""
            )
        response.put(
            "metadata",
            json("channelMetadataRenderer" to json("keywords" to "Topic \"Two words\" Topic")),
        )
        val channel = channelInfo("owner", response, ChannelTab.PODCASTS)
        assertEquals(listOf("Topic", "Two words"), channel.keywords)
        assertEquals(mapOf(ChannelTab.PODCASTS to "updated"), channel.tabParams)
        assertEquals("PLtest", channel.page.playlists.single().id)
        assertTrue(channelInfo("owner", response, ChannelTab.VIDEOS).page.playlists.isEmpty())
    }

    @Test
    fun showsNeedAPlaylistDestination() {
        val endpoint = json("browseId" to "VLPLxyz")
        val row =
            json(
                "title" to json("simpleText" to "Series"),
                "navigationEndpoint" to json("browseEndpoint" to endpoint),
            )
        assertEquals("PLxyz", showRenderer(row)?.id)
        endpoint.put("browseId", "UCother")
        assertNull(showRenderer(row))
    }

    @Test
    fun aboutValidatesTheChannelAndRevealsTheActualLinkHost() {
        fun link(url: String): JSONObject {
            val command = json("urlEndpoint" to json("url" to url))
            val action = json("onTap" to json("innertubeCommand" to command))
            return json(
                "channelExternalLinkViewModel" to
                    json(
                        "title" to json("content" to "Shop"),
                        "link" to json("commandRuns" to JSONArray().put(action)),
                    )
            )
        }
        val safe = link("https://www.youtube.com/redirect?q=https%3A%2F%2Fexample.org%2Fitem")
        val links =
            JSONArray()
                .put(safe)
                .put(safe)
                .put(link("intent://open"))
                .put(link("https://user@example.com/"))
        val data =
            json(
                "channelId" to "owner",
                "links" to links,
                "joinedDateText" to json("content" to "Joined 2020"),
            )
        val item =
            json(
                "aboutChannelRenderer" to json("metadata" to json("aboutChannelViewModel" to data))
            )
        val action =
            json(
                "appendContinuationItemsAction" to
                    json("continuationItems" to JSONArray().put(item))
            )
        val response = json("onResponseReceivedEndpoints" to JSONArray().put(action))
        assertThrows(IOException::class.java) { channelAbout("other", response) }
        val about = channelAbout("owner", response)
        assertEquals("Joined 2020", about.joined)
        assertEquals(
            ChannelLink("Shop", "example.org", "https://example.org/item"),
            about.links.single(),
        )
    }
}
