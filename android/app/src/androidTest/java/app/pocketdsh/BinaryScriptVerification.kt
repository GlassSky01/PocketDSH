package app.pocketdsh

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Run on both app-private files and a real SAF tree. No provider or network required. */
internal fun verifyBinaryScripts(context: Context, storage: WorkspaceStorage) {
    val directory = "byte-io"
    val owner = checkNotNull(WorkspaceHistory.owner(UUID.randomUUID().toString(), "binary"))
    val history = WorkspaceHistory(context.fileTransactions)
    val raw = ByteArray(4096) { it.toByte() }
    val observed = mutableListOf<String>()
    val cwd = ShellState(directory)
    fun run(command: String, policy: String, approve: (JSONObject) -> Boolean = { error("Unexpected approval") }): String {
        val args = JSONObject().put("command", command)
        val result = ScriptSnapshot(context, storage, null, cwd, args, policy, { _, _ -> })
            .execute({}, approve, owner) { path, before, after ->
                check(before is WorkspaceChanges.Version.Binary || after is WorkspaceChanges.Version.Binary)
                observed.add(path)
            }
        check(!result.isError) { result.content }
        return result.content
    }
    fun get(path: String) = storage.readBounded("$directory/$path", SCRIPT_FILE_LIMIT)
    fun put(path: String, bytes: ByteArray) = storage.write("$directory/$path") { it.write(bytes) }
    storage.createFolder(directory)
    try {
        put("all.bin", raw)
        val command = WorkspaceShell("cat all.bin > redirected.bin && head -n 1 all.bin >> redirected.bin && cat all.bin | cat >> redirected.bin",
            storage, null, ShellState(directory), historyOwner = owner) { plan, files, active ->
            FilterPipeline(context, plan, files).run(active)
        }
        check(!command.execute(true, context.fileTransactions, {}, { _, _ -> error("Expected streaming IO") }) { _, _, _ -> }.isError)
        check(get("redirected.bin").contentEquals(raw + raw.copyOf(11) + raw))
        history.undo(storage, null, owner, history.review(owner).revision)
        check(!storage.exists("$directory/redirected.bin"))
        val js = """node -e 'const fs=require("fs"), b=fs.readFileSync("all.bin"); b[1]=254; fs.writeFileSync("all.bin",b)'"""
        check(runCatching { run(js, "read-only") }.exceptionOrNull()?.message?.contains("Read-only") == true)
        check(runCatching { run(js, "ask") { false } }.exceptionOrNull()?.message?.contains("rejected") == true)
        check(get("all.bin").contentEquals(raw) && observed.isEmpty())
        val external = raw.clone().apply { set(lastIndex, 8) }
        val error = runCatching { run(js, "ask") {
            put("all.bin", external)
            true
        } }.exceptionOrNull()
        check(error?.message?.contains("changed during script") == true && get("all.bin").contentEquals(external))
        put("all.bin", raw)
        run(js, "ask") { request ->
            check("all.bin" in request.getJSONArray("changes").toString() && BinaryFiles.encode(raw) !in request.toString())
            true
        }
        check(get("all.bin").contentEquals(raw.clone().apply { set(1, -2) }))
        run("""cat all.bin | python3 -c 'import sys; sys.stdout.buffer.write(sys.stdin.buffer.read()[::-1])' | node -e 'process.stdout.write(require("fs").readFileSync(0,null))' > out.bin""",
            "workspace-write")
        check(get("out.bin").contentEquals(get("all.bin").reversedArray()))
        check(observed.toSet() == setOf("$directory/all.bin", "$directory/out.bin"))
        val review = history.review(owner)
        check(review.items.size == 2)
        history.undo(storage, null, owner, review.revision)
        check(get("all.bin").contentEquals(raw) && !storage.exists("$directory/out.bin"))

        val archive = ByteArrayOutputStream()
        ZipOutputStream(archive).use { zip ->
            for ((path, bytes) in mapOf("word/document.xml" to "<t>before</t>".toByteArray(), "word/media/fixture.bin" to raw)) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        put("source.zip", archive.toByteArray())
        run("""python3 -c 'from zipfile import ZipFile
with ZipFile("source.zip") as src, ZipFile("result.zip","w") as dst:
    for item in src.infolist():
        data=src.read(item)
        if item.filename=="word/document.xml": data=data.replace(b"before","已更新".encode())
        dst.writestr(item,data)'""", "workspace-write")
        ZipInputStream(get("result.zip").inputStream()).use { zip ->
            check(zip.nextEntry.name == "word/document.xml" && zip.readBytes().decodeToString() == "<t>已更新</t>")
            check(zip.nextEntry.name == "word/media/fixture.bin" && zip.readBytes().contentEquals(raw))
            check(zip.nextEntry == null)
        }
        history.undo(storage, null, owner, history.review(owner).revision)
        check(!storage.exists("$directory/result.zip") && get("source.zip").contentEquals(archive.toByteArray()))
    } finally {
        storage.deleteFolder(directory, true)
    }
}
