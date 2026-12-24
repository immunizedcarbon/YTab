package de.ytab.youtube.sabr

import java.io.IOException
import okio.Buffer
import okio.BufferedSource

/** UMP uses a leading length prefix. Its nested protobuf messages instead use LEB128. */
private fun BufferedSource.uint(): Int {
    val first = readByte().toInt() and 255
    val count =
        when {
            first < 128 -> return first
            first < 192 -> 1
            first < 224 -> 2
            first < 240 -> 3
            else -> return readIntLe().also { if (it < 0) throw IOException("UMP size overflow") }
        }
    var value = first and (127 shr count)
    repeat(count) { value = value or ((readByte().toInt() and 255) shl (7 - count + it * 8)) }
    return value
}

/** The entire payload is buffered. Consume it before reading the next part. */
internal class Part(val type: Int, val size: Int, private val source: BufferedSource) {
    fun readPayload() = source.readByteArray(size.toLong())
}

internal fun BufferedSource.part(): Part {
    val type = uint()
    val size = uint()
    val limit = if (type == 21) 4 * 1024 * 1024 else 512 * 1024
    if (size > limit) throw IOException("UMP part too large")
    require(size.toLong())
    return Part(type, size, this)
}

private fun Buffer.varint(): Long {
    var value = 0L
    for (shift in 0..63 step 7) {
        val byte = readByte().toInt() and 255
        if (shift == 63 && byte > 1) throw IOException("Protobuf overflow")
        value = value or ((byte and 127).toLong() shl shift)
        if (byte < 128) return value
    }
    throw IOException("Invalid protobuf varint")
}

internal class Proto(bytes: ByteArray) {
    private class Field(val id: Int, val number: Long?, val bytes: ByteArray?)

    private val fields = mutableListOf<Field>()

    init {
        val input = Buffer().write(bytes)
        while (!input.exhausted()) {
            val tag = input.varint()
            if (tag !in 8..0xffffffffL || fields.size >= 4096)
                throw IOException("Invalid protobuf message")
            val id = (tag ushr 3).toInt()
            when (tag.toInt() and 7) {
                0 -> fields += Field(id, input.varint(), null)
                1 -> input.skip(8)
                2 -> {
                    val size = input.varint()
                    if (size !in 0..input.size) throw IOException("Truncated protobuf field")
                    fields += Field(id, null, input.readByteArray(size))
                }
                5 -> input.skip(4)
                else -> throw IOException("Invalid protobuf wire type")
            }
        }
    }

    fun number(id: Int, default: Long = 0) = fields.firstOrNull { it.id == id }?.number ?: default

    fun bytes(id: Int) = fields.firstOrNull { it.id == id }?.bytes

    fun text(id: Int) = bytes(id)?.decodeToString().orEmpty()

    fun message(id: Int) = bytes(id)?.let(::Proto)

    fun messages(id: Int) = fields.filter { it.id == id }.mapNotNull { it.bytes?.let(::Proto) }

    fun integers(id: Int) = buildSet {
        for (field in fields) {
            if (field.id != id) continue
            field.number?.let { add(it.toInt()) }
            field.bytes?.let { raw ->
                val packed = Buffer().write(raw)
                while (!packed.exhausted()) {
                    if (size >= 256) throw IOException("Too many context IDs")
                    add(packed.varint().toInt())
                }
            }
        }
    }
}

internal fun encode(content: ProtoWriter.() -> Unit) = ProtoWriter().apply(content).result()

internal class ProtoWriter {
    private val out = Buffer()

    private fun varint(number: Long) {
        var rest = number
        while (rest ushr 7 != 0L) {
            out.writeByte(rest.toInt() or 128)
            rest = rest ushr 7
        }
        out.writeByte(rest.toInt())
    }

    fun int(id: Int, n: Long) {
        varint(8L * id)
        varint(n)
    }

    fun float(id: Int, n: Float) {
        varint(8L * id + 5)
        out.writeIntLe(n.toRawBits())
    }

    fun bytes(id: Int, data: ByteArray?) {
        if (data == null) return
        varint(8L * id + 2)
        varint(data.size.toLong())
        out.write(data)
    }

    fun text(id: Int, value: String) {
        if (value.isNotEmpty()) bytes(id, value.encodeToByteArray())
    }

    fun message(id: Int, content: ProtoWriter.() -> Unit) = bytes(id, encode(content))

    fun result(): ByteArray = out.readByteArray()
}
