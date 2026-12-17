package app.pocketdsh

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

internal val Context.fileTransactions get() = java.io.File(noBackupFilesDir, "file-transactions")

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
    fun listForRemoval(path: String): List<String> = listFolder(path)
    fun createFolder(path: String): String
    fun renameFolder(path: String, name: String): String
    fun moveFolder(path: String, destination: String): String
    fun instructionIdentity(): String = location()
    fun readInstruction(path: String): String? =
        if (exists(path)) open(path).use { WorkspaceFiles.readText(it, 1_048_576) } else null
}

/** Bound the actual stream even when a provider omits or misreports size. */
internal fun WorkspaceStorage.readBounded(path: String, limit: Int, active: () -> Unit = {}): ByteArray =
    open(path).use { it.readBounded(limit, active) }

internal class FileTooLarge(limit: Int) : IllegalArgumentException("[limit] File exceeds $limit bytes.")

internal fun InputStream.readBounded(limit: Int, active: () -> Unit): ByteArray {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(32_768)
    while (true) {
        active()
        val count = read(buffer)
        if (count < 0) break
        if (result.size() + count > limit) throw FileTooLarge(limit)
        result.write(buffer, 0, count)
    }
    return result.toByteArray()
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

    fun textBytes(text: String, maxBytes: Int = MAX_TEXT_BYTES): ByteArray {
        require('\u0000' !in text) { "Expected plain text." }
        val bytes = text.toByteArray()
        require(bytes.size <= maxBytes) { "Text output exceeds the size limit." }
        return bytes
    }
}
