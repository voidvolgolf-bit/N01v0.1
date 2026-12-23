package app.mangatranslate

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class MangaItem(val id: String, val title: String, val coverUrl: String = "", val source: String = "MangaDex")
data class ChapterItem(val id: String, val title: String, val chapter: String = "", val externalUrl: String = "", val source: String = "MangaDex")
data class TopManhwaItem(val malId: Int, val title: String, val coverUrl: String, val score: Double, val malUrl: String)

object MyAnimeListApi {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    suspend fun topOngoingManhwa(): List<TopManhwaItem> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            var lastError: Exception? = null
            for (attempt in 0..3) {
                try {
                    val request = Request.Builder()
                        .url("https://api.tenrai.org/v1/top/manga?type=manhwa&filter=publishing&limit=10")
                        .header("User-Agent", "MangaTranslate/1.0 (Android)")
                        .build()
                    client.newCall(request).execute().use { response ->
                        if (response.code == 429 || response.code == 503) {
                            if (attempt < 3) {
                                kotlinx.coroutines.delay(1200L * (attempt + 1))
                                return@use null
                            }
                            error("Сервис рейтинга временно ограничил запросы (HTTP ${response.code})")
                        }
                        if (!response.isSuccessful) error("MAL API HTTP ${response.code}")
                        val data = JSONObject(response.body?.string() ?: "{}").optJSONArray("data")
                            ?: error("MAL вернул пустой ответ")
                        return@withContext (0 until minOf(data.length(), 10)).mapNotNull { i ->
                            val item = data.optJSONObject(i) ?: return@mapNotNull null
                            val images = item.optJSONObject("images")?.optJSONObject("jpg")
                                ?: item.optJSONObject("images")?.optJSONObject("webp")
                            val cover = images?.optString("large_image_url").orEmpty()
                                .ifBlank { images?.optString("image_url").orEmpty() }
                            TopManhwaItem(
                                item.optInt("mal_id"),
                                item.optString("title").ifBlank { item.optString("title_english") },
                                cover,
                                item.optDouble("score", 0.0),
                                item.optString("url")
                            )
                        }
                    }
                } catch (e: Exception) {
                    lastError = e
                    if (attempt < 3) kotlinx.coroutines.delay(1000L * (attempt + 1))
                }
            }
            throw IllegalStateException(lastError?.message ?: "Не удалось получить рейтинг MAL", lastError)
        }
}

/**
 * Search catalogue backed by Tenrai's public MyAnimeList catalogue API.
 * This is a discovery source; chapter reading is resolved through reader sources.
 */
object TenraiMangaSearch {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun search(query: String): List<MangaItem> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val url = okhttp3.HttpUrl.Builder()
                .scheme("https").host("api.tenrai.org")
                .addPathSegments("v1/manga")
                .addQueryParameter("q", query.trim())
                .addQueryParameter("limit", "20")
                .addQueryParameter("type", "manga")
                .addQueryParameter("sfw", "true")
                .build()
            val request = Request.Builder().url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "MangaTranslate/1.0 (Android)")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("Каталог MAL HTTP ${response.code}")
                val root = JSONObject(response.body?.string() ?: "{}")
                val data = root.optJSONArray("data") ?: error("Каталог MAL вернул ответ без списка")
                (0 until data.length()).mapNotNull { i ->
                    val item = data.optJSONObject(i) ?: return@mapNotNull null
                    val malId = item.optInt("mal_id")
                    if (malId <= 0) return@mapNotNull null
                    val title = item.optString("title_english")
                        .ifBlank { item.optString("title") }
                        .ifBlank { item.optString("title_japanese") }
                    if (title.isBlank()) return@mapNotNull null
                    val images = item.optJSONObject("images")
                    val jpg = images?.optJSONObject("jpg")
                    val webp = images?.optJSONObject("webp")
                    val cover = jpg?.optString("large_image_url").orEmpty()
                        .ifBlank { jpg?.optString("image_url").orEmpty() }
                        .ifBlank { webp?.optString("large_image_url").orEmpty() }
                        .ifBlank { webp?.optString("image_url").orEmpty() }
                    MangaItem("mal:$malId", title, cover, "MyAnimeList")
                }
            }
        }
}

object MangaDex {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private suspend fun get(url: String): JSONObject =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val req = Request.Builder().url(url)
                .header("User-Agent", "MangaTranslate/1.0")
                .build()
            client.newCall(req).execute().use { response ->
                if (!response.isSuccessful) error("MangaDex HTTP ${response.code}")
                JSONObject(response.body?.string() ?: "{}")
            }
        }

    suspend fun search(query: String): List<MangaItem> {
        val normalized = query.trim()
        if (normalized.isBlank()) return emptyList()
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            var lastError: Exception? = null
            // First try the full request; retry with the minimal official search parameters
            // in case an optional filter is rejected by a server/API rollout.
            val urls = listOf(
                okhttp3.HttpUrl.Builder().scheme("https").host("api.mangadex.org")
                    .addPathSegment("manga")
                    .addQueryParameter("title", normalized)
                    .addQueryParameter("limit", "30")
                    .addQueryParameter("includes[]", "cover_art")
                    .addQueryParameter("contentRating[]", "safe")
                    .addQueryParameter("contentRating[]", "suggestive")
                    .addQueryParameter("order[relevance]", "desc")
                    .build(),
                okhttp3.HttpUrl.Builder().scheme("https").host("api.mangadex.org")
                    .addPathSegment("manga")
                    .addQueryParameter("title", normalized)
                    .addQueryParameter("limit", "30")
                    .build()
            )
            for ((attempt, url) in urls.withIndex()) {
                try {
                    val request = Request.Builder().url(url)
                        .header("User-Agent", "MangaTranslate/1.0 (Android)")
                        .header("Accept", "application/json")
                        .build()
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) error("MangaDex HTTP ${response.code}")
                        val json = JSONObject(response.body?.string() ?: "{}")
                        val data = json.optJSONArray("data") ?: return@use emptyList<MangaItem>()
                        val results = (0 until data.length()).mapNotNull { i ->
                            val item = data.optJSONObject(i) ?: return@mapNotNull null
                            val id = item.optString("id")
                            if (id.isBlank()) return@mapNotNull null
                            val attrs = item.optJSONObject("attributes") ?: JSONObject()
                            val titleObj = attrs.optJSONObject("title") ?: JSONObject()
                            val title = titleObj.optString("en")
                                .ifBlank { titleObj.optString("ja-ro") }
                                .ifBlank { titleObj.optString("ja") }
                                .ifBlank {
                                    val keys = titleObj.keys()
                                    if (keys.hasNext()) titleObj.optString(keys.next()) else "Untitled"
                                }
                            var cover = ""
                            val rels = item.optJSONArray("relationships")
                            if (rels != null) for (j in 0 until rels.length()) {
                                val rel = rels.optJSONObject(j) ?: continue
                                if (rel.optString("type") == "cover_art") {
                                    val file = rel.optJSONObject("attributes")?.optString("fileName").orEmpty()
                                    if (file.isNotBlank()) {
                                        cover = "https://uploads.mangadex.org/covers/$id/$file.256.jpg"
                                        break
                                    }
                                }
                            }
                            MangaItem(id, title, cover, "MangaDex")
                        }
                        if (results.isNotEmpty() || attempt == urls.lastIndex) return@withContext results
                    }
                } catch (e: Exception) {
                    lastError = e
                    if (attempt == urls.lastIndex) throw e
                }
            }
            throw IllegalStateException(lastError?.message ?: "MangaDex поиск не вернул ответ", lastError)
        }
    }

    suspend fun chapters(mangaId: String, language: String): List<ChapterItem> {
        suspend fun fetchFeed(lang: String?): List<ChapterItem> {
            val url = okhttp3.HttpUrl.Builder()
                .scheme("https").host("api.mangadex.org")
                .addPathSegments("manga/$mangaId/feed")
                .addQueryParameter("limit", "100")
                .addQueryParameter("order[chapter]", "asc")
                .addQueryParameter("includes[]", "scanlation_group")
                .apply { if (!lang.isNullOrBlank()) addQueryParameter("translatedLanguage[]", lang) }
                .build()
            val data = get(url.toString()).optJSONArray("data") ?: return emptyList()
            return (0 until data.length()).mapNotNull { i ->
                val item = data.optJSONObject(i) ?: return@mapNotNull null
                val attrs = item.optJSONObject("attributes") ?: JSONObject()
                if (attrs.optString("externalUrl").isNotBlank()) return@mapNotNull null
                val chapter = attrs.optString("chapter").takeUnless { it.isBlank() || it == "null" } ?: "?"
                val name = attrs.optString("title").takeUnless { it == "null" }.orEmpty()
                val title = "Chapter $chapter" + if (name.isNotBlank()) " — $name" else ""
                ChapterItem(item.optString("id"), title, chapter, "")
            }
        }
        val preferred = fetchFeed(language)
        return if (preferred.isNotEmpty()) preferred else fetchFeed(null)
    }

    suspend fun pages(chapterId: String): List<String> {
        val json = get("https://api.mangadex.org/at-home/server/$chapterId")
        val base = json.optString("baseUrl")
        val chapter = json.optJSONObject("chapter") ?: JSONObject()
        val hash = chapter.optString("hash")
        val files = chapter.optJSONArray("data") ?: chapter.optJSONArray("dataSaver")
        if (base.isBlank() || hash.isBlank() || files == null || files.length() == 0) return emptyList()
        val folder = if (chapter.optJSONArray("data") != null) "data" else "data-saver"
        return (0 until files.length()).map { i ->
            "$base/$folder/$hash/${files.getString(i)}"
        }
    }
}

object AniListApi {
    private val client = OkHttpClient()

    suspend fun search(query: String): List<Pair<String, String>> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val gql = "query (\$search: String) { Page(perPage: 15) { media(search: \$search, type: ANIME) { title { romaji english } seasonYear } } }"
            val body = JSONObject()
                .put("query", gql)
                .put("variables", JSONObject().put("search", query))
            val req = Request.Builder()
                .url("https://graphql.anilist.co")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(req).execute().use { response ->
                if (!response.isSuccessful) error("AniList HTTP ${response.code}")
                val array = JSONObject(response.body?.string() ?: "{}")
                    .optJSONObject("data")
                    ?.optJSONObject("Page")
                    ?.optJSONArray("media") ?: return@withContext emptyList()
                (0 until array.length()).mapNotNull { i ->
                    val media = array.optJSONObject(i) ?: return@mapNotNull null
                    val title = media.optJSONObject("title") ?: JSONObject()
                    (title.optString("english").ifBlank { title.optString("romaji") }) to
                        media.optString("seasonYear", "")
                }
            }
        }
}


/**
 * Comick catalog adapter. Reader pages are opened in the in-app WebView because
 * Comick's public catalog API exposes reader metadata but its image delivery
 * contract is not a stable documented direct-image endpoint.
 */
object ComickApi {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private suspend fun get(url: String): org.json.JSONTokener =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val request = Request.Builder().url(url)
                .header("Accept", "application/json")
                .header("Referer", "https://comick.dev/")
                .header("User-Agent", "MangaTranslate/1.0")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("Comick HTTP ${response.code}")
                org.json.JSONTokener(response.body?.string() ?: "[]")
            }
        }

    suspend fun search(query: String): List<MangaItem> {
        val q = URLEncoder.encode(query, "UTF-8")
        val value = get("https://api.comick.dev/v1.0/search/?q=$q&type=comic&page=1&limit=20&t=true&tachiyomi=true").nextValue()
        val data = if (value is org.json.JSONArray) value else (value as? JSONObject)?.optJSONArray("data") ?: org.json.JSONArray()
        return (0 until data.length()).mapNotNull { i ->
            val item = data.optJSONObject(i) ?: return@mapNotNull null
            val hid = item.optString("hid")
            val slug = item.optString("slug")
            val title = item.optString("title")
            if (hid.isBlank() || slug.isBlank() || title.isBlank()) return@mapNotNull null
            val cover = item.optString("cover_url")
                .ifBlank { item.optJSONObject("cover")?.optString("medium").orEmpty() }
                .ifBlank { item.optString("thumbnail") }
            MangaItem("$hid|$slug", title, cover, "Comick")
        }
    }

    /**
     * Resolve chapter page metadata through Comick's public chapter endpoint.
     * Each md_images entry contains a b2key stored on Comick's image CDN.
     */
    suspend fun pages(chapterHid: String): List<String> {
        require(chapterHid.matches(Regex("[A-Za-z0-9_-]+"))) { "Некорректный Comick chapter ID" }
        val value = get("https://api.comick.dev/chapter/${URLEncoder.encode(chapterHid, "UTF-8")}").nextValue()
        val root = value as? JSONObject ?: error("Comick вернул неожиданный формат данных главы")
        val chapter = root.optJSONObject("chapter")
            ?: root.optJSONObject("data")?.optJSONObject("pageProps")?.optJSONObject("chapter")
            ?: root.optJSONObject("pageProps")?.optJSONObject("chapter")
            ?: error("Comick не вернул метаданные главы")
        val images = chapter.optJSONArray("md_images")
            ?: error("Comick не вернул список изображений главы")
        val urls = (0 until images.length()).mapNotNull { i ->
            val image = images.optJSONObject(i) ?: return@mapNotNull null
            val key = image.optString("b2key").trim().trimStart('/')
            if (key.isBlank() || key.contains("..")) return@mapNotNull null
            "https://meo.comick.pictures/$key"
        }
        if (urls.isEmpty()) error("В Comick не найдено изображений для этой главы")
        return urls
    }

    fun referer(): String = "https://comick.dev/"

    suspend fun chapters(manga: MangaItem, language: String): List<ChapterItem> {
        val parts = manga.id.split("|", limit = 2)
        if (parts.size != 2) return emptyList()
        val hid = URLEncoder.encode(parts[0], "UTF-8")
        val slug = parts[1]
        val lang = if (language == "ru") "ru" else "en"
        val value = get("https://api.comick.dev/comic/$hid/chapters?lang=$lang&chap-order=1&limit=100&tachiyomi=true").nextValue()
        val data = when (value) {
            is JSONObject -> value.optJSONArray("chapters") ?: value.optJSONArray("data") ?: org.json.JSONArray()
            is org.json.JSONArray -> value
            else -> org.json.JSONArray()
        }
        return (0 until data.length()).mapNotNull { i ->
            val ch = data.optJSONObject(i) ?: return@mapNotNull null
            val chapterHid = ch.optString("hid")
            if (chapterHid.isBlank()) return@mapNotNull null
            val number = ch.optString("chap").ifBlank { "?" }
            val name = ch.optString("title")
            val title = "Chapter $number" + if (name.isNotBlank()) " — $name" else ""
            ChapterItem(chapterHid, title, number, "https://comick.dev/comic/$slug/$chapterHid-chapter-$number", "Comick")
        }.reversed()
    }
}


/**
 * MangaPill adapter. Reads only publicly accessible HTML and page image URLs.
 * It does not automate login, bypass paywalls, or open a browser inside the app.
 */
object MangaPillApi {
    private const val BASE = "https://mangapill.com"
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private suspend fun html(url: String): org.jsoup.nodes.Document =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val request = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Referer", BASE + "/")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("MangaPill HTTP ${response.code}")
                org.jsoup.Jsoup.parse(response.body?.string().orEmpty(), url)
            }
        }

    suspend fun search(query: String): List<MangaItem> {
        val url = "$BASE/search?q=" + URLEncoder.encode(query.trim(), "UTF-8") + "&type=&status="
        val doc = html(url)
        val seen = linkedSetOf<String>()
        return doc.select("a[href^=/manga/]").mapNotNull { link ->
            val href = link.attr("href")
            val match = Regex("^/manga/(\\d+)/([a-zA-Z0-9-]+)/?$").find(href) ?: return@mapNotNull null
            val id = match.groupValues[1] + "|" + match.groupValues[2]
            if (!seen.add(id)) return@mapNotNull null
            val card = link.parent()?.parent() ?: link.parent()
            val image = link.selectFirst("img") ?: card?.selectFirst("img")
            val title = card?.selectFirst("div.mt-3, h3, .font-black, .leading-tight")?.text()?.trim().orEmpty()
                .ifBlank { image?.attr("alt").orEmpty() }
                .ifBlank { link.attr("title") }
                .ifBlank { link.text().trim() }
            if (title.isBlank()) return@mapNotNull null
            val coverRaw = image?.attr("data-src").orEmpty()
                .ifBlank { image?.attr("data-lazy-src").orEmpty() }
                .ifBlank { image?.attr("src").orEmpty() }
            val cover = when {
                coverRaw.startsWith("//") -> "https:$coverRaw"
                coverRaw.startsWith("/") -> "$BASE$coverRaw"
                else -> coverRaw
            }
            MangaItem(id, title, cover, "MangaPill")
        }.distinctBy { it.id }.take(30)
    }

    suspend fun chapters(manga: MangaItem): List<ChapterItem> {
        val parts = manga.id.split("|", limit = 2)
        if (parts.size != 2) return emptyList()
        val doc = html("$BASE/manga/${parts[0]}/${parts[1]}")
        return doc.select("a[href^=/chapters/]").mapNotNull { a ->
            val href = a.attr("href")
            val title = a.text().trim()
            if (href.isBlank() || title.isBlank()) return@mapNotNull null
            val absolute = if (href.startsWith("http")) href else BASE + href
            val id = href.trim('/').substringAfterLast("/")
            ChapterItem("mangapill:$id", title, title, absolute, "MangaPill")
        }.distinctBy { it.id }
    }

    suspend fun pages(chapterUrl: String): List<String> {
        val doc = html(chapterUrl)
        // MangaPill lazy-loads page images. Support its current tags and safe fallbacks.
        val urls = doc.select(".page.issue figure img, .page.issue img, img.js-page, picture img, img[data-src]").mapNotNull { img ->
            val raw = img.attr("data-src")
                .ifBlank { img.attr("data-lazy-src") }
                .ifBlank { img.attr("src") }
                .trim()
            if (raw.isBlank() || raw.startsWith("data:")) return@mapNotNull null
            val absolute = when {
                raw.startsWith("https://") -> raw
                raw.startsWith("//") -> "https:$raw"
                else -> img.absUrl(if (img.hasAttr("data-src")) "data-src" else "src")
            }
            if (absolute.startsWith("https://") &&
                (absolute.contains("readdetectiveconan.com") || absolute.contains("mangapill.com"))) absolute
            else null
        }
        return urls.distinct()
    }

    fun referer(chapterUrl: String): String = chapterUrl
}
