package app.pocketdsh

import android.os.Build
import android.os.Environment
import java.io.File
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

/** Read-only tools for primary shared storage, independent of the selected workspaces. */
internal class SharedStorageFiles(private val ensureActive: () -> Unit) {
    fun search(query: String, directory: String, mode: String): String =
        boundedSearch(ensureActive) { checkActive -> search(query, directory, mode, checkActive) }

    private fun search(query: String, directory: String, mode: String, checkActive: () -> Unit): String {
        val name = query.trim()
        require(name.isNotEmpty() && name.length <= 256) { "Enter a search term of up to 256 characters." }
        require(mode == "name" || mode == "text") { "Search mode must be name or text." }
        val root = sharedRoot()
        val start = if (directory == ".") root else resolve(root, directory)
        check(Files.isDirectory(start.toPath(), NOFOLLOW_LINKS)) { "Shared folder is unavailable." }
        val matches = mutableListOf<Pair<Long, String>>()
        var textsRead = 0
        val complete = scanSharedFiles(root.toPath(), start.toPath(), checkActive) { path ->
            val relative = root.toPath().relativize(path).toString()
            if (relative.length > 1024) return@scanSharedFiles true
            if (mode == "name") {
                if (path.fileName.toString().contains(name, ignoreCase = true)) {
                    val modified = runCatching { Files.getLastModifiedTime(path, NOFOLLOW_LINKS) }.getOrNull()
                    matches.add((modified?.toMillis() ?: 0) to relative)
                }
            } else {
                if (!looksLikeText(path)) return@scanSharedFiles true
                if (textsRead++ >= 200) return@scanSharedFiles false
                findTextMatches(root, relative, name, matches)
                if (matches.size >= 60) return@scanSharedFiles false
            }
            true
        }
        checkAccess()
        val shown = matches.sortedByDescending { it.first }.take(60).joinToString("\n") { (modified, line) ->
            if (mode == "name" && modified > 0) line + "\t" + java.time.Instant.ofEpochMilli(modified) else line
        }.ifEmpty { "No matching files." }
        return if (complete && matches.size <= 60 && shown.length <= 32_000) shown
        else shown.take(32_000) + "\n[Search limited. Try a more specific folder or query.]"
    }

    fun readText(path: String): String {
        val file = resolve(sharedRoot(), path).toPath()
        check(Files.isRegularFile(file, NOFOLLOW_LINKS)) { "Shared file is unavailable." }
        checkAccess()
        val text = try {
            readFile(file)
        } catch (_: java.nio.charset.CharacterCodingException) {
            error("The shared file is not UTF-8 text.")
        } catch (_: java.io.IOException) {
            error("The shared file could not be opened.")
        }
        checkAccess()
        return if (text.length > 32_000) text.take(32_000) + "\n[Output truncated]" else text
    }

    private fun findTextMatches(root: File, relative: String, term: String, matches: MutableList<Pair<Long, String>>) {
        checkAccess()
        val text = runCatching { readFile(resolve(root, relative).toPath()) }.getOrNull() ?: return
        text.lineSequence().forEachIndexed { index, line ->
            if (line.contains(term, ignoreCase = true)) matches.add(0L to "$relative:${index + 1}: ${line.take(240)}")
            if (matches.size >= 60) return
        }
    }

    private fun readFile(file: Path): String =
        Channels.newInputStream(Files.newByteChannel(file, READ, NOFOLLOW_LINKS)).use(WorkspaceFiles::readText)

    private fun looksLikeText(file: Path): Boolean =
        file.fileName.toString().substringAfterLast('.', "").lowercase() in textExtensions

    private fun resolve(root: File, relative: String): File {
        val parts = relative.split('/')
        require(relative.length <= 1024 && parts.size <= 32 && parts.all(::validPathPart)) {
            "Provide a path relative to primary shared storage."
        }
        require(!isPrivateStoragePath(parts)) {
            "Android app-private directories are unavailable."
        }
        var current = root
        for (part in parts) {
            current = File(current, part)
            check(!Files.isSymbolicLink(current.toPath())) { "Symbolic links are unavailable." }
        }
        check(current.canonicalFile.toPath().startsWith(root.toPath())) { "Path is outside shared storage." }
        return current
    }

    @Suppress("DEPRECATION")
    private fun sharedRoot(): File {
        checkAccess()
        return Environment.getExternalStorageDirectory().canonicalFile
    }

    private fun checkAccess() {
        ensureActive()
        check(isGranted()) { "Enable shared storage access in PocketDSH settings." }
    }

    companion object {
        private val textExtensions = setOf("txt", "md", "log", "json", "xml", "csv", "yaml", "yml", "ini", "toml", "conf", "sql", "kt", "java", "py", "js", "ts", "html", "css")
        fun isGranted(): Boolean = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()
    }
}
