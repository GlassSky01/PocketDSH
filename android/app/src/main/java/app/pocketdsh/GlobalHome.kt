package app.pocketdsh

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import org.json.JSONObject
import java.io.File

/** A tree grant covers the parent. Only the global AGENTS.md enters the agent context. */
internal class GlobalHome(private val context: Context) {
    companion object {
        const val ID = "global-home-parent"
        private const val PROVIDER = "com.android.externalstorage.documents"
        private const val DEFAULT = "Documents/PocketDSH/.dsh"
    }

    private val folders = WorkspaceFolderBindings(context)
    private val directory get() = File(Environment.getExternalStorageDirectory(), DEFAULT)

    fun initial(reset: Boolean): Uri {
        if (!reset) folders.get(ID)?.let {
            return DocumentsContract.buildDocumentUriUsingTree(it, DocumentsContract.getTreeDocumentId(it))
        }
        return DocumentsContract.buildDocumentUri(PROVIDER, "primary:Documents")
    }

    private fun relative(uri: Uri): String {
        val path = DocumentsContract.getTreeDocumentId(uri)
        return when {
            uri.authority == PROVIDER && path == "primary:Documents" -> "PocketDSH/.dsh"
            uri.authority == PROVIDER && path.endsWith("/.dsh") -> ""
            else -> ".dsh"
        }
    }

    private fun prepare(storage: DocumentWorkspaceStorage, path: String) {
        check(storage.canWriteWorkspace())
        if (path.contains('/')) storage.ensureDirectory("PocketDSH")
        if (path.isNotEmpty()) storage.ensureDirectory(path)
        else storage.rootName()
    }

    fun bind(uri: Uri, flags: Int, reset: Boolean): JSONObject {
        if (reset) {
            require(uri.authority == PROVIDER && DocumentsContract.getTreeDocumentId(uri) in
                setOf("primary:Documents", "primary:Documents/PocketDSH", "primary:$DEFAULT"))
        }
        folders.bind(ID, uri, flags) { prepare(it, relative(uri)) }
        return status()
    }

    private fun ensureDefault() {
        val dir = directory
        check(dir.absoluteFile == dir.canonicalFile)
        check((dir.isDirectory || dir.mkdirs()) && dir.canRead() && dir.canWrite())
    }

    fun reset(): JSONObject {
        check(SharedStorageFiles.isGranted())
        ensureDefault()
        folders.detach(ID)
        return status()
    }

    fun storage(): WorkspaceStorage {
        val uri = folders.get(ID)
        if (uri == null) {
            check(SharedStorageFiles.isGranted())
            ensureDefault()
            return LocalHomeStorage(directory)
        }
        val parent = WorkspaceFiles.storage(context, ID)
        val path = relative(uri)
        prepare(parent, path)
        return parent.subtree(path)
    }

    fun status(): JSONObject {
        val uri = folders.get(ID)
        val shared = SharedStorageFiles.isGranted()
        val path = if (uri == null) DEFAULT else {
            val doc = DocumentsContract.getTreeDocumentId(uri)
            val label = if (uri.authority == PROVIDER) doc.removePrefix("primary:") else uri.toString()
            listOf(label, relative(uri)).filter { it.isNotEmpty() }.joinToString("/")
        }
        val ready = runCatching {
            val root = storage()
            // Seed once per home. Refreshing permissions must not recreate a user-deleted folder.
            val initialized = context.getSharedPreferences("initialized-homes", Context.MODE_PRIVATE)
            val identity = root.instructionIdentity()
            if (!initialized.getBoolean(identity, false)) {
                for (folder in listOf("skills", "plugins")) {
                    if (!root.exists(folder)) check(root.createFolder(folder) == folder)
                }
                initialized.edit().putBoolean(identity, true).apply()
            }
        }.isSuccess
        return JSONObject().put("shared", shared).put("linked", uri != null)
            .put("path", path).put("ready", ready)
    }

    fun instructions(args: JSONObject? = null): JSONObject = synchronized(WorkspaceFiles) {
        val root = storage()
        val id = root.instructionIdentity()
        if (args != null) WorkspaceTransaction.recover(context.fileTransactions, null, root, true)
        val previous = if (root.exists("AGENTS.md")) WorkspaceFiles.readText(root, "AGENTS.md") else null
        if (args != null) {
            check(args.getString("identity") == id && args.optBoolean("exists") == (previous != null) &&
                args.getString("text") == previous.orEmpty()) { "Global instructions changed. Reopen the editor." }
            val journal = WorkspaceTransaction(context.fileTransactions) {}
            journal.put(ShellPath(root, "AGENTS.md", "~/.dsh/AGENTS.md"),
                previous?.toByteArray(), WorkspaceFiles.textBytes(args.getString("updated")))
            journal.commit()
        }
        JSONObject().put("identity", id).put("exists", previous != null).put("text", previous.orEmpty())
    }
}

internal fun WorkspaceStorage.homePath(): String =
    if (this is DocumentWorkspaceStorage) localDirectory() ?: "~/.dsh" else runtimeDirectory() ?: "~/.dsh"
