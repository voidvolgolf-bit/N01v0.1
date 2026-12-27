package app.mangatranslate

import android.os.Bundle
import android.graphics.drawable.BitmapDrawable
import android.graphics.Bitmap
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.clip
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun MangaTranslateApp(prefs: android.content.SharedPreferences) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var dark by remember { mutableStateOf(prefs.getBoolean("dark", true)) }
    var source by remember { mutableStateOf(prefs.getString("source", "English") ?: "English") }
    var cloud by remember { mutableStateOf(prefs.getBoolean("gemini_cloud", true)) }
    var geminiKey by remember { mutableStateOf(TranslationKey.read(context)) }
    var keyDraft by remember { mutableStateOf("") }
    var keyStatus by remember { mutableStateOf("") }
    var overlay by remember { mutableStateOf(prefs.getBoolean("translate_ru", true)) }
    var autoScroll by remember { mutableStateOf(prefs.getBoolean("autoscroll", false)) }
    var speed by remember { mutableFloatStateOf(prefs.getFloat("speed", 30f)) }
    var tab by remember { mutableIntStateOf(0) }
    val homeCatalogue = remember { CatalogueState() }
    val searchCatalogue = remember { CatalogueState() }
    val libraryCatalogue = remember { CatalogueState() }
    var topManhwa by remember { mutableStateOf<List<TopManhwaItem>>(emptyList()) }
    var readerReferer by remember { mutableStateOf<String?>(null) }
    var imageSizes by remember { mutableStateOf<Map<Int, Pair<Int, Int>>>(emptyMap()) }
    var readerTitle by remember { mutableStateOf("") }
    var chapterId by remember { mutableStateOf("") }
    var activeManga by remember { mutableStateOf<MangaItem?>(null) }
    var chapterJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var chapterGeneration by remember { mutableIntStateOf(0) }
    var pages by remember { mutableStateOf<List<String>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var downloaded by remember { mutableStateOf(prefs.getStringSet("downloads", emptySet())?.toSet() ?: emptySet()) }
    var favorites by remember { mutableStateOf(MangaLibrary.read(prefs)) }
    val favoriteKeys = favorites.map { MangaLibrary.key(it) }.toSet()
    fun toggleFavorite(manga: MangaItem) {
        val key = MangaLibrary.key(manga)
        favorites = if (key in favoriteKeys) favorites.filterNot { MangaLibrary.key(it) == key } else listOf(manga) + favorites
        MangaLibrary.save(prefs, favorites)
    }
    var reader by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val readerImageLoader = remember(context) {
        ImageLoader.Builder(context)
            .okHttpClient(AsuraScansApi.imageHttpClient())
            .memoryCache { MemoryCache.Builder(context).maxSizePercent(0.16).build() }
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

    fun closeReader() {
        chapterGeneration++
        chapterJob?.cancel()
        reader = false
        autoScroll = false
        prefs.edit().putBoolean("autoscroll", false).apply()
        error = ""
        loading = false
    }
    BackHandler(enabled = reader) { closeReader() }
    LaunchedEffect(reader, chapterId, pages.size) {
        if (reader && pages.isNotEmpty()) {
            listState.scrollToItem(prefs.getInt("pos_$chapterId", 0).coerceIn(0, pages.lastIndex))
            snapshotFlow { listState.firstVisibleItemIndex }.collect {
                prefs.edit().putInt("pos_$chapterId", it).apply()
            }
        }
    }

    fun saveSet(key: String, values: Set<String>) { prefs.edit().putStringSet(key, values.toMutableSet()).apply() }
    fun openChapter(ch: ChapterItem, manga: MangaItem? = null) {
        chapterJob?.cancel()
        val ticket = ++chapterGeneration
        chapterJob = scope.launch {
            loading = true
            error = ""
            activeManga = manga
            val mangaTitle = manga?.title.orEmpty()
            readerTitle = if (mangaTitle.isBlank()) ch.title else "$mangaTitle · ${ch.title}"
            chapterId = ch.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
            reader = true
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
                if (ticket != chapterGeneration) return@launch
                if (remotePages.isEmpty()) error("Источник не вернул прямые изображения страниц этой главы.")
                else pages = remotePages
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = e.message ?: "Не удалось открыть страницы главы"
                pages = emptyList()
            } finally { if (ticket == chapterGeneration) loading = false }
        }
    }

    MaterialTheme(colorScheme = if (dark) darkColorScheme(
        primary = Color(0xFF80DCCA), onPrimary = Color(0xFF00382E), primaryContainer = Color(0xFF164D43),
        secondary = Color(0xFFF9B782), background = Color(0xFF10181A), surface = Color(0xFF192426),
        surfaceVariant = Color(0xFF253638), onSurface = Color(0xFFF0F7F5), onSurfaceVariant = Color(0xFFB7CCC8)
    ) else lightColorScheme(primary = Color(0xFF006B5D), secondary = Color(0xFF9B4F23),
        background = Color(0xFFF4F8F6), surface = Color(0xFFFAFDFB), surfaceVariant = Color(0xFFDCEAE6))) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        if (reader) Text(readerTitle, fontWeight = FontWeight.Bold, maxLines = 1)
                        else Row(verticalAlignment = Alignment.CenterVertically) {
                            Image(painterResource(R.drawable.ic_manga_mark), null, Modifier.size(34.dp))
                            Spacer(Modifier.width(10.dp))
                            Text("MangaTranslate", fontWeight = FontWeight.Bold)
                        }
                    },
                    navigationIcon = { if (reader) IconButton(onClick = { closeReader() }) { Icon(Icons.Default.ArrowBack, "Назад") } },
                    actions = {
                        if (reader && activeManga != null) IconButton(onClick = {
                            activeManga?.let { toggleFavorite(it) }
                        }) { Icon(if (activeManga?.let { MangaLibrary.key(it) in favoriteKeys } == true) Icons.Default.Bookmark else Icons.Default.BookmarkBorder, "Сохранить манхву") }
                        else if (!reader) IconButton(onClick = { tab = 3 }) { Icon(Icons.Default.Settings, "Настройки") }
                    }
                )
            },
            bottomBar = {
                if (!reader) NavigationBar {
                    NavigationBarItem(selected = tab == 0, onClick = { tab = 0 }, icon = { Icon(Icons.Default.Home, null) }, label = { Text("Главная") })
                    NavigationBarItem(selected = tab == 4, onClick = { tab = 4 }, icon = { Icon(Icons.Default.Search, null) }, label = { Text("Поиск") })
                    NavigationBarItem(selected = tab == 1, onClick = { tab = 1 }, icon = { Icon(Icons.Default.Bookmarks, null) }, label = { Text("Библиотека") })
                    NavigationBarItem(selected = tab == 2, onClick = { tab = 2 }, icon = { Icon(Icons.Default.Download, null) }, label = { Text("Загрузки") })
                    NavigationBarItem(selected = tab == 3, onClick = { tab = 3 }, icon = { Icon(Icons.Default.Settings, null) }, label = { Text("Настройки") })
                }
            }
        ) { padding ->
            if (reader) {
                Column(Modifier.fillMaxSize().padding(padding)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${(listState.firstVisibleItemIndex + 1).coerceAtMost(pages.size)}/${pages.size}", style = MaterialTheme.typography.labelLarge)
                        Spacer(Modifier.weight(1f))
                        FilterChip(selected = overlay, onClick = {
                            overlay = !overlay
                            prefs.edit().putBoolean("translate_ru", overlay).apply()
                        }, label = { Text(if (overlay) "Русский" else "Оригинал") }, leadingIcon = {
                            Icon(Icons.Default.Translate, null, Modifier.size(18.dp))
                        })
                        Spacer(Modifier.width(6.dp))
                        IconButton(onClick = { autoScroll = !autoScroll; prefs.edit().putBoolean("autoscroll", autoScroll).apply() }) {
                            Icon(if (autoScroll) Icons.Default.Pause else Icons.Default.PlayArrow, "Автопрокрутка")
                        }
                    }
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp))
                    if (pages.isEmpty() && !loading && error.isBlank()) Text("В этой главе нет доступных страниц.", modifier = Modifier.padding(16.dp))
                    LaunchedEffect(autoScroll, speed, pages.size) {
                        while (autoScroll && pages.isNotEmpty()) {
                            delay(32L)
                            if (listState.canScrollForward) listState.scrollBy((speed * 0.045f).coerceAtLeast(0.5f))
                        }
                    }
                    LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
                        items(pages.size, key = { index -> "$chapterId-$index" }) { index ->
                            val url = pages[index]
                            val model = if (url.startsWith("/")) File(url) else url
                            var retryAttempt by remember(url) { mutableIntStateOf(0) }
                            var prepared by remember(url, retryAttempt) { mutableStateOf<PreparedReaderPage?>(null) }
                            var originalBitmap by remember(url, retryAttempt) { mutableStateOf<Bitmap?>(null) }
                            var translated by remember(url, retryAttempt, source, cloud, geminiKey) { mutableStateOf<TranslatedPage?>(null) }
                            var translationStatus by remember(url, retryAttempt, source, cloud, geminiKey) { mutableStateOf("") }
                            var translationRetry by remember(url, retryAttempt, source, cloud, geminiKey) { mutableIntStateOf(0) }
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
                                    originalBitmap = bitmap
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
                            LaunchedEffect(originalBitmap, overlay, source, cloud, geminiKey, translationRetry) {
                                val bitmap = originalBitmap ?: return@LaunchedEffect
                                if (!overlay || translated != null || chapterId == "reader-diagnostic-v3") return@LaunchedEffect
                                translationStatus = if (cloud) "Контекстный перевод Gemini…" else "Офлайн-перевод…"
                                try {
                                    val result = PageTranslator.translate(context, bitmap, url, source, cloud, geminiKey, chapterId, activeManga?.title.orEmpty(), index)
                                    translated = result
                                    translationStatus = if (result.replaced == 0) "Нет распознанного текста для замены"
                                        else if (result.skipped > 0) "Переведено: ${result.replaced} · не поместилось: ${result.skipped}" else ""
                                } catch (e: CancellationException) { throw e }
                                catch (e: TranslationFailure) { translationStatus = e.message ?: "Не удалось перевести." }
                                catch (e: Exception) { translationStatus = "Не удалось перевести. Проверь интернет и повтори." }
                                catch (_: OutOfMemoryError) { translationStatus = "Недостаточно памяти для перевода." }
                            }
                            val page = if (overlay) translated?.page ?: prepared else prepared
                            if (page != null) {
                                Column(Modifier.fillMaxWidth()) {
                                    if (page.sampledBlack) {
                                        Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(12.dp)) {
                                            Text("Изображение получено, но проверенные пиксели чёрные или прозрачные.", color = MaterialTheme.colorScheme.error)
                                            Button(onClick = { retryAttempt++ }) { Text("Загрузить заново") }
                                        }
                                    }
                                    if (overlay && translationStatus.isNotBlank()) {
                                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically) {
                                            Text(translationStatus, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            if (translated == null && !translationStatus.endsWith("…"))
                                                TextButton(onClick = { translationRetry++ }) { Text("Повторить") }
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
                                if (overlay && translated != null && translated!!.replaced > 0)
                                    Text("RU", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            } else when (tab) {
                0 -> CatalogueScreen(homeCatalogue, Modifier.padding(padding), top = topManhwa, showRanking = true,
                    rankingLoading = malLoading, rankingError = malError, onRetryRanking = { loadTopManhwa() },
                    onRankingClick = { title ->
                        tab = 4
                        searchCatalogue.search(scope, title)
                    }, favoriteKeys = favoriteKeys, onFavorite = ::toggleFavorite, onChapter = { manga, ch -> openChapter(ch, manga) })
                4 -> CatalogueScreen(searchCatalogue, Modifier.padding(padding),
                    favoriteKeys = favoriteKeys, onFavorite = ::toggleFavorite, onChapter = { manga, ch -> openChapter(ch, manga) })
                1 -> CatalogueScreen(libraryCatalogue, Modifier.padding(padding), libraryItems = favorites,
                    favoriteKeys = favoriteKeys, onFavorite = ::toggleFavorite, onChapter = { manga, ch -> openChapter(ch, manga) })
                2 -> Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
                    Text("Загрузки", style = MaterialTheme.typography.titleLarge)
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 8.dp))
                    if (downloaded.isEmpty()) Text("Скачанных глав пока нет.")
                    downloaded.forEach { id ->
                        ListItem(headlineContent = { Text("Глава $id") }, supportingContent = { Text("Нажмите, чтобы читать офлайн") }, leadingContent = { Icon(Icons.Default.DownloadDone, null) }, modifier = Modifier.clickable {
                            val dir = File(context.filesDir, "chapters/$id")
                            val localPages = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }?.map { it.absolutePath } ?: emptyList()
                            if (localPages.isNotEmpty()) { activeManga = null; chapterId = id; readerTitle = "Офлайн-глава"; pages = localPages; reader = true; error = ""; imageSizes = emptyMap() }
                            else error = "Файлы главы не найдены"
                        }, trailingContent = { IconButton(onClick = {
                            File(context.filesDir, "chapters/$id").deleteRecursively()
                            downloaded = downloaded - id; saveSet("downloads", downloaded)
                        }) { Icon(Icons.Default.Delete, null) } })
                    }
                }
                else -> Column(Modifier.fillMaxSize().padding(padding).padding(16.dp).verticalScroll(rememberScrollState())) {
                    Text("Настройки", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text("Оформление", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    SettingSwitch("Тёмная тема", dark) { dark = it; prefs.edit().putBoolean("dark", it).apply() }
                    HorizontalDivider(Modifier.padding(vertical = 12.dp))
                    Text("Чтение и перевод", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    SettingSwitch("Переводить страницы на русский", overlay) { overlay = it; prefs.edit().putBoolean("translate_ru", it).apply() }
                    Text("Модель перевода", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = cloud, onClick = { cloud = true; prefs.edit().putBoolean("gemini_cloud", true).apply() }, label = { Text("Gemini · качество") })
                        FilterChip(selected = !cloud, onClick = { cloud = false; prefs.edit().putBoolean("gemini_cloud", false).apply() }, label = { Text("ML Kit · офлайн") })
                    }
                    if (cloud) {
                        Text(if (geminiKey.isBlank()) "Ключ Gemini не настроен" else "Ключ Gemini сохранён", color = MaterialTheme.colorScheme.primary)
                        Text("Создай ключ в бесплатном проекте Google AI Studio без подключения оплаты. Отправляется только распознанный текст и контекст; Google может использовать данные бесплатной квоты для улучшения сервиса.", style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://aistudio.google.com/apikey"))) } }) { Text("Получить API-ключ") }
                        OutlinedTextField(value = keyDraft, onValueChange = { keyDraft = it }, singleLine = true,
                            modifier = Modifier.fillMaxWidth(), label = { Text("API-ключ Gemini") },
                            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                        Row {
                            Button(enabled = keyDraft.isNotBlank(), onClick = {
                                try { TranslationKey.save(context, keyDraft); geminiKey = keyDraft.trim(); keyDraft = ""; keyStatus = "Ключ сохранён." }
                                catch (_: Exception) { keyStatus = "Не удалось сохранить ключ." }
                            }) { Text("Сохранить") }
                            TextButton(enabled = geminiKey.isNotBlank(), onClick = {
                                try { TranslationKey.save(context, ""); geminiKey = ""; keyDraft = ""; keyStatus = "Ключ удалён." }
                                catch (_: Exception) { keyStatus = "Не удалось удалить ключ." }
                            }) { Text("Удалить") }
                        }
                        if (keyStatus.isNotBlank()) Text(keyStatus, style = MaterialTheme.typography.bodySmall)
                    }
                    Text("Язык текста в манхве", style = MaterialTheme.typography.labelLarge)
                    val languages = listOf("English" to "Английский", "Korean" to "Корейский", "Japanese" to "Японский", "Chinese" to "Китайский")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        languages.forEach { (key, label) ->
                            FilterChip(selected = source == key, onClick = { source = key; prefs.edit().putString("source", key).apply() }, label = { Text(label) })
                        }
                    }
                    Text(if (cloud) "Переводим реплики вместе с контекстом страницы; повторные переводы берутся из кэша. Бесплатная квота ограничена." else "Первая загрузка модели требует интернета. Затем перевод выполняется на устройстве.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SettingSwitch("Автопрокрутка в читалке", autoScroll) { autoScroll = it; prefs.edit().putBoolean("autoscroll", it).apply() }
                    Text("Скорость автопрокрутки: ${speed.toInt()}", modifier = Modifier.padding(top = 12.dp))
                    Slider(value = speed, onValueChange = { speed = it; prefs.edit().putFloat("speed", it).apply() }, valueRange = 5f..120f)
                    Button(onClick = {
                        scope.launch {
                            try {
                                val file = withContext(Dispatchers.IO) { createReaderDiagnostic(context.cacheDir) }
                                activeManga = null
                                chapterId = "reader-diagnostic-v3"
                                readerTitle = "Проверка длинной страницы"
                                readerReferer = null
                                imageSizes = emptyMap()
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
                    Text("Версия 1.2.0 · Android 8.0+", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 16.dp))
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

