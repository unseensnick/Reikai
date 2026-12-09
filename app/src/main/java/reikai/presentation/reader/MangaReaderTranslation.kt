package reikai.presentation.reader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import reikai.novel.translate.AskedChapters
import reikai.novel.translate.TranslationCaller
import reikai.novel.translate.TranslationProgress
import reikai.novel.translate.TranslationStatus
import reikai.novel.translate.TranslationStorage
import reikai.novel.translate.engine.TranslationFailure
import reikai.translate.page.MangaPageTranslator
import reikai.translate.page.PageMode
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.model.Manga
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** A page by its chapter and its place in it. */
data class PageId(val chapterId: Long, val index: Int)

/**
 * The manga reader's page translation for one session: each chapter on hand is planned, its pages watched until they
 * load, those already kept handed over at once and the rest translated in the background, a few at a time. The page
 * stays its original until its translation lands, then [arrived] tells the viewer to draw it again with [image].
 */
class MangaReaderTranslation(
    private val scope: CoroutineScope,
    private val translator: MangaPageTranslator,
    /** Where a page's image is read; a test's own scheduler. */
    private val io: CoroutineContext = Dispatchers.IO,
) {

    private val plans = MutableStateFlow<Map<Long, MangaPageTranslator.Plan>>(emptyMap())
    private val asked = AskedChapters()

    // Chapters an engine that charges would read, shown with their kept pages only until Translate is tapped
    private val unasked = MutableStateFlow<Set<Long>>(emptySet())
    private val images = ConcurrentHashMap<PageId, ByteArray>()
    private val waiting = Channel<Waiting>(Channel.UNLIMITED)
    private val watching = HashMap<Long, Job>()
    private var worker: Job? = null

    // Each chapter's storage session, taken before its pages, until it is recorded as translated whole
    private val sessions = ConcurrentHashMap<Long, TranslationStorage.Session>()

    /** A page whose translation is drawn now, or whose original is again. */
    val arrived: Flow<PageId>
        field = MutableSharedFlow<PageId>(extraBufferCapacity = ARRIVALS)

    /** Each planned chapter's pages translated so far, of its pages. */
    val progress: StateFlow<Map<Long, TranslationProgress>>
        field = MutableStateFlow<Map<Long, TranslationProgress>>(emptyMap())

    // The page's image read again when its turn comes, so a long queue holds no copies of the originals
    private class Waiting(
        val run: MangaPageTranslator.Plan.Run,
        val chapterId: Long,
        val index: Int,
        val read: suspend () -> ByteArray,
    )

    /**
     * The chapters on hand now: one not yet followed is planned under [mangaOf] it, its own member of a merged series,
     * as the background queue plans it, and its pages watched once loaded.
     */
    fun follow(chapters: List<ReaderChapter>, mangaOf: (ReaderChapter) -> Manga) {
        val ids = chapters.map { it.chapter.id }.toSet()
        // A chapter out of reach is forgotten, so the worker skips its pages and its translations are let go
        val gone = watching.keys.filter { it !in ids }.toSet()
        gone.forEach { watching.remove(it)?.cancel() }
        if (gone.isNotEmpty()) {
            plans.update { it - gone }
            progress.update { it - gone }
            images.keys.removeAll { it.chapterId in gone }
            sessions.keys.removeAll(gone)
        }
        for (chapter in chapters) {
            val id = chapter.chapter.id
            if (id in watching) continue
            watching[id] = scope.launch { watch(mangaOf(chapter), chapter) }
        }
    }

    /** Forgets every plan and translated page, for the series' switch to be read again by the next [follow]. */
    fun reset() {
        watching.values.forEach(Job::cancel)
        watching.clear()
        while (waiting.tryReceive().isSuccess) Unit
        plans.value = emptyMap()
        progress.value = emptyMap()
        unasked.value = emptySet()
        sessions.clear()
        val shown = images.keys.toList()
        images.clear()
        shown.forEach { arrived.tryEmit(it) }
    }

    /** [page]'s translated image, or null to draw its original. A split page's second half is its parent's. */
    fun image(page: ReaderPage): ByteArray? = images[idOf(page)]

    fun idOf(page: ReaderPage): PageId {
        val own = (page as? InsertPage)?.parent ?: page
        return PageId(own.chapter.chapter.id, own.index)
    }

    /** What [chapterId] shows as: translated, or why it is not. */
    fun statusOf(chapterId: Long): Flow<TranslationStatus> = combine(plans, unasked) { all, waiting ->
        when (val plan = all[chapterId]) {
            is MangaPageTranslator.Plan.Run -> if (chapterId in waiting) {
                TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED)
            } else if (plan.mode == PageMode.OVERLAID) {
                // A scanlation cleaned of its leftover original text, its English kept
                TranslationStatus.Polished(plan.engine)
            } else {
                TranslationStatus.Translated(plan.engine, plan.shownFrom, plan.to)
            }
            is MangaPageTranslator.Plan.Skip -> plan.status
            null -> TranslationStatus.Off
        }
    }.distinctUntilChanged()

    /**
     * [chapterId] translated on a tap, though its engine charges: planned and read again by the next [follow], and
     * every other chapter left as it was.
     */
    fun ask(chapterId: Long) {
        asked.ask(chapterId)
        unasked.update { it - chapterId }
        watching.remove(chapterId)?.cancel()
        plans.update { it - chapterId }
        progress.update { it - chapterId }
    }

    private suspend fun watch(manga: Manga, chapter: ReaderChapter) {
        val id = chapter.chapter.id
        val session = translator.session()
        val planned = translator.plan(manga, chapter.chapter)
        // Shown as waiting on a download, so opening the chapter again once the models are in tries again
        val plan = if (planned is MangaPageTranslator.Plan.Run && !translator.modelsReady()) MODELS_MISSING else planned
        plans.update { it + (id to plan) }
        if (plan !is MangaPageTranslator.Plan.Run) return
        val pages = (chapter.stateFlow.first { it is ReaderChapter.State.Loaded } as ReaderChapter.State.Loaded).pages
        if (!asked.mayTranslate(id, plan.paid)) return keptOnly(id, plan, pages, session)
        sessions[id] = session
        progress.update { it + (id to TranslationProgress(0, pages.size)) }
        if (worker?.isActive != true) worker = scope.launch { work() }
        coroutineScope {
            for (page in pages) {
                launch {
                    page.statusFlow.first { it == Page.State.Ready }
                    val read = page.stream ?: return@launch
                    val kept = withContext(io) { translator.stored(plan, page.index, read().use { it.readBytes() }) }
                    when (kept) {
                        null -> waiting.send(Waiting(plan, id, page.index) { read().use { it.readBytes() } })
                        else -> done(id, page.index, kept)
                    }
                }
            }
        }
    }

    // The pages already kept, drawn translated; the chapter waits for Translate unless every page turns out kept, as
    // pages online load only as the reader nears them
    private suspend fun keptOnly(
        id: Long,
        plan: MangaPageTranslator.Plan.Run,
        pages: List<ReaderPage>,
        session: TranslationStorage.Session,
    ) {
        unasked.update { it + id }
        val missing = AtomicInteger()
        coroutineScope {
            for (page in pages) {
                launch {
                    page.statusFlow.first { it == Page.State.Ready }
                    val read = page.stream
                    val kept = read?.let {
                        withContext(io) { translator.stored(plan, page.index, it().use { s -> s.readBytes() }) }
                    }
                    if (kept == null) missing.incrementAndGet() else done(id, page.index, kept)
                }
            }
        }
        if (missing.get() == 0) {
            unasked.update { it - id }
            // Kept whole, though not asked for: its name only as stored
            if (pages.isNotEmpty()) translator.finished(plan, session, TranslationCaller(false) { true }, asked = false)
        }
    }

    // A few pages at a time, so each model is loaded once for them all
    private suspend fun work() {
        for (first in waiting) {
            val batch = mutableListOf(first)
            while (batch.size < BATCH) batch += waiting.tryReceive().getOrNull() ?: break
            for ((run, own) in batch.groupBy { it.run }) {
                val chapterId = own.first().chapterId
                val caller = TranslationCaller(canTranslate = true) { scope.isActive && plans.value[chapterId] == run }
                if (!caller.wanted()) continue
                try {
                    translator.translate(run, own.map { w -> w.index to w.read }, caller) { index, bytes ->
                        // A batch a reset stopped part way lands nothing after it
                        if (caller.wanted()) done(chapterId, index, bytes)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The chapter shows the failure with Retry, which stops its other pages; the next chapter goes on
                    logcat(LogPriority.ERROR, e) { "Page translation failed" }
                    if (caller.wanted()) {
                        plans.update { it + (chapterId to failed(e)) }
                        progress.update { it - chapterId }
                    }
                }
            }
        }
    }

    private fun failed(e: Exception) = MangaPageTranslator.Plan.Skip(
        TranslationStatus.Original(TranslationStatus.Reason.ENGINE_FAILED, (e as? TranslationFailure)?.code),
    )

    private fun done(chapterId: Long, index: Int, bytes: ByteArray) {
        if (bytes.isNotEmpty()) {
            images[PageId(chapterId, index)] = bytes
            arrived.tryEmit(PageId(chapterId, index))
        }
        val now = progress.updateAndGet { all ->
            val now = all[chapterId] ?: return@updateAndGet all
            all + (chapterId to now.copy(done = (now.done + 1).coerceAtMost(now.total)))
        }[chapterId]
        val run = plans.value[chapterId] as? MangaPageTranslator.Plan.Run
        if (run == null || now == null || now.done != now.total) return
        val session = sessions.remove(chapterId) ?: return
        val caller = TranslationCaller(canTranslate = true) { scope.isActive && plans.value[chapterId] == run }
        scope.launch { translator.finished(run, session, caller, asked.mayTranslate(chapterId, paid = true)) }
    }

    private companion object {
        const val BATCH = 4
        const val ARRIVALS = 64
        val MODELS_MISSING =
            MangaPageTranslator.Plan.Skip(TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING))
    }
}
