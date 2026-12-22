// Castwire 0.1.0 does not expose RECEIVER_STATUS through CastSession. Keep the dependency on
// its internal wire API isolated here and compile against the pinned version in the catalog.
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package de.ytab.cast

import io.github.biolend83.castwire.internal.CastChannel
import java.io.Closeable
import kotlinx.serialization.json.JsonObject

/** Single connection for receiver and media messages. Never log device or media identifiers. */
internal interface CastLink : Closeable {
    fun listen(onMessage: (String, String, JsonObject) -> Unit, onClosed: () -> Unit)

    fun send(namespace: String, destination: String, body: JsonObject, withId: Boolean = true)

    suspend fun request(
        namespace: String,
        destination: String,
        body: JsonObject,
        timeoutMs: Long,
    ): JsonObject
}

internal class CastwireLink(device: Receiver) : CastLink {
    private val channel = CastChannel(requireNotNull(device.address.hostAddress), device.port)

    override fun listen(onMessage: (String, String, JsonObject) -> Unit, onClosed: () -> Unit) {
        channel.onMessage = onMessage
        channel.onClosed = { onClosed() }
        if (channel.closed) onClosed()
    }

    override fun send(namespace: String, destination: String, body: JsonObject, withId: Boolean) {
        channel.send(namespace, destination, body, withId)
    }

    override suspend fun request(
        namespace: String,
        destination: String,
        body: JsonObject,
        timeoutMs: Long,
    ) = channel.request(namespace, destination, body, timeoutMs)

    override fun close() = channel.close()
}
