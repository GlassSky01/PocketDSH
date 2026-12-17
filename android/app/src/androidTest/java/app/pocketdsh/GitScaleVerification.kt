package app.pocketdsh

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream

/** A reproducible pack/index pair without requiring a system Git on the device. */
internal fun verifyGitScale(context: Context): String {
    val root = File(context.cacheDir, "scale-" + UUID.randomUUID())
    val meta = File(root, ".git")
    val packs = File(meta, "objects/pack")
    check(packs.mkdirs())
    val storage = LocalHomeStorage(root)
    fun run(command: String) = ScriptSnapshot(context, storage, null, ShellState(), JSONObject().put("command", command),
        "read-only", { _, _ -> }).execute({}, { error("Unexpected approval") }, { _, _, _ -> }).also {
        check(!it.isError) { it.content }
    }.content
    fun bytes(block: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also {
        DataOutputStream(it).use(block)
    }.toByteArray()
    fun sha(data: ByteArray) = MessageDigest.getInstance("SHA-1").digest(data)
    try {
        val content = "fixture\n".toByteArray()
        val blob = gitDigest("blob", content.size.toLong()).digest(content)
        val paths = (0 until 640).map { "item-" + it.toString().padStart(3, '0') }
        val tree = bytes {
            for (path in paths) {
                File(root, path).writeBytes(content)
                write("100644 $path\u0000".toByteArray())
                write(blob)
            }
        }
        val treeId = gitDigest("tree", tree.size.toLong()).digest(tree)
        val who = "Fixture <test@example.invalid> 1700000000 +0000"
        val head = ("tree " + treeId.gitHex() + "\nauthor $who\ncommitter $who\n\nscale\n").toByteArray()
        val commitId = gitDigest("commit", head.size.toLong()).digest(head)
        val index = bytes {
            writeBytes("DIRC")
            writeInt(2)
            writeInt(paths.size)
            for (path in paths) {
                repeat(6) { writeInt(0) }
                writeInt(0x81a4)
                repeat(2) { writeInt(0) }
                writeInt(content.size)
                write(blob)
                writeShort(path.length)
                writeBytes(path)
                write(ByteArray(8 - (62 + path.length) % 8))
            }
        }
        File(meta, "index").writeBytes(index + sha(index))
        File(meta, "HEAD").writeText("ref: refs/heads/main\n")
        check(File(meta, "refs/heads").mkdirs())
        File(meta, "refs/heads/main").writeText(commitId.gitHex() + "\n")
        data class Record(val id: ByteArray, val offset: Int, val crc: Int)
        val entries = mutableListOf<Record>()
        val pack = bytes {
            writeBytes("PACK")
            writeInt(2)
            writeInt(3)
            for ((type, id, data) in listOf(Triple(1, commitId, head), Triple(2, treeId, tree), Triple(3, blob, content))) {
                val encoded = bytes {
                    var n = data.size shr 4
                    write((type shl 4) or (data.size and 15) or (if (n > 0) 128 else 0))
                    while (n > 0) {
                        write((n and 127) or (if (n >= 128) 128 else 0))
                        n = n shr 7
                    }
                    val compressed = ByteArrayOutputStream()
                    DeflaterOutputStream(compressed).use { it.write(data) }
                    write(compressed.toByteArray())
                }
                entries.add(Record(id, size(), CRC32().also { it.update(encoded) }.value.toInt()))
                write(encoded)
            }
        }
        val packId = sha(pack)
        entries.sortBy { it.id.gitHex() }
        val idx = bytes {
            writeInt(0xff744f63.toInt())
            writeInt(2)
            repeat(256) { i -> writeInt(entries.count { (it.id[0].toInt() and 255) <= i }) }
            entries.forEach { write(it.id) }
            entries.forEach { writeInt(it.crc) }
            entries.forEach { writeInt(it.offset) }
            write(packId)
        }
        File(packs, "pack-" + packId.gitHex() + ".pack").writeBytes(pack + packId)
        File(packs, "pack-" + packId.gitHex() + ".idx").writeBytes(idx + sha(idx))
        check(run("git show HEAD:item-500") == "fixture\n")
        check(run("git status --short") == "(no output)")
        File(root, "item-215").writeText("modified\n")
        check(run("git status --short") == " M item-215\n")
        check(run("git diff --name-only") == "item-215\n")
        return "PASS: packed Git, batch status and diff on 640 tracked files.\n"
    } finally {
        root.deleteRecursively()
    }
}
