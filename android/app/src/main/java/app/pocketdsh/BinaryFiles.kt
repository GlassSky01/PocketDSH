package app.pocketdsh

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64

/** Hash the complete file even for a metadata-only read. Only the selected
 * byte window needs to be retained or sent to the model. */
internal object BinaryFiles {
    const val FILE_LIMIT = 16_777_216
    const val WINDOW_LIMIT = 4096
    const val WRITE_LIMIT = 65_536

    data class Window(val size: Int, val hash: ByteArray, val bytes: ByteArray, val nextOffset: Int?)

    fun number(value: Any?, key: String): Int {
        require(value is Number && value.toInt() in 0..FILE_LIMIT && value.toInt().toDouble() == value.toDouble()) {
            "INVALID_ARGUMENT: invalid $key."
        }
        return value.toInt()
    }

    fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun decode(data: String, limit: Int = WRITE_LIMIT): ByteArray {
        require(data.length <= (limit + 2) / 3 * 4) { "FS_TOO_LARGE: maximum $limit decoded bytes." }
        val bytes = try {
            Base64.getDecoder().decode(data)
        } catch (_: IllegalArgumentException) {
            error("INVALID_ARGUMENT: expected standard padded Base64.")
        }
        require(bytes.size <= limit) { "FS_TOO_LARGE: maximum $limit decoded bytes." }
        require(encode(bytes) == data) { "INVALID_ARGUMENT: expected standard padded Base64." }
        return bytes
    }

    fun read(input: InputStream, offset: Int, limit: Int, active: () -> Unit): Window {
        require(offset in 0..FILE_LIMIT && limit in 0..WINDOW_LIMIT) {
            "INVALID_ARGUMENT: offset must be non-negative and limit must be 0..4096."
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val chunk = ByteArrayOutputStream(limit)
        val buffer = ByteArray(32_768)
        var total = 0
        while (true) {
            active()
            val count = input.read(buffer)
            if (count < 0) break
            require(total + count <= FILE_LIMIT) { "FS_TOO_LARGE: file exceeds 16 MiB." }
            digest.update(buffer, 0, count)
            val start = maxOf(total, offset)
            val end = minOf(total + count, offset + limit)
            if (end > start) chunk.write(buffer, start - total, end - start)
            total += count
        }
        require(offset <= total) { "INVALID_ARGUMENT: offset is past the end of the file." }
        val next = (offset + chunk.size()).takeIf { limit > 0 && it < total }
        return Window(total, digest.digest(), chunk.toByteArray(), next)
    }

    fun patch(before: ByteArray?, bytes: ByteArray, offset: Int?): ByteArray {
        require(bytes.size <= WRITE_LIMIT) { "FS_TOO_LARGE: write exceeds 64 KiB." }
        if (offset == null) return bytes
        val size = before?.size ?: 0
        require(offset in 0..size) { "INVALID_ARGUMENT: offset must be within the current file or at EOF." }
        val next = maxOf(size, offset + bytes.size)
        require(next <= FILE_LIMIT) { "FS_TOO_LARGE: file exceeds 16 MiB." }
        val result = before?.copyOf(next) ?: ByteArray(next)
        bytes.copyInto(result, offset)
        return result
    }
}
