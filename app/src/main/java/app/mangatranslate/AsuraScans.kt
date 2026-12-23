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

    // Respect Asura's image CDN rate limit: uncontrolled parallel Coil requests
    // can cause most images in a chapter to fail.
    private val lastImageRequestNanos = AtomicLong(0L)

    private fun paceImageRequests(chain: Interceptor.Chain): okhttp3.Response {
        while (true) {
            val now = System.nanoTime()
            val previous = lastImageRequestNanos.get()
            val waitNanos = 950_000_000L - (now - previous)
            if (waitNanos > 0) {
                try {
                    Thread.sleep(waitNanos / 1_000_000L, (waitNanos % 1_000_000L).toInt())
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Загрузка страницы прервана")
                }
            }
            if (lastImageRequestNanos.compareAndSet(previous, System.nanoTime())) break
        }
        var response = chain.proceed(chain.request())
        var retries = 0
        while ((response.code == 429 || response.code == 503) && retries < 2) {
            response.close()
            try { Thread.sleep(1200L * (retries + 1)) }
            catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Повторная загрузка страницы прервана")
            }
            response = chain.proceed(chain.request())
            retries++
        }
        return response
    }

    fun imageHttpClient(): OkHttpClient {
        val dispatcher = Dispatcher().apply {
            maxRequests = 4
            maxRequestsPerHost = 2
        }
        return client.newBuilder()
            .dispatcher(dispatcher)
            .addInterceptor(::paceImageRequests)
            .addInterceptor(::unscrambleImage)
            .build()
    }

    private fun unscrambleImage(chain: Interceptor.Chain): okhttp3.Response {
        val request = chain.request()
        val response = chain.proceed(request)
        val fragment = request.url.fragment ?: return response
        if (!fragment.startsWith("{")) return response
        val metadata = JSONObject(fragment)
        val tiles = metadata.optJSONArray("tiles") ?: return response
        val cols = metadata.optInt("tileCols", 4)
        val rows = metadata.optInt("tileRows", 5)
        if (cols <= 0 || rows <= 0 || tiles.length() != cols * rows) {
            response.close()
            throw IOException("Некорректная схема плиток Asura Scans")
        }
        val source = response.use { res ->
            BitmapFactory.decodeStream(res.body?.byteStream())
        } ?: throw IOException("Не удалось декодировать страницу Asura Scans")
        val tileW = source.width / cols
        val tileH = source.height / rows
        if (tileW <= 0 || tileH <= 0) {
            source.recycle()
            throw IOException("Некорректный размер плиток Asura Scans")
        }
        val output = Bitmap.createBitmap(tileW * cols, tileH * rows, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        for (w in 0 until tiles.length()) {
            val j = tiles.optInt(w, -1)
            if (j !in 0 until cols * rows) {
                source.recycle(); output.recycle()
                throw IOException("Некорректный индекс плитки Asura Scans")
            }
            val srcCol = w % cols
            val srcRow = w / cols
            val dstCol = j % cols
            val dstRow = j / cols
            val srcRect = Rect(srcCol * tileW, srcRow * tileH, (srcCol + 1) * tileW, (srcRow + 1) * tileH)
            val dstRect = Rect(dstCol * tileW, dstRow * tileH, (dstCol + 1) * tileW, (dstRow + 1) * tileH)
            canvas.drawBitmap(source, srcRect, dstRect, null)
        }
        val buffer = Buffer().apply {
            output.compress(Bitmap.CompressFormat.WEBP, 100, outputStream())
        }
        source.recycle()
        output.recycle()
        return response.newBuilder()
            .body(buffer.asResponseBody("image/webp".toMediaType()))
            .build()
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
