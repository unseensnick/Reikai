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
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import kotlinx.coroutines.flow.MutableStateFlow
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
import reikai.translate.Billing
import reikai.translate.ChapterKey
import reikai.translate.HoldReason
import reikai.translate.ModelsState
import reikai.translate.Payees
import reikai.translate.QueueEntry
import reikai.translate.QueueState
import reikai.translate.QueueSubject
import reikai.translate.TranslationActions
import reikai.translate.TranslationQueue
import reikai.translate.listedAs
import reikai.translate.page.model.PageModels
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import java.util.concurrent.ConcurrentHashMap

/** The chapters waiting to be translated in the background, each removable; reached from settings and downloads. */
@Serializable
data object TranslationQueueRoute : NavKey

/** Where a listed chapter stands, which its row says and, where the user can act, offers. */
@Immutable
sealed interface QueueRowStatus {
    data object Waiting : QueueRowStatus

    data object Translating : QueueRowStatus

    data class Held(val reason: HoldReason) : QueueRowStatus

    data class Failed(val failure: QueueState.Failed) : QueueRowStatus
}

/** [entry]'s status, translating while it is in [now], the running set. */
internal fun queueRowStatus(entry: QueueEntry, now: Set<ChapterKey>): QueueRowStatus {
    val state = entry.state
    return when {
        entry.key in now -> QueueRowStatus.Translating
        state is QueueState.Held -> QueueRowStatus.Held(state.reason)
        state is QueueState.Failed -> QueueRowStatus.Failed(state)
        else -> QueueRowStatus.Waiting
    }
}

@Immutable
data class WaitingChapter(val key: ChapterKey, val name: String, val status: QueueRowStatus = QueueRowStatus.Waiting)

@Immutable
data class WaitingSeries(val series: EntryId, val title: String, val chapters: List<WaitingChapter>)

@Immutable
data class TranslationQueueState(
    val series: List<WaitingSeries> = emptyList(),
    val paused: Boolean = false,
    val hasFailed: Boolean = false,
    /** Where the page models stand while a manga chapter waits on them and no download is fetching them. */
    val models: ModelsState? = null,
    /** An engine that charges ran past its length limit, which paused the queue. */
    val ranAway: Boolean = false,
)

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class TranslationQueueScreenModel(
    private val queue: TranslationQueue,
    subjects: List<QueueSubject>,
    private val actions: TranslationActions,
    pageModels: PageModels,
    @AppCoroutineScope private val appScope: CoroutineScope,
) : ViewModel() {

    private val subjects = subjects.associateBy { it.type }

    // Read once a chapter, since the queue changes with every chapter done and a series can have thousands
    private val names = ConcurrentHashMap<ChapterKey, String>()

    /** A chapter held for a charge nobody agreed to, with what would charge, while the user is asked. */
    val asking: StateFlow<Pair<ChapterKey, Billing>?>
        field = MutableStateFlow(null)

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
            TranslationQueueState(rows, paused, failed.isNotEmpty(), modelsBanner(rows, models))
        }
            .combine(queue.stoppedRunaway) { state, ranAway -> state.copy(ranAway = ranAway) }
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

    fun undoClear() {
        appScope.launch { queue.undoClear() }
    }

    /** Asks to pay for [chapter], held for a charge nobody agreed to, as a Translate tap does; queued at once if free. */
    fun agree(chapter: ChapterKey) {
        // What charges is read off Main, since the planning it reads may check files
        viewModelScope.launchIO {
            val billing = actions.billing(chapter.type)
            if (billing == null) translate(chapter, null) else asking.value = chapter to billing
        }
    }

    fun confirmAgree() {
        val (chapter, billing) = asking.value ?: return
        asking.value = null
        translate(chapter, billing.payees)
    }

    fun dismissAgree() {
        asking.value = null
    }

    private fun translate(key: ChapterKey, agreed: Payees?) {
        appScope.launch {
            val entry = queue.queued.value.firstOrNull { it.key == key } ?: return@launch
            val chapter = listOf(entry.chapterId to entry.sourceOrder)
            val _ = queue.enqueue(entry.series, chapter, tap = true, agreed, entry.ownCopy)
        }
    }

    private suspend fun rows(tasks: List<QueueEntry>, now: Set<ChapterKey>): List<WaitingSeries> {
        if (tasks.isEmpty()) return emptyList()
        val titles = mutableMapOf<EntryId, String>()
        val listed = mutableMapOf<EntryId, EntryId>()
        // One read per type, of the series queued and the series their merged groups are listed as
        tasks.groupBy({ it.type }, { it.seriesId }).forEach { (type, ids) ->
            val subject = subjects[type] ?: return@forEach
            val groups = subject.mergeManager.listedAs(ids)
            groups.forEach { (id, anchor) -> listed[EntryId.of(type, id)] = EntryId.of(type, anchor) }
            subject.rows(ids + groups.values).forEach { titles[it.series.series] = it.title }
        }
        tasks.filterNot { names.containsKey(it.key) }.groupBy { it.type }.forEach { (type, unnamed) ->
            val read = subjects[type]?.chapterNames(unnamed.map { it.seriesId }) ?: return@forEach
            unnamed.forEach { names[it.key] = read[it.chapterId].orEmpty() }
        }
        return waitingSeries(tasks, now, titles, names) { listed[it] ?: it }
    }

    private companion object {
        const val STOP_MILLIS = 5_000L
    }
}

/**
 * Where the page models stand, shown above the list only while a manga chapter is held for them and no download is
 * fetching them: it would wait for good, so the screen offers the fetch. Null shows no banner.
 */
internal fun modelsBanner(rows: List<WaitingSeries>, models: ModelsState): ModelsState? {
    val waiting = rows.any { series ->
        series.series is EntryId.Manga && series.chapters.any { it.status == QueueRowStatus.Held(HoldReason.MODELS) }
    }
    val stuck = models == ModelsState.MISSING || models == ModelsState.FAILED
    return models.takeIf { waiting && stuck }
}

/**
 * [tasks] by series in the order they were first met, a merged series' members under the one it is [listedAs], a manga
 * and a novel of one id apart, each series' chapters in reading order, those translating [now] marked; a chapter
 * listed twice shows once.
 */
internal fun waitingSeries(
    tasks: List<QueueEntry>,
    now: Set<ChapterKey>,
    titles: Map<EntryId, String>,
    names: Map<ChapterKey, String>,
    listedAs: (EntryId) -> EntryId,
): List<WaitingSeries> = tasks.distinctBy { it.key }.groupBy { listedAs(it.series) }.map { (series, own) ->
    WaitingSeries(
        series,
        titles[series].orEmpty(),
        own.sortedBy {
            it.sourceOrder
        }.map { WaitingChapter(it.key, names[it.key].orEmpty(), queueRowStatus(it, now)) },
    )
}

@Composable
fun TranslationQueueScreen() {
    val navigator = LocalNavigator.current
    val model = metroViewModel<TranslationQueueScreenModel>()
    val state by model.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val offerUndo = rememberQueueClearedUndo(snackbarHostState, model::undoClear)
    Scaffold(snackbarHost = { SnackbarHost(hostState = snackbarHostState) }) {
        TranslationQueueContent(
            state = state,
            onRemove = model::remove,
            onRetry = model::retry,
            onPause = model::pause,
            onResume = model::resume,
            onClear = {
                model.clear()
                offerUndo()
            },
            onClose = navigator::pop,
            onAgree = model::agree,
            onOpenSettings = { navigator.push(SettingsTranslationScreen) },
        )
        val asking by model.asking.collectAsStateWithLifecycle()
        asking?.let { (_, billing) ->
            TranslateAskDialog(
                count = 1,
                billing,
                // The row does not say whether Translate again queued it, so it names the larger bill
                again = true,
                onConfirm = model::confirmAgree,
                onDismissRequest = model::dismissAgree,
            )
        }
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
    onAgree: (ChapterKey) -> Unit = {},
    onOpenSettings: () -> Unit = {},
) {
    Column(Modifier.fillMaxSize()) {
        AppBar(
            title = stringResource(MR.strings.pref_translation_queue),
            navigateUp = onClose,
            actions = {
                // Paused, a Retry starts nothing
                if (state.hasFailed && !state.paused) {
                    TextButton(onClick = { onRetry(null) }) { Text(stringResource(MR.strings.action_retry)) }
                }
                // An empty queue too, or what is queued next would wait with nothing here to resume it by
                if (state.paused) {
                    TextButton(onClick = onResume) { Text(stringResource(MR.strings.action_resume)) }
                } else if (state.series.isNotEmpty()) {
                    TextButton(onClick = onPause) { Text(stringResource(MR.strings.action_pause)) }
                }
                if (state.series.isNotEmpty()) {
                    TextButton(onClick = onClear) { Text(stringResource(MR.strings.action_clear)) }
                }
            },
        )
        if (state.ranAway) RunawayText(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        state.models?.let { PageModelsRow(failed = it == ModelsState.FAILED) }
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
                    WaitingChapterRow(chapter, onRemove, onRetry, onAgree, onOpenSettings)
                }
            }
        }
    }
}

@Composable
private fun WaitingChapterRow(
    chapter: WaitingChapter,
    onRemove: (ChapterKey) -> Unit,
    onRetry: (ChapterKey?) -> Unit,
    onAgree: (ChapterKey) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val status = chapter.status
    // The line under the name, and the action it offers where the user can do something about it
    val (line, action) = when (status) {
        QueueRowStatus.Waiting -> null to null
        QueueRowStatus.Translating -> stringResource(MR.strings.translation_queue_now) to null
        is QueueRowStatus.Failed -> failureText(status.failure) to null
        is QueueRowStatus.Held -> when (status.reason) {
            HoldReason.OFF -> stringResource(MR.strings.translation_queue_held_off) to
                (MR.strings.action_settings to onOpenSettings)
            HoldReason.SETUP -> stringResource(MR.strings.translation_no_engine) to
                (MR.strings.action_settings to onOpenSettings)
            HoldReason.CHARGES -> stringResource(MR.strings.translation_queue_held_charges) to
                (MR.strings.translation_translate to { onAgree(chapter.key) })
            HoldReason.MODELS -> stringResource(MR.strings.translation_queue_held_models) to null
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(chapter.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            line?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (status is QueueRowStatus.Failed) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
        action?.let { (label, onClick) -> TextButton(onClick = onClick) { Text(stringResource(label)) } }
        if (status is QueueRowStatus.Failed) {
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
    null -> stringResource(MR.strings.translation_incomplete)
    else -> stringResource(MR.strings.translation_queue_failed_because, engineErrorText(code))
}
