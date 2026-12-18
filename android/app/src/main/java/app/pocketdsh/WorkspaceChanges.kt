package app.pocketdsh

import java.io.File
import org.json.JSONObject
import kotlin.math.min

/** Computes net changes from the first version touched by a tool in this turn. */
internal class WorkspaceChanges(private val directory: File) {
    sealed interface Version {
        data class Text(val content: String) : Version
        data object Missing : Version
        data class Binary(val sha256: String) : Version
        data class Oversized(val sha256: String) : Version
        data object Unavailable : Version
    }

    private val baselines = mutableMapOf<String, Version>()

    @Synchronized fun record(path: String, before: Version, after: Version): JSONObject {
        val original = baselines.getOrPut(path) { before }
        val entry = JSONObject().put("path", path)
        val state = when {
            original == Version.Unavailable || after == Version.Unavailable -> "unavailable"
            original == after -> "unchanged"
            original is Version.Binary || after is Version.Binary -> "binary"
            original is Version.Oversized || after is Version.Oversized -> "oversized"
            else -> {
                val oldLines = lines(original)
                val newLines = lines(after)
                if (oldLines == newLines && original != Version.Missing && after != Version.Missing) {
                    "unchanged"
                } else {
                    val match = commonLines(oldLines, newLines)
                    entry.put("added", newLines.size - match.count).put("deleted", oldLines.size - match.count)
                    if (match.coarse) entry.put("coarse", true)
                    if (oldLines != newLines) {
                        DiffPages(directory).save(entry) { renderHunks(oldLines, newLines, match, it) }
                    }
                    "text"
                }
            }
        }
        return entry.put("state", state)
    }

    companion object {
        fun version(bytes: ByteArray?): Version = when {
            bytes == null -> Version.Missing
            0.toByte() in bytes -> Version.Binary(WorkspaceTransaction.digest(bytes).gitHex())
            bytes.size > FILTER_LIMIT -> Version.Oversized(WorkspaceTransaction.digest(bytes).gitHex())
            else -> try {
                Version.Text(bytes.decodeToString(throwOnInvalidSequence = true))
            } catch (_: java.nio.charset.CharacterCodingException) {
                Version.Binary(WorkspaceTransaction.digest(bytes).gitHex())
            }
        }

        private fun lines(version: Version): List<String> {
            val content = (version as? Version.Text)?.content.orEmpty()
            if (content.isEmpty()) return emptyList()
            return content.lineSequence().toList().let { if (it.last().isEmpty()) it.dropLast(1) else it }
        }

        private data class Edit(val x: Int, val y: Int, val deleted: Int, val added: Int)
        private data class Match(val count: Int, val edits: List<Edit>, val coarse: Boolean = false)

        // Recover the shortest edit script from the bounded Myers frontiers.
        private fun recover(trace: List<IntArray>, center: Int, prefix: Int, width: Int, height: Int): List<Edit> {
            var x = width
            var y = height
            val edits = mutableListOf<Edit>()
            for (d in trace.size downTo 1) {
                val previous = trace[d - 1]
                val k = x - y
                val insert = k == -d || k != d && previous[center + k - 1] < previous[center + k + 1]
                val diagonal = if (insert) k + 1 else k - 1
                x = previous[center + diagonal]
                y = x - diagonal
                edits.add(Edit(prefix + x, prefix + y, if (insert) 0 else 1, if (insert) 1 else 0))
            }
            return edits.asReversed()
        }

        private fun renderHunks(old: List<String>, new: List<String>, match: Match, pages: DiffPages) {
            var i = 0
            while (i < match.edits.size) {
                val first = match.edits[i]
                val context = min(3, first.x)
                val startX = first.x - context
                val startY = first.y - context
                var x = startX
                var y = startY
                pages.begin(startX, startY)
                do {
                    val edit = match.edits[i++]
                    while (x < edit.x) {
                        pages.emit(' ', old[x++])
                        y++
                    }
                    repeat(edit.deleted) { pages.emit('-', old[x++]) }
                    repeat(edit.added) { pages.emit('+', new[y++]) }
                } while (i < match.edits.size && match.edits[i].x - x <= 6)
                repeat(min(3, old.size - x)) {
                    pages.emit(' ', old[x++])
                    y++
                }
            }
        }

        private fun commonLines(old: List<String>, new: List<String>): Match {
            val shorter = min(old.size, new.size)
            var prefix = 0
            while (prefix < shorter && old[prefix] == new[prefix]) prefix++
            var suffix = 0
            while (suffix < shorter - prefix && old[old.lastIndex - suffix] == new[new.lastIndex - suffix]) suffix++
            val matchingEdges = prefix + suffix
            val oldSize = old.size - matchingEdges
            val newSize = new.size - matchingEdges
            val replacement = listOf(Edit(prefix, prefix, oldSize, newSize))
            if (oldSize == 0 || newSize == 0) return Match(matchingEdges, replacement)
            val trace = mutableListOf<IntArray>()

            // Myers light-space diff. Bound work on highly divergent files.
            val maxDistance = min(512, oldSize + newSize)
            val center = maxDistance + 1
            val furthest = IntArray(2 * center + 1)
            var comparisonsLeft = 1_000_000
            for (distance in 0..maxDistance) {
                for (diagonal in -distance..distance step 2) {
                    val index = center + diagonal
                    var x = if (diagonal == -distance || diagonal != distance && furthest[index - 1] < furthest[index + 1]) {
                        furthest[index + 1]
                    } else {
                        furthest[index - 1] + 1
                    }
                    var y = x - diagonal
                    while (x < oldSize && y < newSize) {
                        if (--comparisonsLeft == 0) return Match(matchingEdges, replacement, coarse = true)
                        if (old[prefix + x] != new[prefix + y]) break
                        x++
                        y++
                    }
                    if (x >= oldSize && y >= newSize) {
                        return Match(matchingEdges + (oldSize + newSize - distance) / 2,
                            recover(trace, center, prefix, oldSize, newSize))
                    }
                    furthest[index] = x
                }
                trace.add(furthest.copyOf())
            }
            return Match(matchingEdges, replacement, coarse = true)
        }
    }
}
