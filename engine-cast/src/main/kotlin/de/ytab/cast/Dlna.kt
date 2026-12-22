package de.ytab.cast

import android.net.Network
import android.os.SystemClock
import java.io.IOException
import java.net.*
import java.util.Locale
import kotlinx.coroutines.*

/** SSDP and SOAP for explicitly selected, directly addressed IPv4 LAN renderers only. */
internal class Dlna(
    private val device: Receiver,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val exchange: (URI, String, String, Long) -> String = { uri, soap, body, deadline ->
        request(device.network, device.address, uri, soap, body, deadline)
    },
) : Remote {
    @Volatile private var last = 0L
    @Volatile private var live = true
    private var resource = ""
    private var nextAudioPoll = 0L
    private var controls: RenderingControl? = null
    private var startupDeadline = Long.MAX_VALUE
    @Volatile private var active: Boolean? = null
    @Volatile private var reportedLevel: Float? = null
    @Volatile private var reportedMute: Boolean? = null

    private fun command(action: String, parameters: String = "", volume: Boolean = false): String {
        val type = if (volume) "RenderingControl" else "AVTransport"
        val endpoint = requireNotNull(if (volume) device.controls else device.transport)
        val ns = "urn:schemas-upnp-org:service:$type:1"
        val body =
            """<?xml version="1.0"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
            <s:Body><u:$action xmlns:u="$ns"><InstanceID>0</InstanceID>$parameters</u:$action></s:Body></s:Envelope>"""
        return exchange(endpoint, "$ns#$action", body, startupDeadline)
    }

    override suspend fun load(
        url: String,
        mime: String,
        title: String,
        at: Long,
        autoplay: Boolean,
        isLive: Boolean,
    ) {
        startupDeadline = now() + 12_000
        try {
            command(
                "SetAVTransportURI",
                "<CurrentURI>$url</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>",
            )
            resource = url
            last = 0L
            // Some TVs still report the preceding track immediately after SetAVTransportURI.
            await { (currentUri() ?: positionInfo().trackUri()) == resource }
            command("Play", "<Speed>1</Speed>")
            var pauseSent = false
            await {
                val state = transportState()
                if (!owns(positionInfo())) return@await false
                if (!autoplay && state == "PLAYING" && !pauseSent) {
                    command("Pause")
                    pauseSent = true
                }
                state == if (autoplay) "PLAYING" else "PAUSED_PLAYBACK"
            }
            active = autoplay
            if (at > 0) seek(at)
        } finally {
            startupDeadline = Long.MAX_VALUE
        }
    }

    private suspend fun await(confirmed: () -> Boolean) {
        var interval = 180L
        while (now() < startupDeadline) {
            currentCoroutineContext().ensureActive()
            if (confirmed()) return
            delay(minOf(interval, startupDeadline - now()))
            interval = (interval * 2).coerceAtMost(750L)
        }
        throw IOException("Renderer did not confirm the requested media")
    }

    private fun transportState() = command("GetTransportInfo").field("CurrentTransportState")

    private fun positionInfo() =
        try {
            command("GetPositionInfo")
        } catch (_: SoapFault) {
            "" // Some renderers only implement GetMediaInfo for this stream.
        }

    private fun currentUri() =
        try {
            command("GetMediaInfo").field("CurrentURI").reportedUri()
        } catch (_: SoapFault) {
            null
        }

    private fun String?.reportedUri() = this?.takeIf { it.isNotBlank() && it != "NOT_IMPLEMENTED" }

    private fun String.trackUri() = field("TrackURI").reportedUri()

    private fun owns(info: String) = (info.trackUri() ?: currentUri()) == resource

    override fun play() {
        if (bound()) command("Play", "<Speed>1</Speed>")
    }

    override fun pause() {
        if (bound()) command("Pause")
    }

    override fun seek(position: Long) {
        val sec = position / 1000
        val time = String.format(Locale.ROOT, "%02d:%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60)
        if (!bound()) return
        command("Seek", "<Unit>REL_TIME</Unit><Target>$time</Target>")
        // Keep the accepted whole-second position on renderers without a RelTime field.
        last = sec * 1000
    }

    override suspend fun volume(level: Float) {
        val rc = controls?.takeIf { it.hasLevel } ?: return
        if (!bound()) return
        command("SetVolume", "${MASTER}<DesiredVolume>${rc.value(level)}</DesiredVolume>", true)
        reportedLevel = readLevel(rc)
    }

    override suspend fun mute(value: Boolean) {
        if (controls?.canMute != true || !bound()) return
        command("SetMute", "${MASTER}<DesiredMute>${if (value) 1 else 0}</DesiredMute>", true)
        reportedMute = readMute()
    }

    override fun level() = reportedLevel

    override fun muted() = reportedMute

    override fun playing() = active

    override fun step() =
        controls?.takeIf { it.hasLevel }?.let { it.step.toFloat() / (it.max - it.min) }

    private fun bound(): Boolean {
        if (resource.isBlank() || !live) return false
        val same = owns(positionInfo())
        if (!same) live = false
        return same
    }

    private fun readLevel(rc: RenderingControl) =
        command("GetVolume", MASTER, true).field("CurrentVolume")?.toIntOrNull()?.let(rc::level)

    private fun readMute(): Boolean? =
        when (command("GetMute", MASTER, true).field("CurrentMute")?.lowercase()) {
            "1",
            "true",
            "on" -> true
            "0",
            "false",
            "off" -> false
            else -> null
        }

    private fun pollAudio() {
        val description = device.controlsDescription ?: return
        if (device.controls == null || now() < nextAudioPoll) return
        nextAudioPoll = now() + 6000L
        val rc =
            controls
                ?: runCatching {
                    RenderingControl.parse(request(device.network, device.address, description))
                }
                    .getOrNull()
                    ?.also { controls = it }
                ?: return
        if (rc.hasLevel) reportedLevel = runCatching { readLevel(rc) }.getOrNull()
        if (rc.canMute) reportedMute = runCatching { readMute() }.getOrNull()
    }

    override fun position(): Long {
        val info = positionInfo()
        if (!owns(info)) {
            live = false
            return last
        }
        when (transportState()) {
            "PLAYING" -> active = true
            "PAUSED_PLAYBACK" -> active = false
            "TRANSITIONING" -> active = null
            else -> {
                live = false
                return last
            }
        }
        if (nextAudioPoll == 0L) nextAudioPoll = now() + 500 else pollAudio()
        val time = info.field("RelTime")?.substringBefore('.')?.split(':')
        if (
            time?.size == 3 &&
                (time[0].toIntOrNull() ?: -1) in 0..9999 &&
                (time[1].toIntOrNull() ?: -1) in 0..59 &&
                (time[2].toIntOrNull() ?: -1) in 0..59
        )
            last = time.fold(0L) { total, n -> total * 60 + n.toLong() } * 1000
        return last
    }

    override fun connected() = live

    override fun release(stop: Boolean) {
        try {
            if (stop && bound()) command("Stop")
        } finally {
            live = false
        }
    }

    private class SoapFault : IOException("Renderer rejected request")

    companion object {
        private const val MASTER = "<Channel>Master</Channel>"

        suspend fun discover(network: Network): List<Receiver> = coroutineScope {
            val started = SystemClock.elapsedRealtime()
            val addresses = mutableMapOf<InetAddress, URI>()
            DatagramSocket().use { socket ->
                network.bindSocket(socket)
                val request =
                    ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\n" +
                            "MX: 1\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n")
                        .toByteArray()
                socket.send(
                    DatagramPacket(
                        request,
                        request.size,
                        InetAddress.getByName("239.255.255.250"),
                        1900,
                    )
                )
                val deadline = started + 1800
                while (SystemClock.elapsedRealtime() < deadline && addresses.size < 8) {
                    ensureActive()
                    socket.soTimeout =
                        (deadline - SystemClock.elapsedRealtime()).coerceIn(1, 300).toInt()
                    val response = DatagramPacket(ByteArray(4096), 4096)
                    try {
                        socket.receive(response)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val location =
                        String(response.data, 0, response.length)
                            .lineSequence()
                            .firstOrNull { it.startsWith("location:", true) }
                            ?.substringAfter(':')
                            ?.trim() ?: continue
                    val uri = runCatching { URI(location) }.getOrNull() ?: continue
                    if (localEndpoint(response.address, uri)) addresses[response.address] = uri
                }
            }
            // A silent SSDP responder must not hold up the whole list for an extra timeout per TV.
            val workers = Dispatchers.IO.limitedParallelism(3)
            addresses
                .map { (peer, uri) ->
                    async(workers) {
                        ensureActive()
                        runCatching { describe(network, peer, uri, started + 4200) }.getOrNull()
                    }
                }
                .awaitAll()
                .filterNotNull()
        }

        private fun describe(
            network: Network,
            peer: InetAddress,
            uri: URI,
            deadline: Long,
        ): Receiver {
            val xml = request(network, peer, uri, deadline = deadline)
            fun endpoint(name: String, field: String = "controlURL"): URI? {
                val service =
                    xml.split("<service>").firstOrNull {
                        it.substringBefore("</service>")
                            .field("serviceType")
                            ?.contains(":$name:") == true
                    } ?: return null
                return service
                    .substringBefore("</service>")
                    .field(field)
                    ?.let { runCatching { uri.resolve(it) }.getOrNull() }
                    ?.takeIf { localEndpoint(peer, it) }
            }
            val av = requireNotNull(endpoint("AVTransport"))
            return Receiver(
                receiverLabel(xml.field("friendlyName").orEmpty()).ifBlank { "DLNA" },
                Protocol.DLNA,
                peer,
                av.port.takeIf { it > 0 } ?: 80,
                av,
                endpoint("RenderingControl"),
                controlsDescription = endpoint("RenderingControl", "SCPDURL"),
                network = network,
            )
        }

        // Restrict both the device description and every advertised service to the SSDP peer.
        internal fun localEndpoint(peer: InetAddress, url: URI) =
            peer is Inet4Address &&
                peer.isSiteLocalAddress &&
                url.host == peer.hostAddress &&
                url.scheme == "http" &&
                url.userInfo == null &&
                (url.port == -1 || url.port in 1..65535)

        private fun request(
            network: Network?,
            peer: InetAddress,
            url: URI,
            soap: String? = null,
            body: String = "",
            deadline: Long = Long.MAX_VALUE,
        ): String {
            require(localEndpoint(peer, url))
            val end = minOf(deadline, SystemClock.elapsedRealtime() + 3200)
            fun remaining(max: Int): Int {
                val ms = end - SystemClock.elapsedRealtime()
                if (ms <= 0) throw SocketTimeoutException()
                return minOf(max.toLong(), ms).toInt()
            }
            val port = url.port.takeIf { it > 0 } ?: 80
            val path = url.rawPath.ifEmpty { "/" } + (url.rawQuery?.let { "?$it" } ?: "")
            val method = if (soap == null) "GET" else "POST"
            val headers =
                if (soap == null) ""
                else
                    "Content-Type: text/xml; charset=utf-8\r\nSOAPAction: \"$soap\"\r\nContent-Length: ${body.toByteArray().size}\r\n"
            // DLNA opens a new connection per command. Never follow a changed default route.
            return requireNotNull(network).socketFactory.createSocket().use { socket ->
                socket.connect(InetSocketAddress(peer, port), remaining(1200))
                val request =
                    "$method $path HTTP/1.0\r\nHost: ${peer.hostAddress}:$port\r\n${headers}Connection: close\r\n\r\n$body"
                socket.getOutputStream().write(request.toByteArray())
                val input = socket.getInputStream()
                val limit = 256 * 1024
                var bytes = ByteArray(8192)
                var used = 0
                var bodyOffset = -1
                var expected: Int? = null
                while (used < (expected ?: limit)) {
                    if (used == bytes.size) bytes = bytes.copyOf(expected ?: bytes.size * 2)
                    socket.soTimeout = remaining(2000)
                    val n = input.read(bytes, used, minOf(expected ?: limit, bytes.size) - used)
                    if (n < 0) break
                    used += n
                    if (bodyOffset >= 0) continue
                    val prefix = String(bytes, 0, minOf(8192, used), Charsets.ISO_8859_1)
                    val split = prefix.indexOf("\r\n\r\n")
                    if (split < 0) {
                        if (used >= 8192) throw IOException("Oversized renderer headers")
                        continue
                    }
                    val headers = prefix.take(split).lineSequence()
                    if (headers.first().substringAfter(' ').substringBefore(' ') != "200")
                        throw SoapFault()
                    bodyOffset = split + 4
                    val length =
                        headers
                            .firstOrNull { it.startsWith("Content-Length:", true) }
                            ?.substringAfter(':')
                            ?.trim()
                            ?.toIntOrNull()
                    if (length != null) {
                        require(length in 0..(limit - bodyOffset))
                        expected = bodyOffset + length
                    }
                }
                if (
                    bodyOffset < 0 ||
                        (expected != null && used < expected) ||
                        (expected == null && used == limit)
                )
                    throw IOException("Incomplete renderer response")
                String(bytes, bodyOffset, (expected ?: used) - bodyOffset, Charsets.UTF_8)
            }
        }
    }
}
