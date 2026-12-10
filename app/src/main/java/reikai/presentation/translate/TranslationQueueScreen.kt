package reikai.presentation.translate

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation3.runtime.NavKey
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.components.AppBar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import mihon.core.metro.AppCoroutineScope
import mihon.core.navigation.LocalNavigator
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.Refresh
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.translate.ChapterKey
import reikai.translate.HoldReason
import reikai.translate.QueueEntry
import reikai.translate.QueueState
import reikai.translate.TranslationQueue
import reikai.translate.page.model.PageModels
import reikai.translate.page.model.PageModelsState
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen

/** The chapters waiting to be translated in the background, each removable; reached from settings and downloads. */
@Serializable
data object TranslationQueueRoute : NavKey

@Immutable
data class WaitingChapter(
    val key: ChapterKey,
    val name: String,
    val translatingNow: Boolean,
    val failure: QueueState.Failed? = null,
)

@Immutable
data class WaitingSeries(val series: EntryId, val title: String, val chapters: List<WaitingChapter>)

@Immutable
data class TranslationQueueState(
    val series: List<WaitingSeries> = emptyList(),
    val paused: Boolean = false,
    val hasFailed: Boolean = false,
    /** Where the page models stand while a manga chapter waits on them and no download is fetching them. */
    val models: PageModelsState? = null,
)

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class TranslationQueueScreenModel(
    private val queue: TranslationQueue,
    private val novels: NovelRepository,
    private val chapters: NovelChapterRepository,
    private val mangas: MangaRepository,
    private val mangaChapters: ChapterRepository,
    pageModels: PageModels,
    @AppCoroutineScope private val appScope: CoroutineScope,
) : ViewModel() {

    @OptIn(ExperimentalCoroutinesApi::class)
    val state: StateFlow<TranslationQueueState> =
        combine(queue.queued, queue.running, queue.paused, queue.failed, pageModels.state) {
                queued,
                running,
                paused,
                failed,
                models,
            ->
            val rows = rows(queued + failed, running)
            val waiting = queued.any { it.type == StoredType.MANGA && it.state == QueueState.Held(HoldReason.MODELS) }
            // Held on page models no download is fetching, it would wait for good, so the screen offers the fetch
            val stuck = models == PageModelsState.MISSING || models == PageModelsState.FAILED
            TranslationQueueState(rows, paused, failed.isNotEmpty(), models.takeIf { waiting && stuck })
        }
            // A queue can hold a library's worth of chapters, named from one read per type, grouped off Main
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), TranslationQueueState())

    init {
        // The queue reads its file only when first touched, so a queue saved before a restart shows here too
        viewModelScope.launch { queue.restore() }
    }

    fun remove(chapter: ChapterKey) {
        appScope.launch { queue.dequeue(listOf(chapter)) }
    }

    /** Tries [chapter] again, every failed chapter when null. */
    fun retry(chapter: ChapterKey?) {
        appScope.launch { queue.retry(chapter?.let(::listOf)) }
    }

    fun pause() = queue.pause()

    fun resume() {
        appScope.launch { queue.resume() }
    }

    fun clear() {
        appScope.launch { queue.clear() }
    }

    private suspend fun rows(tasks: List<QueueEntry>, now: Set<ChapterKey>): List<WaitingSeries> {
        if (tasks.isEmpty()) return emptyList()
        val titles = mutableMapOf<EntryId, String>()
        val names = mutableMapOf<ChapterKey, String>()
        val novelIds = tasks.filter { it.type == StoredType.NOVELS }.map { it.seriesId }.distinct()
        if (novelIds.isNotEmpty()) {
            novels.getByIds(novelIds).forEach { titles[EntryId.Novel(it.id)] = it.title }
            chapters.getByNovelIds(novelIds).values.flatten().forEach {
                names[ChapterKey(StoredType.NOVELS, it.id)] =
                    it.name
            }
        }
        val mangaIds = tasks.filter { it.type == StoredType.MANGA }.map { it.seriesId }.distinct()
        if (mangaIds.isNotEmpty()) {
            mangas.getMangaByIds(mangaIds).forEach { titles[EntryId.Manga(it.id)] = it.title }
            mangaChapters.getChaptersByMangaIds(mangaIds).values.flatten()
                .forEach { names[ChapterKey(StoredType.MANGA, it.id)] = it.name }
        }
        return waitingSeries(tasks, now, titles, names)
    }

    private companion object {
        const val STOP_MILLIS = 5_000L
    }
}

/**
 * [tasks] by series in the order they were first met, a manga and a novel of one id apart, each series' chapters in
 * reading order, those translating [now] marked; a chapter listed twice shows once.
 */
internal fun waitingSeries(
    tasks: List<QueueEntry>,
    now: Set<ChapterKey>,
    titles: Map<EntryId, String>,
    names: Map<ChapterKey, String>,
): List<WaitingSeries> = tasks.distinctBy { it.key }.groupBy { it.series }.map { (series, own) ->
    WaitingSeries(
        series,
        titles[series].orEmpty(),
        own.sortedBy { it.sourceOrder }.map {
            WaitingChapter(it.key, names[it.key].orEmpty(), it.key in now, it.state as? QueueState.Failed)
        },
    )
}

@Composable
fun TranslationQueueScreen() {
    val navigator = LocalNavigator.current
    val model = metroViewModel<TranslationQueueScreenModel>()
    val state by model.state.collectAsStateWithLifecycle()
    Surface(Modifier.fillMaxSize()) {
        TranslationQueueContent(
            state = state,
            onRemove = model::remove,
            onRetry = model::retry,
            onPause = model::pause,
            onResume = model::resume,
            onClear = model::clear,
            onClose = navigator::pop,
        )
    }
}

@Composable
fun TranslationQueueContent(
    state: TranslationQueueState,
    onRemove: (ChapterKey) -> Unit,
    onRetry: (ChapterKey?) -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onClear: () -> Unit,
    onClose: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        AppBar(
            title = stringResource(MR.strings.pref_translation_queue),
            navigateUp = onClose,
            actions = {
                if (state.hasFailed) {
                    TextButton(onClick = { onRetry(null) }) { Text(stringResource(MR.strings.action_retry)) }
                }
                if (state.series.isNotEmpty()) {
                    if (state.paused) {
                        TextButton(onClick = onResume) { Text(stringResource(MR.strings.action_resume)) }
                    } else {
                        TextButton(onClick = onPause) { Text(stringResource(MR.strings.action_pause)) }
                    }
                    TextButton(onClick = onClear) { Text(stringResource(MR.strings.action_clear)) }
                }
            },
        )
        state.models?.let { PageModelsRow(failed = it == PageModelsState.FAILED) }
        if (state.series.isEmpty()) {
            EmptyScreen(stringRes = MR.strings.translation_queue_nothing)
            return@Column
        }
        LazyColumn(Modifier.fillMaxSize()) {
            state.series.forEach { series ->
                item(key = "series-${series.series}", contentType = "series") {
                    Text(
                        series.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
                    )
                }
                items(series.chapters, key = {
                    "${it.key.type}-${it.key.chapterId}"
                }, contentType = { "chapter" }) { chapter ->
                    WaitingChapterRow(chapter, onRemove, onRetry)
                }
            }
        }
    }
}

@Composable
private fun WaitingChapterRow(chapter: WaitingChapter, onRemove: (ChapterKey) -> Unit, onRetry: (ChapterKey?) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(chapter.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (chapter.translatingNow) {
                Text(
                    stringResource(MR.strings.translation_queue_now),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            chapter.failure?.let { failure ->
                Text(
                    failureText(failure),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (chapter.failure != null) {
            IconButton(onClick = { onRetry(chapter.key) }) {
                Icon(MaterialSymbols.Rounded.Refresh, contentDescription = stringResource(MR.strings.action_retry))
            }
        }
        // One translating now stops at its next chunk, as it does when the queue is cleared
        IconButton(onClick = { onRemove(chapter.key) }) {
            Icon(MaterialSymbols.Rounded.Close, contentDescription = stringResource(MR.strings.action_remove))
        }
    }
}

@Composable
private fun PageModelsRow(failed: Boolean) {
    val (text, action) = pageModelsFetch(failed)
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        TextButton(onClick = action.second) { Text(stringResource(action.first)) }
    }
}

@Composable
private fun failureText(failure: QueueState.Failed): String = when (val code = failure.code) {
    null -> stringResource(MR.strings.translation_queue_pages_missing)
    else -> stringResource(MR.strings.translation_queue_failed_because, engineErrorText(code))
}
