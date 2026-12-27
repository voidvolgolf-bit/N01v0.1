package app.mangatranslate

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File

private const val STRIP_HEIGHT = 1024
private const val MAX_TEXTURE_WIDTH = 2048

internal fun pageSliceRanges(height: Int): List<IntRange> {
    require(height > 0)
    return (0 until height step STRIP_HEIGHT).map { top ->
        top until minOf(height, top + STRIP_HEIGHT)
    }
}

internal data class PreparedReaderPage(
    val width: Int,
    val height: Int,
    val slices: List<ImageBitmap>,
    val sampledBlack: Boolean
)

internal fun prepareReaderPage(source: Bitmap): PreparedReaderPage {
    require(source.config != Bitmap.Config.HARDWARE) { "A software bitmap is required" }
    val bitmap = if (source.width > MAX_TEXTURE_WIDTH) {
        val scaledHeight = (source.height.toLong() * MAX_TEXTURE_WIDTH / source.width).toInt().coerceAtLeast(1)
        Bitmap.createScaledBitmap(source, MAX_TEXTURE_WIDTH, scaledHeight, true)
    } else source
    // A diagnostic, not a proof of corruption: a real page may be dark.
    val sampledBlack = (0 until 24).all { y ->
        (0 until 12).all { x ->
            val px = bitmap.getPixel(x * (bitmap.width - 1) / 11, y * (bitmap.height - 1) / 23)
            val a = (px ushr 24) and 255
            val r = (px ushr 16) and 255
            val g = (px ushr 8) and 255
            val b = px and 255
            a <= 8 || (r <= 4 && g <= 4 && b <= 4)
        }
    }
    val slices = pageSliceRanges(bitmap.height).map { range ->
        Bitmap.createBitmap(bitmap, 0, range.first, bitmap.width, range.last - range.first + 1).asImageBitmap()
    }
    return PreparedReaderPage(bitmap.width, bitmap.height, slices, sampledBlack)
}

/** A local synthetic image of the same dimensions reported on the affected phone. */
internal fun createReaderDiagnostic(cacheDir: File): File {
    val bitmap = Bitmap.createBitmap(504, 8192, Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val colors = intArrayOf(0xFF1565C0.toInt(), 0xFF00897B.toInt(), 0xFF7B1FA2.toInt(), 0xFFEF6C00.toInt())
        for ((index, range) in pageSliceRanges(bitmap.height).withIndex()) {
            paint.color = colors[index % colors.size]
            canvas.drawRect(0f, range.first.toFloat(), bitmap.width.toFloat(), (range.last + 1).toFloat(), paint)
            paint.color = android.graphics.Color.WHITE
            paint.textSize = 42f
            canvas.drawText("TEST ${index + 1} / 8", 24f, range.first + 100f, paint)
            paint.textSize = 24f
            canvas.drawText("504 x 8192 px", 24f, range.first + 150f, paint)
            canvas.drawLine(0f, range.first + 512f, bitmap.width.toFloat(), range.first + 512f, paint)
        }
        val file = File(cacheDir, "reader-diagnostic-v3.png")
        file.outputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "Diagnostic bitmap could not be saved" }
        }
        return file
    } finally { bitmap.recycle() }
}
