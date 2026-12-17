package app.pocketdsh

import org.json.JSONObject
import java.io.File

internal object NativeSearch {
    private val loaded by lazy {
        try {
            System.loadLibrary("pdsh_search")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    private external fun search(root: String, base: String, pattern: String, include: String,
                                prefix: String, thread: Thread, glob: Boolean): ByteArray?

    private external fun compile(pattern: String, include: String, glob: Boolean): Long
    private external fun release(id: Long)
    private external fun rules(id: Long, dir: String, priority: Int, body: String)
    private external fun select(id: Long, dir: String, relative: String, names: String): ByteArray
    private external fun scan(id: Long, input: java.io.InputStream, thread: Thread): ByteArray

    class Provider(private val id: Long) : AutoCloseable {
        fun ignore(dir: String, priority: Int, body: String) = rules(id, dir, priority, body)
        fun filter(dir: String, relative: String, names: List<String>): List<String> {
            if (names.isEmpty()) return emptyList()
            val mask = select(id, dir, relative, names.joinToString("\n"))
            check(mask.size == names.size)
            return names.filterIndexed { index, _ -> mask[index].toInt() != 0 }
        }
        fun grep(input: java.io.InputStream): String =
            scan(id, input, Thread.currentThread()).toString(Charsets.UTF_8)
        override fun close() = release(id)
    }

    fun provider(pattern: String, include: String, glob: Boolean): Provider? =
        if (loaded) Provider(compile(pattern, include, glob)) else null

    fun run(storage: WorkspaceStorage, base: String, global: Boolean, args: JSONObject, glob: Boolean = false): String? {
        val path = when (storage) {
            is LocalHomeStorage -> storage.runtimeDirectory()
            is DocumentWorkspaceStorage -> storage.searchDirectory()
            else -> null
        } ?: return null
        val pattern = args.getString("pattern")
        require(pattern.isNotEmpty()) { "INVALID_ARGUMENT: pattern is required." }
        if (base != "." && workspacePath(base).any { it in vcsNames(glob) }) return null
        if (!loaded) return null
        val root = File(path)
        val start = if (base == ".") root else File(root, base)
        try {
            if (root.canonicalFile != root || start.canonicalFile != start || !start.canRead()) return null
        } catch (_: java.io.IOException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        if (glob && !start.isDirectory) return null
        return search(path, base, pattern, args.optString("include"), if (global) "~/.dsh/" else "",
            Thread.currentThread(), glob)?.toString(Charsets.UTF_8)
    }
}
