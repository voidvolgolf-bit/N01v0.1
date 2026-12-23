package app.mangatranslate

import android.os.Bundle
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.viewinterop.AndroidView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.withContext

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
    var dark by remember { mutableStateOf(prefs.getBoolean("dark", false)) }
    var target by remember { mutableStateOf(prefs.getString("target", "Русский") ?: "Русский") }
    var source by remember { mutableStateOf(prefs.getString("source", "English") ?: "English") }
    var overlay by remember { mutableStateOf(prefs.getBoolean("overlay", true)) }
    var autoScroll by remember { mutableStateOf(prefs.getBoolean("autoscroll", false)) }
    var speed by remember { mutableFloatStateOf(prefs.getFloat("speed", 30f)) }
    var tab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var mangas by remember { mutableStateOf<List<MangaItem>>(emptyList()) }
    var anime by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var chapters by remember { mutableStateOf<List<ChapterItem>>(emptyList()) }
    var selectedManga by remember { mutableStateOf<MangaItem?>(null) }
    var readerTitle by remember { mutableStateOf("") }
    var chapterId by remember { mutableStateOf("") }
    var externalUrl by remember { mutableStateOf("") }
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
    val scroll = rememberScrollState()

    // Samsung/Android system Back must close the reader, not finish the activity.
    BackHandler(enabled = reader) {
        reader = false
        externalUrl = ""
        autoScroll = false
        prefs.edit().putBoolean("autoscroll", false).apply()
        error = ""
    }
    LaunchedEffect(reader, chapterId, pages.size) {
        if (reader && pages.isNotEmpty()) {
            scroll.scrollTo(prefs.getInt("pos_$chapterId", 0).coerceAtLeast(0))
            snapshotFlow { scroll.value }.collect { prefs.edit().putInt("pos_$chapterId", it).apply() }
        }
    }

    fun saveSet(key: String, values: Set<String>) { prefs.edit().putStringSet(key, values.toMutableSet()).apply() }
    fun openChapter(ch: ChapterItem) {
        if (ch.externalUrl.isNotBlank()) {
            readerTitle = ch.title
            chapterId = ch.id
            externalUrl = ch.externalUrl
            pages = emptyList()
            translationBlocks = emptyMap()
            error = ""
            reader = true
            return
        }
        scope.launch {
            loading = true; error = ""; readerTitle = ch.title; chapterId = ch.id; externalUrl = ""; reader = true; translationBlocks = emptyMap()
            try {
                pages = MangaDex.pages(ch.id)
                if (pages.isEmpty()) error = "У этой главы нет доступных файлов изображений на MangaDex. Возможно, глава размещена вне MangaDex или издатель не загрузил страницы."
                failedImages = emptySet()
            } catch (e: Exception) { error = e.message ?: "Не удалось загрузить страницы"; pages = emptyList() }
            loading = false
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
                }
            }
        ) { padding ->
            if (reader && externalUrl.isNotBlank()) {
                ExternalChapterReader(
                    url = externalUrl,
                    target = target,
                    source = source,
                    overlay = overlay,
                    onTargetChange = { target = it; prefs.edit().putString("target", it).apply() },
                    onTranslate = { blocks -> translationBlocks = mapOf(-1 to blocks) },
                    blocks = translationBlocks[-1].orEmpty(),
                    onError = { error = it },
                    error = error,
                    modifier = Modifier.fillMaxSize().padding(padding)
                )
            } else if (reader) {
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
                                            val result = ReaderEngine.translatePage(context, pages[i], target, source)
                                            translationBlocks = translationBlocks + (i to result.second)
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
                        while (autoScroll && scroll.value < scroll.maxValue) {
                            delay(50)
                            scroll.animateScrollTo((scroll.value + (speed * 0.05f).toInt().coerceAtLeast(1)).coerceAtMost(scroll.maxValue))
                        }
                    }
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)) {
                        pages.forEachIndexed { index, url ->
                            val model = if (url.startsWith("/")) File(url) else url
                            BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(0.70f).background(Color.Black)) {
                                AsyncImage(model = ImageRequest.Builder(context).data(model).addHeader("Referer", "https://mangadex.org/").addHeader("User-Agent", "MangaTranslate/1.0").build(), contentDescription = "Страница ${index + 1}", contentScale = ContentScale.FillBounds, modifier = Modifier.fillMaxSize(), onError = { failedImages = failedImages + index })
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
                                Text("Страница ${index + 1}/${pages.size}", style = MaterialTheme.typography.labelSmall)
                                Spacer(Modifier.weight(1f))
                                if (overlay) TextButton(enabled = index !in translating, onClick = {
                                    scope.launch {
                                        translating = translating + index
                                        try {
                                            val result = ReaderEngine.translatePage(context, url, target, source)
                                            translationBlocks = translationBlocks + (index to result.second)
                                            if (result.first == 0) error = "На странице ${index + 1} текст не найден"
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
                    OutlinedTextField(value = query, onValueChange = { query = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Название манги или аниме") }, trailingIcon = {
                        IconButton(enabled = query.isNotBlank() && !loading, onClick = {
                            scope.launch {
                                loading = true; error = ""
                                try {
                                    val dexResults = runCatching { MangaDex.search(query) }.getOrElse { emptyList() }
                                    val comickResults = runCatching { ComickApi.search(query) }.getOrElse { emptyList() }
                                    mangas = dexResults + comickResults
                                    anime = AniListApi.search(query)
                                    if (mangas.isEmpty() && anime.isEmpty()) error = "Ничего не найдено или источники временно недоступны."
                                }
                                catch (e: Exception) { error = e.message ?: "Ошибка поиска" }
                                loading = false
                            }
                        }) { Icon(Icons.Default.Search, null) }
                    }, singleLine = true)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Источники: MangaDex + Comick · аниме: AniList", style = MaterialTheme.typography.labelSmall)
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { language = if (language == "en") "ru" else "en" }) { Text(if (language == "en") "Главы EN" else "Главы RU") }
                    }
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                    LazyColumn {
                        items(mangas, key = { it.id }) { manga ->
                            ListItem(
                                headlineContent = { Text(manga.title, fontWeight = FontWeight.SemiBold) },
                                supportingContent = { Text("${manga.source} · Манга / манхва") },
                                leadingContent = { AsyncImage(manga.coverUrl, null, Modifier.size(52.dp, 72.dp), contentScale = ContentScale.Crop) },
                                modifier = Modifier.clickable {
                                    selectedManga = manga
                                    scope.launch {
                                        loading = true
                                        try { chapters = if (manga.source == "Comick") ComickApi.chapters(manga, language) else MangaDex.chapters(manga.id, language) }
                                        catch (e: Exception) { error = e.message ?: "Не удалось загрузить главы" }
                                        loading = false
                                    }
                                }
                            )
                            if (selectedManga?.id == manga.id) chapters.forEach { ch ->
                                ListItem(headlineContent = { Text(ch.title) }, supportingContent = { Text(if (ch.externalUrl.startsWith("https://comick.dev/")) "Comick · открыть в читалке" else if (ch.externalUrl.isNotBlank()) "Внешний источник · открыть" else "MangaDex · читать") }, leadingContent = { Icon(if (ch.externalUrl.isNotBlank()) Icons.Default.OpenInNew else Icons.Default.MenuBook, null) }, modifier = Modifier.clickable { openChapter(ch) })
                            }
                            HorizontalDivider()
                        }
                        if (anime.isNotEmpty()) item { Text("Аниме · AniList", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(12.dp)) }
                        items(anime) { item -> ListItem(headlineContent = { Text(item.first) }, supportingContent = { Text(item.second) }, leadingContent = { Icon(Icons.Default.LiveTv, null) }) }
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


@Composable
private fun ExternalChapterReader(
    url: String,
    target: String,
    source: String,
    overlay: Boolean,
    onTargetChange: (String) -> Unit,
    onTranslate: (List<TranslationBlock>) -> Unit,
    blocks: List<TranslationBlock>,
    onError: (String) -> Unit,
    error: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var webView by remember { mutableStateOf<WebView?>(null) }
    var translating by remember { mutableStateOf(false) }
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Перевод:", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.width(8.dp))
            FilterChip(selected = target == "Русский", onClick = { onTargetChange("Русский") }, label = { Text("RU") })
            Spacer(Modifier.width(6.dp))
            FilterChip(selected = target == "English", onClick = { onTargetChange("English") }, label = { Text("EN") })
            Spacer(Modifier.weight(1f))
            TextButton(enabled = !translating, onClick = {
                val view = webView
                if (view == null || view.width <= 0 || view.height <= 0) {
                    onError("Страница ещё загружается. Попробуй снова через несколько секунд.")
                } else {
                    translating = true
                    scope.launch {
                        try {
                            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                            view.draw(Canvas(bitmap))
                            val file = File(context.cacheDir, "external-page-capture.png")
                            withContext(kotlinx.coroutines.Dispatchers.IO) {
                                FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                            }
                            bitmap.recycle()
                            val result = ReaderEngine.translatePage(context, file.absolutePath, target, source)
                            onTranslate(result.second)
                            if (result.first == 0) onError("Текст на видимой части страницы не распознан. Попробуй увеличить масштаб или прокрутить страницу.")
                            else onError("Переведено текстовых блоков: ${result.first}. Прокрути страницу и запусти перевод снова для следующей части.")
                        } catch (e: Exception) {
                            onError("Не удалось распознать страницу: ${e.message}")
                        } finally {
                            translating = false
                        }
                    }
                }
            }) { Text(if (translating) "Распознаю…" else "Перевести экран") }
        }
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.loadsImagesAutomatically = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        webViewClient = WebViewClient()
                        webView = this
                        loadUrl(url)
                    }
                },
                update = { view ->
                    webView = view
                    if (view.url != url) view.loadUrl(url)
                }
            )
            if (overlay && blocks.isNotEmpty()) {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    blocks.forEach { block ->
                        val x = maxWidth * block.x.coerceIn(0f, 0.98f)
                        val y = maxHeight * block.y.coerceIn(0f, 0.98f)
                        val w = (maxWidth * block.width).coerceIn(30.dp, maxWidth)
                        val h = (maxHeight * block.height).coerceIn(18.dp, maxHeight)
                        Box(Modifier.offset(x, y).width(w).height(h).background(Color(0xFFFDFBF2)), contentAlignment = Alignment.Center) {
                            Text(block.text, color = Color.Black, fontSize = 10.sp, lineHeight = 11.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        }
        Text("Встроенный источник · переводится видимая область страницы", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(8.dp))
    }
}
