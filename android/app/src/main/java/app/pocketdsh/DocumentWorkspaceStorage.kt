package app.pocketdsh

import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.webkit.MimeTypeMap
import java.io.InputStream
import java.io.OutputStream

/** Provider access is rooted at the Android tree grant. Direct search requires both grants. */
internal class DocumentWorkspaceStorage(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val rootId: String = DocumentsContract.getTreeDocumentId(tree),
) : WorkspaceStorage {
    private data class Entry(val id: String, val name: String, val mime: String, val flags: Int, val modified: Long?, val size: Long?) {
        val isDirectory get() = mime == Document.MIME_TYPE_DIR
    }

    fun watchChanges(changed: () -> Unit): AutoCloseable {
        val observer = object : android.database.ContentObserver(null) {
            override fun onChange(selfChange: Boolean) = changed()
        }
        resolver.registerContentObserver(tree, true, observer)
        return AutoCloseable { resolver.unregisterContentObserver(observer) }
    }

    private val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE)

    private fun uri(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    private fun entries(location: Uri, signal: android.os.CancellationSignal? = null, complete: Boolean = false): List<Entry> =
        resolver.query(location, projection, null, null, null, signal)?.use { cursor ->
            if (complete) {
                check(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) &&
                    !cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR)) { "Incomplete folder listing." }
            }
            val modified = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
            val sizeColumn = cursor.getColumnIndex(Document.COLUMN_SIZE)
            buildList {
                while (cursor.moveToNext()) {
                    signal?.throwIfCanceled()
                    if (complete) check(!cursor.isNull(0) && !cursor.isNull(1) && !cursor.isNull(2)) { "Incomplete folder entry." }
                    val id = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val time = if (modified >= 0 && !cursor.isNull(modified)) cursor.getLong(modified) else null
                    val bytes = if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) cursor.getLong(sizeColumn) else null
                    add(Entry(id, name, cursor.getString(2).orEmpty(), cursor.getInt(3), time, bytes?.takeIf { it >= 0 }))
                }
            }
        } ?: error("The selected folder could not be opened.")

    private fun children(id: String): List<Entry> =
        entries(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id))

    fun rootName(): String = entries(uri(rootId)).singleOrNull()?.takeIf { it.isDirectory }?.name
        ?: error("The selected folder could not be opened.")

    override fun location(): String {
        return "Workspace folder: ${directoryLabel()}\nUse . for the workspace root and relative paths for its contents."
    }

    override fun runtimeDirectory(): String? =
        if (resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }) {
            runCatching(::directoryLabel).getOrNull()
        } else null

    override fun canWriteWorkspace(): Boolean =
        resolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }

    private fun directoryLabel(): String {
        val name = rootName()
        return if (tree.authority == "com.android.externalstorage.documents" && ':' in rootId) {
            val (volume, path) = rootId.split(':', limit = 2)
            (if (volume == "primary") "Internal storage" else volume) + "/" + path
        } else {
            "$name (storage provider: ${tree.authority})"
        }
    }

    private fun folder(parts: List<String>): Entry =
        resolve(parts)?.takeIf { it.isDirectory } ?: error("The folder does not exist.")

    private fun requireWritable() {
        check(canWriteWorkspace()) {
            "The selected folder is read-only."
        }
    }

    private fun requireFreeName(parent: Entry, name: String) {
        require(children(parent.id).none { it.name == name }) { "An item with that name already exists." }
    }

    private fun folderPath(path: String): List<String> = if (path == ".") emptyList() else workspacePath(path)

    private fun listed(id: String): List<Entry> = listed(children(id))

    private fun listed(entries: List<Entry>, limit: Int = 5001): List<Entry> =
        entries.filter { validPathPart(it.name) }
            .sortedWith(compareByDescending<Entry> { it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            .take(limit)

    private fun Entry.displayName() = name + if (isDirectory) "/" else ""

    override fun listFolder(path: String): List<String> =
        listed(folder(folderPath(path)).id).map { it.displayName() }

    fun searchDirectory() = localDirectory()?.takeIf {
        val grantedId = DocumentsContract.getTreeDocumentId(tree)
        (rootId == grantedId || rootId.startsWith("$grantedId/")) &&
            SharedStorageFiles.isGranted() &&
            resolver.persistedUriPermissions.any { grant -> grant.uri == tree && grant.isReadPermission }
    }

    /** One read phase only. Never reuse a provider listing across approval or a write. */
    internal fun readView(): WorkspaceStorage = object : WorkspaceStorage by this {
        private val root by lazy(LazyThreadSafetyMode.NONE) { rootEntry() }
        private val directories = mutableMapOf<String, Map<String, List<Entry>>>()
        private var remaining = 40_000
        private val direct by lazy(LazyThreadSafetyMode.NONE) { searchDirectory() }

        private fun directory(id: String): Map<String, List<Entry>> {
            directories[id]?.let { return it }
            val rows = children(id)
            val index = rows.groupBy { it.name }
            if (rows.size <= remaining && directories.size < 1024) {
                remaining -= rows.size
                directories[id] = index
            }
            return index
        }

        private fun lookup(path: String): Entry? {
            var current = root
            for (part in folderPath(path)) {
                require(current.isDirectory) { "The parent path is not a folder." }
                val matches = directory(current.id)[part] ?: return null
                require(matches.size == 1) { "More than one document has the requested name." }
                current = matches.single()
            }
            return current
        }

        override fun listFolder(path: String): List<String> {
            val folder = lookup(path)?.takeIf { it.isDirectory } ?: error("The folder does not exist.")
            return listed(directory(folder.id).values.flatten()).map { it.displayName() }
        }

        override fun exists(path: String) = lookup(path) != null
        override fun byteSize(path: String) = lookup(path)?.size
        override fun modifiedAt(path: String) = lookup(path)?.modified
        override fun open(path: String): InputStream {
            val entry = lookup(path)?.takeUnless { it.isDirectory } ?: error("The file does not exist.")
            return openEntry(entry, path, direct)
        }
    }

    private fun openEntry(entry: Entry, path: String, local: String?, signal: android.os.CancellationSignal? = null): InputStream {
        if (local != null && entry.id == "$rootId/$path") {
            val file = java.io.File(local, path)
            try {
                if (file.absoluteFile == file.canonicalFile && file.isFile) return file.inputStream()
            } catch (_: java.io.IOException) {
                // Scoped storage may still require the provider for individual files.
            } catch (_: SecurityException) {
                // Retry through the original tree grant.
            }
        }
        if (signal != null) {
            val descriptor = resolver.openAssetFileDescriptor(uri(entry.id), "r", signal)
                ?: throw java.io.IOException("Could not read $path")
            return try { descriptor.createInputStream() } catch (error: Exception) {
                descriptor.close()
                throw error
            }
        }
        return resolver.openInputStream(uri(entry.id)) ?: throw java.io.IOException("Could not read $path")
    }

    /** Reuse IDs only during this read-only traversal. Mutations still resolve fresh paths. */
    fun searchView(resources: SearchResources): WorkspaceStorage = object : WorkspaceStorage by this {
        private val found = java.util.concurrent.ConcurrentHashMap<String, Entry>()
        private val local = searchDirectory()
        private fun find(path: String): Entry? = found[path] ?: resources.request { signal ->
            resolve(folderPath(path), signal)
        }
        override fun exists(path: String) = find(path) != null
        override fun modifiedAt(path: String) = found[path]?.modified
        override fun listFolder(path: String): List<String> {
            val parent = find(path) ?: throw java.io.FileNotFoundException(path)
            check(parent.isDirectory) { "Not a directory." }
            val prefix = if (path == ".") "" else "$path/"
            val directory = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent.id)
            val children = resources.request { entries(directory, it) }
            return listed(children, 100_001).map { entry ->
                val key = prefix + entry.name
                check(found.put(key, entry) == null) { "Ambiguous document path: $key" }
                entry.displayName()
            }
        }

        override fun open(path: String): InputStream {
            val entry = find(path) ?: throw java.io.FileNotFoundException(path)
            check(!entry.isDirectory)
            return resources.request { openEntry(entry, path, local, it) }
        }
    }

    override fun createFolder(path: String): String {
        requireWritable()
        val parts = workspacePath(path)
        val parent = folder(parts.dropLast(1))
        val name = parts.last()
        requireFreeName(parent, name)
        require(parent.flags and Document.FLAG_DIR_SUPPORTS_CREATE != 0) { "This folder cannot contain new items." }
        val created = DocumentsContract.createDocument(resolver, uri(parent.id), Document.MIME_TYPE_DIR, name)
            ?: error("The folder could not be created.")
        val actualName = entries(created).singleOrNull()?.name ?: name
        return (parts.dropLast(1) + actualName).joinToString("/")
    }

    override fun renameFolder(path: String, name: String): String {
        requireWritable()
        require(validPathPart(name)) { "Provide a single folder name." }
        val parts = workspacePath(path)
        val source = folder(parts)
        if (name == source.name) return path
        require(source.flags and Document.FLAG_SUPPORTS_RENAME != 0) { "This folder cannot be renamed." }
        requireFreeName(folder(parts.dropLast(1)), name)
        val renamed = DocumentsContract.renameDocument(resolver, uri(source.id), name)
            ?: error("The folder could not be renamed.")
        val actualName = entries(renamed).singleOrNull()?.name ?: name
        return (parts.dropLast(1) + actualName).joinToString("/")
    }

    override fun moveFolder(path: String, destination: String): String {
        requireWritable()
        val parts = workspacePath(path)
        val targetParts = folderPath(destination)
        require(targetParts.take(parts.size) != parts) { "A folder cannot be moved into itself." }
        val source = folder(parts)
        val parent = folder(parts.dropLast(1))
        val target = folder(targetParts)
        if (parent.id == target.id) return path
        require(source.flags and Document.FLAG_SUPPORTS_MOVE != 0 && target.flags and Document.FLAG_DIR_SUPPORTS_CREATE != 0) {
            "This storage provider does not allow moving this folder."
        }
        requireFreeName(target, source.name)
        val moved = DocumentsContract.moveDocument(resolver, uri(source.id), uri(parent.id), uri(target.id))
            ?: error("The folder could not be moved.")
        val actualName = entries(moved).singleOrNull()?.name ?: source.name
        return (targetParts + actualName).joinToString("/")
    }

    private fun rootEntry() = entries(uri(rootId)).singleOrNull() ?: error("The selected folder is unavailable.")

    private fun resolve(path: List<String>, signal: android.os.CancellationSignal? = null): Entry? {
        var current = if (signal == null) rootEntry() else entries(uri(rootId), signal).singleOrNull() ?: return null
        for (part in path) {
            require(current.isDirectory) { "The parent path is not a folder." }
            val matches = entries(DocumentsContract.buildChildDocumentsUriUsingTree(tree, current.id), signal).filter { it.name == part }
            require(matches.size < 2) { "More than one document has the requested name." }
            current = matches.firstOrNull() ?: return null
        }
        return current
    }

    override fun exists(path: String): Boolean = resolve(workspacePath(path)) != null

    override fun instructionIdentity() = "$tree#$rootId"

    fun subtree(path: String): DocumentWorkspaceStorage =
        if (path.isEmpty()) this else DocumentWorkspaceStorage(resolver, tree, folder(workspacePath(path)).id)

    fun localDirectory(): String? = if (tree.authority == "com.android.externalstorage.documents" && rootId.startsWith("primary:"))
        java.io.File(android.os.Environment.getExternalStorageDirectory(), rootId.substringAfter(':')).absolutePath else null

    fun ensureDirectory(path: String) {
        if (!exists(path)) check(createFolder(path) == path)
        check(folder(workspacePath(path)).flags and Document.FLAG_DIR_SUPPORTS_CREATE != 0)
    }

    fun hasInstructionDirectory(path: String): Boolean = path == "." ||
        resolve(workspacePath(path))?.isDirectory == true

    override fun readInstruction(path: String): String? {
        val entry = resolve(workspacePath(path))?.takeUnless { it.isDirectory } ?: return null
        return checkNotNull(resolver.openInputStream(uri(entry.id))) {
            "The instruction file could not be opened."
        }.use { WorkspaceFiles.readText(it, 1_048_576) }
    }

    override fun list(): List<String> {
        val found = mutableListOf<String>()
        val visited = mutableSetOf<String>()
        fun walk(parent: String, prefix: String) {
            if (found.size >= 1000 || visited.size >= 300 || !visited.add(parent)) return
            for (entry in children(parent).sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })) {
                if (found.size >= 1000) break
                if (!validPathPart(entry.name)) continue
                val path = prefix + entry.name
                if (entry.isDirectory) walk(entry.id, "$path/") else found.add(path)
            }
        }
        walk(rootId, "")
        return found
    }

    fun documentUri(path: String) = uri(resolve(workspacePath(path))?.takeUnless { it.isDirectory }?.id
        ?: error("The file does not exist."))

    internal fun isFolder(path: String) = resolve(workspacePath(path))?.isDirectory == true

    internal fun openIfPresent(path: String): InputStream? {
        val entry = resolve(workspacePath(path)) ?: return null
        check(!entry.isDirectory) { "Expected a regular file." }
        return resolver.openInputStream(uri(entry.id)) ?: error("Could not read the selected file.")
    }

    override fun open(path: String): InputStream =
        openIfPresent(path) ?: error("The file does not exist.")

    fun checkOutsideOtherRoot(path: String, other: DocumentWorkspaceStorage) {
        if (tree.authority != other.tree.authority) return
        val target = subtree(path)
        val containsRoot = if (Build.VERSION.SDK_INT >= 29) {
            target.rootId == other.rootId ||
                DocumentsContract.isChildDocument(resolver, uri(target.rootId), other.uri(other.rootId))
        } else target.containsFolderById(other)
        require(!containsRoot) { "Cannot delete an active root or its parent." }
    }

    // On API 26–28 provider IDs are opaque and isChildDocument isn't public.
    // Walk only directories under the candidate, rejecting incomplete listings.
    internal fun containsFolderById(other: DocumentWorkspaceStorage): Boolean {
        if (tree.authority != other.tree.authority) return false
        val visited = mutableSetOf<String>()
        val pending = ArrayDeque<String>()
        pending.add(rootId)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE)
        while (pending.isNotEmpty()) {
            val id = pending.removeLast()
            if (id == other.rootId) return true
            if (!visited.add(id)) continue
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            val cursor = resolver.query(children, columns, null, null, null) ?: error("Cannot check folder contents.")
            cursor.use {
                check(!it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) &&
                    !it.extras.containsKey(DocumentsContract.EXTRA_ERROR)) { "Incomplete folder listing." }
                val docId = it.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
                val mime = it.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
                while (it.moveToNext()) {
                    if (checkNotNull(it.getString(mime)) == Document.MIME_TYPE_DIR) {
                        pending.add(checkNotNull(it.getString(docId)))
                    }
                }
            }
        }
        return false
    }

    private fun removalChildren(id: String) = entries(
        DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), complete = true)

    override fun listForRemoval(path: String): List<String> {
        val target = folder(workspacePath(path))
        require(target.id != rootId && target.flags and Document.FLAG_SUPPORTS_DELETE != 0)
        return removalChildren(target.id).map {
            require(validPathPart(it.name) && it.id != rootId) { "Cannot back up a folder entry." }
            it.displayName()
        }
    }

    override fun deleteFolder(path: String, recursive: Boolean) {
        requireWritable()
        val target = folder(workspacePath(path))
        require(target.id != rootId && target.flags and Document.FLAG_SUPPORTS_DELETE != 0) {
            "This folder cannot be deleted."
        }
        require(recursive || removalChildren(target.id).isEmpty()) { "Folder is not empty. Recursive deletion is required." }
        check(DocumentsContract.deleteDocument(resolver, uri(target.id))) { "The folder could not be deleted." }
    }

    override fun deleteFile(path: String) {
        requireWritable()
        val entry = resolve(workspacePath(path)) ?: error("The file does not exist.")
        require(!entry.isDirectory) { "Only files can be deleted with this tool." }
        require(entry.flags and Document.FLAG_SUPPORTS_DELETE != 0) { "This storage provider does not allow deleting this file." }
        check(DocumentsContract.deleteDocument(resolver, uri(entry.id))) { "The file could not be deleted." }
    }

    override fun write(path: String, writer: (OutputStream) -> Unit) {
        requireWritable()
        val parts = workspacePath(path)
        val parent = resolve(parts.dropLast(1))?.takeIf { it.isDirectory } ?: error("The parent folder does not exist.")
        val name = parts.last()
        val siblings = children(parent.id).filter { it.name == name }
        require(siblings.size < 2) { "More than one document has the requested name." }
        val previous = siblings.firstOrNull()
        val target = if (previous != null) {
            require(!previous.isDirectory && previous.flags and Document.FLAG_SUPPORTS_WRITE != 0) { "The file is read-only." }
            uri(previous.id)
        } else {
            require(parent.flags and Document.FLAG_DIR_SUPPORTS_CREATE != 0) { "The folder does not allow new files." }
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"
            DocumentsContract.createDocument(resolver, uri(parent.id), mime, name) ?: error("Could not create the document.")
        }
        if (previous == null) {
            check(entries(target).singleOrNull()?.name == name) { "The storage provider changed the file name." }
        }
        // The transaction owns cleanup. A failed open, write or close gives us
        // no guarantee that a new document still contains only our own data.
        val output = resolver.openOutputStream(target, "wt") ?: error("Could not open the destination.")
        output.use(writer)
    }
}
