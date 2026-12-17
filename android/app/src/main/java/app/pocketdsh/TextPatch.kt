package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject

/** Match the provider's majority vote in the first 4096 UTF-16 units. */
internal fun restoreLineEndings(before: String, normalized: String): String {
    var balance = 0
    for (i in 0 until minOf(before.length, 4096)) {
        if (before[i] == '\n') balance += if (i > 0 && before[i - 1] == '\r') 1 else -1
    }
    return if (balance > 0) normalized.replace("\n", "\r\n") else normalized
}

internal data class TextChange(val path: String, val before: String?, val after: String?)

internal class PatchFailure(message: String, val diagnostics: JSONArray, cause: Throwable? = null,
                            val code: String = "FS_IO_ERROR") : IllegalStateException("$code: $message", cause)

private val errorPrefix = Regex("^([A-Z][A-Z_]+): ")
private fun patchCode(e: Exception) = when (e) {
    is PatchMismatch -> "FS_PATCH_MISMATCH"
    is WorkspaceFiles.BinaryContent -> "FS_NOT_TEXT"
    is WorkspaceFiles.TextTooLarge -> "FS_TOO_LARGE"
    else -> when (val code = errorPrefix.find(e.message.orEmpty())?.groupValues?.get(1)) {
        "FS_CHANGED" -> "FS_STALE_VERSION"
        "FS_NOT_READ" -> "FS_NOT_OBSERVED"
        else -> code ?: "FS_IO_ERROR"
    }
}

internal data class PatchOperation(
    val index: Int, val line: Int, val kind: String, val path: String, val destination: String?,
    val changes: List<TextChange>
) {
    fun diagnostic(status: String, reason: String? = null) = JSONObject()
        .put("index", index - 1).put("patchLine", line).put("kind", kind)
        .put("path", path).put("destination", destination).put("status", status)
        .put("message", reason?.take(512))

    fun describe() = "- operation $index ($kind $path" +
        (destination?.let { " -> $it" } ?: "") + ", patch line $line)"
    fun summary() = when (kind) {
        "add" -> "A $path"
        "delete" -> "D $path"
        else -> "M " + (destination ?: path)
    }
}

private fun List<PatchOperation>.summaries() = sortedBy { "AMD".indexOf(it.summary().first()) }
    .joinToString("\n") { it.summary() }

/** Only admitted operations feed the next operation. No writes occur during simulation. */
internal fun planPatch(input: String, resolve: (String) -> String = { it },
                       validate: (TextChange) -> Unit = {}, load: (String) -> String?): List<PatchOperation> {
    val operations = try {
        parsePatch(input)
    } catch (syntax: PatchSyntax) {
        val message = checkNotNull(syntax.message)
        val entry = JSONObject().put("index", 0).put("patchLine", syntax.line).put("kind", "syntax")
            .put("path", "").put("status", "refused").put("code", "PATCH_SYNTAX").put("message", message)
        throw PatchFailure(message, JSONArray().put(entry), syntax, "PATCH_SYNTAX")
    }
    val staged = mutableMapOf<String, String?>()
    val directories = mutableSetOf<String>()
    fun parents(path: String) = generateSequence(path.substringBeforeLast('/', "")) {
        it.substringBeforeLast('/', "")
    }.takeWhile { it.isNotEmpty() }
    fun state(path: String) = if (staged.containsKey(path)) staged[path] else load(path)
    val plan = mutableListOf<PatchOperation>()
    val refused = mutableListOf<String>()
    val diagnostics = JSONArray()
    for ((index, operation) in operations.withIndex()) {
        val raw = operation.path
        val move = operation.move
        val kind = if (move != null) "move" else operation.action
        val op = PatchOperation(index + 1, operation.line, kind, raw, move, emptyList())
        try {
            val path = resolve(raw)
            val destination = move?.let(resolve)
            require(destination != path) { "FS_SAME_TARGET: cannot move \"$path\" to itself" }
            val before = state(path)
            val changes = when (kind) {
                "add" -> listOf(TextChange(path, before, operation.content.toString()))
                "delete" -> listOf(TextChange(path, before ?: error("FS_NOT_FOUND: $path"), null))
                else -> {
                    val source = before ?: error("FS_NOT_FOUND: $path")
                    val target = destination?.let(::state)
                    val after = restoreLineEndings(source,
                        updateText(source.removePrefix("\uFEFF"), path, operation.hunks))
                    if (destination == null) listOf(TextChange(path, before, after))
                    else listOf(TextChange(destination, target, after), TextChange(path, before, null))
                }
            }
            for (change in changes) {
                validate(change)
                if (change.after != null) {
                    check(change.path !in directories && parents(change.path).none { staged[it] != null }) {
                        "PATCH_CONFLICT: file and directory paths overlap at " + change.path
                    }
                }
            }
            for (change in changes) {
                staged[change.path] = change.after
                if (change.after != null) directories.addAll(parents(change.path))
            }
            plan.add(op.copy(path = path, destination = destination, changes = changes))
        } catch (error: Exception) {
            if (error is java.util.concurrent.CancellationException || error is InterruptedException) throw error
            if (error is ToolTimeoutError) throw error
            val message = errorPrefix.replaceFirst(error.message ?: "File operation failed.", "")
            val detail = op.diagnostic("refused", message).put("code", patchCode(error))
            if (error is PatchMismatch) detail.put("hunkLine", error.hunkLine).put("stage", error.stage)
            diagnostics.put(detail)
            refused.add("- operation ${op.index} ($kind $raw, patch line ${op.line}): $message")
        }
    }
    if (refused.isNotEmpty()) throw PatchFailure(
        "Patch rejected before any change (" + refused.size + " problems):\n" + refused.joinToString("\n"), diagnostics, code = diagnostics.getJSONObject(0).getString("code")
    )
    return plan
}

internal fun executePatch(plan: List<PatchOperation>, batch: WorkspaceTransaction,
                          apply: (List<TextChange>, WorkspaceTransaction) -> Unit): String {
    if (plan.isEmpty()) return "Success. No operations in patch."
    // Resolve chains on one path into one publication and one observed version.
    val combined = linkedMapOf<String, TextChange>()
    for (op in plan) for (change in op.changes) {
        val previous = combined[change.path]
        combined[change.path] = previous?.copy(after = change.after) ?: change
    }
    try {
        apply(combined.values.filter { it.before != it.after }, batch)
    } catch (failure: Exception) {
        if (failure is java.util.concurrent.CancellationException || failure is InterruptedException) throw failure
        val index = plan.indexOfFirst { op -> op.changes.any { it.path == batch.destination } }.coerceAtLeast(0)
        val diagnostics = JSONArray()
        plan.forEachIndexed { n, op ->
            val status = when {
                n > index -> "skipped"
                batch.incomplete -> "unknown"
                n == index -> "failed"
                else -> "rolled_back"
            }
            diagnostics.put(op.diagnostic(status, failure.message.takeIf { n == index })
                .put("code", patchCode(failure).takeIf { n == index }))
        }
        val outcome = if (batch.incomplete) "Recovery incomplete. Check affected paths before retrying."
            else "No patch changes retained."
        throw PatchFailure("Patch failed at " + plan[index].describe() + ": " +
            (failure.message ?: "FS_IO_ERROR") + "\n" + outcome, diagnostics, failure, patchCode(failure))
    }
    return "Success. Updated the following files:\n" + plan.summaries()
}
