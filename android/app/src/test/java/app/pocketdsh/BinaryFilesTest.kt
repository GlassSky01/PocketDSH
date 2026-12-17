package app.pocketdsh

import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

class BinaryFilesTest {
    @Test fun rangeAcrossBufferBoundaryStillHashesTheWholeFile() {
        val file = ByteArray(100_000) { (it * 199).toByte() }
        val expected = MessageDigest.getInstance("SHA-256").digest(file)
        for ((offset, limit) in listOf(0 to 0, 0 to 4096, 32767 to 2, 65534 to 4021, 99999 to 23, file.size to 1)) {
            val result = BinaryFiles.read(file.inputStream(), offset, limit) {}
            assertEquals(file.size, result.size)
            assertArrayEquals(expected, result.hash)
            val end = minOf(file.size, offset + limit)
            assertArrayEquals(file.copyOfRange(offset, end), result.bytes)
            assertEquals(end.takeIf { it < file.size && limit > 0 }, result.nextOffset)
        }
    }

    @Test fun readChecksBoundsAndCancellationEvenWithoutOutput() {
        for ((offset, limit) in listOf(-1 to 1, 0 to -1, 0 to 4097, 7 to 1, Int.MAX_VALUE to 0)) {
            assertThrows(IllegalArgumentException::class.java) {
                BinaryFiles.read(ByteArray(6).inputStream(), offset, limit) {}
            }
        }
        var checks = 0
        assertThrows(IllegalStateException::class.java) {
            BinaryFiles.read(ByteArray(100_000).inputStream(), 0, 0) { if (++checks > 1) error("cancelled") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinaryFiles.read(ByteArray(BinaryFiles.FILE_LIMIT + 1).inputStream(), 0, 1) {}
        }
    }

    @Test fun strictBase64RejectsWhitespaceMissingPaddingNonzeroTrailingBitsAndOversizedData() {
        val bytes = ByteArray(BinaryFiles.WRITE_LIMIT) { it.toByte() }
        assertArrayEquals(bytes, BinaryFiles.decode(BinaryFiles.encode(bytes)))
        assertEquals(0, BinaryFiles.decode("").size)
        for (invalid in listOf("!!", "AA", "AA=", "AB==", "AA==\n", "AA== ", "AAB=", "-_8=", "AA===",
            BinaryFiles.encode(bytes + 0.toByte()))) {
            assertThrows(RuntimeException::class.java) { BinaryFiles.decode(invalid) }
        }
    }

    @Test fun writesReplacePatchAndAppendWithoutHolesOrMutatingTheOriginal() {
        val previous = byteArrayOf(1, 0, -1, 7)
        val part = byteArrayOf(0, -127)
        assertArrayEquals(part, BinaryFiles.patch(null, part, 0))
        assertArrayEquals(part, BinaryFiles.patch(previous, part, null))
        assertArrayEquals(byteArrayOf(1, 0, -127, 7), BinaryFiles.patch(previous, part, 1))
        assertArrayEquals(previous + part, BinaryFiles.patch(previous, part, 4))
        assertArrayEquals(byteArrayOf(1, 0, -1, 7), previous)
        for (offset in listOf(-1, 5, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { BinaryFiles.patch(previous, part, offset) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            BinaryFiles.patch(ByteArray(BinaryFiles.FILE_LIMIT), part, BinaryFiles.FILE_LIMIT - 1)
        }
    }
}
