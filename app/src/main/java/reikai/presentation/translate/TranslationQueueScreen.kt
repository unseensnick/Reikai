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
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.novel.translate.ChapterKey
import reikai.novel.translate.TranslationQueue
import reikai.novel.translate.TranslationTask
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen

/** The chapters waiting to be translated in the background, each removable; reached from settings and downloads. */
@Serializable
data object TranslationQueueRoute : NavKey

@Immutable
data class WaitingChapter(val chapterId: Long, val name: String, val translatingNow: Boolean)

@Immutable
data class WaitingNovel(val novelId: Long, val title: String, val chapters: List<WaitingChapter>)

@Immutable
data class TranslationQueueState(val novels: List<WaitingNovel> = emptyList(), val paused: Boolean = false)

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class TranslationQueueScreenModel(
    private val queue: TranslationQueue,
    private val novels: NovelRepository,
    private val chapters: NovelChapterRepository,
    @AppCoroutineScope private val appScope: CoroutineScope,
) : ViewModel() {

    @OptIn(ExperimentalCoroutinesApi::class)
    val state: StateFlow<TranslationQueueState> =
        combine(queue.queued, queue.running, queue.paused) { queued, running, paused ->
            Triple(queued, running, paused)
        }.mapLatest { (queued, running, paused) ->
            TranslationQueueState(rows(running.toList() + queued, running.mapTo(HashSet()) { it.chapterId }), paused)
        }
            // A queue can hold a library's worth of chapters, named from one read per novel, grouped off Main
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), TranslationQueueState())

    init {
        // The queue reads its file only when first touched, so a queue saved before a restart shows here too
        viewModelScope.launch { queue.restore() }
    }

    fun remove(chapterId: Long) {
        appScope.launch { queue.dequeue(listOf(ChapterKey(StoredType.NOVELS, chapterId))) }
    }

    fun pause() = queue.pause()

    fun resume() {
        appScope.launch { queue.resume() }
    }

    fun clear() {
        appScope.launch { queue.clear() }
    }

    private suspend fun rows(tasks: List<TranslationTask>, now: Set<Long>): List<WaitingNovel> {
        if (tasks.isEmpty()) return emptyList()
        val novelIds = tasks.map { it.seriesId }.distinct()
        val titles = novels.getByIds(novelIds).associate { it.id to it.title }
        val names = chapters.getByNovelIds(novelIds).values.flatten().associate { it.id to it.name }
        return waitingNovels(tasks, now, titles, names)
    }

    private companion object {
        const val STOP_MILLIS = 5_000L
    }
}

/**
 * [tasks] by novel in the order they were first met, each novel's chapters in reading order, those translating
 * [now] marked; a chapter listed twice (queued and running) shows once.
 */
internal fun waitingNovels(
    tasks: List<TranslationTask>,
    now: Set<Long>,
    titles: Map<Long, String>,
    names: Map<Long, String>,
): List<WaitingNovel> = tasks.distinctBy { it.chapterId }.groupBy { it.seriesId }.map { (novelId, own) ->
    WaitingNovel(
        novelId,
        titles[novelId].orEmpty(),
        own.sortedBy { it.sourceOrder }.map {
            WaitingChapter(it.chapterId, names[it.chapterId].orEmpty(), it.chapterId in now)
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
    onRemove: (Long) -> Unit,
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
                if (state.novels.isNotEmpty()) {
                    if (state.paused) {
                        TextButton(onClick = onResume) { Text(stringResource(MR.strings.action_resume)) }
                    } else {
                        TextButton(onClick = onPause) { Text(stringResource(MR.strings.action_pause)) }
                    }
                    TextButton(onClick = onClear) { Text(stringResource(MR.strings.action_clear)) }
                }
            },
        )
        if (state.novels.isEmpty()) {
            EmptyScreen(stringRes = MR.strings.translation_queue_nothing)
            return@Column
        }
        LazyColumn(Modifier.fillMaxSize()) {
            state.novels.forEach { novel ->
                item(key = "novel-${novel.novelId}", contentType = "novel") {
                    Text(
                        novel.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
                    )
                }
                items(novel.chapters, key = { it.chapterId }, contentType = { "chapter" }) { chapter ->
                    WaitingChapterRow(chapter, onRemove)
                }
            }
        }
    }
}

@Composable
private fun WaitingChapterRow(chapter: WaitingChapter, onRemove: (Long) -> Unit) {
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
        }
        // One translating now stops at its next chunk, as it does when the queue is cleared
        IconButton(onClick = { onRemove(chapter.chapterId) }) {
            Icon(MaterialSymbols.Rounded.Close, contentDescription = stringResource(MR.strings.action_remove))
        }
    }
}
