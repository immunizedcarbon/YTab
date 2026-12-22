package de.ytab.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import io.github.biolend83.castwire.Castwire
import java.net.*
import kotlinx.coroutines.*

internal suspend fun findReceivers(
    app: Context,
    wire: Castwire,
    castOnly: Boolean,
    onFound: (Receiver) -> Unit,
): List<Receiver> =
    withContext(Dispatchers.IO) {
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        val network = connectivity.activeNetwork ?: return@withContext emptyList()
        val wifi =
            app.getSystemService(WifiManager::class.java).createMulticastLock("YTab:discovery")
        wifi.acquire()
        try {
            // Android NSD also resolves cached announcements and the friendly-name TXT field.
            val google = async { services(app, Protocol.Cast, network, onFound) }
            val raw = async {
                val results =
                    try {
                        wire.discover(3100)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: SecurityException) {
                        throw e
                    } catch (_: Exception) {
                        // Keep NSD and SSDP results when multicast discovery is unavailable.
                        emptyList()
                    }
                results.mapNotNull { item ->
                    val ip = localIPv4(item.host) ?: return@mapNotNull null
                    if (!item.hasVideo || item.port !in 1..65535) return@mapNotNull null
                    Receiver(
                        receiverLabel(item.name).ifBlank { Protocol.Cast.name },
                        Protocol.Cast,
                        ip,
                        item.port,
                        model = receiverLabel(item.model),
                        network = network,
                    )
                }
            }
            val fast = async {
                if (castOnly) emptyList() else services(app, Protocol.FCast, network, onFound)
            }
            val dlna = async {
                if (castOnly) emptyList()
                else
                    try {
                        Dlna.discover(network)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
            }
            val results = google.await() + raw.await() + fast.await() + dlna.await()
            if (network != connectivity.activeNetwork) return@withContext emptyList()
            results.distinctBy { it.address to it.protocol }.sortedBy { it.name.lowercase() }
        } finally {
            wifi.release()
        }
    }

/** A network announcement is untrusted display text, including its fallback service name. */
internal fun receiverLabel(raw: String): String = buildString {
    val points = raw.codePoints().iterator()
    while (points.hasNext() && length < 100) {
        val point = points.nextInt()
        when (Character.getType(point)) {
            Character.CONTROL.toInt(),
            Character.FORMAT.toInt(),
            Character.SURROGATE.toInt(),
            Character.LINE_SEPARATOR.toInt(),
            Character.PARAGRAPH_SEPARATOR.toInt() -> continue
        }
        if (length + Character.charCount(point) > 100) break
        appendCodePoint(point)
    }
}
    .trim()

/** Require a literal address, without resolving a name advertised by another LAN client. */
internal fun localIPv4(address: String): InetAddress? {
    if (address.length !in 7..15) return null
    val parts = address.split('.')
    if (parts.size != 4) return null
    val bytes = ByteArray(4)
    for ((i, part) in parts.withIndex()) {
        if (part.length !in 1..3 || part.any { it !in '0'..'9' }) return null
        bytes[i] = part.toInt().takeIf { it <= 255 }?.toByte() ?: return null
    }
    return InetAddress.getByAddress(bytes).takeIf { it.isSiteLocalAddress }
}

private suspend fun services(
    app: Context,
    protocol: Protocol,
    network: Network,
    onFound: (Receiver) -> Unit,
): List<Receiver> =
    withContext(Dispatchers.Main.immediate) {
        val nsd = app.getSystemService(NsdManager::class.java)
        val type = if (protocol == Protocol.Cast) "_googlecast._tcp." else "_fcast._tcp."
        val found = mutableMapOf<String, Receiver>()
        val registered = mutableMapOf<String, NsdManager.ServiceInfoCallback>()
        var closed = false
        val listener =
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(type: String) = Unit

                override fun onDiscoveryStopped(type: String) = Unit

                override fun onStartDiscoveryFailed(type: String, error: Int) = Unit

                override fun onStopDiscoveryFailed(type: String, error: Int) = Unit

                override fun onServiceLost(service: NsdServiceInfo) {
                    val key = service.serviceName
                    found.remove(key)
                    registered.remove(key)?.let {
                        releaseSafely { nsd.unregisterServiceInfoCallback(it) }
                    }
                }

                override fun onServiceFound(service: NsdServiceInfo) {
                    val key = service.serviceName
                    if (closed || registered.size >= 24 || key in registered) return
                    val info =
                        object : NsdManager.ServiceInfoCallback {
                            override fun onServiceInfoCallbackRegistrationFailed(error: Int) = Unit

                            override fun onServiceInfoCallbackUnregistered() = Unit

                            override fun onServiceLost() {
                                found.remove(key)
                            }

                            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                                if (closed || serviceInfo.port !in 1..65535) return
                                val address =
                                    serviceInfo.hostAddresses.firstOrNull {
                                        it is Inet4Address && it.isSiteLocalAddress
                                    } ?: return
                                fun attr(field: String) =
                                    receiverLabel(
                                        serviceInfo.attributes[field]
                                            ?.toString(Charsets.UTF_8)
                                            .orEmpty()
                                    )
                                if (
                                    protocol == Protocol.Cast &&
                                        attr("ca").toIntOrNull()?.and(1) == 0
                                )
                                    return
                                val result =
                                    Receiver(
                                        attr("fn")
                                            .ifBlank { receiverLabel(key) }
                                            .ifBlank { protocol.name },
                                        protocol,
                                        address,
                                        serviceInfo.port,
                                        model = attr("md"),
                                        idle = attr("st").toIntOrNull()?.let { it == 0 },
                                        network = network,
                                    )
                                if (found.put(key, result) != result) onFound(result)
                            }
                        }
                    try {
                        nsd.registerServiceInfoCallback(service, app.mainExecutor, info)
                        registered[key] = info
                    } catch (_: RuntimeException) {
                        // Discovery continues for the remaining services and the multicast path.
                    }
                }
            }
        try {
            nsd.discoverServices(
                type,
                NsdManager.PROTOCOL_DNS_SD,
                network,
                app.mainExecutor,
                listener,
            )
            delay(3200)
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            // Castwire's multicast path can still be available.
        } finally {
            closed = true
            releaseSafely { nsd.stopServiceDiscovery(listener) }
            registered.values.toList().forEach {
                releaseSafely { nsd.unregisterServiceInfoCallback(it) }
            }
        }
        found.values.toList()
    }
