package de.ytab.youtube

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class WatchTest {
    @Test
    fun seekFramesUseTheCorrectSheetAndClampToTheLastPartialRow() {
        val spec =
            "https://i.ytimg.com/sb/test/storyboard3_L\$L/\$N.jpg?sqp=x|" +
                "48#27#100#10#10#0#default#a|160#90#36#5#5#1000#M\$M#b"
        val board = checkNotNull(Storyboard.parse(spec, 35_000))
        assertEquals(0, board.frame(-1).column)
        assertTrue(board.frame(24_999).url.contains("storyboard3_L1/M0.jpg"))
        val page = board.frame(25_000)
        assertTrue(page.url.endsWith("/M1.jpg?sqp=x&sigh=b"))
        assertEquals(3, page.rows)
        assertEquals(PreviewFrame(page.url, 0, 2, 5, 3, 160, 90), board.frame(Long.MAX_VALUE))
        assertNull(Storyboard.parse(spec.replace("i.ytimg.com", "i.ytimg.com.example"), 35_000))
    }

    @Test
    fun watchPagePrefersCreatorChaptersAndAllowsAutomaticChapters() {
        val panel =
            JSONObject(
                """{
            "targetId":"engagement-panel-macro-markers-description-chapters",
            "content":{"macroMarkersListRenderer":{"contents":[{"macroMarkersListItemRenderer":{
              "onTap":{"watchEndpoint":{"startTimeSeconds":3}}, "title":{"simpleText":"Manuell"}
            }}]}}
        }"""
            )
        val response =
            JSONObject(
                """{
            "playerOverlays":{"playerOverlayRenderer":{"decoratedPlayerBarRenderer":{
                "decoratedPlayerBarRenderer":{"playerBar":{"multiMarkersPlayerBarRenderer":{
                    "markersMap":[{"key":"AUTO_CHAPTERS","value":{"chapters":[{"chapterRenderer":{
                        "title":{"simpleText":"Auto"},"timeRangeStartMillis":12000
                    }}]}}]
                }}}
            }}}
        }"""
            )
        assertEquals(Chapter(12_000, "Auto"), videoDetails("test", response).chapters.single())
        response.append("engagementPanels", json("engagementPanelSectionListRenderer" to panel))
        assertEquals(Chapter(3000, "Manuell"), videoDetails("test", response).chapters.single())
    }

    @Test
    fun channelCourseTabContainsPlaylistsAndSkipsNestedVideoPreviews() {
        val response =
            JSONObject(
                """{"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{
              "selected":true,"endpoint":{"browseEndpoint":{"params":"Egdjb3Vyc2Vz8gYFCgPCAQA%3D"}},
              "content":{"richGridRenderer":{"contents":[{"richItemRenderer":{"content":{"playlistRenderer":{
                "playlistId":"PL_COURSE","title":{"simpleText":"Course"},
                "videoCountText":{"runs":[{"text":"10"},{"text":" Videos"}]},
                "thumbnails":[{"thumbnails":[{"url":"https://i.ytimg.com/vi/test/hqdefault.jpg","width":480}]}],
                "videos":[{"videoRenderer":{"videoId":"abcdefghijk","title":{"simpleText":"Preview"}}}]
              }}}}]}}
            }}]}}}"""
            )
        val channel = channelInfo("test", response)
        assertEquals(listOf(ChannelTab.COURSES), channel.tabs)
        assertTrue(channel.page.videos.isEmpty())
        assertEquals(
            ChannelPlaylist(
                "PL_COURSE",
                "Course",
                "https://i.ytimg.com/vi/test/hqdefault.jpg",
                "10 Videos",
            ),
            channel.page.playlists.single(),
        )
    }

    @Test
    fun commentsKeepOnlyTopLevelThreadsAndThePageContinuation() {
        val page =
            commentPage(
                JSONObject(
                    """{
          "onResponseReceivedEndpoints":[{"reloadContinuationItemsCommand":{
            "targetId":"comments-section-header","continuationItems":[
                {"commentsHeaderRenderer":{"sortMenu":{"sortFilterSubMenuRenderer":{"subMenuItems":[
                    {"selected":true,"serviceEndpoint":{"continuationCommand":{"token":"top"}}},
                    {"serviceEndpoint":{"continuationCommand":{"token":"recent"}}}
                ]}}}}
            ]}},{"reloadContinuationItemsCommand":{
            "targetId":"comments-section","continuationItems":[
                {"commentThreadRenderer":{
                  "replies":{"commentRepliesRenderer":{"targetId":"comment-replies-item-a","contents":[
                    {"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"reply"}}}}
                  ]}},
                  "commentViewModel":{"commentViewModel":{"commentId":"a","commentKey":"key","toolbarStateKey":"heart","pinnedText":"Pinned"}}}},
                {"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"more"}}}}
          ]}}],
          "frameworkUpdates":{"entityBatchUpdate":{"mutations":[{"payload":{"commentEntityPayload":{
            "key":"key","toolbar":{"likeCountNotliked":"7","replyCount":"2"},"properties":{"commentId":"a","content":{"content":"Test"}}
          }}},{"payload":{"engagementToolbarStateEntityPayload":{"key":"heart","heartState":"TOOLBAR_HEART_STATE_HEARTED"}}}]}}
        }"""
                )
            )
        assertEquals("Test", page.comments.single().text)
        assertEquals("more", page.next)
        assertEquals(CommentOrder.TOP, page.selected)
        assertEquals("recent", page.sorts[CommentOrder.NEWEST])
        assertEquals("7", page.comments.single().likes)
        assertTrue(page.comments.single().pinned)
        assertTrue(page.comments.single().hearted)
        assertEquals("reply", page.comments.single().repliesToken)
        assertEquals("2", page.comments.single().replyCount)
    }

    @Test
    fun replyPagesAreBoundToOneParentAndPreserveAllFiftyReplies() {
        val response =
            JSONObject(
                """{
              "onResponseReceivedEndpoints":[
                {"appendContinuationItemsAction":{"targetId":"comment-replies-item-other","continuationItems":[
                  {"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"wrong"}}}}
                ]}},
                {"appendContinuationItemsAction":{"targetId":"comment-replies-item-root","continuationItems":[]}}
              ]
            }"""
            )
        val entries =
            response
                .getJSONArray("onResponseReceivedEndpoints")
                .getJSONObject(1)
                .getJSONObject("appendContinuationItemsAction")
                .getJSONArray("continuationItems")
        val mutations = JSONArray()
        for (index in 0..50) {
            val id = if (index == 0) "other.0" else "root.$index"
            val key = "k$index"
            entries.put(json("commentViewModel" to json("commentId" to id, "commentKey" to key)))
            val payload =
                json(
                    "key" to key,
                    "properties" to
                        json(
                            "commentId" to id,
                            "replyLevel" to 1,
                            "content" to json("content" to "Reply $index"),
                        ),
                )
            mutations.put(json("payload" to json("commentEntityPayload" to payload)))
        }
        entries.put(
            JSONObject(
                """{"continuationItemRenderer":{"button":{"buttonRenderer":{
            "command":{"continuationCommand":{"token":"reply-page-2"}}
        }}}}"""
            )
        )
        response.put(
            "frameworkUpdates",
            json("entityBatchUpdate" to json("mutations" to mutations)),
        )
        val page = commentPage(response, "root")
        assertEquals(50, page.comments.size)
        assertEquals("Reply 50", page.comments.last().text)
        assertEquals("reply-page-2", page.next)
        assertTrue(page.comments.all { it.repliesToken == null })
        assertTrue(page.sorts.isEmpty())
        assertThrows(IOException::class.java) { commentPage(response, "missing") }
        assertThrows(IOException::class.java) { commentPage(response) }
    }
}
