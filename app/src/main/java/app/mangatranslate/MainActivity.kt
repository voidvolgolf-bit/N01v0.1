package app.mangatranslate

import android.os.Bundle
import android.graphics.BitmapFactory
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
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
    var imageRatios by remember { mutableStateOf<Map<Int, Float>>(emptyMap()) }
    var imageSizes by remember { mutableStateOf<Map<Int, Pair<Int, Int>>>(emptyMap()) }
    var anime by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var chapters by remember { mutableStateOf<List<ChapterItem>>(emptyList()) }
    var selectedManga by remember { mutableStateOf<MangaItem?>(null) }
    var readerTitle by remember { mutableStateOf("") }
    var chapterId by remember { mutableStateOf("") }
    var pages by remember { mutableStateOf<List<String>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var failedImages by remember { mutableStateOf<Set<Int>>(emptySet()) }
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
            imageRatios = emptyMap()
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
                failedImages = emptySet()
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
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Перевод: ", style = MaterialTheme.typography.labelLarge)
                        FilterChip(selected = target == "Русский", onClick = { target = "Русский"; prefs.edit().putString("target", target).apply(); translationBlocks = emptyMap() }, label = { Text("RU") })
                        Spacer(Modifier.width(6.dp))
                        FilterChip(selected = target == "English", onClick = { target = "English"; prefs.edit().putString("target", target).apply(); translationBlocks = emptyMap() }, label = { Text("EN") })
                        Spacer(Modifier.weight(1f))
                        IconButton(onClick = { autoScroll = !autoScroll; prefs.edit().putBoolean("autoscroll", autoScroll).apply() }) { Icon(if (autoScroll) Icons.Default.Pause else Icons.Default.PlayArrow, "Автопрокрутка") }
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.End) {
                        TextButton(enabled = pages.isNotEmpty() && !loading, onClick = {
                            scope.launch {
                                loading = true
                                for (i in pages.indices) {
                                    if (translationBlocks[i] == null) {
                                        try {
                                            translating = translating + i
                                            val result = ReaderEngine.translatePage(context, pages[i], target, source, readerReferer)
                                            if (result.first > 0) {
                                                translationBlocks = translationBlocks + (i to result.second)
                                            } else {
                                                translationBlocks = translationBlocks - i
                                                error = "На странице ${i + 1} OCR не нашёл текст. Проверь язык оригинала в настройках."
                                            }
                                        } catch (e: Exception) { error = "Страница ${i + 1}: ${e.message}" }
                                        translating = translating - i
                                    }
                                }
                                loading = false
                            }
                        }) { Text("Перевести всю главу") }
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
                            var zoom by remember(url) { mutableFloatStateOf(1f) }
                            var pan by remember(url) { mutableStateOf(Offset.Zero) }
                            val imageRatio = imageRatios[index] ?: remember(url) {
                                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                if (!url.startsWith("http")) BitmapFactory.decodeFile(url, options)
                                if (options.outWidth > 0 && options.outHeight > 0) options.outWidth.toFloat() / options.outHeight.toFloat() else 0.70f
                            }
                            BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(imageRatio).background(Color.Black).clipToBounds()) {
                                AsyncImage(model = ImageRequest.Builder(context).data(model).size(coil.size.Size.ORIGINAL).addHeader("Referer", readerReferer ?: "https://mangadex.org/").addHeader("User-Agent", "MangaTranslate/1.0").build(), imageLoader = readerImageLoader, contentDescription = "Страница ${index + 1}", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()
                                    .pointerInput(url) {
                                        detectTransformGestures { _, panChange, zoomChange, _ ->
                                            zoom = (zoom * zoomChange).coerceIn(1f, 5f)
                                            pan = if (zoom <= 1f) Offset.Zero else pan + panChange
                                        }
                                    }
                                    .graphicsLayer(scaleX = zoom, scaleY = zoom, translationX = pan.x, translationY = pan.y),
                                    onSuccess = { state ->
                                    val size = state.painter.intrinsicSize
                                    if (size.width > 0f && size.height > 0f) {
                                        val ratio = size.width / size.height
                                        if (imageRatios[index] != ratio) imageRatios = imageRatios + (index to ratio)
                                        val widthPx = size.width.toInt()
                                        val heightPx = size.height.toInt()
                                        if (widthPx > 0 && heightPx > 0 && imageSizes[index] != (widthPx to heightPx)) {
                                            imageSizes = imageSizes + (index to (widthPx to heightPx))
                                        }
                                    }
                                }, onError = { failedImages = failedImages + index })
                                if (index in failedImages) Text("Не удалось загрузить изображение. Проверь интернет или выбери другую главу.", color = Color.White, modifier = Modifier.align(Alignment.Center).padding(20.dp))
                                if (overlay) translationBlocks[index]?.forEach { block ->
                                    val x = maxWidth * block.x.coerceIn(0f, 0.98f)
                                    val y = maxHeight * block.y.coerceIn(0f, 0.98f)
                                    val w = (maxWidth * block.width).coerceIn(30.dp, maxWidth)
                                    val h = (maxHeight * block.height).coerceIn(18.dp, maxHeight)
                                    Box(Modifier.offset(x, y).width(w).height(h).background(Color(0xFFFDFBF2)), contentAlignment = Alignment.Center) {
                                        Text(block.text, color = Color.Black, fontSize = 10.sp, lineHeight = 11.sp, fontWeight = FontWeight.Medium)
                                    }
                                }
                            }
                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("Страница ${index + 1}/${pages.size}" + (imageSizes[index]?.let { " · ${it.first}×${it.second} px" } ?: ""), style = MaterialTheme.typography.labelSmall)
                                Spacer(Modifier.weight(1f))
                                if (overlay) TextButton(enabled = index !in translating, onClick = {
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
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Скорость", style = MaterialTheme.typography.labelSmall)
                        Slider(value = speed, onValueChange = { speed = it; prefs.edit().putFloat("speed", it).apply() }, valueRange = 5f..120f, modifier = Modifier.weight(1f))
                        Text("${speed.toInt()}", style = MaterialTheme.typography.labelSmall)
                    }
                    Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                        OutlinedButton(onClick = {
                            scope.launch {
                                loading = true
                                try {
                                    if (pages.isEmpty()) error("Нет страниц для скачивания. Открой главу заново или выбери другую.")
                                    val local = ReaderEngine.downloadChapter(context, chapterId, pages)
                                    if (local.isEmpty() || local.any { !File(it).exists() || File(it).length() == 0L }) error("Не все страницы удалось скачать.")
                                    pages = local
                                    downloaded = downloaded + chapterId; saveSet("downloads", downloaded)
                                    error = "Скачано страниц: ${local.size}. Глава доступна офлайн."
                                } catch (e: Exception) { error = e.message ?: "Ошибка загрузки" }
                                loading = false
                            }
                        }) { Icon(Icons.Default.Download, null); Spacer(Modifier.width(4.dp)); Text("Скачать главу") }
                        OutlinedButton(onClick = { overlay = !overlay; prefs.edit().putBoolean("overlay", overlay).apply() }) { Text(if (overlay) "Скрыть перевод" else "Показать перевод") }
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
                    OutlinedTextField(value = query, onValueChange = { query = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Название манги или манхвы") }, trailingIcon = {
                        IconButton(enabled = query.isNotBlank() && !loading, onClick = {
                            scope.launch {
                                loading = true; error = ""
                                val searchText = query.trim()
                                mangas = emptyList()
                                anime = emptyList()
                                try {
                                    // Search providers are deliberately independent from the home-page MAL ranking.
                                    // The ranking uses Tenrai; search never calls that host.
                                    val attempts = coroutineScope {
                                        val dex = async { runCatching { kotlinx.coroutines.withTimeout(15000) { MangaDex.search(searchText) } } }
                                        val pill = async { runCatching { kotlinx.coroutines.withTimeout(15000) { MangaPillApi.search(searchText) } } }
                                        val tenrai = async { runCatching { kotlinx.coroutines.withTimeout(15000) { TenraiMangaSearch.search(searchText) } } }
                                        listOf(dex.await(), pill.await(), tenrai.await())
                                    }
                                    val labels = listOf("MangaDex", "MangaPill", "Каталог MAL")
                                    val results = attempts.mapNotNull { it.getOrNull() }.flatten()
                                    mangas = results.distinctBy { "${it.source}:${it.id}" }
                                    val sourceErrors = attempts.mapIndexedNotNull { index, attempt ->
                                        if (attempt.isFailure) "${labels[index]}: ${attempt.exceptionOrNull()?.message ?: "ошибка запроса"}" else null
                                    }
                                    error = when {
                                        mangas.isNotEmpty() && sourceErrors.isNotEmpty() ->
                                            "Найдено: ${mangas.size}. Не ответили: ${sourceErrors.joinToString("; ")}"
                                        mangas.isNotEmpty() -> ""
                                        else -> "Источники поиска не вернули результатов. ${sourceErrors.joinToString("; ")}"
                                    }
                                }
                                catch (e: Exception) { error = e.message ?: "Ошибка поиска" }
                                loading = false
                            }
                        }) { Icon(Icons.Default.Search, null) }
                    }, singleLine = true)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Источники чтения: MangaDex · Asura Scans · MangaPill", style = MaterialTheme.typography.labelSmall)
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { language = if (language == "en") "ru" else "en" }) { Text(if (language == "en") "Главы EN" else "Главы RU") }
                    }
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                    LazyColumn {
                        items(mangas, key = { "${it.source}:${it.id}" }) { manga ->
                            ListItem(
                                headlineContent = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(manga.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                        if (selectedManga?.let { it.source == manga.source && it.id == manga.id } == true) {
                                            Text("${chapters.size} глав", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                        }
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
                                                val candidates = coroutineScope {
                                                    val dex = async { runCatching { MangaDex.search(manga.title) } }
                                                    val pill = async { runCatching { MangaPillApi.search(manga.title) } }
                                                    listOf(dex.await(), pill.await())
                                                }.filter { it.isSuccess }.flatMap { it.getOrNull().orEmpty() }
                                                fun norm(value: String) = value.lowercase().filter { it.isLetterOrDigit() }
                                                val wanted = norm(manga.title)
                                                val targetCandidate = candidates
                                                    .filter { norm(it.title).isNotBlank() }
                                                    .maxByOrNull { candidate ->
                                                        val actual = norm(candidate.title)
                                                        (when {
                                                            actual == wanted -> 1000
                                                            actual.contains(wanted) || wanted.contains(actual) -> 500
                                                            else -> 0
                                                        }) + if (candidate.source == "MangaDex") 10 else 0
                                                    }
                                                targetCandidate?.takeIf {
                                                    val actual = norm(it.title)
                                                    actual == wanted || actual.contains(wanted) || wanted.contains(actual)
                                                } ?: error("В каталоге MAL серия найдена, но MangaDex и MangaPill не нашли совпадающую читаемую версию. Попробуй поиск по альтернативному названию.")
                                            } else manga
                                            selectedManga = target
                                            chapters = when (target.source) {
                                                "MangaPill" -> MangaPillApi.chapters(target)
                                                "Asura Scans" -> AsuraScansApi.chapters(target)
                                                else -> MangaDex.chapters(target.id, language)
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
                            if (selectedManga?.let { it.source == manga.source && it.id == manga.id } == true) chapters.forEach { ch ->
                                ListItem(headlineContent = { Text(ch.title) }, supportingContent = { Text(when (ch.source) {
                                "MangaPill" -> "MangaPill · читать и переводить онлайн"
                                "Asura Scans" -> "Asura Scans · читать онлайн (публичные главы)"
                                else -> if (ch.externalUrl.isNotBlank()) "MangaDex · внешняя ссылка без страниц" else "MangaDex · читать онлайн"
                            }) }, leadingContent = { Icon(Icons.Default.MenuBook, null) }, modifier = Modifier.clickable(enabled = ch.externalUrl.isBlank() || ch.source != "MangaDex") { openChapter(ch) })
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
                                val attempts = coroutineScope {
                                    val asura = async { runCatching { kotlinx.coroutines.withTimeout(18000) { AsuraScansApi.search(q) } } }
                                    val dex = async { runCatching { kotlinx.coroutines.withTimeout(18000) { MangaDex.search(q) } } }
                                    listOf(asura.await(), dex.await())
                                }
                                manhwaResults = attempts.mapNotNull { it.getOrNull() }.flatten().distinctBy { "${it.source}:${it.id}" }
                                val failures = attempts.mapIndexedNotNull { i, result -> if (result.isFailure) listOf("Asura Scans", "MangaDex")[i] + ": " + (result.exceptionOrNull()?.message ?: "ошибка") else null }
                                manhwaError = when {
                                    manhwaResults.isNotEmpty() && failures.isNotEmpty() -> "Найдено: ${manhwaResults.size}. Не ответили: ${failures.joinToString("; ")}"
                                    manhwaResults.isEmpty() -> "Манхва не найдена. " + failures.joinToString("; ")
                                    else -> ""
                                }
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
                                        if (selectedManhwa?.let { it.source == item.source && it.id == item.id } == true) {
                                            Text("${manhwaChapters.size} глав", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                        }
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
                                                else -> MangaDex.chapters(item.id, language)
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
                                manhwaChapters.forEach { ch ->
                                    ListItem(headlineContent = { Text(ch.title) }, supportingContent = { Text("${ch.source} · открыть главу") }, leadingContent = { Icon(Icons.Default.MenuBook, null) }, modifier = Modifier.clickable { openChapter(ch) })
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
                            if (localPages.isNotEmpty()) { chapterId = id; readerTitle = "Офлайн-глава"; pages = localPages; reader = true; error = ""; failedImages = emptySet() }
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
                    SettingSwitch("Перевод поверх изображения", overlay) { overlay = it; prefs.edit().putBoolean("overlay", it).apply() }
                    SettingSwitch("Автопрокрутка в читалке", autoScroll) { autoScroll = it; prefs.edit().putBoolean("autoscroll", it).apply() }
                    Text("Скорость автопрокрутки: ${speed.toInt()}", modifier = Modifier.padding(top = 12.dp))
                    Slider(value = speed, onValueChange = { speed = it; prefs.edit().putFloat("speed", it).apply() }, valueRange = 5f..120f)
                    Text("Язык оригинала для OCR", modifier = Modifier.padding(top = 12.dp), fontWeight = FontWeight.SemiBold)
                    listOf("Japanese", "Korean", "Chinese", "English").forEach { lang -> FilterChip(selected = source == lang, onClick = { source = lang; prefs.edit().putString("source", lang).apply() }, label = { Text(lang) }) }
                    Text("Язык перевода", modifier = Modifier.padding(top = 12.dp), fontWeight = FontWeight.SemiBold)
                    Row {
                        FilterChip(selected = target == "Русский", onClick = { target = "Русский"; prefs.edit().putString("target", target).apply() }, label = { Text("Русский") })
                        Spacer(Modifier.width(8.dp))
                        FilterChip(selected = target == "English", onClick = { target = "English"; prefs.edit().putString("target", target).apply() }, label = { Text("English") })
                    }
                    Text("Распознавание и перевод выполняются на устройстве через ML Kit. При первом запуске языковые модели загружаются из интернета.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 16.dp))
                    Text("Версия 1.0.0 · Android 8.0+", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 16.dp))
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

