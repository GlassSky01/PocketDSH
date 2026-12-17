package app.pocketdsh

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import java.util.zip.InflaterInputStream

class GitPackTest {
    @get:Rule val folder = TemporaryFolder()

    private fun git(vararg args: String, input: String = ""): String {
        val proc = ProcessBuilder(listOf("git") + args).directory(folder.root).start()
        proc.outputStream.bufferedWriter().use { it.write(input) }
        val text = proc.inputStream.bufferedReader().use { it.readText() }
        val error = proc.errorStream.bufferedReader().use { it.readText() }
        check(proc.waitFor() == 0) { error }
        return text.trim()
    }

    @Test fun resolvesRealGitPacks() {
        git("init", "-q", "-b", "main")
        git("config", "core.autocrlf", "false")
        val content = File(folder.root, "sample.txt")
        val objects = linkedMapOf<String, ByteArray>()
        repeat(15) { n ->
            content.writeText(("a".repeat(9000) + "b".repeat(5000) + "中文 $n\n").repeat(3))
            val oid = git("hash-object", "-w", "sample.txt")
            objects[oid] = content.readBytes()
        }
        val noise = File(folder.root, "random.bin")
        noise.writeBytes(ByteArray(5 * 1024 * 1024).also { Random(25).nextBytes(it) })
        val big = git("hash-object", "-w", "random.bin")
        for (offsets in listOf(false, true)) {
            val prefix = if (offsets) "ofs" else "ref"
            val type = if (offsets) "--delta-base-offset" else "--no-delta-base-offset"
            val hash = git("pack-objects", "--quiet", "--window=15", "--depth=10", type, prefix,
                input = (objects.keys + big).joinToString("\n", postfix = "\n"))
            val packFile = File(folder.root, "$prefix-$hash.pack")
            val idx = File(folder.root, "$prefix-$hash.idx")
            check(packFile.length() > 4_194_304)
            val delta = git("verify-pack", "-v", idx.name).lineSequence()
                .first { it.trim().split(Regex("\\s+")).size == 7 && it.substringBefore(' ') in objects }
                .substringBefore(' ')
            var opens = 0
            val pack = GitPack(idx.readBytes(), { opens++; packFile.inputStream() }, {})
            val raw = InflaterInputStream(checkNotNull(pack.loose(delta)).inputStream()).use { it.readBytes() }
            check(opens >= 2)
            check(raw.contentEquals(("blob " + objects.getValue(delta).size + "\u0000").toByteArray() + objects.getValue(delta)))
            check(pack.loose("0".repeat(40)) == null)
            check(runCatching { pack.loose(big) }.isFailure)
            val broken = idx.readBytes()
            broken[1050] = (broken[1050].toInt() xor 1).toByte()
            check(runCatching { GitPack(broken, { packFile.inputStream() }, {}) }.isFailure)
            val short = GitPack(idx.readBytes(), { packFile.inputStream().use { it.readNBytes(12) }.inputStream() }, {})
            check(runCatching { short.loose(delta) }.isFailure)
        }
    }

    @Test fun streamsBinaryFilesAndRejectsStaleData() {
        val storage = LocalHomeStorage(folder.root)
        val file = File(folder.root, "data.bin")
        val bytes = ByteArray(5 * 1024 * 1024).also { Random(8).nextBytes(it) }
        file.writeBytes(bytes)
        val files = ShellFiles(storage, null, ShellState(), false, {}, { _, _ -> }, { _, _, _ -> })
        val content = GitContent(files) {}
        val path = files.resolve("data.bin")
        git("init", "-q")
        check(content.hash(path) == git("hash-object", file.name))
        content.verify(path, bytes)
        content.verifyUnloaded(emptySet())
        bytes[1234]++
        file.writeBytes(bytes)
        check(runCatching { content.verifyUnloaded(emptySet()) }.exceptionOrNull()?.message?.contains("Git input changed") == true)
        content.verifyUnloaded(setOf(path)) // loaded bytes get a separate exact comparison
        check(runCatching { content.verify(path, bytes) }.isFailure)
    }
}
