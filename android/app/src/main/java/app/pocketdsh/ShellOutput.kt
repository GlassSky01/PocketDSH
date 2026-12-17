package app.pocketdsh

import java.io.File

/** Unconsumed output. Spill older chunks to the app's private temp directory. */
internal class ShellOutput : AutoCloseable {
    private val tail = StringBuilder()
    private var spill: File? = null
    var dropped = false
        private set
    val length get() = tail.length + (spill?.length() ?: 0L)
    val empty get() = length == 0L

    fun append(text: String) {
        tail.append(text)
        if (tail.length <= 131072) return
        var end = tail.length - 65536
        if (tail[end].isLowSurrogate()) end++
        if (!dropped) try {
            val file = spill ?: File.createTempFile("pdsh-shell-", ".part").also { spill = it }
            val bytes = tail.substring(0, end).toByteArray()
            if (file.length() + bytes.size <= 4L * 1024 * 1024) file.appendBytes(bytes)
            else dropped = true
        } catch (_: Exception) {
            dropped = true
        }
        tail.delete(0, end)
    }

    fun text(): String {
        val file = spill ?: return tail.toString()
        return try { file.readText() + tail } catch (_: Exception) {
            dropped = true
            tail.toString()
        }
    }

    override fun close() {
        tail.clear()
        spill?.delete()
        spill = null
        dropped = false
    }

    companion object {
        fun expire() {
            val cutoff = System.currentTimeMillis() - 86400000L
            File(System.getProperty("java.io.tmpdir") ?: return).listFiles()?.forEach {
                if (it.name.startsWith("pdsh-shell-") && it.name.endsWith(".part") && it.lastModified() < cutoff) it.delete()
            }
        }
    }
}
