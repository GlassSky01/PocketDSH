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

    private external fun grep(root: String, base: String, pattern: String, include: String,
                              prefix: String, thread: Thread): String?

    fun run(storage: WorkspaceStorage, base: String, global: Boolean, args: JSONObject): String? {
        val path = when (storage) {
            is LocalHomeStorage -> storage.runtimeDirectory()
            is DocumentWorkspaceStorage -> storage.searchDirectory()
            else -> null
        } ?: return null
        val pattern = args.getString("pattern")
        require(pattern.isNotEmpty()) { "INVALID_ARGUMENT: pattern is required." }
        if (base != "." && workspacePath(base).any { it in setOf(".git", ".hg", ".svn") }) return null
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
        return grep(path, base, pattern, args.optString("include"), if (global) "~/.dsh/" else "",
            Thread.currentThread())
    }
}
