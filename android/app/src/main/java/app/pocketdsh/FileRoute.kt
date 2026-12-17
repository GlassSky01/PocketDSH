package app.pocketdsh

import org.json.JSONObject

/** Resolve both ends before a mutation. The SAF parent itself is never a tool root. */
internal class FileRoute(val root: WorkspaceStorage, private val global: Boolean) {
    fun display(path: String) = if (global) "~/.dsh/$path" else path

    companion object {
        private const val HOME = "~/.dsh"
        private val changes = setOf("write_workspace_file", "delete_workspace_file", "delete_workspace_folder", "create_workspace_folder",
            "rename_workspace_folder", "move_workspace_folder")

        fun resolve(workspace: WorkspaceStorage?, home: WorkspaceStorage?, tool: String, args: JSONObject): FileRoute {
            val field = if (tool.endsWith("_folder")) "path" else "name"
            val raw = args.optString(field)
            fun isHome(path: String) = path == HOME || path.startsWith("$HOME/")
            val global = isHome(raw)
            val root = if (global) checkNotNull(home) { "DSH home is unavailable." }
                else checkNotNull(workspace) { "No workspace. Use ~/.dsh/ for global paths." }
            fun normalize(key: String, allowRoot: Boolean): String {
                val path = args.getString(key)
                require(isHome(path) == global) { "Cannot move between the workspace and DSH home." }
                val suffix = if (global) path.removePrefix(HOME).removePrefix("/") else path.removePrefix("./")
                val trimmed = if (key == "name") suffix else suffix.removeSuffix("/")
                val relative = if (allowRoot) trimmed.ifEmpty { "." } else trimmed
                if (!allowRoot || relative != ".") workspacePath(relative)
                require(global || !relative.startsWith("~")) { "Invalid workspace path." }
                args.put(key, relative)
                return relative
            }
            if (args.has(field)) normalize(field, tool == "list_workspace_folder")
            if (tool == "move_workspace_folder") normalize("destination", true)
            if (tool == "rename_workspace_folder") require(validPathPart(args.getString("name")))
            if (tool in changes) {
                check(root.canWriteWorkspace()) { "This folder is read-only." }
                val other = if (global) workspace else home
                if (tool in setOf("delete_workspace_folder", "rename_workspace_folder", "move_workspace_folder")) {
                    protectOtherRoot(root, other, args.getString(field))
                }
            }
            return FileRoute(root, global)
        }

        // An undo must honor the current root bindings as well as the old grant.
        fun protectOtherRoot(root: WorkspaceStorage, other: WorkspaceStorage?, path: String) {
            if (other == null) return
            val base = root.homePath().replace(java.io.File.separatorChar, '/')
            val otherPath = other.homePath().replace(java.io.File.separatorChar, '/')
            if (base != HOME && otherPath != HOME) {
                require(!"$otherPath/".startsWith("$base/$path/", ignoreCase = true)) {
                    "Cannot delete an active root or its parent."
                }
            } else if (root is DocumentWorkspaceStorage && other is DocumentWorkspaceStorage) {
                root.checkOutsideOtherRoot(path, other)
            }
        }
    }
}
