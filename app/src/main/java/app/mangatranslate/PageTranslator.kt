package app.mangatranslate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

internal data class OcrWindow(val top: Int, val bottom: Int, val ownerTop: Int, val ownerBottom: Int)
internal fun ocrWindows(height: Int): List<OcrWindow> {
    require(height > 0)
    return (0 until height step 1400).map { top ->
        OcrWindow(maxOf(0, top - 160), minOf(height, top + 1560), top, minOf(height, top + 1400))
    }
}
private data class LocalText(val text: String, val rect: Rect)
internal data class TranslatedPage(val page: PreparedReaderPage, val replaced: Int, val skipped: Int)

internal object PageTranslator {
    private val gate = Mutex()
    private val contexts = LinkedHashMap<Pair<String, Int>, List<String>>()

    suspend fun translate(context: Context, original: Bitmap, id: String, language: String, cloud: Boolean, key: String, chapter: String, title: String, index: Int): TranslatedPage =
        withContext(Dispatchers.Default) {
            gate.withLock {
                // Use the very bitmap already decoded by the reader: no extra network image request.
                val folder = File(context.cacheDir, "ru_text_v2")
                val digest = MessageDigest.getInstance("SHA-256")
                    .digest("$id|${original.width}|${original.height}|$language|ru|${if (cloud) GeminiTranslator.MODEL else "offline"}".toByteArray())
                    .joinToString("") { "%02x".format(it) }
                val file = File(folder, "$digest.json")
                val cached = withContext(Dispatchers.IO) { readCache(file) }
                val blocks = cached ?: run {
                    if (cloud && key.isBlank()) throw TranslationFailure("Добавь бесплатный API-ключ Gemini в настройках.")
                    val recognized = recognize(original, language)
                    if (cloud && recognized.isNotEmpty()) {
                        val previous = contexts[chapter to (index - 1)].orEmpty()
                        val translated = GeminiTranslator.translate(key, language, title, recognized.map { it.text }, previous)
                        recognized.zip(translated).map { (item, text) -> LocalText(text, item.rect) }
                    } else if (cloud) emptyList() else translateOffline(recognized, language)
                }.also { result ->
                    withContext(Dispatchers.IO) { writeCache(folder, file, result) }
                }
                if (cloud) {
                    contexts[chapter to index] = blocks.map { it.text }.takeLast(16)
                    while (contexts.size > 40) contexts.remove(contexts.keys.first())
                }
                currentCoroutineContext().ensureActive()
                val output = original.copy(Bitmap.Config.ARGB_8888, true)
                    ?: error("Не удалось создать изображение перевода")
                var replaced = 0
                try {
                    val canvas = Canvas(output)
                    for (block in blocks) {
                        currentCoroutineContext().ensureActive()
                        if (drawReplacement(original, canvas, block)) replaced++
                    }
                    val page = prepareReaderPage(output)
                    // prepareReaderPage can return the same bitmap for a short page; do not recycle output.
                    TranslatedPage(page, replaced, blocks.size - replaced)
                } catch (e: Throwable) {
                    output.recycle()
                    throw e
                }
            }
        }

    private suspend fun recognize(bitmap: Bitmap, language: String): List<LocalText> {
        val recognizer = when (language) {
            "Japanese" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            "Chinese" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            "Korean" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }
        try {
            val recognized = mutableListOf<LocalText>()
            for (window in ocrWindows(bitmap.height)) {
                currentCoroutineContext().ensureActive()
                val crop = Bitmap.createBitmap(bitmap, 0, window.top, bitmap.width, window.bottom - window.top)
                try {
                    val scale = (1000f / crop.width).coerceIn(1f, 2f)
                    val input = if (scale > 1f) Bitmap.createScaledBitmap(crop, (crop.width * scale).toInt(), (crop.height * scale).toInt(), true) else crop
                    val result = try { recognizer.process(InputImage.fromBitmap(input, 0)).awaitCompletion() }
                        finally { if (input !== crop) input.recycle() }
                    for (block in result.textBlocks) {
                        val rect = block.boundingBox ?: continue
                        val global = Rect((rect.left / scale).toInt(), (rect.top / scale).toInt() + window.top, (rect.right / scale).toInt(), (rect.bottom / scale).toInt() + window.top)
                        // Overlapping OCR windows: give ownership to the window containing the block center.
                        if (global.centerY() !in window.ownerTop until window.ownerBottom) continue
                        val text = block.text.replace(Regex("\\s+"), " ").trim()
                        if (text.isBlank() || global.width() < 5 || global.height() < 5) continue
                        if (!text.any { it.isLetter() }) continue
                        recognized += LocalText(text, global)
                    }
                } finally { if (crop !== bitmap) crop.recycle() }
            }
            return recognized.sortedWith(compareBy<LocalText> { it.rect.top }.thenBy { it.rect.left })
        } finally { recognizer.close() }
    }

    private suspend fun translateOffline(recognized: List<LocalText>, language: String): List<LocalText> {
        if (recognized.isEmpty()) return emptyList()
        val from = when (language) {
            "Japanese" -> TranslateLanguage.JAPANESE
            "Chinese" -> TranslateLanguage.CHINESE
            "Korean" -> TranslateLanguage.KOREAN
            else -> TranslateLanguage.ENGLISH
        }
        val translator = Translation.getClient(TranslatorOptions.Builder()
            .setSourceLanguage(from).setTargetLanguage(TranslateLanguage.RUSSIAN).build())
        try {
            // The language model downloads only when needed. The text is translated on-device.
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).awaitCompletion()
            val repeated = mutableMapOf<String, String>()
            return recognized.mapNotNull { item ->
                currentCoroutineContext().ensureActive()
                val translated = repeated[item.text] ?: translator.translate(item.text).awaitCompletion().trim()
                    .also { repeated[item.text] = it }
                if (translated.isBlank() || translated.equals(item.text, ignoreCase = true)) null
                else LocalText(translated, item.rect)
            }
        } finally {
            translator.close()
        }
    }

    private fun drawReplacement(source: Bitmap, canvas: Canvas, block: LocalText): Boolean {
        val r = block.rect
        val padX = (r.width() * 0.06f).toInt().coerceIn(2, 14)
        val padY = (r.height() * 0.10f).toInt().coerceIn(2, 12)
        val cover = Rect(
            (r.left - padX).coerceIn(0, source.width), (r.top - padY).coerceIn(0, source.height),
            (r.right + padX).coerceIn(0, source.width), (r.bottom + padY).coerceIn(0, source.height))
        if (cover.width() < 10 || cover.height() < 10) return false
        val inset = 2
        val textWidth = cover.width() - inset * 2
        val textHeight = cover.height() - inset * 2
        val background = sampleBackground(source, cover)
        val brightness = 0.299 * Color.red(background) + 0.587 * Color.green(background) + 0.114 * Color.blue(background)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (brightness > 135) Color.BLACK else Color.WHITE
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        }
        var layout: StaticLayout? = null
        // Find the largest font that fits the replacement area without truncation.
        var size = minOf(textHeight.toFloat(), (textWidth * 0.38f), 72f).coerceAtLeast(5f)
        while (size >= 5f) {
            paint.textSize = size
            val candidate = StaticLayout.Builder.obtain(block.text, 0, block.text.length, paint, textWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false).setLineSpacing(0f, 0.95f).build()
            if (candidate.height <= textHeight && candidate.getLineEnd(candidate.lineCount - 1) == block.text.length) {
                layout = candidate
                break
            }
            size -= 1f
        }
        val fitted = layout ?: return false // Never cover original text if translation does not fit.
        canvas.drawRoundRect(RectF(cover), 2f, 2f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = background })
        canvas.save()
        canvas.translate((cover.left + inset).toFloat(), cover.top + (cover.height() - fitted.height) / 2f)
        fitted.draw(canvas)
        canvas.restore()
        return true
    }

    private fun sampleBackground(bitmap: Bitmap, r: Rect): Int {
        val pixels = mutableListOf<Int>()
        fun add(x: Int, y: Int) {
            val pixel = bitmap.getPixel(x.coerceIn(0, bitmap.width - 1), y.coerceIn(0, bitmap.height - 1))
            if (Color.alpha(pixel) >= 128) pixels += pixel
        }
        for (i in 0..10) {
            val x = r.left + (r.width() - 1) * i / 10
            val y = r.top + (r.height() - 1) * i / 10
            add(x, r.top); add(x, r.bottom - 1); add(r.left, y); add(r.right - 1, y)
        }
        if (pixels.isEmpty()) return Color.WHITE
        // Median perimeter color is resistant to isolated black letters and borders.
        return Color.rgb(pixels.map { Color.red(it) }.sorted()[pixels.size / 2],
            pixels.map { Color.green(it) }.sorted()[pixels.size / 2],
            pixels.map { Color.blue(it) }.sorted()[pixels.size / 2])
    }

    private fun readCache(file: File): List<LocalText>? = runCatching {
        if (!file.isFile) return@runCatching null
        val json = JSONArray(file.readText())
        (0 until json.length()).map { i ->
            val item = json.getJSONObject(i)
            LocalText(item.getString("t"), Rect(item.getInt("l"), item.getInt("y"), item.getInt("r"), item.getInt("b")))
        }
    }.getOrNull()

    private fun writeCache(dir: File, file: File, blocks: List<LocalText>) {
        runCatching {
            dir.mkdirs()
            val json = JSONArray()
            blocks.forEach { block -> json.put(JSONObject().put("t", block.text)
                .put("l", block.rect.left).put("y", block.rect.top).put("r", block.rect.right).put("b", block.rect.bottom)) }
            val temp = File(dir, file.name + ".tmp")
            temp.writeText(json.toString())
            if (!temp.renameTo(file)) temp.delete()
            val files = dir.listFiles()?.filter { it.extension == "json" }?.sortedByDescending { it.lastModified() }.orEmpty()
            var total = 0L
            files.forEach { total += it.length(); if (total > 12L * 1024 * 1024) it.delete() }
        }
    }
}

// Keep bitmap resources valid until ML Kit finishes even if the UI is scrolled away.
private suspend fun <T> Task<T>.awaitCompletion(): T = suspendCoroutine { continuation ->
    addOnCompleteListener { task ->
        if (task.isSuccessful) continuation.resume(task.result)
        else continuation.resumeWithException(task.exception ?: IllegalStateException("ML Kit operation cancelled"))
    }
}
