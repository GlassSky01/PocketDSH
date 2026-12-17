package app.pocketdsh

import android.content.Context
import org.json.JSONObject
import java.util.UUID

/** Exercise the same SAF grant, journal and native actions used by the WebView. */
internal fun verifyRecoveryActions(context: Context, workspace: String, storage: WorkspaceStorage) {
    val session = UUID.randomUUID().toString()
    val reply = UUID.randomUUID().toString()
    val owner = checkNotNull(WorkspaceHistory.owner(session, reply))
    val bytes = byteArrayOf(0, -1, 8, 9, 0, 10)
    val directory = context.fileTransactions
    val actions = HistoryActions(context)
    fun call(action: String, input: JSONObject = JSONObject()) = actions.call(input.put("session", session)
        .put("reply", reply).put("workspace", workspace).put("action", action))
    storage.write("remove/sub/binary.bin") { it.write(bytes) }
    storage.createFolder("remove/empty")
    WorkspaceTransaction(directory) {}.retain(owner).removeTree(ShellPath(storage, "remove", "remove"), true)
    check(!storage.exists("remove"))
    val item = call("trash").getJSONArray("items").objects().single { it.getString("path") == "remove/" }
    check(item.getInt("count") == 5 && item.getLong("bytes") == bytes.size.toLong() + 4L)
    val request = JSONObject().put("id", item.getString("id"))
    check(runCatching { call("restore", request) }.isFailure && !storage.exists("remove"))
    call("restore", request.put("allowWrite", true))
    check(storage.readBounded("remove/sub/binary.bin", 1024).contentEquals(bytes))
    check(storage.listFolder("remove/empty").isEmpty())
    check(call("review").getInt("total") == 0)
    check(runCatching { call("restore", request) }.isFailure)

    val tools = TextTools(storage, null, directory, historyOwner = owner) {}
    fun text(name: String, path: String, value: String? = null) = tools.call(name,
        JSONObject().put("file_path", path).put("content", value), {}, { _, _, _ -> })
    text("read", "remove/sub/child.txt")
    text("write", "remove/sub/child.txt", "first save")
    val shell = WorkspaceShell("echo next > remove/sub/child.txt", storage, null, historyOwner = owner)
    check(!shell.execute(true, directory, {}, { _, _ -> error("Unexpected filter") }) { _, _, _ -> }.isError)
    text("write", "remove/other.txt", "created")
    val review = call("review")
    check(review.getInt("total") == 2)
    val child = review.getJSONArray("items").objects().single { it.getString("path") == "remove/sub/child.txt" }
    val single = JSONObject().put("id", child.getString("id")).put("allowWrite", true)
        .put("revision", review.getString("revision"))
    call("undo", single)
    check(WorkspaceFiles.readText(storage, "remove/sub/child.txt") == "test")
    check(storage.exists("remove/other.txt"))
    check(runCatching { call("undo", single.put("all",true)) }.isFailure)
    call("undo", single.put("revision", call("review").getString("revision")))
    check(!storage.exists("remove/other.txt") && call("review").getInt("total") == 0)
}
