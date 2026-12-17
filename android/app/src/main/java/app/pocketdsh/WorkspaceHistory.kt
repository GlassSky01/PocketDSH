package app.pocketdsh

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * The pending journal doubles as the backup. A single atomic rename makes
 * the operation durable and removes it from crash recovery. Only the native
 * user interface can request a restore. The provider never sees archive ids.
 */
internal class WorkspaceHistory(
    private val directory: File,
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class Owner(val turn: String, val inverse: Boolean = false, val omitGit: Boolean = false, val move: Boolean = false) {
        fun includes(path: String) = !omitGit || path.split('/').none { it.equals(".git", true) }
    }

    data class Item(val id: String, val path: String, val folder: Boolean, val bytes: Long, val at: Long, val count: Int,
                    val kind: String = "deleted")
    data class Review(val revision: String, val items: List<Item>)

    private val history = File(directory, "history")
    private data class Log(val file: File, val at: Long, val turn: String, val inverse: Boolean, val id: String, val move: Boolean)
    private data class Key(val grant: String, val path: String)
    private data class Entry(
        val log: Log, val index: Int, val key: Key, val folder: Boolean, val start: Long, val size: Int,
        val after: String?, val before: String? = null, val global: Boolean = false,
    ) {
        val label get() = (if (global) "~/.dsh/" else "") + key.path + if (folder) "/" else ""
        val id get() = log.id + "-" + index

        fun original(): ByteArray? {
            check(size != HASH_ONLY) { "BACKUP_DAMAGED" }
            if (size < 0) return null
            val bytes = ByteArray(size)
            RandomAccessFile(log.file, "r").use { source -> source.seek(start); source.readFully(bytes) }
            check(hash(bytes) == before) { "BACKUP_DAMAGED" }
            return bytes
        }
    }

    companion object {
        const val FOOTER = 0x50444831
        const val KEEP_DAYS = 7
        const val MAX_BYTES = 128L * 1024 * 1024
        private const val MAX_BATCH = 32L * 1024 * 1024
        private const val MAX_LOGS = 256
        private const val HASH_ONLY = -2
        private val filename = Regex("""([0-9]{1,18})_([0-9a-f]{64})_([0-9a-f-]{36})[.](undo|inverse|move)""")
        private fun hash(bytes: ByteArray) = WorkspaceTransaction.digest(bytes).gitHex()
        fun owner(session: String?, reply: String?): Owner? {
            if (session.isNullOrBlank() || reply.isNullOrBlank()) return null
            return Owner(hash((session.length.toString() + ":" + session + reply).toByteArray()))
        }
    }

    // Keep whole turns together. Evicting just the first transaction of a
    // multi-step turn would silently change the version a later undo restores.
    private fun logs(): List<Log> {
        val cutoff = now() - KEEP_DAYS * 86_400_000L
        val all = history.listFiles().orEmpty().mapNotNull { file ->
            val (time, turn, id, type) = filename.matchEntire(file.name)?.destructured ?: return@mapNotNull null
            Log(file, time.toLong(), turn, type == "inverse", id, type == "move")
        }.sortedBy { it.at }
        val live = all.groupBy { it.turn }.filterValues { it.last().at >= cutoff }
        for (log in all) if (log.turn !in live) log.file.delete()
        return all.filter { it.turn in live }
    }

    fun trim() = synchronized(WorkspaceFiles) { logs(); Unit }

    // A continuation only needs its two hashes. Keep the first preimage of
    // the turn and the actual bytes of every deletion (the recycle bin may
    // need a newer version than the turn undo). Never compact a pending log.
    private fun redundant(log: Log, previous: Log?): List<Entry> {
        if (log.move) return emptyList()
        if (log.inverse) return entries(log).filter { it.size > 0 }
        if (previous == null || previous.inverse) return emptyList()
        val updates = entries(log).filter { it.size > 0 && it.after != null }
        if (updates.isEmpty()) return emptyList()
        val prior = entries(previous).associateBy { it.key }
        return updates.filter { row ->
            val old = prior[row.key]
            old != null && !old.folder && old.global == row.global && old.after == row.before
        }
    }

    /** Copy the journal metadata and any required originals, omitting only
     * known duplicate payloads. The rollback journal stays intact until commit. */
    private fun compact(source: File, target: File, duplicates: List<Entry>) {
        RandomAccessFile(source, "r").use { input ->
            RandomAccessFile(target, "rw").use { output ->
                output.setLength(0)
                val buffer = ByteArray(32_768)
                fun copyUntil(end: Long) {
                    check(end >= input.filePointer)
                    while (input.filePointer < end) {
                        val count = minOf(buffer.size.toLong(), end - input.filePointer).toInt()
                        input.readFully(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
                for (entry in duplicates) {
                    copyUntil(entry.start - Int.SIZE_BYTES)
                    output.writeInt(HASH_ONLY)
                    input.seek(entry.start + entry.size)
                }
                copyUntil(input.length())
                output.fd.sync()
            }
        }
    }

    internal fun finish(owner: Owner, pending: File) {
        check(Thread.holdsLock(WorkspaceFiles))
        check(history.isDirectory || history.mkdirs())
        require(owner.turn.matches(Regex("[a-f0-9]{64}")))
        val current = logs()
        val at = maxOf(now(), (current.lastOrNull()?.at ?: 0L) + 1)
        val suffix = when {
            owner.inverse -> "inverse"
            owner.move -> "move"
            else -> "undo"
        }
        val id = UUID.randomUUID().toString()
        val dest = File(history, "${at}_${owner.turn}_$id.$suffix")
        val log = Log(pending, at, owner.turn, owner.inverse, id, owner.move)
        val duplicates = redundant(log, current.lastOrNull { it.turn == owner.turn })
        val reduced = File(directory, "$id.tmp").takeIf { duplicates.isNotEmpty() }
        try {
            if (reduced != null) compact(pending, reduced, duplicates)
            // Inverse records contain metadata only. A full history must not
            // prevent the user from restoring the final allowed batch.
            var bytes = current.sumOf { it.file.length() } + (reduced ?: pending).length()
            var count = current.count { !it.inverse } + if (owner.inverse) 0 else 1
            val evict = mutableListOf<File>()
            for (group in current.groupBy { it.turn }.values.sortedBy { it.last().at }) {
                if (bytes <= MAX_BYTES && count <= MAX_LOGS) break
                if (group.first().turn == owner.turn) continue
                for (old in group) {
                    bytes -= old.file.length()
                    if (!old.inverse) count--
                    evict.add(old.file)
                }
            }
            check(owner.inverse || bytes <= MAX_BYTES && count <= MAX_LOGS) {
                "[limit] Too many changes in this turn. Start a new turn before writing more files."
            }
            Files.move(pending.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
            // A crash between renames simply leaves a complete, larger backup.
            // Nothing may fail the transaction once the pending marker is gone.
            if (reduced != null) runCatching {
                Files.move(reduced.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
            evict.forEach { runCatching { it.delete() } }
        } finally {
            if (reduced != null) runCatching { reduced.delete() }
        }
    }

    // List metadata without bringing old file contents into memory. Validate
    // the digest when a selected preimage is actually read for restoration.
    private fun entries(log: Log): List<Entry> = RandomAccessFile(log.file, "r").use { input ->
        val count = input.readInt()
        check(count in 1..512 && input.readInt() == WorkspaceTransaction.MAGIC && input.readInt() == count)
        fun digest() = ByteArray(32).also(input::readFully).gitHex()
        val items = List(count) { index ->
            val key = Key(input.readUTF(), input.readUTF())
            workspacePath(key.path)
            val folder = input.readBoolean()
            val size = input.readInt()
            check(size in HASH_ONLY..16_777_216 && (!folder || size in -1..0))
            val start = input.filePointer
            if (size > 0) input.seek(start + size)
            val after = if (input.readBoolean()) digest() else null
            Entry(log, index, key, folder, start, size, after)
        }
        check(input.readInt() == FOOTER)
        items.mapNotNull { item ->
            val visible = input.readBoolean()
            val global = input.readBoolean()
            val before = if (item.size == -1) null else digest()
            if (visible) item.copy(before = before, global = global) else null
        }.also { check(input.filePointer == input.length()) }
    }

    private data class Change(val first: Entry, val last: Entry, val conflict: Boolean = false) {
        val key get() = first.key
        val folder get() = first.folder
        val desired get() = first.before
        fun item() = Item(first.id, first.label, folder, first.size.coerceAtLeast(0).toLong(), last.log.at, 1,
            when {
                conflict -> "conflict"
                first.before == null -> "created"
                last.after == null -> "deleted"
                else -> "modified"
            })
    }

    private data class Plan(val revision: String, val rows: List<Change>, val moves: Map<Key, Set<Key>>)

    private fun changes(turn: String): Plan {
        val logs = logs().filter { it.turn == turn }
        val changes = linkedMapOf<Key, Change>()
        val moves = mutableMapOf<Key, MutableSet<Key>>()
        for (log in logs) {
            val rows = entries(log)
            if (log.move) {
                check(rows.size % 2 == 0)
                for (i in 0 until rows.size / 2) {
                    val from = rows[i].key
                    val to = rows[rows.lastIndex - i].key
                    moves.getOrPut(from) { mutableSetOf() }.add(to)
                    moves.getOrPut(to) { mutableSetOf() }.add(from)
                }
            }
            for (entry in rows) {
                val earlier = changes[entry.key]
                if (earlier == null) {
                    if (!log.inverse) {
                        check(entry.size != HASH_ONLY) { "BACKUP_DAMAGED" }
                        changes[entry.key] = Change(entry, entry)
                    }
                } else {
                    changes[entry.key] = Change(earlier.first, entry, earlier.conflict ||
                        earlier.last.after != entry.before || earlier.folder != entry.folder ||
                        earlier.first.global != entry.global)
                }
            }
        }
        return Plan(logs.lastOrNull()?.id.orEmpty(),
            changes.values.filter { it.conflict || it.desired != it.last.after }, moves)
    }

    fun review(owner: Owner): Review = synchronized(WorkspaceFiles) {
        val (revision, changes, moves) = changes(owner.turn)
        Review(revision, changes.map { row ->
            val item = row.item()
            if (!row.conflict && row.key in moves) item.copy(kind = "moved") else item
        }.sortedBy { it.path })
    }

    private fun grants(workspace: WorkspaceStorage?, home: WorkspaceStorage?) =
        listOfNotNull(workspace?.let { false to it }, home?.let { true to it })
            .associateBy({ (global, root) -> global to WorkspaceTransaction.identity(root) }, { it.second })

    private data class Deleted(val item: Item, val rows: List<Entry>)

    private fun deleted(workspace: WorkspaceStorage?, home: WorkspaceStorage?): Sequence<Deleted> = sequence {
        val roots = grants(workspace, home)
        val consumed = mutableSetOf<Pair<String, Key>>()
        for (log in logs().asReversed()) {
            if (log.move) continue
            val rows = entries(log)
            if (log.inverse) {
                for (row in rows) consumed.add(log.turn to row.key)
                continue
            }
            val deleted = rows.filter { it.after == null && it.before != null &&
                (it.global to it.key.grant) in roots && (log.turn to it.key) !in consumed }
            val folders = deleted.filter { it.folder }.mapTo(mutableSetOf()) { it.key }
            for (row in deleted) {
                if (folders.any { it.grant == row.key.grant && row.key.path.startsWith(it.path + "/") }) continue
                val subtree = if (!row.folder) listOf(row) else deleted.filter {
                    it.key == row.key || it.key.grant == row.key.grant && it.key.path.startsWith(row.key.path + "/")
                }
                yield(Deleted(Item(row.id, row.label, row.folder, subtree.sumOf { it.size.toLong() }, log.at, subtree.size), subtree))
            }
        }
    }

    fun trash(workspace: WorkspaceStorage?, home: WorkspaceStorage?, offset: Int = 0): List<Item> =
        synchronized(WorkspaceFiles) {
            require(offset >= 0)
            deleted(workspace, home).drop(offset).take(51).map { it.item }.toList()
        }

    fun restore(workspace: WorkspaceStorage?, home: WorkspaceStorage?, id: String) = synchronized(WorkspaceFiles) {
        val item = deleted(workspace, home).firstOrNull { it.item.id == id } ?: error("BACKUP_EXPIRED")
        val rows = item.rows.map { Change(it, it) }
        reverse(workspace, home, Owner(rows.first().first.log.turn, inverse = true), rows)
    }

    fun undo(workspace: WorkspaceStorage?, home: WorkspaceStorage?, owner: Owner, revision: String, id: String? = null) =
        synchronized(WorkspaceFiles) {
            val (current, all, moves) = changes(owner.turn)
            check(current.isNotEmpty() && current == revision) { "BACKUP_EXPIRED" }
            val selected = if (id == null) all else {
                val row = all.singleOrNull { it.first.id == id } ?: error("BACKUP_EXPIRED")
                // A moved entry has a source and a destination. Follow all
                // moves of that entry, even if intermediate names net to zero.
                val selected = mutableSetOf<Key>()
                fun include(key: Key) {
                    val queue = ArrayDeque<Key>()
                    queue.add(key)
                    while (queue.isNotEmpty()) {
                        val currentKey = queue.removeFirst()
                        if (selected.add(currentKey)) queue.addAll(moves[currentKey].orEmpty())
                    }
                }
                include(row.key)
                if (row.folder) {
                    val folders = selected.toList()
                    for (entry in all) if (folders.any { it.grant == entry.key.grant &&
                        entry.key.path.startsWith(it.path + "/") }) include(entry.key)
                }
                val restoring = all.filter { it.key in selected && it.desired != null }
                all.filter { other -> other.key in selected ||
                    other.folder && other.desired != null && restoring.any { it.key.grant == other.key.grant &&
                        it.key.path.startsWith(other.key.path + "/") } }
            }
            reverse(workspace, home, owner.copy(inverse = true), selected)
        }

    private fun reverse(workspace: WorkspaceStorage?, home: WorkspaceStorage?, owner: Owner, rows: List<Change>): Int {
        check(rows.isNotEmpty()) { "BACKUP_EXPIRED" }
        check(rows.size <= 512 && rows.sumOf { it.first.size.coerceAtLeast(0).toLong() } <= MAX_BATCH) {
            "BACKUP_LIMIT"
        }
        // Never mix a user-initiated reversal with an interrupted operation.
        // A read-only recovery check refuses any pending write on these roots.
        WorkspaceTransaction.recover(directory, workspace, home, writable = false)
        val roots = grants(workspace, home)
        val batch = WorkspaceTransaction(directory) {}.retain(owner)
        val removing = rows.filter { it.desired == null }.mapTo(mutableSetOf()) { it.key }
        val folders = rows.filter { it.folder }.sortedBy { it.key.path.length }
        val ordered = folders.filter { it.desired != null } + rows.filterNot { it.folder } +
            folders.asReversed().filter { it.desired == null }
        var total = 0L
        // Preflight every selected file and directory before changing anything.
        // The transaction rechecks them again at each write.
        for (change in ordered) {
            val first = change.first
            val key = change.key
            val root = roots[first.global to key.grant] ?: error("BACKUP_GRANT")
            check(root.canWriteWorkspace()) { "BACKUP_GRANT" }
            val path = key.path
            val expected = change.last.after
            fun conflict(): Nothing = error("BACKUP_CHANGED " + first.label)
            if (change.conflict || root.exists(path) != (expected != null)) conflict()
            val current = when {
                expected == null -> null
                change.folder -> {
                    FileRoute.protectOtherRoot(root, if (first.global) workspace else home, path)
                    val children = runCatching { root.listForRemoval(path) }.getOrElse { conflict() }
                    if (children.any { Key(key.grant, path + "/" + it.removeSuffix("/")) !in removing }) conflict()
                    ByteArray(0)
                }
                else -> {
                    val bytes = runCatching { root.readBounded(path, 16_777_216) }.getOrElse { conflict() }
                    if (hash(bytes) != expected) conflict()
                    total += bytes.size
                    check(total <= MAX_BATCH) { "BACKUP_LIMIT" }
                    bytes
                }
            }
            val label = first.label.removeSuffix("/")
            batch.put(ShellPath(root, path, label), current, first.original(), first.folder)
        }
        batch.commit()
        return rows.size
    }
}
