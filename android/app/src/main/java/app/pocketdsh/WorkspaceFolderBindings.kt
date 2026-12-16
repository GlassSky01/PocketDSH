package app.pocketdsh

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray

internal class WorkspaceFolderBindings(context: Context) {
    private val resolver = context.contentResolver
    private val bindings = context.getSharedPreferences("workspace-folders", Context.MODE_PRIVATE)

    fun get(id: String): Uri? = bindings.getString(validateWorkspaceId(id), null)?.let(Uri::parse)

    fun ids() = JSONArray(bindings.all.keys.toList())

    fun requireFolder(id: String): Uri {
        val uri = get(id) ?: error("This workspace has no linked folder.")
        check(resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) {
            "Access to this folder has expired."
        }
        return uri
    }

    fun bind(id: String, uri: Uri, flags: Int, prepare: (DocumentWorkspaceStorage) -> Unit = {}): String {
        validateWorkspaceId(id)
        require(uri.scheme == "content" && DocumentsContract.isTreeUri(uri)) { "Select a folder in Android's file manager." }
        val access = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        require(access and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) { "Android did not grant access to the folder." }
        val previous = get(id)
        resolver.takePersistableUriPermission(uri, access)
        try {
            val storage = DocumentWorkspaceStorage(resolver, uri)
            val name = storage.rootName()
            prepare(storage)
            check(bindings.edit().putString(id, uri.toString()).commit()) { "Could not save the selected folder." }
            if (previous != uri) releaseIfUnused(previous)
            return name
        } catch (error: Exception) {
            releaseIfUnused(uri)
            throw error
        }
    }

    fun detach(id: String) {
        val uri = get(id) ?: return
        check(bindings.edit().remove(id).commit()) { "Could not disconnect the selected folder." }
        releaseIfUnused(uri)
    }

    private fun releaseIfUnused(uri: Uri?) {
        if (uri == null || uri.toString() in bindings.all.values) return
        val grant = resolver.persistedUriPermissions.firstOrNull { it.uri == uri } ?: return
        val access = (if (grant.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
            (if (grant.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        runCatching { resolver.releasePersistableUriPermission(uri, access) }
    }
}
