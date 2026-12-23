package app.mangatranslate

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class MangaItem(val id: String, val title: String, val coverUrl: String = "")
data class ChapterItem(val id: String, val title: String, val chapter: String = "")

object MangaDex {
    private val client = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private suspend fun get(url: String): JSONObject = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val req = Request.Builder().url(url).header("User-Agent", "MangaTranslate/1.0").build()
        client.newCall(req).execute().use { response ->
            if (!response.isSuccessful) error("HTTP \${response.code}")
            JSONObject(response.body?.string() ?: "{}")
        }
    }
    suspend fun search(query: String): List<MangaItem> {
        val q = URLEncoder.encode(query, "UTF-8")
        val json = get("https://api.mangadex.org/manga?title=$q&limit=30&includes[]=cover_art&contentRating[]=safe&contentRating[]=suggestive&order[relevance]=desc")
        val data = json.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            val item = data.optJSONObject(i) ?: return@mapNotNull null
            val attrs = item.optJSONObject("attributes") ?: JSONObject()
            val titleObj = attrs.optJSONObject("title") ?: JSONObject()
            val title = titleObj.optString("en", titleObj.optString("ja-ro", titleObj.optString("ja", "Untitled")))
            var cover = ""
            val rels = item.optJSONArray("relationships")
            if (rels != null) for (j in 0 until rels.length()) {
                val rel = rels.optJSONObject(j) ?: continue
                if (rel.optString("type") == "cover_art") {
                    val file = rel.optJSONObject("attributes")?.optString("fileName").orEmpty()
                    if (file.isNotBlank()) cover = "https://uploads.mangadex.org/covers/\${item.optString("id")}/$file.256.jpg"
                }
            }
            MangaItem(item.optString("id"), title, cover)
        }
    }
    suspend fun chapters(mangaId: String, language: String): List<ChapterItem> {
        val lang = URLEncoder.encode(language, "UTF-8")
        val json = get("https://api.mangadex.org/manga/$mangaId/feed?limit=100&translatedLanguage[]=$lang&order[chapter]=asc&includes[]=scanlation_group")
        val data = json.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            val item = data.optJSONObject(i) ?: return@mapNotNull null
            val a = item.optJSONObject("attributes") ?: JSONObject()
            val ch = a.optString("chapter", "")
            val name = a.optString("title", "")
            val title = listOf(if (ch.isNotBlank()) "Chapter $ch" else "Chapter", name).filter { it.isNotBlank() }.joinToString(" — ")
            ChapterItem(item.optString("id"), title, ch)
        }
    }
    suspend fun pages(chapterId: String): List<String> {
        val json = get("https://api.mangadex.org/at-home/server/$chapterId")
        val base = json.optString("baseUrl")
        val chapter = json.optJSONObject("chapter") ?: JSONObject()
        val hash = chapter.optString("hash")
        val files = chapter.optJSONArray("data") ?: return emptyList()
        return (0 until files.length()).map { i -> "$base/data/$hash/\${files.getString(i)}" }
    }
}
object AniListApi {
    private val client = OkHttpClient()
    suspend fun search(query: String): List<Pair<String, String>> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val gql = """query (${': String) { Page(perPage: 15) { media(search: \$search, type: ANIME) { title { romaji english } seasonYear } } }"""
        val body = JSONObject().put("query", gql).put("variables", JSONObject().put("search", query))
        val req = Request.Builder().url("https://graphql.anilist.co").post(body.toString().toRequestBody("application/json".toMediaType())).build()
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) error("AniList HTTP \${res.code}")
            val arr = JSONObject(res.body?.string() ?: "{}").optJSONObject("data")?.optJSONObject("Page")?.optJSONArray("media") ?: return@withContext emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val m = arr.optJSONObject(i) ?: return@mapNotNull null
                val t = m.optJSONObject("title") ?: JSONObject()
                (t.optString("english").ifBlank { t.optString("romaji") }) to m.optString("seasonYear", "")
            }
        }
    }
}
}search: String) { Page(perPage: 15) { media(search: ${', type: ANIME) { title { romaji english } seasonYear } } }"""
        val body = JSONObject().put("query", gql).put("variables", JSONObject().put("search", query))
        val req = Request.Builder().url("https://graphql.anilist.co").post(body.toString().toRequestBody("application/json".toMediaType())).build()
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) error("AniList HTTP \${res.code}")
            val arr = JSONObject(res.body?.string() ?: "{}").optJSONObject("data")?.optJSONObject("Page")?.optJSONArray("media") ?: return@withContext emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val m = arr.optJSONObject(i) ?: return@mapNotNull null
                val t = m.optJSONObject("title") ?: JSONObject()
                (t.optString("english").ifBlank { t.optString("romaji") }) to m.optString("seasonYear", "")
            }
        }
    }
}
}search, type: ANIME) { title { romaji english } seasonYear } } }"""
        val body = JSONObject().put("query", gql).put("variables", JSONObject().put("search", query))
        val req = Request.Builder().url("https://graphql.anilist.co").post(body.toString().toRequestBody("application/json".toMediaType())).build()
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) error("AniList HTTP \${res.code}")
            val arr = JSONObject(res.body?.string() ?: "{}").optJSONObject("data")?.optJSONObject("Page")?.optJSONArray("media") ?: return@withContext emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val m = arr.optJSONObject(i) ?: return@mapNotNull null
                val t = m.optJSONObject("title") ?: JSONObject()
                (t.optString("english").ifBlank { t.optString("romaji") }) to m.optString("seasonYear", "")
            }
        }
    }
}
