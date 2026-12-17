package app.pocketdsh

import org.json.JSONObject
import java.nio.file.FileSystems
import java.nio.file.Paths

internal const val INCOMPLETE_SEARCH = "(Incomplete result: some paths could not be read, so some results are missing.)"

internal class SearchFailure(val code: String, detail: String, cause: Throwable? = null) :
    IllegalArgumentException("$code: $detail", cause)

internal fun validateSearch(tool: String, args: JSONObject) {
    fun invalid(reason: String): Nothing = throw SearchFailure("INVALID_ARGS", reason)
    val pattern = args.getString("pattern")
    if (pattern.isEmpty() || tool == "glob" && pattern.isBlank()) invalid("pattern must be a non-empty string")
    if (args.has("path") && args.getString("path").isBlank()) invalid("path must be a non-empty string when given")
    val include = args.optString("include")
    if (include.isEmpty()) return
    if (include.isBlank()) invalid("include must be a non-empty glob when given")
    if (include.startsWith('!')) invalid("include must be a positive glob filter")
    var level = 0
    for (ch in include) when (ch) {
        '{' -> level++
        '}' -> if (level > 0) level--
        ',' -> if (level == 0) invalid("include must be one glob, use {a,b} alternation for extensions")
    }
}

internal fun <T> searchPattern(tool: String, action: () -> T): T = try {
    action()
} catch (error: IllegalArgumentException) {
    val message = error.message.orEmpty()
    if (error is SearchFailure || message.startsWith("SEARCH_")) throw error
    throw SearchFailure("SEARCH_INVALID_PATTERN", "$tool pattern rejected: $message", error)
}

/** A search-local view of ignore rules. No workspace data survives the call. */
internal class SearchSelection(
    private val root: WorkspaceStorage, private val base: String, private val glob: Boolean,
    pattern: String, include: String, private val active: () -> Unit,
    private val native: NativeSearch.Provider?
) {
    private val excluded = vcsNames(glob)
    private val gitRoots = mutableSetOf<String>()
    private val overrides = if (native == null) (if (glob) pattern else include).takeIf { it.isNotEmpty() }?.let {
        searchPattern(if (glob) "glob" else "grep") { Rule(it.removePrefix("./")) }
    } else null
    private val fallback = mutableMapOf<String, Array<List<Rule>?>>()
    var warnings = 0
        private set

    // In a provider-only build the platform's glob implementation is used.
    private class Rule(line: String) {
        val negated = line.startsWith('!')
        private val folderOnly = line.endsWith('/')
        private val value = line.removePrefix("!").removeSuffix("/")
        private val pathPattern = '/' in value
        private val matchers = run {
            val text = value.removePrefix("/")
            val all = mutableSetOf(text)
            for (index in text.indices.reversed()) {
                if (text.startsWith("**/", index) && (index == 0 || text[index - 1] == '/')) {
                    require(all.size <= 32) { "Too many globstar segments." }
                    all.addAll(all.map { it.removeRange(index, index + 3) })
                }
            }
            all.map { FileSystems.getDefault().getPathMatcher("glob:$it") }
        }

        fun matches(path: String, directory: Boolean): Boolean {
            if (folderOnly && !directory) return false
            val candidate = Paths.get(if (pathPattern) path else path.substringAfterLast('/'))
            return matchers.any { it.matches(candidate) }
        }
    }

    private fun ignore(dir: String, priority: Int, file: String) {
        active()
        try {
            val body = root.open(file).use { WorkspaceFiles.readText(it, 1_048_576) }.removePrefix("\uFEFF")
            if (native != null) native.ignore(dir, priority, body)
            else fallback.getOrPut(dir) { arrayOfNulls(4) }[priority] = body.lineSequence()
                .map { it.trimEnd() }.filter { it.isNotEmpty() && !it.startsWith('#') }.map(::Rule).toList()
        } catch (e: Exception) {
            if (e is InterruptedException || e is java.util.concurrent.CancellationException || e is ToolTimeoutError) throw e
            active()
            warnings++
        }
    }

    private fun enter(dir: String, entries: List<String>) {
        if (glob) return
        val prefix = if (dir.isEmpty()) "" else "$dir/"
        if (".git/" in entries || ".git" in entries) {
            gitRoots.add(dir)
            val exclude = prefix + ".git/info/exclude"
            if (".git/" in entries && root.exists(exclude)) ignore(dir, 3, exclude)
        }
        if (".rgignore" in entries) ignore(dir, 0, prefix + ".rgignore")
        if (".ignore" in entries) ignore(dir, 1, prefix + ".ignore")
        if (".gitignore" in entries && gitRoots.any { it.isEmpty() || it == dir || dir.startsWith("$it/") }) {
            ignore(dir, 2, prefix + ".gitignore")
        }
    }

    // Load ancestor rules only, without visiting siblings of an explicit root.
    fun parents() {
        if (glob || base == ".") return
        var parent = ""
        for (part in base.split('/')) {
            active()
            enter(parent, root.listFolder(parent.ifEmpty { "." }))
            parent = if (parent.isEmpty()) part else "$parent/$part"
        }
    }

    fun accept(folder: String, entries: List<String>): List<String> {
        val dir = folder.takeUnless { it == "." }.orEmpty()
        val relative = if (folder == base) "" else dir.removePrefix("$base/")
        enter(dir, entries)
        val names = entries.filter {
            val name = it.removeSuffix("/")
            validPathPart(name) && name !in excluded
        }
        if (native != null) return native.filter(dir, relative, names)
        val parents = generateSequence(dir) { if (it.isEmpty()) null else it.substringBeforeLast('/', "") }.toList()
        return names.filter { entry ->
            val folderOnly = entry.endsWith('/')
            val name = entry.removeSuffix("/")
            val path = if (relative.isEmpty()) name else "$relative/$name"
            if (overrides != null) {
                if (overrides.matches(path, folderOnly)) return@filter !overrides.negated
                if (!folderOnly && !overrides.negated) return@filter false
            }
            if (glob) return@filter true
            val full = if (dir.isEmpty()) name else "$dir/$name"
            for (priority in 0..3) for (parent in parents) {
                val rules = fallback[parent]?.get(priority) ?: continue
                val candidate = full.removePrefix("$parent/")
                val match = rules.lastOrNull { it.matches(candidate, folderOnly) }
                if (match != null) return@filter match.negated
            }
            !name.startsWith('.')
        }
    }
}
