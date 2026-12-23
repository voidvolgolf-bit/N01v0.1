package app.mangatranslate

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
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
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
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
            page.optString("url").takeIf { it.startsWith("https://") }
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
