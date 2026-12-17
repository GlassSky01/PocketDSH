package app.pocketdsh

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

internal interface WorkspaceStorage {
    fun byteSize(path: String): Long? = null
    fun modifiedAt(path: String): Long? = null
    fun list(): List<String>
    fun exists(path: String): Boolean
    fun open(path: String): InputStream
    fun write(path: String, writer: (OutputStream) -> Unit)
    fun deleteFile(path: String)
    fun deleteFolder(path: String, recursive: Boolean)
    fun location(): String
    fun runtimeDirectory(): String? = location()
    fun canWriteWorkspace(): Boolean = true
    fun listFolder(path: String): List<String>
    fun createFolder(path: String): String
    fun renameFolder(path: String, name: String): String
    fun moveFolder(path: String, destination: String): String
    fun instructionIdentity(): String = location()
    fun readInstruction(path: String): String? =
        if (exists(path)) open(path).use { WorkspaceFiles.readText(it, 1_048_576) } else null
}

private val workspaceIdPattern = Regex("[A-Za-z0-9-]{1,80}")
internal fun validateWorkspaceId(id: String): String =
    id.also { require(workspaceIdPattern.matches(it)) { "Invalid workspace ID" } }

internal fun validPathPart(part: String): Boolean =
    part.isNotBlank() && part !in setOf(".", "..") && !part.startsWith(".incoming-") &&
        part.none { it == '/' || it == '\\' || it.isISOControl() }

internal fun workspacePath(path: String): List<String> =
    path.split('/').also { require(path.length <= 4096 && it.all(::validPathPart)) { "Provide a relative file path inside this workspace." } }

internal object WorkspaceFiles {
    private const val MAX_TEXT_BYTES = 262_144
    class TextTooLarge(maxBytes: Int) : IllegalArgumentException("The text file is larger than ${maxBytes / 1024} KiB.")
    class BinaryContent : IllegalArgumentException("The selected file is not plain text.")

    fun storage(context: Context, id: String): DocumentWorkspaceStorage =
        DocumentWorkspaceStorage(context.contentResolver, WorkspaceFolderBindings(context).requireFolder(id))

    fun readText(storage: WorkspaceStorage, path: String): String = storage.open(path).use(::readText)

    fun readText(input: InputStream, maxBytes: Int = MAX_TEXT_BYTES): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val size = input.read(buffer)
            if (size < 0) break
            if (output.size() + size > maxBytes) throw TextTooLarge(maxBytes)
            output.write(buffer, 0, size)
        }
        return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(output.toByteArray())).toString().also {
            if ('\u0000' in it) throw BinaryContent()
        }
    }

    @Synchronized
    fun writeText(storage: WorkspaceStorage, path: String, text: String, maxBytes: Int = MAX_TEXT_BYTES,
                  checkPrevious: ((String?) -> Unit)? = null, onPrevious: ((WorkspaceChanges.Version) -> Unit)? = null): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= maxBytes) { "Text output exceeds the size limit." }
        val previous = if (storage.exists(path)) storage.open(path).use { readText(it, maxBytes) } else null
        checkPrevious?.invoke(previous)
        try {
            storage.write(path) { it.write(bytes) }
        } catch (error: Exception) {
            if (previous != null) {
                runCatching { storage.write(path) { it.write(previous.toByteArray(Charsets.UTF_8)) } }
            }
            throw error
        }
        onPrevious?.invoke(previous?.let { WorkspaceChanges.Version.Text(it) } ?: WorkspaceChanges.Version.Missing)
        return "Saved $path (${bytes.size} bytes)."
    }

    @Synchronized
    fun deleteFile(storage: WorkspaceStorage, path: String, onPrevious: ((WorkspaceChanges.Version) -> Unit)? = null): String {
        val previous = onPrevious?.let { WorkspaceChanges.capture(storage, path) }
        storage.deleteFile(path)
        if (previous != null) onPrevious?.invoke(previous)
        return "Deleted $path."
    }
}
