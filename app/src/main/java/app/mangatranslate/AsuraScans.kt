package app.mangatranslate

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import okhttp3.OkHttpClient
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import java.io.IOException
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Public Asura Scans adapter. Uses the public series API and chapter page metadata.
 * Premium chapters are intentionally skipped; this does not bypass login or access controls.
 */
object AsuraScansApi {
    private const val SITE = "https://asurascans.com"
    private const val API = "https://api.asurascans.com/api"
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .build()

    private suspend fun text(url: String, accept: String = "application/json"): String =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/122 Mobile Safari/537.36")
                .header("Accept", accept)
                .header("Referer", "$SITE/")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("Asura Scans HTTP ${response.code}")
                response.body?.string().orEmpty()
            }
        }

    suspend fun search(query: String): List<MangaItem> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val root = JSONObject(text("$API/series?offset=0&limit=30&search=$q"))
        val data = root.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            val item = data.optJSONObject(i) ?: return@mapNotNull null
            val slug = item.optString("slug")
            val title = item.optString("title")
            if (slug.isBlank() || title.isBlank()) return@mapNotNull null
            val cover = item.optString("coverUrl").ifBlank { item.optString("cover") }
            val publicUrl = item.optString("public_url")
            MangaItem(publicUrl.ifBlank { "/comics/$slug" }, title, cover, "Asura Scans")
        }
    }

    suspend fun chapters(manga: MangaItem): List<ChapterItem> {
        val rawId = manga.id
        val url = when {
            rawId.startsWith("https://") || rawId.startsWith("http://") -> rawId
            rawId.startsWith("/") -> SITE + rawId
            else -> "$SITE/comics/$rawId"
        }
        val path = url.removePrefix(SITE)
        val doc = Jsoup.parse(text(url, "text/html,application/xhtml+xml"), url)
        val raw = astroValue(doc, "chapters") ?: error("Asura Scans: список глав не найден")
        val root = raw as? JSONObject
        val array = when {
            raw is JSONArray -> raw
            root?.optJSONArray("chapters") != null -> root.optJSONArray("chapters")
            else -> null
        } ?: error("Asura Scans: неожиданный формат списка глав")
        val slug = path.substringBefore("/chapter/").substringAfterLast("/")
        return (0 until array.length()).mapNotNull { i ->
            val ch = array.optJSONObject(i) ?: return@mapNotNull null
            if (ch.optBoolean("is_premium") || ch.optBoolean("is_locked")) return@mapNotNull null
            val number = ch.opt("number")?.toString()?.takeIf { it != "null" }
                ?: ch.opt("chapter")?.toString()?.takeIf { it != "null" }
                ?: return@mapNotNull null
            val title = ch.optString("title")
            val seriesSlug = ch.optString("series_slug").ifBlank { slug }
            val chapterUrl = "$SITE/comics/$seriesSlug/chapter/$number"
            ChapterItem(chapterUrl, "Chapter $number" + if (title.isNotBlank()) " — $title" else "", number, chapterUrl, "Asura Scans")
        }.reversed()
    }

    // Share one dispatcher and pace every attempt, including retries.
    private val lastImageRequestNanos = AtomicLong(0L)

    private fun waitForImageRequest(chain: Interceptor.Chain, millis: Long) {
        var remaining = millis
        while (remaining > 0) {
            if (chain.call().isCanceled()) throw IOException("Загрузка страницы отменена")
            val chunk = minOf(remaining, 100L)
            try { Thread.sleep(chunk) }
            catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Загрузка страницы прервана")
            }
            remaining -= chunk
        }
        if (chain.call().isCanceled()) throw IOException("Загрузка страницы отменена")
    }

    private fun awaitImageSlot(chain: Interceptor.Chain) {
        while (true) {
            if (chain.call().isCanceled()) throw IOException("Загрузка страницы отменена")
            val now = System.nanoTime()
            val previous = lastImageRequestNanos.get()
            val waitNanos = if (previous == 0L) 0L else 950_000_000L - (now - previous)
            if (waitNanos > 0L) {
                waitForImageRequest(chain, (waitNanos + 999_999L) / 1_000_000L)
            } else if (lastImageRequestNanos.compareAndSet(previous, now)) {
                return
            }
        }
    }

    private fun paceImageRequests(chain: Interceptor.Chain): okhttp3.Response {
        var retries = 0
        while (true) {
            awaitImageSlot(chain)
            val response = chain.proceed(chain.request())
            if (!(response.code == 429 || response.code == 503) || retries >= 2) return response
            val header = response.header("Retry-After")
            val seconds = header?.toLongOrNull()
            // Don't automatically retry an imposed long or date-based wait.
            if (header != null && (seconds == null || seconds !in 0L..5L)) return response
            val waitMillis = maxOf(1200L * (retries + 1), (seconds ?: 0L) * 1000L)
            response.close()
            waitForImageRequest(chain, waitMillis)
            retries++
        }
    }

    private val sharedImageClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 4
            maxRequestsPerHost = 2
        }
        client.newBuilder()
            .dispatcher(dispatcher)
            // Decode only the final response, after network retries have completed.
            .addInterceptor(::unscrambleImage)
            .addInterceptor(::paceImageRequests)
            .build()
    }

    fun imageHttpClient(): OkHttpClient = sharedImageClient

    private fun unscrambleImage(chain: Interceptor.Chain): okhttp3.Response {
        val request = chain.request()
        val response = chain.proceed(request)
        // Preserve HTTP errors for the caller. Never try to decode a 429/503 HTML body.
        if (!response.isSuccessful) return response
        val fragment = request.url.fragment ?: return response
        if (!fragment.startsWith("{")) return response

        val body = response.body
        val bytes = response.use {
            val stream = body?.source() ?: throw IOException("Пустое изображение")
            val byteLimit = 24L * 1024 * 1024
            if (stream.request(byteLimit + 1L)) throw IOException("Слишком большой файл изображения")
            stream.readByteArray()
        }
        val metadata = try { JSONObject(fragment) }
        catch (e: org.json.JSONException) { throw IOException("Некорректные метаданные страницы", e) }
        val tiles = metadata.optJSONArray("tiles") ?: throw IOException("Нет схемы страницы")
        val cols = metadata.optInt("tileCols", 4)
        val rows = metadata.optInt("tileRows", 5)
        if (cols !in 1..64 || rows !in 1..64 || tiles.length() != cols * rows) {
            throw IOException("Некорректная схема плиток Asura Scans")
        }
        val indexes = (0 until tiles.length()).map { tiles.optInt(it, -1) }
        if (indexes.any { it !in 0 until cols * rows } || indexes.toSet().size != indexes.size) {
            throw IOException("Некорректные индексы плиток Asura Scans")
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Не удалось декодировать страницу Asura Scans")
        var sample = 1
        while (bounds.outWidth / sample > 4096 || bounds.outHeight / sample > 8192 ||
            (bounds.outWidth.toLong() / sample) * (bounds.outHeight.toLong() / sample) > 6_000_000L) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw IOException("Не удалось декодировать страницу Asura Scans")
        try {
            val tileW = source.width / cols
            val tileH = source.height / rows
            if (tileW <= 0 || tileH <= 0) throw IOException("Некорректный размер плиток Asura Scans")
            val output = Bitmap.createBitmap(tileW * cols, tileH * rows, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(output)
                for ((w, j) in indexes.withIndex()) {
                    val srcCol = w % cols
                    val srcRow = w / cols
                    val dstCol = j % cols
                    val dstRow = j / cols
                    val srcRect = Rect(srcCol * tileW, srcRow * tileH, (srcCol + 1) * tileW, (srcRow + 1) * tileH)
                    val dstRect = Rect(dstCol * tileW, dstRow * tileH, (dstCol + 1) * tileW, (dstRow + 1) * tileH)
                    canvas.drawBitmap(source, srcRect, dstRect, null)
                }
                val buffer = Buffer()
                if (!output.compress(Bitmap.CompressFormat.WEBP, 94, buffer.outputStream())) {
                    throw IOException("Не удалось подготовить изображение")
                }
                val length = buffer.size
                return response.newBuilder()
                    .removeHeader("Content-Encoding")
                    .removeHeader("Content-Length")
                    .removeHeader("Content-Type")
                    .header("Content-Type", "image/webp")
                    .header("Content-Length", length.toString())
                    .body(buffer.asResponseBody("image/webp".toMediaType(), length))
                    .build()
            } finally { output.recycle() }
        } finally { source.recycle() }
    }

    suspend fun pages(chapterUrl: String): List<String> {
        val url = if (chapterUrl.startsWith("http")) chapterUrl else SITE + chapterUrl
        val doc = Jsoup.parse(text(url, "text/html,application/xhtml+xml"), url)
        val raw = astroValue(doc, "pages") ?: error("Asura Scans: страницы главы не найдены")
        val root = raw as? JSONObject
        val array = when {
            raw is JSONArray -> raw
            root?.optJSONArray("pages") != null -> root.optJSONArray("pages")
            else -> null
        } ?: error("Asura Scans: неожиданный формат страниц")
        val result = (0 until array.length()).mapNotNull { i ->
            val page = array.optJSONObject(i) ?: return@mapNotNull null
            val pageUrl = page.optString("url").takeIf { it.startsWith("https://") }
                ?: return@mapNotNull null
            val tiles = page.optJSONArray("tiles")
            if (tiles == null || tiles.length() == 0) pageUrl
            else {
                val metadata = JSONObject()
                    .put("tiles", tiles)
                    .put("tileCols", page.optInt("tile_cols", 4))
                    .put("tileRows", page.optInt("tile_rows", 5))
                pageUrl.substringBefore("#") + "#" + metadata.toString()
            }
        }
        if (result.isEmpty()) error("Asura Scans не вернул прямые изображения")
        return result
    }

    fun referer(chapterUrl: String): String =
        if (chapterUrl.startsWith("http")) chapterUrl else SITE + chapterUrl

    private fun astroValue(doc: org.jsoup.nodes.Document, key: String): Any? {
        val el = doc.select("[props*=$key]").firstOrNull() ?: return null
        val encoded = el.attr("props")
        if (encoded.isBlank()) return null
        val parsed = runCatching { JSONTokener(encoded).nextValue() }.getOrNull()
        return unwrapAstro(parsed)
    }

    private fun unwrapAstro(value: Any?): Any? = when (value) {
        is JSONArray -> {
            if (value.length() == 2 && value.opt(0) is Number) unwrapAstro(value.opt(1))
            else JSONArray().also { out ->
                for (i in 0 until value.length()) out.put(unwrapAstro(value.opt(i)))
            }
        }
        is JSONObject -> JSONObject().also { out ->
            val keys = value.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                out.put(key, unwrapAstro(value.opt(key)))
            }
        }
        else -> value
    }
}
