package app.pocketdsh

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/** Read individual objects from self-contained SHA-1 packs (Git index v2).
 * Keep the index, not the pack, in memory. Verify each reconstructed object
 * against the requested ID before exposing it as a loose object to the worker.
 */
internal class GitPack(
    bytes: ByteArray,
    private val open: () -> InputStream,
    private val active: () -> Unit,
) {
    private val index = ByteBuffer.wrap(bytes)
    private val count: Int

    init {
        require(bytes.size >= 1072 && index.getInt(0) == 0xff744f63.toInt() && index.getInt(4) == 2) {
            "Expected Git pack index version 2."
        }
        count = index.getInt(1028)
        require(count in 0..500_000 && 1072 + 28 * count <= bytes.size)
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update(bytes, 0, bytes.size - 20)
        check(digest.digest().contentEquals(bytes.copyOfRange(bytes.size - 20, bytes.size))) {
            "Invalid Git pack index checksum."
        }
    }

    private fun offset(oid: ByteArray): Long? {
        var low = 0
        var high = count
        while (low < high) {
            val pos = (high + low) ushr 1
            var cmp = 0
            for (i in oid.indices) {
                cmp = (index.get(1032 + 20 * pos + i).toInt() and 255) - (oid[i].toInt() and 255)
                if (cmp != 0) break
            }
            if (cmp == 0) {
                val value = index.getInt(1032 + 24 * count + 4 * pos)
                if (value >= 0) return value.toLong()
                val slot = value and Int.MAX_VALUE
                require(slot < (index.limit() - 1072 - 28 * count) / 8)
                return index.getLong(1032 + 28 * count + 8 * slot)
            }
            if (cmp < 0) low = pos + 1 else high = pos
        }
        return null
    }

    private data class Item(val type: String, val data: ByteArray)

    fun loose(oid: String): ByteArray? {
        val id = ByteArray(20) { oid.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        var position = offset(id) ?: return null
        val chain = ArrayDeque<ByteArray>()
        val visited = mutableSetOf<Long>()
        var total = 0
        var item: Item? = null
        while (item == null) {
            active()
            require(position >= 12 && visited.size <= 64 && visited.add(position)) { "Invalid Git delta chain." }
            DataInputStream(open()).use { source ->
                require(source.readInt() == 0x5041434b && source.readInt() in 2..3 && source.readInt() == count) {
                    "Git pack header does not match index."
                }
                var skip = position - 12
                while (skip > 0) {
                    active()
                    val step = source.skip(skip)
                    if (step > 0) skip -= step else {
                        check(source.read() >= 0) { "Truncated Git pack." }
                        skip--
                    }
                }
                val header = source.readUnsignedByte()
                val kind = (header shr 4) and 7
                val size = (header and 15) + if (header >= 128) source.number(MAX_OBJECT / 16) * 16 else 0
                total += size
                require(size <= MAX_OBJECT && total <= 16_777_216) { "[limit] Packed object is too large." }
                when (kind) {
                    6 -> {
                        var b = source.readUnsignedByte()
                        var back = (b and 127).toLong()
                        while (b >= 128) {
                            require(back < Long.MAX_VALUE / 128)
                            b = source.readUnsignedByte()
                            back = ((back + 1) shl 7) or (b and 127).toLong()
                        }
                        require(back in 1 until position)
                        position -= back
                    }
                    7 -> position = checkNotNull(offset(ByteArray(20).also { source.readFully(it) })) {
                        "Missing base object in Git pack."
                    }
                    else -> require(kind in 1..4)
                }
                val content = ByteArray(size)
                InflaterInputStream(source).use { stream ->
                    var n = 0
                    while (n < size) {
                        active()
                        val read = stream.read(content, n, minOf(size - n, 32768))
                        check(read > 0) { "Truncated packed object." }
                        n += read
                    }
                    check(stream.read() == -1) { "Incorrect packed object length." }
                }
                if (kind >= 6) chain.add(content)
                else item = Item(listOf("", "commit", "tree", "blob", "tag")[kind], content)
            }
        }
        val (type, base) = checkNotNull(item)
        var data = base
        while (chain.isNotEmpty()) {
            active()
            data = delta(data, chain.removeLast())
        }
        require(gitDigest(type, data.size.toLong()).digest(data).contentEquals(id)) { "Wrong packed Git object ID." }
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed).use {
            it.write("$type ${data.size}\u0000".toByteArray())
            it.write(data)
        }
        return compressed.toByteArray()
    }

    private fun DataInputStream.number(max: Int): Int {
        var value = 0
        for (shift in 0..21 step 7) {
            val b = readUnsignedByte()
            value = value or ((b and 127) shl shift)
            require(value <= max) { "[limit] Packed object is too large." }
            if (b < 128) return value
        }
        error("Invalid Git pack length.")
    }

    private fun delta(base: ByteArray, instructions: ByteArray): ByteArray {
        val source = DataInputStream(ByteArrayInputStream(instructions))
        require(source.number(MAX_OBJECT) == base.size)
        val result = ByteArray(source.number(MAX_OBJECT))
        var pos = 0
        while (source.available() > 0) {
            val op = source.readUnsignedByte()
            require(op != 0)
            if (op < 128) {
                require(op <= result.size - pos)
                source.readFully(result, pos, op)
                pos += op
            } else {
                fun field(mask: Int) = if (op and mask != 0) source.readUnsignedByte() else 0
                val start = field(1) or (field(2) shl 8) or (field(4) shl 16) or (field(8) shl 24)
                val size = field(16) or (field(32) shl 8) or (field(64) shl 16)
                val length = if (size == 0) 65536 else size
                require(start in 0..base.size && length <= base.size - start && length <= result.size - pos)
                base.copyInto(result, pos, start, start + length)
                pos += length
            }
        }
        check(pos == result.size) { "Truncated Git delta." }
        return result
    }

    private companion object {
        const val MAX_OBJECT = 4_194_304
    }
}
