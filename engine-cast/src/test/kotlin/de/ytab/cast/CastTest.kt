package de.ytab.cast

import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CastTest {
    @Test
    fun localHistoryKeepsLastPositionOnInvalidReceiverTime() {
        assertEquals(42_000L, receiverPosition(60_000L, 50_000L, 42_000L))
        assertEquals(50_000L, receiverPosition(50_721L, 50_000L, 42_000L))
        assertEquals(42_000L, receiverPosition(Long.MAX_VALUE, 0L, 42_000L))
        assertEquals(60_000L, receiverPosition(60_000L, 0L, 42_000L))
    }

    @Test
    fun unknownAndFixedLevelsAreNotControllable() {
        assertNull(ReceiverVolume.read(null).level)
        assertNull(ReceiverVolume.read(buildJsonObject { put("level", 2) }).level)
        val fixed =
            ReceiverVolume.read(
                buildJsonObject {
                    put("controlType", "fixed")
                    put("level", 1.0)
                    put("muted", false)
                }
            )
        assertNull(fixed.level)
        assertNull(fixed.muted)
    }

    @Test
    fun volumeIsReportedAndLoweredBeforeUnmuting() = runBlocking {
        val link = FakeReceiver()
        val google = GoogleCast(link)
        try {
            google.load("first", "video/mp4", "", 0)
            assertEquals(.6f, google.level())
            assertEquals(true, google.muted())
            link.rejectChange = true
            google.setLevel(.3f)
            assertEquals(.6f, google.level())
            assertEquals(true, google.muted())
            link.rejectChange = false
            google.setLevel(.3f)
            assertEquals(.3f, google.level())
            assertEquals(false, google.muted())
            assertEquals(listOf("level", "level", "muted"), link.volumeKeys)
            assertEquals(3, link.receiverStatusRequests)
        } finally {
            google.release(false)
        }
        assertTrue(link.closed)
    }

    @Test
    fun pausedHandoffAcceptsThePausedAcknowledgement() = runBlocking {
        val link = FakeReceiver()
        val google = GoogleCast(link)
        try {
            google.load("first", HlsRelay.MIME, "", 10_500, autoplay = false)
            val media = link.lastLoad.getValue("media").jsonObject
            assertEquals("BUFFERED", media.getValue("streamType").jsonPrimitive.content)
            assertEquals(10.5, link.lastLoad.getValue("currentTime").jsonPrimitive.double, 0.0)
            assertFalse(media.containsKey("duration"))
            assertEquals(false, google.playing())
            assertTrue(google.connected())
            assertTrue(link.commands.isEmpty())
        } finally {
            google.release(true)
        }
    }

    @Test
    fun liveHandoffStartsAtTheReceiverLiveEdge() = runBlocking {
        val link = FakeReceiver()
        val google = GoogleCast(link)
        try {
            google.load("live", HlsRelay.MIME, "", 0, isLive = true)
            val media = link.lastLoad.getValue("media").jsonObject
            assertEquals("LIVE", media.getValue("streamType").jsonPrimitive.content)
            assertEquals(-1, media.getValue("duration").jsonPrimitive.int)
            assertFalse(link.lastLoad.containsKey("currentTime"))
            assertEquals(true, google.playing())
        } finally {
            google.release(true)
        }
    }

    @Test
    fun liveLoadCanConfirmThePendingSessionWhenTheReadyMessageIsMissing() = runBlocking {
        val link = FakeReceiver(waitForStatus = true)
        val google = GoogleCast(link)
        try {
            withTimeout(5_000) { google.load("live", HlsRelay.MIME, "", 0, isLive = true) }
            assertEquals(1, link.loads)
            assertEquals(true, google.playing())
            assertTrue(link.commands.isEmpty())
        } finally {
            google.release(true)
        }
    }

    @Test
    fun lateLaunchNotificationStartsWithoutAnotherStatusRequest() = runBlocking {
        val link = FakeReceiver(deferLaunch = true)
        val google = GoogleCast(link)
        try {
            val load = async(start = CoroutineStart.UNDISPATCHED) {
                google.load("live", HlsRelay.MIME, "", 0, isLive = true)
            }
            assertEquals(0, link.loads)
            link.device("own")
            load.await()
            assertEquals(1, link.loads)
            assertEquals(0, link.receiverStatusRequests)
        } finally {
            google.release(true)
        }
    }

    @Test
    fun disconnectWhileWaitingForLaunchPreventsLoad() = runBlocking {
        val link = FakeReceiver(deferLaunch = true)
        val google = GoogleCast(link)
        try {
            val load = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { google.load("live", HlsRelay.MIME, "", 0, isLive = true) }
            }
            link.disconnect()
            link.device("own")
            assertTrue(load.await().exceptionOrNull() is IOException)
            assertEquals(0, link.loads)
            assertEquals(0, link.receiverStatusRequests)
        } finally {
            google.release(false)
        }
    }

    @Test
    fun liveBufferingKeepsTheExistingWakeTimeoutWithoutRenewingIt() = runBlocking {
        val link = FakeReceiver()
        val google = GoogleCast(link)
        try {
            google.load("live", HlsRelay.MIME, "", 0, isLive = true)
            assertEquals(RelayWakeAction.Renew, google.wakeAction)
            repeat(2) {
                link.notifyMedia(1, "BUFFERING")
                assertNull(google.playing())
                assertEquals(RelayWakeAction.Keep, google.wakeAction)
            }
            link.notifyMedia(1, "PAUSED")
            assertEquals(RelayWakeAction.Release, google.wakeAction)
            link.playing(1)
            assertEquals(RelayWakeAction.Renew, google.wakeAction)
            link.finish(1)
            assertEquals(RelayWakeAction.Release, google.wakeAction)
        } finally {
            google.release(true)
        }
    }

    @Test
    fun skipKeepsPauseEvenWhenControllerAndReceiverUpdatesArriveApart() = runBlocking {
        val link = FakeReceiver()
        val google = GoogleCast(link)
        try {
            google.load("first", "video/mp4", "", 0)
            assertTrue(google.autoplayForNext(QueueStart.Keep, playWhenReady = true))
            assertFalse(google.autoplayForNext(QueueStart.Pause, playWhenReady = true))
            assertFalse(google.autoplayForNext(QueueStart.Keep, playWhenReady = false))
            link.notifyMedia(1, "PAUSED")
            val autoplay = google.autoplayForNext(QueueStart.Keep, playWhenReady = true)
            google.load("second", "video/mp4", "", 0, autoplay)
            assertFalse(link.lastLoad.getValue("autoplay").jsonPrimitive.boolean)
            link.finish(1)
            assertEquals(false, google.playing())
            assertTrue(google.connected())
            assertTrue(google.autoplayForNext(QueueStart.Play, playWhenReady = false))
            assertTrue(link.commands.isEmpty())
        } finally {
            google.release(true)
        }
        assertEquals("STOP" to 2, link.commands.single())
    }

    @Test
    fun queueUsesOneChannelAndIgnoresThePreviousEnd() = runBlocking {
        val link = FakeReceiver()
        val google = GoogleCast(link)
        try {
            google.load("first", "video/mp4", "", 0)
            link.finish(1)
            assertTrue(google.finished)
            assertTrue(google.canReplace)
            val autoplay = google.autoplayForNext(QueueStart.Play, playWhenReady = false)
            google.load("second", "video/mp4", "", 0, autoplay)
            link.finish(1)
            assertEquals(true, google.playing())
            assertFalse(google.finished)
            google.seek(4000)
            assertEquals(2, link.commands.single().second)
            assertEquals(1, link.launches)
        } finally {
            google.release(true)
        }
        assertEquals("STOP" to 2, link.commands.last())
    }

    @Test
    fun queueWaitsForProofOfOwnershipEvenIfListenerIsLate() {
        for (next in listOf(null, 2)) {
            val link = FakeReceiver()
            val google = GoogleCast(link)
            try {
                runBlocking { google.load("first", "video/mp4", "", 0) }
                link.currentId = next
                assertThrows(IOException::class.java) {
                    runBlocking { google.load("second", "video/mp4", "", 0) }
                }
                assertFalse(google.connected())
                assertEquals(1, link.loads)
            } finally {
                google.release(true)
            }
            assertTrue(link.commands.isEmpty())
        }
    }

    @Test
    fun replacementAndSignalLossNeverControlTheSuccessor() = runBlocking {
        repeat(3) { reason ->
            var clock = 0L
            val link = FakeReceiver()
            val google = GoogleCast(link) { clock }
            google.load("first", "video/mp4", "", 0)
            when (reason) {
                0 -> link.playing(42)
                1 -> link.device("other")
                2 -> clock += 16_000
            }
            assertFalse(google.connected())
            assertEquals(RelayWakeAction.Release, google.wakeAction)
            google.pause()
            google.setLevel(.5f)
            google.release(true)
            assertTrue(link.commands.isEmpty())
            assertTrue(link.volumeKeys.isEmpty())
        }
    }

    @Test
    fun dlnaUsesActualDeviceRangeAndActions() {
        val rc =
            RenderingControl.parse(
                """
            <actionList><action><name>GetVolume</name></action><action><name>SetVolume</name></action></actionList>
            <stateVariable><name>Volume</name><allowedValueRange>
                <minimum>10</minimum><maximum>50</maximum><step>2</step>
            </allowedValueRange></stateVariable>
        """
            )
        assertFalse(rc.canMute)
        assertEquals(.5f, rc.level(30))
        assertEquals(32, rc.value(.56f))
        assertNull(rc.level(100))
        assertFalse(RenderingControl.parse("").hasLevel)
    }
}

private class FakeReceiver(
    private val deferLaunch: Boolean = false,
    private val waitForStatus: Boolean = false,
) : CastLink {
    private lateinit var receive: (String, String, JsonObject) -> Unit
    lateinit var disconnect: () -> Unit
        private set
    private var id = 0
    private var level = .6f
    private var muted = true
    var rejectChange = false
    var currentId: Int? = null
    var loads = 0
    var launches = 0
    var receiverStatusRequests = 0
    lateinit var lastLoad: JsonObject
    var closed = false
    val commands = mutableListOf<Pair<String, Int>>()
    val volumeKeys = mutableListOf<String>()

    override fun listen(onMessage: (String, String, JsonObject) -> Unit, onClosed: () -> Unit) {
        receive = onMessage
        disconnect = onClosed
    }

    override fun send(namespace: String, destination: String, body: JsonObject, withId: Boolean) {
        val type = body.getValue("type").jsonPrimitive.content
        if (type == "LOAD") {
            loads++
            lastLoad = body
            if (id > 0) finish(id)
            id++
            currentId = id
            // Only the first status echoes the request ID.
            notifyMedia(id, "BUFFERING", body.getValue("requestId").jsonPrimitive.int)
            if (waitForStatus) return
            if (body.getValue("autoplay").jsonPrimitive.boolean) playing(id)
            else notifyMedia(id, "PAUSED")
        }
        if (waitForStatus && type == "GET_STATUS" && destination == "transport" &&
            body["mediaSessionId"]?.jsonPrimitive?.int == currentId
        ) playing(id)
        if (type in setOf("PLAY", "PAUSE", "SEEK", "STOP"))
            commands.add(type to body.getValue("mediaSessionId").jsonPrimitive.int)
    }

    override suspend fun request(
        namespace: String,
        destination: String,
        body: JsonObject,
        timeoutMs: Long,
    ): JsonObject {
        if (destination != "receiver-0")
            return buildJsonObject {
                put("type", "MEDIA_STATUS")
                putJsonArray("status") {
                    currentId?.let { addJsonObject { put("mediaSessionId", it) } }
                }
            }
        when (body.getValue("type").jsonPrimitive.content) {
            "LAUNCH" -> {
                launches++
                if (deferLaunch) return device("own", notify = false)
            }
            "GET_STATUS" -> receiverStatusRequests++
            "SET_VOLUME" -> {
                val value = body.getValue("volume").jsonObject
                volumeKeys.add(value.keys.single())
                if (!rejectChange) {
                    value["level"]?.let { level = it.jsonPrimitive.float }
                    value["muted"]?.let { muted = it.jsonPrimitive.boolean }
                }
            }
        }
        return device("own")
    }

    fun device(session: String, notify: Boolean = true): JsonObject = buildJsonObject {
        put("type", "RECEIVER_STATUS")
        putJsonObject("status") {
            putJsonObject("volume") {
                put("level", level)
                put("muted", muted)
            }
            putJsonArray("applications") {
                addJsonObject {
                    put("appId", "CC1AD845")
                    put("transportId", "transport")
                    put("sessionId", session)
                }
            }
        }
    }
        .also { if (notify) receive("urn:x-cast:com.google.cast.receiver", "receiver-0", it) }

    fun playing(id: Int) = notifyMedia(id, "PLAYING")

    fun finish(id: Int) {
        if (currentId == id) currentId = null
        notifyMedia(id, "IDLE")
    }

    fun notifyMedia(id: Int, state: String, requestId: Int = 0) {
        receive(
            "urn:x-cast:com.google.cast.media",
            "transport",
            buildJsonObject {
                put("type", "MEDIA_STATUS")
                put("requestId", requestId)
                putJsonArray("status") {
                    addJsonObject {
                        put("mediaSessionId", id)
                        put("playerState", state)
                        if (state == "IDLE") put("idleReason", "FINISHED")
                    }
                }
            },
        )
    }

    override fun close() {
        closed = true
    }
}
