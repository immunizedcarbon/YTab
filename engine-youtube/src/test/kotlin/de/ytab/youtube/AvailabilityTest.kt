package de.ytab.youtube

import org.json.JSONArray
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class AvailabilityTest {
    @Test
    fun onlyExplicitRemovalMarksSavedVideo() {
        fun response(status: String, reason: String) =
            json("playabilityStatus" to json("status" to status, "reason" to reason))
        assertTrue(removedVideo(response("ERROR", "This video has been removed by the uploader")))
        assertTrue(removedVideo(response("UNPLAYABLE", "Dieses Video wurde gelöscht.")))
        assertFalse(
            removedVideo(response("UNPLAYABLE", "This video is not available in your country"))
        )
        assertFalse(removedVideo(response("LOGIN_REQUIRED", "Private video")))
        assertFalse(removedVideo(response("ERROR", "Video unavailable")))
        assertFalse(removedVideo(json()))
    }

    @Test
    fun providerRefusalsAreIndependentOfPermanentRemoval() {
        val cases =
            listOf(
                Triple(
                    "UNPLAYABLE",
                    "Nur für Mitglieder dieses Kanals verfügbar",
                    AccessReason.Membership,
                ),
                Triple("UNPLAYABLE", "Join this channel to watch", AccessReason.Membership),
                Triple(
                    "UNPLAYABLE",
                    "Vidéo réservée aux membres de cette chaîne",
                    AccessReason.Membership,
                ),
                Triple("UNPLAYABLE", "Solo para miembros del canal", AccessReason.Membership),
                Triple("LOGIN_REQUIRED", "Sign in to confirm your age", AccessReason.Age),
                Triple("AGE_VERIFICATION_REQUIRED", "", AccessReason.Age),
                Triple("AGE_CHECK_REQUIRED", "", AccessReason.Age),
                Triple("LOGIN_REQUIRED", "Sign in to continue", AccessReason.SignIn),
                Triple(
                    "LOGIN_REQUIRED",
                    "Sign in to confirm you’re not a bot",
                    AccessReason.Verification,
                ),
                Triple(
                    "ERROR",
                    "This video is no longer available because the YouTube account associated with this video has been terminated.",
                    AccessReason.ChannelClosed,
                ),
                Triple("LOGIN_REQUIRED", "This video is private", AccessReason.Private),
                Triple("UNPLAYABLE", "In deinem Land nicht verfügbar", AccessReason.Region),
                Triple("UNPLAYABLE", "YouTube Music Premium", AccessReason.Premium),
                Triple("UNPLAYABLE", "This video requires payment", AccessReason.Purchase),
                Triple("ERROR", "Blocked for copyright reasons", AccessReason.Copyright),
                Triple("LIVE_STREAM_OFFLINE", "", AccessReason.LiveOffline),
            )
        for ((status, reason, expected) in cases) {
            val result = json("playabilityStatus" to json("status" to status, "reason" to reason))
            val error = assertThrows(VideoAccessException::class.java) { checkVideoAccess(result) }
            assertEquals(expected, error.reason)
            assertFalse(removedVideo(result))
        }
    }

    @Test
    fun ageGateHasPriorityOverLocalizedSignInCopyOnlyWhenAccessIsDenied() {
        val status =
            json(
                "status" to "LOGIN_REQUIRED",
                "desktopLegacyAgeGateReason" to 1,
                "reasonTitle" to "Sign in to continue",
            )
        val response = json("playabilityStatus" to status)
        fun refusal() =
            assertThrows(VideoAccessException::class.java) { checkVideoAccess(response) }.reason
        assertEquals(AccessReason.Age, refusal())
        status.put("desktopLegacyAgeGateReason", 0)
        assertEquals(AccessReason.SignIn, refusal())
        status.put("reason", "Dieses Video ist eventuell für einige Nutzer unangemessen.")
        assertEquals(AccessReason.Age, refusal())
        status.put("status", "OK").put("desktopLegacyAgeGateReason", 1)
        checkVideoAccess(response)
    }

    @Test
    fun privateMessagesAndPlayerErrorsTakePrecedenceOverGenericPrompts() {
        val status =
            json(
                "status" to "LOGIN_REQUIRED",
                "messages" to JSONArray().put("This video is private"),
            )
        val page = json("playabilityStatus" to status)
        assertEquals(
            AccessReason.Private,
            assertThrows(VideoAccessException::class.java) {
                    checkVideoAccess(page)
                }
                .reason,
        )
        status
            .put("status", "ERROR")
            .put("messages", JSONArray().put("This video has been removed"))
        assertFalse(removedVideo(page))
        status.put("status", "LOGIN_REQUIRED").remove("messages")
        status.put(
            "errorScreen",
            json(
                "playerErrorMessageRenderer" to
                    json(
                        "subreason" to
                            json("simpleText" to "Video is not available in your country")
                    )
            ),
        )
        assertEquals(
            AccessReason.Region,
            assertThrows(VideoAccessException::class.java) {
                    checkVideoAccess(page)
                }
                .reason,
        )
    }

    @Test
    fun onlyAConfirmedRemovalIsTerminalForTheSavedCopy() {
        val status =
            json(
                "status" to "UNPLAYABLE",
                "reason" to "This video has been removed due to copyright.",
            )
        val response = json("playabilityStatus" to status)
        assertThrows(VideoUnavailableException::class.java) { checkVideoAccess(response) }
        status.put("reason", "Blocked in your country on copyright grounds")
        assertFalse(removedVideo(response))
        assertEquals(
            AccessReason.Region,
            assertThrows(VideoAccessException::class.java) { checkVideoAccess(response) }.reason,
        )
    }

    @Test
    fun refusalOnlyAfterTheLastSourceAndOnlyWithoutStreams() {
        val status = json("status" to "UNPLAYABLE", "reason" to "Unsupported client")
        val response = json("playabilityStatus" to status)
        checkVideoAccess(response)
        assertEquals(
            AccessReason.NotPlayable,
            assertThrows(VideoAccessException::class.java) {
                    checkVideoAccess(response, lastSource = true)
                }
                .reason,
        )
        assertFalse(removedVideo(response))
        response.put("streamingData", json("formats" to JSONArray()))
        checkVideoAccess(response, lastSource = true)
        checkVideoAccess(json(), lastSource = true)
    }

    @Test
    fun newerPlayerDialogsProvideStructuredAccessHints() {
        val status = json("status" to "LOGIN_REQUIRED")
        val response = json("playabilityStatus" to status)
        fun refusal() =
            assertThrows(VideoAccessException::class.java) { checkVideoAccess(response) }.reason
        status.put("errorScreen", json("playerCaptchaViewModel" to json()))
        assertEquals(AccessReason.Verification, refusal())
        val dialog =
            json(
                "description" to
                    json("content" to "This video is unavailable with Restricted Mode enabled.")
            )
        status.put(
            "errorScreen",
            json(
                "playerInterstitialRenderer" to
                    json("content" to json("interstitialViewModel" to dialog))
            ),
        )
        assertEquals(AccessReason.RestrictedMode, refusal())
        dialog.put("description", json("content" to "Nur für Mitglieder dieses Kanals"))
        assertEquals(AccessReason.Membership, refusal())
        status.remove("errorScreen")
        status
            .put("status", "UNPLAYABLE")
            .put("reason", "This content isn’t available, try again later")
        assertEquals(AccessReason.NotPlayable, refusal())
        status.put("status", "LIVE_STREAM_OFFLINE")
        assertEquals(AccessReason.LiveOffline, refusal())
        response.put("videoDetails", json("isUpcoming" to true))
        assertEquals(AccessReason.Upcoming, refusal())
        status.put("status", "OK")
        checkVideoAccess(response)
    }

    @Test
    fun titlesAndUnknownRefusalsNeverImplyRestrictions() {
        val page =
            json("videoDetails" to json("title" to "Members only, private video, age-restricted"))
        checkVideoAccess(page)
        page.put("playabilityStatus", json("status" to "OK", "reason" to "Private video"))
        checkVideoAccess(page)
        page.put("playabilityStatus", json("status" to "UNPLAYABLE", "reason" to "Try again later"))
        checkVideoAccess(page)
    }

    @Test
    fun memberBadgesFromBothResultLayoutsAreHintsOnly() {
        val row = json("videoId" to "abcdefghijk", "title" to json("simpleText" to "Members only"))
        assertFalse(requireNotNull(renderer(row, null)).second.membership)
        row.put(
            "badges",
            JSONArray()
                .put(
                    json(
                        "metadataBadgeRenderer" to json("style" to "BADGE_STYLE_TYPE_MEMBERS_ONLY")
                    )
                ),
        )
        assertTrue(requireNotNull(renderer(row, null)).second.membership)
        val line =
            json(
                "badges" to
                    JSONArray()
                        .put(json("badgeViewModel" to json("badgeStyle" to "BADGE_MEMBERS_ONLY")))
            )
        val meta =
            json(
                "title" to json("content" to "Example"),
                "metadata" to
                    json(
                        "contentMetadataViewModel" to json("metadataRows" to JSONArray().put(line))
                    ),
            )
        val item =
            json(
                "contentId" to "abcdefghijk",
                "contentType" to "LOCKUP_CONTENT_TYPE_VIDEO",
                "metadata" to json("lockupMetadataViewModel" to meta),
            )
        assertTrue(requireNotNull(lockup(item, null)).second.membership)
        checkVideoAccess(item)
    }

    @Test
    fun channelShortsDistinguishMemberLabelsFromViewCounts() {
        val id = "abcdefghijk"
        val overlay =
            json(
                "primaryText" to json("content" to "✪ Example"),
                "secondaryText" to json("content" to "✪ Members only"),
            )
        val item =
            json(
                "onTap" to
                    json("innertubeCommand" to json("reelWatchEndpoint" to json("videoId" to id))),
                "overlayMetadata" to overlay,
            )
        val page = json("contents" to json("shortsLockupViewModel" to item))
        fun stats() = videos(page, "browse", owner = json("title" to "Channel")).stats.getValue(id)

        val members = VideoStats("", "", membership = true)
        assertEquals(members, stats())
        val text = json("content" to "123 views")
        overlay.put("secondRow", json("metadataParts" to JSONArray().put(json("text" to text))))
        assertEquals(VideoStats("123 views", ""), stats())
        text.put("content", "Miembros ✪")
        assertEquals(members, stats())
        checkVideoAccess(page)
    }

    @Test
    fun channelRemovalRequiresConfirmedAlert() {
        fun channel(text: String, type: String = "ERROR") =
            json(
                "alerts" to
                    JSONArray()
                        .put(
                            json(
                                "alertRenderer" to
                                    json("type" to type, "text" to json("simpleText" to text))
                            )
                        )
            )
        assertTrue(removedChannel(channel("This channel does not exist.")))
        assertFalse(removedChannel(channel("This channel does not exist.", "INFO")))
        assertFalse(removedChannel(channel("This channel has no videos.")))
        assertFalse(
            removedChannel(
                channel("This account has been terminated.")
                    .put("metadata", json("channelMetadataRenderer" to json("title" to "Present")))
            )
        )
        assertFalse(removedChannel(json()))
    }

    @Test
    fun channelSchedulesRecognizeFrenchAndSpanishDates() {
        val time = requireNotNull(scheduledStart("Scheduled for 20/05/2027, 18:30"))
        assertEquals(time, scheduledStart("Prévu le 20/05/2027 à 18:30"))
        assertEquals(time, scheduledStart("Programado para el 20/05/2027 a las 18:30"))
    }
}
