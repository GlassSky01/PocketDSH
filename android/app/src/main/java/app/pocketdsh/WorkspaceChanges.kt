package app.pocketdsh

import org.json.JSONObject
import java.nio.charset.CharacterCodingException
import kotlin.math.min

/** Computes net changes from the first version touched by a tool in this turn. */
internal class WorkspaceChanges {
    sealed interface Version {
        data class Text(val content: String) : Version
        data object Missing : Version
        data object Binary : Version
        data object Oversized : Version
        data object Unavailable : Version
    }

    private val baselines = mutableMapOf<String, Version>()

    fun record(path: String, before: Version, after: Version): JSONObject {
        val original = baselines.getOrPut(path) { before }
        val entry = JSONObject().put("path", path)
        val state = when {
            original == Version.Unavailable -> "unavailable"
            original == Version.Oversized -> "oversized"
            original == Version.Binary -> "binary"
            original == after -> "unchanged"
            else -> {
                val oldLines = lines(original)
                val newLines = lines(after)
                if (oldLines == newLines && original != Version.Missing && after != Version.Missing) {
                    "unchanged"
                } else {
                    val match = commonLines(oldLines, newLines)
                    entry.put("added", newLines.size - match.count).put("deleted", oldLines.size - match.count)
                    if (match.coarse) entry.put("coarse", true)
                    "text"
                }
            }
        }
        return entry.put("state", state)
    }

    companion object {
        fun capture(storage: WorkspaceStorage, path: String): Version = try {
            Version.Text(WorkspaceFiles.readText(storage, path))
        } catch (_: WorkspaceFiles.TextTooLarge) {
            Version.Oversized
        } catch (_: WorkspaceFiles.BinaryContent) {
            Version.Binary
        } catch (_: CharacterCodingException) {
            Version.Binary
        } catch (_: Exception) {
            Version.Unavailable
        }

        private fun lines(version: Version): List<String> {
            val content = (version as? Version.Text)?.content.orEmpty()
            if (content.isEmpty()) return emptyList()
            return content.lineSequence().toList().let { if (it.last().isEmpty()) it.dropLast(1) else it }
        }

        private data class Match(val count: Int, val coarse: Boolean = false)

        private fun commonLines(old: List<String>, new: List<String>): Match {
            val shorter = min(old.size, new.size)
            var prefix = 0
            while (prefix < shorter && old[prefix] == new[prefix]) prefix++
            var suffix = 0
            while (suffix < shorter - prefix && old[old.lastIndex - suffix] == new[new.lastIndex - suffix]) suffix++
            val matchingEdges = prefix + suffix
            val oldSize = old.size - matchingEdges
            val newSize = new.size - matchingEdges
            if (oldSize == 0 || newSize == 0) return Match(matchingEdges)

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
                        if (--comparisonsLeft == 0) return Match(matchingEdges, coarse = true)
                        if (old[prefix + x] != new[prefix + y]) break
                        x++
                        y++
                    }
                    if (x >= oldSize && y >= newSize) {
                        return Match(matchingEdges + (oldSize + newSize - distance) / 2)
                    }
                    furthest[index] = x
                }
            }
            return Match(matchingEdges, coarse = true)
        }
    }
}
