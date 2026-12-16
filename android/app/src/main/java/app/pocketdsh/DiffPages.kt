package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/** Immutable local diff pages. The index at the end allows direct reads without scanning older pages. */
internal class DiffPages(private val directory: File) {
    private val id = UUID.randomUUID().toString()
    private val file = File(directory, id)
    private val offsets = mutableListOf<Long>()
    private var page = JSONArray()
    private var rows = 0
    private var chars = 0
    private var startX = 0
    private var startY = 0
    private var x = 0
    private var y = 0
    private var lines = JSONArray()
    private var clipped = false
    private lateinit var out: RandomAccessFile

    fun begin(old: Int, new: Int) {
        endBlock()
        startX = old
        startY = new
        x = old
        y = new
    }

    fun emit(sign: Char, text: String) {
        if (rows >= 240 || rows > 0 && chars + text.length > 48 * 1024) flush()
        val display = if (text.length <= 48 * 1024) text else {
            clipped = true
            utf8Prefix(text.take(48 * 1024 + 2), 48 * 1024) + "…"
        }
        lines.put(sign + display)
        chars += display.length
        rows++
        if (sign != '+') x++
        if (sign != '-') y++
    }

    private fun endBlock() {
        if (lines.length() == 0) return
        page.put(JSONObject().put("oldStart", startX + 1).put("newStart", startY + 1)
            .put("oldLines", x - startX).put("newLines", y - startY).put("lines", lines))
        lines = JSONArray()
        startX = x
        startY = y
    }

    private fun flush() {
        endBlock()
        val data = page.toString().toByteArray()
        offsets.add(out.filePointer)
        out.writeInt(data.size)
        out.write(data)
        page = JSONArray()
        rows = 0
        chars = 0
    }

    fun save(entry: JSONObject, render: (DiffPages) -> Unit) {
        try {
            check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
            RandomAccessFile(file, "rw").use {
                out = it
                it.writeLong(0)
                render(this)
                flush()
                val index = it.filePointer
                offsets.forEach(it::writeLong)
                it.seek(0)
                it.writeLong(index)
            }
            entry.put("diffRef", id).put("diffPages", offsets.size)
            if (clipped) entry.put("diffClipped", true)
        } catch (_: Exception) {
            file.delete()
            entry.put("diffOmitted", true)
        }
    }

    companion object {
        private val valid = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")

        fun read(directory: File, id: String, number: Int): JSONArray {
            require(valid.matches(id) && number >= 0)
            val file = File(directory, id)
            return RandomAccessFile(file, "r").use {
                val index = it.readLong()
                require(index in 8..it.length() && number < (it.length() - index) / 8)
                it.seek(index + 8L * number)
                val offset = it.readLong()
                require(offset in 8 until index)
                it.seek(offset)
                val size = it.readInt()
                require(size in 1..524288 && it.filePointer + size <= index)
                val bytes = ByteArray(size)
                it.readFully(bytes)
                JSONArray(String(bytes, Charsets.UTF_8))
            }
        }

        fun trim(directory: File) {
            var total = 0L
            directory.listFiles()?.filter { valid.matches(it.name) && it.isFile }
                ?.sortedByDescending { it.lastModified() }?.forEach {
                    total += it.length()
                    if (total > 128L * 1024 * 1024) it.delete()
                }
        }
    }
}
