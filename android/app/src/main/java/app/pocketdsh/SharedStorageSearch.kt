package app.pocketdsh

import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.ArrayDeque

internal fun scanSharedFiles(root: Path, start: Path, ensureActive: () -> Unit, onFile: (Path) -> Boolean): Boolean {
    val queue = ArrayDeque<Pair<Path, Int>>()
    queue.add(start to 0)
    var seen = 0
    var complete = true
    while (queue.isNotEmpty()) {
        val (dir, depth) = queue.removeFirst()
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) continue
        try {
            Files.newDirectoryStream(dir).use { stream ->
                for (entry in stream) {
                    if (seen++ >= 8000) return false
                    ensureActive()
                    if (isPrivateStoragePath(root.relativize(entry).toString().split('/'))) continue
                    if (Files.isRegularFile(entry, NOFOLLOW_LINKS) && !onFile(entry)) return false
                    if (Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                        if (depth < 16) queue.add(entry to depth + 1) else complete = false
                    }
                }
            }
        } catch (_: IOException) {
            complete = false
        } catch (_: DirectoryIteratorException) {
            complete = false
        }
    }
    return complete
}

internal fun isPrivateStoragePath(parts: List<String>): Boolean =
    parts.firstOrNull().equals("Android", ignoreCase = true) &&
        (parts.getOrNull(1).equals("data", ignoreCase = true) || parts.getOrNull(1).equals("obb", ignoreCase = true))
