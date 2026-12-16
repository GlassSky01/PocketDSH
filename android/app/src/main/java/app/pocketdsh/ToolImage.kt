package app.pocketdsh

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Locale
import kotlin.math.roundToInt

internal data class ToolImage(val summary: String, val media: String, val data: String) {
    fun messagesContent() = JSONArray().put(JSONObject().put("type", "text").put("text", summary))
        .put(JSONObject().put("type", "image").put("source", JSONObject().put("type", "base64")
            .put("media_type", media).put("data", data)))

    fun chatContent() = JSONObject().put("type", "image_url")
        .put("image_url", JSONObject().put("url", "data:$media;base64,$data"))

    companion object {
        private const val MAX_EDGE = 1568
        private val types = mapOf("png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
            "webp" to "image/webp", "gif" to "image/gif")

        fun read(file: ToolFile): ToolImage {
            val ext = file.path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
            require(ext.isEmpty() || ext in types) { "read_image accepts PNG/JPEG/WebP/GIF files." }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            file.root.open(file.path).use { BitmapFactory.decodeStream(it, null, bounds) }
            val width = bounds.outWidth
            val height = bounds.outHeight
            require(width > 0 && height > 0 && bounds.outMimeType in types.values) { "Invalid or unsupported image." }
            require(ext.isEmpty() || types[ext] == bounds.outMimeType) { "Image format does not match its extension." }
            require(width <= 65535 && height <= 65535 && width.toLong() * height <= 64_000_000) {
                "Image exceeds the supported dimension or pixel limit."
            }
            val edge = maxOf(width, height)
            val options = BitmapFactory.Options().apply {
                inSampleSize = 1
                while (edge / inSampleSize > MAX_EDGE * 2) inSampleSize *= 2
            }
            val decoded = file.root.open(file.path).use { BitmapFactory.decodeStream(it, null, options) }
                ?: error("Could not decode image.")
            val scale = minOf(1.0, MAX_EDGE.toDouble() / edge)
            val w = (width * scale).roundToInt().coerceAtLeast(1)
            val h = (height * scale).roundToInt().coerceAtLeast(1)
            val bitmap = try { Bitmap.createScaledBitmap(decoded, w, h, true) }
                catch (e: Exception) { decoded.recycle(); throw e }
            if (bitmap !== decoded) decoded.recycle()
            val output = ByteArrayOutputStream()
            var format = Bitmap.CompressFormat.JPEG
            try {
                if (bitmap.hasAlpha() && w * h <= 500_000) format = Bitmap.CompressFormat.PNG
                // JPEG discards alpha. Preserve the readability of dark text on transparent pages.
                val encoded = if (bitmap.hasAlpha() && format == Bitmap.CompressFormat.JPEG) {
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { flat ->
                        flat.eraseColor(Color.WHITE)
                        Canvas(flat).drawBitmap(bitmap, 0f, 0f, null)
                    }
                } else bitmap
                try {
                    check(encoded.compress(format, 90, output)) { "Could not encode image." }
                } finally {
                    if (encoded !== bitmap) encoded.recycle()
                }
            } finally {
                bitmap.recycle()
            }
            val media = if (format == Bitmap.CompressFormat.PNG) "image/png" else "image/jpeg"
            val scaled = if (scale == 1.0) "" else String.format(Locale.ROOT,
                " (downscaled from %dx%d px; multiply x coordinates by %.2f and y coordinates by %.2f to locate features in the original file)",
                width, height, width.toDouble() / w, height.toDouble() / h)
            val summary = "<path>${file.display}</path>\n<type>image</type>\n<content>\n" +
                "$media image, ${w}x$h px, ${output.size()} bytes$scaled\n</content>"
            return ToolImage(summary, media, Base64.getEncoder().encodeToString(output.toByteArray()))
        }
    }
}
