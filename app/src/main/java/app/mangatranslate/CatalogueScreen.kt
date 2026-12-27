package app.mangatranslate

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal fun nextExpanded(current: String?, clicked: String): String? = if (current == clicked) null else clicked

internal class CatalogueState {
    var query by mutableStateOf("")
    var results by mutableStateOf<List<MangaItem>>(emptyList())
    var expanded by mutableStateOf<String?>(null)
    var searching by mutableStateOf(false)
    var loadingChapter by mutableStateOf<String?>(null)
    var error by mutableStateOf("")
    var chapterError by mutableStateOf("")
    val chapterCache = mutableStateMapOf<String, List<ChapterItem>>()
    private var searchJob: Job? = null
    private var chapterJob: Job? = null
    private var generation = 0
    private var chapterGeneration = 0

    fun search(scope: CoroutineScope, value: String = query) {
        val term = value.trim()
        if (term.isEmpty()) return
        query = term
        searchJob?.cancel()
        chapterJob?.cancel()
        chapterGeneration++
        expanded = null
        loadingChapter = null
        chapterError = ""
        val ticket = ++generation
        searching = true
        error = ""
        results = emptyList()
        searchJob = scope.launch {
            try {
                val found = AsuraScansApi.search(term)
                if (ticket == generation) {
                    results = found
                    if (found.isEmpty()) error = "Ничего не найдено. Попробуй другое название."
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (ticket == generation) error = "Не удалось выполнить поиск. Попробуй ещё раз." }
            finally { if (ticket == generation) searching = false }
        }
    }

    fun toggle(scope: CoroutineScope, item: MangaItem) {
        val id = item.id
        val next = nextExpanded(expanded, id)
        val ticket = ++chapterGeneration
        chapterJob?.cancel()
        loadingChapter = null
        chapterError = ""
        expanded = next
        if (next == null || chapterCache.containsKey(id)) return
        loadingChapter = id
        chapterJob = scope.launch {
            try {
                val chapters = AsuraScansApi.chapters(item)
                if (expanded == id && ticket == chapterGeneration) {
                    if (chapterCache.size >= 40) chapterCache.keys.firstOrNull()?.let { chapterCache.remove(it) }
                    chapterCache[id] = chapters
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (expanded == id && ticket == chapterGeneration) chapterError = "Не удалось загрузить главы." }
            finally { if (expanded == id && ticket == chapterGeneration) loadingChapter = null }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CatalogueScreen(
    state: CatalogueState,
    modifier: Modifier = Modifier,
    top: List<TopManhwaItem> = emptyList(),
    showRanking: Boolean = false,
    rankingLoading: Boolean = false,
    rankingError: String = "",
    onRetryRanking: () -> Unit = {},
    onRankingClick: (String) -> Unit = {},
    libraryItems: List<MangaItem>? = null,
    favoriteKeys: Set<String> = emptySet(),
    onFavorite: (MangaItem) -> Unit = {},
    onChapter: (MangaItem, ChapterItem) -> Unit
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    fun doSearch() { focus.clearFocus(); state.search(scope) }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (showRanking) {
            item {
                Text("Твоя манхва — твой мир", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("Выбирай историю и читай в своём темпе.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (libraryItems != null) item {
            Text("Моя библиотека · ${libraryItems.size}", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            if (libraryItems.isEmpty()) Text("Сохраняй манхву кнопкой закладки в поиске или читалке.")
        }
        if (libraryItems == null) item {
            OutlinedTextField(value = state.query, onValueChange = { state.query = it },
                modifier = Modifier.fillMaxWidth(), placeholder = { Text("Название манхвы") }, singleLine = true,
                shape = RoundedCornerShape(22.dp),
                leadingIcon = { Icon(Icons.Default.Search, null) },
                trailingIcon = { IconButton(onClick = { doSearch() }, enabled = state.query.isNotBlank()) { Icon(Icons.Default.ArrowForward, "Искать") } },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { doSearch() }))
        }
        if (showRanking) {
            item { Text("Топ‑10 онгоинг манхвы", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold) }
            if (rankingLoading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (rankingError.isNotBlank()) item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Рейтинг временно недоступен", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = onRetryRanking) { Text("Повторить") }
                }
            }
            if (top.isNotEmpty()) item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(top, key = { it.malId }) { entry ->
                        ElevatedCard(onClick = { onRankingClick(entry.title) }, modifier = Modifier.width(132.dp),
                            shape = RoundedCornerShape(18.dp)) {
                            AsyncImage(entry.coverUrl, entry.title, Modifier.fillMaxWidth().height(168.dp), contentScale = ContentScale.Crop)
                            Column(Modifier.padding(10.dp)) {
                                Text(entry.title, maxLines = 2, minLines = 2, style = MaterialTheme.typography.labelLarge)
                                if (entry.score > 0) Text("★ ${"%.2f".format(entry.score)}", color = MaterialTheme.colorScheme.primary,
                                    style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }
        if (state.searching) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (state.error.isNotBlank()) item { Text(state.error, color = MaterialTheme.colorScheme.error) }
        if (libraryItems == null && state.results.isNotEmpty()) item { Text("Результаты · ${state.results.size}", style = MaterialTheme.typography.titleMedium) }
        (libraryItems ?: state.results).forEach { manga ->
            item(key = "series:${manga.id}") {
                val isOpen = state.expanded == manga.id
                ElevatedCard(onClick = { state.toggle(scope, manga) }, modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp)) {
                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        AsyncImage(manga.coverUrl, null, Modifier.size(64.dp, 88.dp).clip(RoundedCornerShape(10.dp)), contentScale = ContentScale.Crop)
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(manga.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 3)
                            Text(state.chapterCache[manga.id]?.let { "${it.size} глав" } ?: "Открыть главы",
                                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        }
                        IconButton(onClick = { onFavorite(manga) }) {
                            Icon(if (MangaLibrary.key(manga) in favoriteKeys) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                                if (MangaLibrary.key(manga) in favoriteKeys) "Убрать из библиотеки" else "Сохранить манхву",
                                tint = MaterialTheme.colorScheme.primary)
                        }
                        Icon(if (isOpen) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                            if (isOpen) "Свернуть главы" else "Развернуть главы")
                    }
                }
            }
            if (state.expanded == manga.id) {
                val chapters = state.chapterCache[manga.id]
                if (state.loadingChapter == manga.id) item(key = "loading:${manga.id}") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                else if (state.chapterError.isNotBlank()) item(key = "error:${manga.id}") {
                    Text(state.chapterError, color = MaterialTheme.colorScheme.error)
                    Text("Сверни и открой список заново.", style = MaterialTheme.typography.bodySmall)
                }
                else if (chapters.isNullOrEmpty()) item(key = "empty:${manga.id}") { Text("Нет доступных глав.") }
                else items(chapters, key = { "chapter:${manga.id}:${it.id}" }) { ch ->
                    Surface(modifier = Modifier.fillMaxWidth().clickable { onChapter(manga, ch) },
                        shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.MenuBook, null, tint = MaterialTheme.colorScheme.primary)
                            Text(ch.title, Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.bodyMedium)
                            Icon(Icons.Default.ChevronRight, "Читать")
                        }
                    }
                }
            }
        }
        if (libraryItems == null && !showRanking && state.results.isEmpty() && !state.searching && state.error.isBlank()) item {
            Text("Найди произведение по названию", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
