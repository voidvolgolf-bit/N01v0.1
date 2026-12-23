package app.mangatranslate

import android.content.Context
import android.graphics.BitmapFactory
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.common.model.DownloadConditions
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

data class TranslationBlock(val text: String, val x: Float, val y: Float, val width: Float, val height: Float)

object ReaderEngine {
    private val http = OkHttpClient()
    suspend fun download(context: Context, url: String, destination: File, referer: String? = null): File {
        if (destination.exists() && destination.length() > 0) return destination
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            destination.parentFile?.mkdirs()
            val requestBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 10; SM-G960F) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Accept", "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8")
            when {
                !referer.isNullOrBlank() -> requestBuilder.header("Referer", referer)
                url.contains("mangadex", ignoreCase = true) -> requestBuilder.header("Referer", "https://mangadex.org/")
            }
            var lastError: Exception? = null
            repeat(3) { attempt ->
                try {
                            val downloader = if (url.contains("#")) AsuraScansApi.imageHttpClient() else http
                    downloader.newCall(requestBuilder.build()).execute().use { response ->
                        if (!response.isSuccessful) error("HTTP ${response.code}")
                        val body = response.body ?: error("Пустой ответ сервера")
                        val type = body.contentType()?.type.orEmpty()
                        if (type != "image" && !body.contentType()?.subtype.orEmpty().contains("octet-stream")) {
                            error("Сервер вернул не изображение (${body.contentType()})")
                        }
                        FileOutputStream(destination).use { output ->
                            body.byteStream().use { input -> input.copyTo(output) }
                        }
                    }
                    if (destination.length() < 1024L) error("Получен пустой или повреждённый файл")
                    return@withContext
                } catch (e: Exception) {
                    lastError = e
                    destination.delete()
                    if (attempt < 2) kotlinx.coroutines.delay(500L * (attempt + 1))
                }
            }
            throw IllegalStateException("Не удалось скачать страницу: ${lastError?.message ?: "ошибка сети"}", lastError)
        }
        return destination
    }

    suspend fun downloadChapter(context: Context, chapterId: String, urls: List<String>, referer: String? = null): List<String> {
        val dir = File(context.filesDir, "chapters/$chapterId")
        return urls.mapIndexed { index, url ->
            val file = File(dir, "%04d.jpg".format(index + 1))
            download(context, url, file, referer).absolutePath
        }
    }

    suspend fun translatePage(context: Context, pathOrUrl: String, target: String, source: String, referer: String? = null): Pair<Int, List<TranslationBlock>> {
        val file = if (pathOrUrl.startsWith("http")) {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(pathOrUrl.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            download(context, pathOrUrl, File(context.cacheDir, "ocr_$digest.img"), referer)
        } else File(pathOrUrl)
        val bitmap = BitmapFactory.decodeFile(file.absolutePath)
            ?: error("Не удалось декодировать изображение страницы")
        val recognizer = when (source) {
            "Japanese" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            "Chinese" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            "Korean" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }
        var translator: com.google.mlkit.nl.translate.Translator? = null
        return try {
            val recognized = recognizer.process(InputImage.fromBitmap(bitmap, 0)).awaitTask()
            if (recognized.textBlocks.isEmpty()) return 0 to emptyList()
            val sourceLang = when (source) {
                "Japanese" -> TranslateLanguage.JAPANESE
                "Chinese" -> TranslateLanguage.CHINESE
                "Korean" -> TranslateLanguage.KOREAN
                else -> TranslateLanguage.ENGLISH
            }
            val targetLang = if (target == "Русский") TranslateLanguage.RUSSIAN else TranslateLanguage.ENGLISH
            val activeTranslator = Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(sourceLang)
                    .setTargetLanguage(targetLang)
                    .build()
            )
            translator = activeTranslator
            activeTranslator.downloadModelIfNeeded(DownloadConditions.Builder().build()).awaitTask()
            val blocks = mutableListOf<TranslationBlock>()
            for (block in recognized.textBlocks) {
                val rect = block.boundingBox ?: continue
                val raw = block.text.trim()
                if (raw.isBlank()) continue
                val translated = activeTranslator.translate(raw).awaitTask().trim()
                if (translated.isBlank()) continue
                blocks += TranslationBlock(
                    translated,
                    (rect.left.toFloat() / bitmap.width).coerceIn(0f, 1f),
                    (rect.top.toFloat() / bitmap.height).coerceIn(0f, 1f),
                    (rect.width().toFloat() / bitmap.width).coerceIn(0f, 1f),
                    (rect.height().toFloat() / bitmap.height).coerceIn(0f, 1f)
                )
            }
            blocks.size to blocks
        } catch (e: Exception) {
            throw IllegalStateException("Ошибка распознавания/перевода: ${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            translator?.close()
            recognizer.close()
            bitmap.recycle()
        }
    }
}

private suspend fun <T> com.google.android.gms.tasks.Task<T>.awaitTask(): T =
    suspendCancellableCoroutine { continuation ->
        addOnSuccessListener { if (continuation.isActive) continuation.resume(it) }
        addOnFailureListener { if (continuation.isActive) continuation.resumeWithException(it) }
        addOnCanceledListener { continuation.cancel() }
    }
