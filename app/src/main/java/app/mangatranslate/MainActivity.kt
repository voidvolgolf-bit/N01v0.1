package app.mangatranslate

import android.os.Bundle
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.Image
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import coil.ImageLoader
import coil.memory.MemoryCache
import coil.disk.DiskCache
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.request.CachePolicy
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MangaTranslateApp(getSharedPreferences("manga_translate", MODE_PRIVATE)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MangaTranslateApp(prefs: android.content.SharedPreferences) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var dark by remember { mutableStateOf(prefs.getBoolean("dark", true)) }
    var target by remember { mutableStateOf(prefs.getString("target", "Русский") ?: "Русский") }
    var source by remember { mutableStateOf(prefs.getString("source", "English") ?: "English") }
    var overlay by remember { mutableStateOf(prefs.getBoolean("overlay", true)) }
    var autoScroll by remember { mutableStateOf(prefs.getBoolean("autoscroll", false)) }
    var speed by remember { mutableFloatStateOf(prefs.getFloat("speed", 30f)) }
    var tab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var manhwaQuery by remember { mutableStateOf("") }
    var manhwaResults by remember { mutableStateOf<List<MangaItem>>(emptyList()) }
    var manhwaLoading by remember { mutableStateOf(false) }
    var manhwaError by remember { mutableStateOf("") }
    var manhwaChapters by remember { mutableStateOf<List<ChapterItem>>(emptyList()) }
    var selectedManhwa by remember { mutableStateOf<MangaItem?>(null) }
    var mangas by remember { mutableStateOf<List<MangaItem>>(emptyList()) }
    var topManhwa by remember { mutableStateOf<List<TopManhwaItem>>(emptyList()) }
    var readerReferer by remember { mutableStateOf<String?>(null) }
    var imageSizes by remember { mutableStateOf<Map<Int, Pair<Int, Int>>>(emptyMap()) }
    var asuraChapterCounts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var anime by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var chapters by remember { mutableStateOf<List<ChapterItem>>(emptyList()) }
    var selectedManga by remember { mutableStateOf<MangaItem?>(null) }
    var readerTitle by remember { mutableStateOf("") }
    var chapterId by remember { mutableStateOf("") }
    var pages by remember { mutableStateOf<List<String>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var downloaded by remember { mutableStateOf(prefs.getStringSet("downloads", emptySet())?.toSet() ?: emptySet()) }
    var bookmarks by remember { mutableStateOf(prefs.getStringSet("bookmarks", emptySet())?.toSet() ?: emptySet()) }
    var translationBlocks by remember { mutableStateOf<Map<Int, List<TranslationBlock>>>(emptyMap()) }
    var translating by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var reader by remember { mutableStateOf(false) }
    var language by remember { mutableStateOf("en") }
    val listState = rememberLazyListState()
    val readerImageLoader = remember(context) {
        ImageLoader.Builder(context)
            .okHttpClient(AsuraScansApi.imageHttpClient())
            .memoryCache { MemoryCache.Builder(context).maxSizePercent(0.20).build() }
            .diskCache { DiskCache.Builder().directory(context.cacheDir.resolve("reader_images_v3")).maxSizeBytes(250L * 1024 * 1024).build() }
            .crossfade(false)
            .build()
    }
    var malLoading by remember { mutableStateOf(false) }
    var malError by remember { mutableStateOf("") }
    fun loadTopManhwa() {
        scope.launch {
            malLoading = true
            malError = ""
            try {
                topManhwa = MyAnimeListApi.topOngoingManhwa()
                if (topManhwa.isEmpty()) malError = "MAL пока не вернул список. Попробуй обновить."
            } catch (e: Exception) {
                malError = e.message ?: "Не удалось загрузить рейтинг MAL"
            } finally { malLoading = false }
        }
    }
    LaunchedEffect(tab) { if (tab == 0 && topManhwa.isEmpty() && !malLoading) loadTopManhwa() }

    // Samsung/Android system Back must close the reader, not finish the activity.
    BackHandler(enabled = reader) {
        reader = false
        autoScroll = false
        prefs.edit().putBoolean("autoscroll", false).apply()
        error = ""
    }
    LaunchedEffect(reader, chapterId, pages.size) {
        if (reader && pages.isNotEmpty()) {
            listState.scrollToItem(prefs.getInt("pos_$chapterId", 0).coerceIn(0, pages.lastIndex))
            snapshotFlow { listState.firstVisibleItemIndex }.collect {
                prefs.edit().putInt("pos_$chapterId", it).apply()
            }
        }
    }

    fun saveSet(key: String, values: Set<String>) { prefs.edit().putStringSet(key, values.toMutableSet()).apply() }
    fun openChapter(ch: ChapterItem) {
        scope.launch {
            loading = true
            error = ""
            readerTitle = ch.title
            chapterId = ch.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
            reader = true
            translationBlocks = emptyMap()
            pages = emptyList()
            imageSizes = emptyMap()
            readerReferer = when (ch.source) {
                "MangaPill" -> MangaPillApi.referer(ch.externalUrl)
                "Asura Scans" -> AsuraScansApi.referer(ch.externalUrl)
                else -> "https://mangadex.org/"
            }
            try {
                val remotePages = when (ch.source) {
                    "MangaPill" -> MangaPillApi.pages(ch.externalUrl)
                    "Comick" -> error("Comick не предоставляет стабильные прямые изображения глав. Выбери источник с доступными страницами.")
                    "Asura Scans" -> AsuraScansApi.pages(ch.externalUrl)
                    else -> MangaDex.pages(ch.id)
                }
                if (remotePages.isEmpty()) error("Источник не вернул прямые изображения страниц этой главы.")
                else pages = remotePages
            } catch (e: Exception) {
                error = e.message ?: "Не удалось открыть страницы главы"
                pages = emptyList()
            } finally { loading = false }
        }
    }

    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(if (reader) readerTitle else "MangaTranslate", fontWeight = FontWeight.Bold) },
                    navigationIcon = { if (reader) IconButton(onClick = { reader = false }) { Icon(Icons.Default.ArrowBack, "Назад") } },
                    actions = {
                        if (reader) IconButton(onClick = {
                            val next = bookmarks.toMutableSet()
                            if (chapterId in next) next.remove(chapterId) else next.add(chapterId)
                            bookmarks = next; saveSet("bookmarks", next)
                        }) { Icon(if (chapterId in bookmarks) Icons.Default.Bookmark else Icons.Default.BookmarkBorder, "Закладка") }
                        else IconButton(onClick = { tab = 3 }) { Icon(Icons.Default.Settings, "Настройки") }
                    }
                )
            },
            bottomBar = {
                if (!reader) NavigationBar {
                    NavigationBarItem(selected = tab == 0, onClick = { tab = 0 }, icon = { Icon(Icons.Default.Explore, null) }, label = { Text("Каталог") })
                    NavigationBarItem(selected = tab == 1, onClick = { tab = 1 }, icon = { Icon(Icons.Default.Bookmarks, null) }, label = { Text("Закладки") })
                    NavigationBarItem(selected = tab == 2, onClick = { tab = 2 }, icon = { Icon(Icons.Default.Download, null) }, label = { Text("Загрузки") })
                    NavigationBarItem(selected = tab == 3, onClick = { tab = 3 }, icon = { Icon(Icons.Default.Settings, null) }, label = { Text("Настройки") })
                    NavigationBarItem(selected = tab == 4, onClick = { tab = 4 }, icon = { Icon(Icons.Default.AutoStories, null) }, label = { Text("Манхва") })
                }
            }
        ) { padding ->
            if (reader) {
                Column(Modifier.fillMaxSize().padding(padding)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Страниц: ${pages.size}", style = MaterialTheme.typography.labelLarge)
                        Spacer(Modifier.weight(1f))
                        IconButton(onClick = { autoScroll = !autoScroll; prefs.edit().putBoolean("autoscroll", autoScroll).apply() }) {
                            Icon(if (autoScroll) Icons.Default.Pause else Icons.Default.PlayArrow, "Автопрокрутка")
                        }
                    }
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp))
                    if (pages.isEmpty() && !loading && error.isBlank()) Text("В этой главе нет доступных страниц.", modifier = Modifier.padding(16.dp))
                    LaunchedEffect(autoScroll, speed, pages.size) {
                        while (autoScroll && listState.firstVisibleItemIndex < pages.lastIndex) {
                            delay((1200f / (speed / 10f).coerceAtLeast(0.5f)).toLong().coerceIn(120L, 2400L))
                            listState.animateScrollToItem((listState.firstVisibleItemIndex + 1).coerceAtMost(pages.lastIndex))
                        }
                    }
                    LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
                        items(pages.size, key = { index -> "$chapterId-$index" }) { index ->
                            val url = pages[index]
                            val model = if (url.startsWith("/")) File(url) else url
                            var retryAttempt by remember(url) { mutableIntStateOf(0) }
                            var prepared by remember(url, retryAttempt) { mutableStateOf<PreparedReaderPage?>(null) }
                            var pageError by remember(url, retryAttempt) { mutableStateOf<String?>(null) }
                            val imageRequest = remember(url, readerReferer, retryAttempt) {
                                ImageRequest.Builder(context).data(model).size(coil.size.Size(2048, 8192))
                                    // Never hand a full-height hardware bitmap to the GPU.
                                    .allowHardware(false)
                                    .scale(coil.size.Scale.FIT)
                                    .crossfade(false)
                                    .addHeader("Referer", readerReferer ?: "https://mangadex.org/")
                                    .addHeader("User-Agent", "MangaTranslate/1.0")
                                    .apply {
                                        if (url.startsWith("https://")) {
                                            diskCacheKey("reader-v3:$url")
                                            memoryCacheKey("reader-v3:$url")
                                        }
                                        if (retryAttempt > 0) {
                                            diskCachePolicy(CachePolicy.WRITE_ONLY)
                                            memoryCachePolicy(CachePolicy.WRITE_ONLY)
                                        }
                                    }.build()
                            }
                            LaunchedEffect(imageRequest, retryAttempt) {
                                pageError = null
                                prepared = null
                                try {
                                    val result = readerImageLoader.execute(imageRequest)
                                    if (result is coil.request.ErrorResult) throw result.throwable
                                    val bitmap = (result.drawable as? BitmapDrawable)?.bitmap
                                        ?: error("Неподдерживаемый тип изображения")
                                    val page = withContext(Dispatchers.Default) { prepareReaderPage(bitmap) }
                                    prepared = page
                                    imageSizes = imageSizes + (index to (page.width to page.height))
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    // Don't expose remote URL or tokens in error text.
                                    pageError = "Не удалось подготовить страницу ${index + 1} (${e.javaClass.simpleName})"
                                } catch (_: OutOfMemoryError) {
                                    pageError = "Недостаточно памяти для страницы ${index + 1}"
                                }
                            }
                            val page = prepared
                            if (page != null) {
                                Column(Modifier.fillMaxWidth()) {
                                    if (page.sampledBlack) {
                                        Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(12.dp)) {
                                            Text("Изображение получено, но проверенные пиксели чёрные или прозрачные.", color = MaterialTheme.colorScheme.error)
                                            Button(onClick = { retryAttempt++ }) { Text("Загрузить заново") }
                                        }
                                    }
                                    // Each real bitmap is a separate, bounded GPU texture.
                                    page.slices.forEachIndexed { part, slice ->
                                        Image(
                                            bitmap = slice,
                                            contentDescription = if (part == 0) "Страница ${index + 1}" else null,
                                            contentScale = ContentScale.FillBounds,
                                            modifier = Modifier.fillMaxWidth().aspectRatio(slice.width.toFloat() / slice.height)
                                        )
                                    }
                                }
                                // Translation remains disabled, as in the previous reader version.
                            } else {
                                Box(Modifier.fillMaxWidth().height(220.dp).background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center) {
                                    Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                        if (pageError == null) {
                                            CircularProgressIndicator(Modifier.size(28.dp))
                                            Text("Загрузка страницы ${index + 1}…", modifier = Modifier.padding(top = 8.dp))
                                        } else {
                                            Text(pageError.orEmpty(), color = MaterialTheme.colorScheme.error)
                                            Button(onClick = { retryAttempt++ }) { Text("Повторить") }
                                        }
                                    }
                                }
                            }
                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("Страница ${index + 1}/${pages.size}" + (imageSizes[index]?.let { " · ${it.first}×${it.second} px" } ?: ""), style = MaterialTheme.typography.labelSmall)
                                Spacer(Modifier.weight(1f))
                                if (false) TextButton(enabled = index !in translating, onClick = {
                                    scope.launch {
                                        translating = translating + index
                                        try {
                                            val result = ReaderEngine.translatePage(context, url, target, source, readerReferer)
                                            if (result.first > 0) {
                                                translationBlocks = translationBlocks + (index to result.second)
                                                error = ""
                                            } else {
                                                translationBlocks = translationBlocks - index
                                                error = "На странице ${index + 1} OCR не нашёл текст. Проверь язык оригинала в настройках."
                                            }
                                        } catch (e: Exception) { error = "OCR/перевод: ${e.message}" }
                                        translating = translating - index
                                    }
                                }) { Text(if (index in translating) "Перевожу…" else if (index in translationBlocks) "Обновить перевод" else "Перевести страницу") }
                            }
                        }
                    }
                }
            } else when (tab) {
                0 -> Column(Modifier.fillMaxSize().padding(padding).padding(12.dp)) {
                    Text("Топ‑10 онгоинг манхвы", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (malLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (malError.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(malError, modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { loadTopManhwa() }, enabled = !malLoading) { Text("Повторить") }
                    }
                    if (topManhwa.isNotEmpty()) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                            items(topManhwa, key = { it.malId }) { item ->
                                Card(Modifier.width(142.dp).clickable { tab = 4; manhwaQuery = item.title }) {
                                    Column(Modifier.padding(8.dp)) {
                                        AsyncImage(item.coverUrl, null, Modifier.fillMaxWidth().height(170.dp), contentScale = ContentScale.Crop)
                                        Text(item.title, maxLines = 2, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                        Text("★ ${if (item.score > 0) "%.2f".format(item.score) else "—"}", style = MaterialTheme.typography.labelSmall)
                                        Text("MAL #${item.malId}", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                    OutlinedTextField(value = query, onValueChange = { query = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Поиск манхвы (Asura Scans)") }, trailingIcon = {
                        IconButton(enabled = query.isNotBlank() && !loading, onClick = {
                            scope.launch {
                                loading = true; error = ""; mangas = emptyList(); chapters = emptyList(); selectedManga = null; asuraChapterCounts = emptyMap()
                                try {
                                    mangas = AsuraScansApi.search(query.trim())
                                    if (mangas.isEmpty()) error = "Asura Scans не нашёл произведений."
                                    else {
                                        val gate = Semaphore(2)
                                        mangas.forEach { item ->
                                            launch {
                                                val count = runCatching { gate.withPermit { AsuraScansApi.chapters(item).size } }.getOrNull()
                                                if (count != null) asuraChapterCounts = asuraChapterCounts + (item.id to count)
                                            }
                                        }
                                    }
                                } catch (e: Exception) { error = e.message ?: "Ошибка поиска Asura Scans" }
                                loading = false
                            }
                        }) { Icon(Icons.Default.Search, null) }
                    }, singleLine = true)
                    Text("Источник чтения: Asura Scans. Остальные источники временно отключены.", style = MaterialTheme.typography.labelSmall)
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                    LazyColumn {
                        items(mangas, key = { "${it.source}:${it.id}" }) { manga ->
                            ListItem(
                                headlineContent = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(manga.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                        Text("${asuraChapterCounts[manga.id]?.let { "$it глав" } ?: "главы…"}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                    }
                                },
                                supportingContent = { Text(if (manga.source == "MyAnimeList") "Каталог MAL · источник чтения подбирается при открытии" else "${manga.source} · Манга / манхва") },
                                leadingContent = { AsyncImage(manga.coverUrl, null, Modifier.size(52.dp, 72.dp), contentScale = ContentScale.Crop) },
                                modifier = Modifier.clickable {
                                    error = ""
                                    scope.launch {
                                        loading = true
                                        try {
                                            val target = if (manga.source == "MyAnimeList") {
                                                val candidates = AsuraScansApi.search(manga.title)
                                                fun norm(value: String) = value.lowercase().filter { it.isLetterOrDigit() }
                                                val wanted = norm(manga.title)
                                                candidates.maxByOrNull { candidate ->
                                                    val actual = norm(candidate.title)
                                                    when {
                                                        actual == wanted -> 1000
                                                        actual.contains(wanted) || wanted.contains(actual) -> 500
                                                        else -> 0
                                                    }
                                                }?.takeIf { candidate ->
                                                    val actual = norm(candidate.title)
                                                    actual == wanted || actual.contains(wanted) || wanted.contains(actual)
                                                } ?: error("Asura Scans не нашёл читаемую версию этой серии.")
                                            } else manga
                                            selectedManga = target
                                            chapters = when (target.source) {
                                                "Asura Scans" -> AsuraScansApi.chapters(target)
                                                else -> emptyList()
                                            }
                                            if (chapters.isEmpty()) error = "Серия найдена (${target.source}), но источник не вернул доступных глав."
                                        } catch (e: Exception) {
                                            error = e.message ?: "Не удалось загрузить главы"
                                            chapters = emptyList()
                                        }
                                        loading = false
                                    }
                                }
                            )
                            if (selectedManga?.let { it.source == manga.source && it.id == manga.id } == true) {
                                if (chapters.isEmpty()) {
                                    Text("Список глав пуст. Попробуй обновить поиск или выбрать другую серию.", color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 72.dp, top = 8.dp, bottom = 8.dp))
                                } else {
                                    chapters.forEach { ch ->
                                        ListItem(
                                            headlineContent = { Text(ch.title) },
                                            supportingContent = { Text("Asura Scans · открыть главу") },
                                            leadingContent = { Icon(Icons.Default.MenuBook, null) },
                                            modifier = Modifier.clickable { openChapter(ch) }
                                        )
                                    }
                                }
                            }
                            HorizontalDivider()
                        }
                        if (anime.isNotEmpty()) item { Text("Аниме · AniList", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(12.dp)) }
                        items(anime) { item -> ListItem(headlineContent = { Text(item.first) }, supportingContent = { Text(item.second) }, leadingContent = { Icon(Icons.Default.LiveTv, null) }) }
                    }
                }
                4 -> Column(Modifier.fillMaxSize().padding(padding).padding(12.dp)) {
                    OutlinedTextField(value = manhwaQuery, onValueChange = { manhwaQuery = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Поиск манхвы") }, trailingIcon = {
                        IconButton(enabled = manhwaQuery.isNotBlank() && !manhwaLoading, onClick = {
                            scope.launch {
                                manhwaLoading = true
                                manhwaError = ""
                                manhwaResults = emptyList()
                                manhwaChapters = emptyList()
                                selectedManhwa = null
                                val q = manhwaQuery.trim()
                                try {
                                    manhwaResults = AsuraScansApi.search(q)
                                    if (manhwaResults.isEmpty()) manhwaError = "Asura Scans не нашёл манхву."
                                    else {
                                        val gate = Semaphore(2)
                                        manhwaResults.forEach { item ->
                                            launch {
                                                val count = runCatching { gate.withPermit { AsuraScansApi.chapters(item).size } }.getOrNull()
                                                if (count != null) asuraChapterCounts = asuraChapterCounts + (item.id to count)
                                            }
                                        }
                                    }
                                } catch (e: Exception) { manhwaError = e.message ?: "Ошибка поиска Asura Scans" }
                                manhwaLoading = false
                            }
                        }) { Icon(Icons.Default.Search, null) }
                    }, singleLine = true)
                    if (manhwaLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (manhwaError.isNotBlank()) Text(manhwaError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    LazyColumn {
                        items(manhwaResults, key = { "${it.source}:${it.id}" }) { item ->
                            ListItem(
                                headlineContent = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(item.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                        Text("${asuraChapterCounts[item.id]?.let { "$it глав" } ?: "главы…"}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                    }
                                },
                                supportingContent = { Text(item.source) },
                                leadingContent = { AsyncImage(item.coverUrl, null, Modifier.size(52.dp, 72.dp), contentScale = ContentScale.Crop) },
                                modifier = Modifier.clickable {
                                    scope.launch {
                                        manhwaLoading = true
                                        manhwaError = ""
                                        selectedManhwa = item
                                        try {
                                            manhwaChapters = when (item.source) {
                                                "Asura Scans" -> AsuraScansApi.chapters(item)
                                                else -> emptyList()
                                            }
                                            if (manhwaChapters.isEmpty()) manhwaError = "Серия найдена, но источник не вернул доступных глав."
                                        } catch (e: Exception) {
                                            manhwaError = e.message ?: "Не удалось загрузить главы"
                                            manhwaChapters = emptyList()
                                        }
                                        manhwaLoading = false
                                    }
                                }
                            )
                            if (selectedManhwa?.let { it.source == item.source && it.id == item.id } == true) {
                                if (manhwaChapters.isEmpty()) {
                                    Text("Список глав пуст. Попробуй обновить поиск или выбрать другую серию.", color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 72.dp, top = 8.dp, bottom = 8.dp))
                                } else {
                                    manhwaChapters.forEach { ch ->
                                        ListItem(
                                            headlineContent = { Text(ch.title) },
                                            supportingContent = { Text("Asura Scans · открыть главу") },
                                            leadingContent = { Icon(Icons.Default.MenuBook, null) },
                                            modifier = Modifier.clickable { openChapter(ch) }
                                        )
                                    }
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
                1 -> Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
                    Text("Закладки", style = MaterialTheme.typography.titleLarge)
                    if (bookmarks.isEmpty()) Text("Здесь будут сохранённые главы.")
                    else bookmarks.forEach { id ->
                        ListItem(headlineContent = { Text("Глава $id") }, supportingContent = { Text("Нажмите, чтобы открыть закладку") }, leadingContent = { Icon(Icons.Default.Bookmark, null) }, modifier = Modifier.clickable { openChapter(ChapterItem(id, "Сохранённая глава")) }, trailingContent = { IconButton(onClick = { bookmarks = bookmarks - id; saveSet("bookmarks", bookmarks) }) { Icon(Icons.Default.Delete, null) } })
                    }
                }
                2 -> Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
                    Text("Загрузки", style = MaterialTheme.typography.titleLarge)
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 8.dp))
                    if (downloaded.isEmpty()) Text("Скачанных глав пока нет.")
                    downloaded.forEach { id ->
                        ListItem(headlineContent = { Text("Глава $id") }, supportingContent = { Text("Нажмите, чтобы читать офлайн") }, leadingContent = { Icon(Icons.Default.DownloadDone, null) }, modifier = Modifier.clickable {
                            val dir = File(context.filesDir, "chapters/$id")
                            val localPages = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }?.map { it.absolutePath } ?: emptyList()
                            if (localPages.isNotEmpty()) { chapterId = id; readerTitle = "Офлайн-глава"; pages = localPages; reader = true; error = "" }
                            else error = "Файлы главы не найдены"
                        }, trailingContent = { IconButton(onClick = {
                            File(context.filesDir, "chapters/$id").deleteRecursively()
                            downloaded = downloaded - id; saveSet("downloads", downloaded)
                        }) { Icon(Icons.Default.Delete, null) } })
                    }
                }
                else -> Column(Modifier.fillMaxSize().padding(padding).padding(16.dp).verticalScroll(rememberScrollState())) {
                    Text("Настройки", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    SettingSwitch("Тёмная тема", dark) { dark = it; prefs.edit().putBoolean("dark", it).apply() }
                    SettingSwitch("Автопрокрутка в читалке", autoScroll) { autoScroll = it; prefs.edit().putBoolean("autoscroll", it).apply() }
                    Text("Скорость автопрокрутки: ${speed.toInt()}", modifier = Modifier.padding(top = 12.dp))
                    Slider(value = speed, onValueChange = { speed = it; prefs.edit().putFloat("speed", it).apply() }, valueRange = 5f..120f)
                    Button(onClick = {
                        scope.launch {
                            try {
                                val file = withContext(Dispatchers.IO) { createReaderDiagnostic(context.cacheDir) }
                                chapterId = "reader-diagnostic-v3"
                                readerTitle = "Проверка длинной страницы"
                                readerReferer = null
                                imageSizes = emptyMap()
                                translationBlocks = emptyMap()
                                error = ""
                                loading = false
                                pages = listOf(file.absolutePath)
                                reader = true
                            } catch (e: Exception) {
                                error = "Не удалось создать тестовую страницу: ${e.javaClass.simpleName}"
                            }
                        }
                    }) { Text("Проверка длинной страницы") }
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                    Text("Версия 1.0.2 · Android 8.0+", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 16.dp))
                }
            }
        }
    }
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

