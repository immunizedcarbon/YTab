package de.ytab.cast

import java.io.IOException
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** All commands are answered in memory. No LAN discovery, sockets or DNS are needed. */
class DlnaTest {
    private val address = requireNotNull(localIPv4("192.168.10.11"))
    private val endpoint = URI("http://192.168.10.11:8080/av")
    private val device = Receiver("TV", Protocol.DLNA, address, 8080, endpoint)
    private val media = "http://192.168.10.12:10000/session/combined.mp4"

    @Test
    fun announcementsUseCleanLabelsAndSamePeerPrivateIpv4Only() {
        assertEquals("TV Đà Nẵng", receiverLabel("  TV \u202EĐà\n Nẵng\u2069  "))
        assertEquals(100, receiverLabel("A".repeat(150)).length)
        assertNull(localIPv4("172.16.0.999"))
        assertNull(localIPv4("8.8.8.8"))
        assertNull(localIPv4("localhost"))
        assertTrue(Dlna.localEndpoint(address, endpoint))
        assertFalse(Dlna.localEndpoint(address, URI(media)))
        assertFalse(Dlna.localEndpoint(address, URI("http://device.local/control")))
        assertFalse(Dlna.localEndpoint(address, URI("http://user@192.168.10.11/control")))
        assertFalse(Dlna.localEndpoint(address, URI("http://192.168.10.11:65536/control")))
    }

    @Test
    fun stoppedOrForeignPlaybackCannotCompleteTheHandoff() {
        for (foreign in listOf(false, true)) {
            var elapsed = 0L
            val commands = mutableListOf<String>()
            val player =
                Dlna(device, { elapsed }) { _, soap, _, deadline ->
                    val action = soap.substringAfter('#')
                    commands += action
                    when (action) {
                        "GetMediaInfo" -> "<CurrentURI>$media</CurrentURI>"
                        "GetPositionInfo" -> {
                            elapsed = deadline
                            val uri = if (foreign) "other" else media
                            "<TrackURI>$uri</TrackURI>"
                        }
                        "GetTransportInfo" -> state(if (foreign) "PLAYING" else "STOPPED")
                        else -> ""
                    }
                }
            assertThrows(IOException::class.java) {
                runBlocking { player.load(media, "video/mp4", "", 1000) }
            }
            player.release(false)
            assertFalse(player.connected())
            assertFalse(commands.any { it in setOf("Seek", "Pause", "Stop") })
        }
    }

    @Test
    fun fallbackUriAndConfirmedPauseProtectTheNextOwner() = runBlocking {
        var uri = media
        var paused = false
        val commands = mutableListOf<String>()
        val player =
            Dlna(device, { 0L }) { _, soap, _, _ ->
                when (val action = soap.substringAfter('#')) {
                    "GetMediaInfo" -> "<CurrentURI>$uri</CurrentURI>"
                    "GetPositionInfo" ->
                        "<TrackURI>NOT_IMPLEMENTED</TrackURI><RelTime>00:00:03</RelTime>"
                    "GetTransportInfo" -> state(if (paused) "PAUSED_PLAYBACK" else "PLAYING")
                    else -> {
                        commands += action
                        if (action == "Pause") paused = true
                        ""
                    }
                }
            }
        player.load(media, "video/mp4", "", 3000, autoplay = false)
        assertFalse(requireNotNull(player.playing()))
        assertEquals(3000L, player.position())
        uri = "other"
        player.play()
        player.release(true)
        assertEquals(listOf("SetAVTransportURI", "Play", "Pause", "Seek"), commands)
    }

    @Test
    fun missingPositionKeepsTheLastAcknowledgedSeek() = runBlocking {
        var time = ""
        val player =
            Dlna(device, { 0L }) { _, soap, _, _ ->
                when (soap.substringAfter('#')) {
                    "GetMediaInfo" -> "<CurrentURI>$media</CurrentURI>"
                    "GetTransportInfo" -> state("PLAYING")
                    "GetPositionInfo" -> time
                    else -> ""
                }
            }
        player.load(media, "video/mp4", "", 42300)
        assertEquals(42000L, player.position())
        player.seek(81000)
        time = "<RelTime>00:00:99</RelTime>"
        assertEquals(81000L, player.position())
        time = "<RelTime>00:01:22.340</RelTime>"
        assertEquals(82000L, player.position())
    }

    private fun state(name: String) = "<CurrentTransportState>$name</CurrentTransportState>"
}
