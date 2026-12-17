package app.pocketdsh

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Only called by the trusted local WebView. No arbitrary source/destination
 * paths, backup contents or storage identifiers cross this bridge. */
internal class HistoryActions(private val context: Context) {
    private val history = WorkspaceHistory(context.fileTransactions)

    fun call(args: JSONObject): JSONObject {
        val action = args.getString("action")
        val owner = WorkspaceHistory.owner(args.optString("session"), args.optString("reply"))
        val offset = args.optInt("offset", 0).also { require(it >= 0) }
        if (action == "review") {
            val review = history.review(requireNotNull(owner))
            return page(review.items.drop(offset)).put("revision", review.revision).put("total", review.items.size)
        }
        val workspace = args.optString("workspace").takeIf { it.isNotEmpty() && it != "unassigned" }?.let {
            require(it != GlobalHome.ID && !it.startsWith("instruction-home-"))
            runCatching { WorkspaceFiles.storage(context, validateWorkspaceId(it)) }.getOrNull()
        }
        val home = runCatching { GlobalHome(context).storage() }.getOrNull()
        if (action == "trash") return page(history.trash(workspace, home, offset))
        check(args.optBoolean("allowWrite", false)) { "BACKUP_READ_ONLY" }
        val count = when (action) {
            "undo" -> history.undo(workspace, home, requireNotNull(owner), args.getString("revision"),
                if (args.optBoolean("all")) null else args.getString("id"))
            "restore" -> history.restore(workspace, home, args.getString("id"))
            else -> error("Unknown file history operation.")
        }
        return JSONObject().put("count", count)
    }

    private fun page(rows: List<WorkspaceHistory.Item>): JSONObject {
        val items = JSONArray()
        for (item in rows.take(50)) {
            items.put(JSONObject().put("id", item.id).put("path", item.path).put("folder", item.folder)
                .put("bytes", item.bytes).put("at", item.at).put("count", item.count).put("kind", item.kind))
        }
        return JSONObject().put("items", items).put("more", rows.size > 50)
    }
}
