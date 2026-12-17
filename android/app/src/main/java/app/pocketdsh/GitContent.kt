package app.pocketdsh

import java.io.ByteArrayOutputStream
import java.security.MessageDigest

internal fun ByteArray.gitHex(): String {
    val digits = "0123456789abcdef"
    return buildString(size * 2) {
        for (byte in this@gitHex) {
            append(digits[byte.toInt() shr 4 and 15])
            append(digits[byte.toInt() and 15])
        }
    }
}

internal fun gitDigest(type: String, size: Long): MessageDigest =
    MessageDigest.getInstance("SHA-1").apply { update("$type $size\u0000".toByteArray()) }

/** Only retain the object ID of unchanged work files, never their complete contents. */
internal class GitContent(private val files: ShellFiles, private val active: () -> Unit) {
    private val hashes = mutableMapOf<ShellPath, String>()
    private var bytes = 0L
    private val buffer = ByteArray(32768)

    fun hash(file: ShellPath): String = hashes.getOrPut(file) {
        val storage = files.reader(file.root)
        val expected = storage.byteSize(file.path)
        require(expected == null || expected in 0..MAX_BLOB) { "[limit] Work file exceeds 32 MiB." }
        val streamHash = expected?.let { gitDigest("blob", it) }
        val unknown = if (expected == null) ByteArrayOutputStream() else null
        var size = 0L
        storage.open(file.path).use { input ->
            while (true) {
                active()
                val count = input.read(buffer)
                if (count < 0) break
                size += count
                bytes += count
                require(bytes <= 268_435_456 && size <= MAX_BLOB && (expected != null || size <= 4_194_304)) {
                    "[limit] Work file scan exceeded its byte limit."
                }
                if (streamHash != null) streamHash.update(buffer, 0, count)
                else checkNotNull(unknown).write(buffer, 0, count)
            }
        }
        check(expected == null || expected == size) { "File changed during scan: " + file.label }
        (streamHash?.digest() ?: gitDigest("blob", size).digest(checkNotNull(unknown).toByteArray())).gitHex()
    }

    // Status and branch planning stream some work files without ever asking
    // for their bytes. Re-read those inputs from the new post-approval view,
    // with a separate bounded scan, before changing the repository.
    fun verifyUnloaded(loaded: Set<ShellPath>) {
        val current = GitContent(files, active)
        for ((file, hash) in hashes) {
            if (file in loaded) continue
            active()
            check(files.reader(file.root).exists(file.path) && current.hash(file) == hash) {
                "Git input changed: " + file.label
            }
        }
    }

    fun verify(file: ShellPath, data: ByteArray?) {
        val expected = hashes[file] ?: return
        check(data != null && gitDigest("blob", data.size.toLong()).digest(data).gitHex() == expected) {
            "Git input changed: " + file.label
        }
    }

    companion object {
        const val MAX_BLOB = 33_554_432L
    }
}
