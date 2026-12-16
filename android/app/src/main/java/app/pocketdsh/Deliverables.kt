package app.pocketdsh

import android.app.Activity
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64

internal data class ToolFile(val root: WorkspaceStorage, val path: String, val display: String) {
    companion object {
        fun resolve(workspace: WorkspaceStorage?, home: WorkspaceStorage?, raw: String): ToolFile {
            require(raw.isNotBlank()) { "A non-empty file path is required." }
            val args = JSONObject().put("name", raw)
            val route = FileRoute.resolve(workspace, home, "read", args)
            val path = args.getString("name")
            return ToolFile(route.root, path, route.display(path))
        }
    }

    fun binding(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(root.instructionIdentity().toByteArray()))
}

internal object Deliverables {
    fun declaration(openAI: Boolean) = toolDeclaration(openAI, "present",
        "Declare existing files as final deliverables for the user. Call once files are final. " +
        "The user opens current files after the turn ends; contents are not copied. Prefer a final response when it suffices.",
        JSONObject("""{"type":"object","required":["files"],"additionalProperties":false,"properties":{
            "files":{"type":"array","description":"Usually the 1-2 most important deliverables; at most 4 per call.",
            "items":{"type":"object","additionalProperties":false,"required":["path"],"properties":{
                "path":{"type":"string","description":"Existing regular file, relative to the workspace or under ~/.dsh/."},
                "description":{"type":"string","description":"Brief description for the user."}
            }}}}}"""))

    fun present(workspace: WorkspaceStorage?, home: WorkspaceStorage?, args: JSONObject): JSONArray {
        val files = args.getJSONArray("files")
        require(files.length() in 1..4) { "present accepts 1 to 4 files" }
        val refs = JSONArray()
        for (i in 0 until files.length()) {
            val item = files.getJSONObject(i)
            require(item.opt("path") is String && (!item.has("description") || item.opt("description") is String))
            val file = ToolFile.resolve(workspace, home, item.getString("path"))
            check(file.root.exists(file.path)) { "Cannot present ${file.display}: file not found." }
            file.root.open(file.path).use { /* Validate readability without copying. */ }
            refs.put(JSONObject().put("path", file.display).put("binding", file.binding())
                .put("description", item.optString("description")))
        }
        return refs
    }

    fun open(activity: Activity, args: JSONObject): JSONObject {
        val path = args.getString("path")
        val global = path.startsWith("~/.dsh/")
        val workspace = if (global) null else {
            val id = validateWorkspaceId(args.getString("workspaceId"))
            require(id != GlobalHome.ID && !id.startsWith("instruction-home-"))
            WorkspaceFiles.storage(activity, id)
        }
        val file = ToolFile.resolve(workspace, if (global) GlobalHome(activity).storage() else null, path)
        check(file.binding() == args.getString("binding")) { "Folder binding changed." }
        val uri = when (val root = file.root) {
            is DocumentWorkspaceStorage -> root.documentUri(file.path)
            is LocalHomeStorage -> FileProvider.getUriForFile(activity, activity.packageName + ".deliverables",
                root.deliverable(file.path))
            else -> error("Unsupported file provider")
        }
        val mime = activity.contentResolver.getType(uri)?.takeUnless { it == "application/octet-stream" }
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(path.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        return JSONObject()
    }
}
