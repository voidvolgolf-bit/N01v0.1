package app.mangatranslate

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

internal object MangaLibrary {
    private const val STORAGE = "favorite_manga_v1"
    fun key(manga: MangaItem): String = manga.source + ":" + if (manga.source == "Asura Scans")
        manga.id.substringBefore('?').substringBefore('#').trimEnd('/').substringAfter("/comics/", manga.id.trimEnd('/'))
        else manga.id
    fun read(prefs: SharedPreferences): List<MangaItem> {
        val raw = prefs.getString(STORAGE, null)
        if (raw != null) return runCatching {
            val rows = JSONArray(raw)
            (0 until rows.length()).map { i ->
                val row = rows.getJSONObject(i)
                MangaItem(row.getString("id"), row.getString("title"), row.optString("cover"), row.getString("source"))
            }.distinctBy { key(it) }
        }.getOrDefault(emptyList())
        val migrated = prefs.getStringSet("bookmarks", emptySet()).orEmpty().mapNotNull { id ->
            runCatching {
                val row = JSONObject(prefs.getString("bookmark_meta_$id", null) ?: return@runCatching null)
                val title = row.optString("manga")
                val url = row.optString("url")
                val match = Regex("^(https://[^/]+/comics/[^/]+)/chapter(?:/|-)", RegexOption.IGNORE_CASE).find(url)
                if (row.optString("source") != "Asura Scans" || title.isBlank() || match == null) null
                else MangaItem(match.groupValues[1], title, "", "Asura Scans")
            }.getOrNull()
        }.distinctBy { key(it) }
        save(prefs, migrated)
        return migrated
    }
    fun save(prefs: SharedPreferences, items: List<MangaItem>) {
        val rows = JSONArray()
        items.forEach { rows.put(JSONObject().put("id", it.id).put("title", it.title).put("cover", it.coverUrl).put("source", it.source)) }
        prefs.edit().putString(STORAGE, rows.toString()).apply()
    }
}
