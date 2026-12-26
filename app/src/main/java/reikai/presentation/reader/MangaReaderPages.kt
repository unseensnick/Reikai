package reikai.presentation.reader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import logcat.LogPriority
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.translate.AskedChapters
import reikai.translate.ChapterKey
import reikai.translate.ChapterTranslationResult
import reikai.translate.Consent
import reikai.translate.KeptPage
import reikai.translate.ModelsState
import reikai.translate.PartResult
import reikai.translate.Replan
import reikai.translate.SourceHold
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationCaller
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationProgress
import reikai.translate.TranslationRun
import reikai.translate.TranslationStatus
import reikai.translate.TranslationSubject
import reikai.translate.chapterResultOf
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.engine.logTranslationFailure
import reikai.translate.fold
import reikai.translate.page.DeviceChapter
import reikai.translate.page.DevicePages
import reikai.translate.page.MangaPageTranslator
import reikai.translate.page.MangaPart
import reikai.translate.page.Neighbour
import reikai.translate.page.PageMarks
import reikai.translate.page.PageMode
import reikai.translate.page.PageNotes
import reikai.translate.page.planOrKept
import reikai.util.changedKeys
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.model.Manga
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext

/** A page by its chapter and its place in it. */
data class PageId(val chapterId: Long, val index: Int)

// Equal only to itself, so a page shown again reads as changed to [MangaReaderPages.arrived] whatever its image; null
// [source] is its original drawn again, kept as a new value so a collector that missed the translation still redraws it.
// [mark] tells one image from another, and [spots] is how many spots it leaves as drawn.
private class Shown(@Volatile var source: Source?, val mark: Pair<Int, Int>? = null, val spots: Int = 0)

// Where a shown page's image comes from: its [file], read as it is drawn, since three long strip chapters held here fill
// the heap; or the bytes [held] while no file is known to have them. [keptBy] is the plan whose run counted it kept, a
// new one each tap and replan: only while the chapter is still under it does its file going say anything of the chapter.
private class Source(
    val file: suspend () -> KeptPage,
    val keptBy: MangaPageTranslator.Plan? = null,
    @Volatile var held: ByteArray? = null,
)

// The last few images read, shared by the pages read at once, each with the two beside it
private class NearbyImages {
    private val reading = Mutex()
    private val held = LinkedHashMap<Int, ByteArray>()

    suspend fun of(index: Int, read: suspend () -> ByteArray): ByteArray = reading.withLock {
        held[index] ?: read().also {
            held[index] = it
            if (held.size > HELD) held -= held.keys.first()
        }
    }

    private companion object {
        // Three pages fed at once and the two beside them
        const val HELD = 5
    }
}

/**
 * The manga reader's page translation for one session: each chapter on hand is planned and run through
 * [TranslationRun], its pages fed in as they load, those already kept handed over at once and the rest translated a
 * few at a time. The page stays its original until its translation lands, then [arrived] tells the viewer to draw it
 * again with [image]. A change that reaches a chapter plans it again, and runs it again if its plan changed.
 */
class MangaReaderPages(
    private val scope: CoroutineScope,
    /** Where each chapter's run goes, so one whose pages were all fed records its finish though the reader closes. */
    private val appScope: CoroutineScope,
    private val translator: MangaPageTranslator,
    private val runs: TranslationRun,
    /** Each change that may alter how a chapter is planned ([reikai.translate.ChapterTranslationService.replans]). */
    replans: Flow<Replan>,
    /** Which chapters may be paid for: this reader's own taps, and those a tap queued ([AskedChapters]). */
    private val asked: AskedChapters,
    /** Whether a chapter is recorded translated whole, which no tap made for chapters to come is counted down for. */
    private val isSettled: suspend (TranslatedChapter) -> Boolean,
    /** A chapter's pages on the device, read again from a loader of the run's own. */
    private val devicePages: DevicePages,
    /** Whether the high quality renderer draws the pages, the only one that shows a translated page. */
    private val highQuality: () -> Boolean,
    /** Where a page's image is read; a test's own scheduler. */
    private val io: CoroutineContext = Dispatchers.IO,
) {

    private val plans = MutableStateFlow<Map<Long, MangaPageTranslator.Plan>>(emptyMap())

    // Chapters an engine that charges would read, shown with their kept pages only until Translate is tapped
    private val unasked = MutableStateFlow<Set<Long>>(emptySet())

    // Of the chapters nobody asked for, those whose kept pages are looked up: true until one is found missing. Begun
    // anew with each run, and read only while [unasked] holds the chapter
    private val checking = MutableStateFlow<Map<Long, Boolean>>(emptyMap())
    private val failures = MutableStateFlow<Map<Long, TranslationStatus>>(emptyMap())

    // Those of [unasked] found short of translated, which a tap made for chapters to come may count for ([reach]): the
    // chapter open, and the one after it where its pages are on the device
    private val waiting = ConcurrentHashMap<Long, TranslatedChapter>()

    @Volatile private var open: Long? = null

    @Volatile private var next: Long? = null

    // Each chapter's plan as watched, and of those served only their kept pages, the ones showing why: until a kept page
    // is drawn, and again once a page turns out not kept or cannot be read
    private val planneds = ConcurrentHashMap<Long, Planned>()
    private val short = MutableStateFlow<Map<Long, TranslationStatus>>(emptyMap())

    // Of each chapter served its kept pages, the pages found not kept or unreadable (-1 for one a run could not name), and
    // whether a kept page was drawn yet
    private val missing = ConcurrentHashMap<Long, MutableSet<Int>>()
    private val drawnAny: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    // The engines a finished run's pages were answered by, a backup's included, which the plan alone cannot name
    private val answeredBy = MutableStateFlow<Map<Long, String>>(emptyMap())
    private val images = MutableStateFlow(emptyMap<PageId, Shown>())

    // The spots of each page shown as its original because it holds nothing else, which has no image to count them on
    private val spotsAlone = MutableStateFlow(emptyMap<PageId, Int>())

    // The plan each chapter's run is out for, of the runs that read more than what is kept
    private val running = ConcurrentHashMap<Long, MangaPageTranslator.Plan>()
    private val watching = HashMap<Long, Job>()
    private val followed = HashMap<Long, Pair<ReaderChapter, Manga>>()

    /** A page whose translation is drawn now, or whose original is again. */
    val arrived: Flow<PageId> = images.changedKeys()

    init {
        // The page models moving on arrive here too, a failed download included, so none waits on one that is over
        scope.launch {
            replans.collect { change ->
                // A tap for chapters to come ends as soon as another engine is picked, though none is read meanwhile
                if (change is Replan.All || change is Replan.Readiness) withContext(io) { asked.restore() }
                replan(change)
            }
        }
        scope.launch(io) { asked.restore() }
        scope.launch { asked.queuedAsks.collect(::rerunIfShort) }
    }

    /**
     * The chapters on hand now: one not yet followed is planned under [mangaOf] it, its own member of a merged series,
     * as the background queue plans it, and its pages watched once loaded. The first is the one open, and [after] the one
     * read next.
     */
    fun follow(chapters: List<ReaderChapter>, after: ReaderChapter? = null, mangaOf: (ReaderChapter) -> Manga) {
        val ids = chapters.map { it.chapter.id }.toSet()
        open = chapters.firstOrNull()?.chapter?.id
        next = after?.chapter?.id
        // A chapter out of reach is let go: its run stops at its next paid call, and its translations are dropped
        watching.keys.filter { it !in ids }.forEach { forget(it, Pages.DROP) }
        for (chapter in chapters) {
            val id = chapter.chapter.id
            if (id in watching) continue
            val manga = mangaOf(chapter)
            followed[id] = chapter to manga
            watching[id] = scope.launch { watch(manga, chapter) }
        }
        listOfNotNull(open, next).forEach(::reach)
    }

    // [id], waiting for Translate, asked for where a tap made before on its series counts for it: once it is open, or the
    // next one with its pages on the device
    private fun reach(id: Long) {
        val chapter = waiting[id] ?: return
        val onDevice = followed[id]?.first?.pageLoader?.isLocal == true
        if (id != open && (id != next || !onDevice)) return
        scope.launch {
            val counted = withContext(io) { asked.reached(chapter) { isSettled(chapter) } }
            val (held, manga) = followed[id] ?: return@launch
            if (counted) rerun(id, held, manga, Pages.KEEP)
        }
    }

    /** Forgets every plan and translated page, for the series' switch to be read again by the next [follow]. */
    fun reset() = synchronized(images) {
        running.forEach { (id, plan) -> runOver(id, plan) }
        watching.values.forEach(Job::cancel)
        watching.clear()
        followed.clear()
        plans.value = emptyMap()
        unasked.value = emptySet()
        waiting.clear()
        failures.value = emptyMap()
        answeredBy.value = emptyMap()
        planneds.clear()
        missing.clear()
        drawnAny.clear()
        short.value = emptyMap()
        spotsAlone.value = emptyMap()
        images.update { all -> all.drawnAgain { true } }
    }

    /** What [page]'s translation is shown as, another value each time that changes; null while it shows its original. */
    fun shown(page: ReaderPage): Any? = images.value[idOf(page)]?.takeIf { it.source != null }

    /** [page]'s translated image, or null to draw its original. A split page's second half is its parent's. */
    suspend fun image(page: ReaderPage): ByteArray? {
        val id = idOf(page)
        val shown = images.value[id] ?: return null
        val source = shown.source ?: return null
        source.held?.let { return it }
        val file = source.file()
        file.fold({ it }, { null }, { null })?.takeUnless(PageMarks::isAsItWas)?.let { return it }
        // Another image, or another file of this one, took the page while its file was read
        return if (drawnAsOriginal(id, shown, source, file)) null else image(page)
    }

    // [page] draws its original from now on, its [file] having yielded nothing, so its translation arriving again, the
    // same image even, is drawn; false where what was drawn is no longer [shown] from [source]. One step under the lock a
    // tap, a replan and a page drawn take, so none of them lands between the page and what is said of its chapter
    private fun drawnAsOriginal(page: PageId, shown: Shown, source: Source, file: KeptPage): Boolean =
        synchronized(images) {
            if (images.value[page] !== shown || shown.source !== source) return false
            images.update { it + (page to Shown(null)) }
            val plan = plans.value[page.chapterId]
            file.fold(
                kept = {},
                none = {
                    if (plan != null && plan === source.keptBy) {
                        notKept(page.chapterId, page.index)
                        if (running[page.chapterId] !== plan) spent(page.chapterId)
                    }
                },
                // Says why, with Retry, never as a page that was not translated; whichever run drew it, one held from before
                // Translate again included, its file may still be there
                unknown = {
                    if (plan != null) {
                        failures.update { it + (page.chapterId to TranslationPlanning.FOLDER_UNREADABLE) }
                    }
                },
            )
            true
        }

    // A page kept for [chapterId] has no file now (Clear translations, another folder, deleted outside the app): not
    // translated, and offered as any such chapter is. The tap that paid for it is spent, or the next replan or visit would
    // pay for the page again; a run still out first finishes the pages that tap agreed to
    private fun spent(chapterId: Long) {
        asked.withdraw(chapterId)
        // Though the reader closes, or the chapter would be given a tap again as one counted before
        val _ = appScope.launch(io) { asked.endAhead(chapterId) }
        unasked.update { it + chapterId }
    }

    // [chapterId]'s run is over or let go; one replaced by a later plan has nothing left to say
    private fun runOver(chapterId: Long, plan: MangaPageTranslator.Plan) = synchronized(images) {
        if (running.remove(chapterId, plan) && anyGone(chapterId)) spent(chapterId)
    }

    // -1 names no page
    private fun anyGone(chapterId: Long) = missing[chapterId].orEmpty().any { it >= 0 }

    fun idOf(page: ReaderPage): PageId {
        val own = (page as? InsertPage)?.parent ?: page
        return PageId(own.chapter.chapter.id, own.index)
    }

    /**
     * What [chapterId] shows as: translated, with the spots its pages shown leave as drawn, or why it is not, and whether
     * some of its pages are drawn translated.
     */
    fun statusOf(chapterId: Long): Flow<TranslationStatus> = combine(
        reasonOf(chapterId),
        images.map { all ->
            all.filter { (page, shown) -> page.chapterId == chapterId && shown.source != null }.values
        },
        spotsAlone.map { all -> all.filterKeys { it.chapterId == chapterId }.values.sum() },
    ) { status, shown, alone ->
        when (status) {
            is TranslationStatus.Original -> status.copy(partly = shown.isNotEmpty())
            is TranslationStatus.Translated -> status.copy(spots = alone + shown.sumOf { it.spots })
            else -> status
        }
    }.distinctUntilChanged()

    private fun reasonOf(chapterId: Long): Flow<TranslationStatus> =
        combine(plans, waits(chapterId), failures, answeredBy, short) { all, waits, failed, engines, whyShort ->
            failed[chapterId]?.let { return@combine it }
            whyShort[chapterId]?.let { return@combine it }
            when (val plan = all[chapterId]) {
                is MangaPageTranslator.Plan.Run -> if (waits != null) {
                    TranslationStatus.Original(waits)
                } else if (plan.mode == PageMode.OVERLAID) {
                    // A scanlation cleaned of its leftover original text, its English kept
                    TranslationStatus.Polished(engines[chapterId] ?: plan.engine)
                } else {
                    TranslationStatus.Translated(engines[chapterId] ?: plan.engine, plan.shownFrom, plan.to)
                }
                is MangaPageTranslator.Plan.Skip -> plan.status
                null -> TranslationStatus.Off
            }
        }

    // Why [chapterId] waits for Translate, null where it does not
    private fun waits(chapterId: Long) = combine(unasked, checking) { waiting, checking ->
        when {
            chapterId !in waiting -> null
            checking[chapterId] == true -> TranslationStatus.Reason.CHECKING
            else -> TranslationStatus.Reason.NOT_ASKED
        }
    }

    private fun foundShort(chapterId: Long) = checking.update { it + (chapterId to false) }

    /** [chapterId]'s pages translated so far, of its pages, while its run translates them. */
    fun progress(chapterId: Long): Flow<TranslationProgress?> = combine(
        runs.progress(ChapterKey(StoredType.MANGA, chapterId)),
        unasked,
        failures,
    ) { run, waiting, failed ->
        run?.takeIf {
            chapterId !in waiting && chapterId !in failed
        }?.let { TranslationProgress(it.partsDone, it.parts) }
    }.distinctUntilChanged()

    /**
     * [chapterId] translated on a tap, though its engine charges: planned and read again by the next [follow], and
     * every other chapter left as it was.
     */
    fun ask(chapterId: Long) {
        asked.ask(chapterId)
        again(chapterId)
    }

    /** [chapterId], just asked for, planned and read again by the next [follow]. */
    fun again(chapterId: Long) = synchronized(images) {
        waiting -= chapterId
        unasked.update { it - chapterId }
        planneds -= chapterId
        missing -= chapterId
        drawnAny -= chapterId
        short.update { it - chapterId }
        failures.update { it - chapterId }
        answeredBy.update { it - chapterId }
        // Its end says nothing of the pages the run this tap starts finds
        running -= chapterId
        watching.remove(chapterId)?.cancel()
        plans.update { it - chapterId }
    }

    /**
     * The line's Retry on [chapterId]: asked anew ([ask]), but for a storage folder that could not be read, whose pages may
     * all be there: it is read again under the taps that stand, since that Retry agrees to pay for nothing.
     */
    fun retry(chapterId: Long) = synchronized(images) {
        val planned = (plans.value[chapterId] as? MangaPageTranslator.Plan.Skip)?.status
        val chapter = followed[chapterId]
        if (chapter != null && TranslationPlanning.isFolderUnreadable(failures.value[chapterId] ?: planned)) {
            rerun(chapterId, chapter.first, chapter.second, Pages.KEEP)
        } else {
            ask(chapterId)
        }
    }

    // Each of [pages] shown translated drawn as its original again, by a new value its collectors cannot miss
    private fun Map<PageId, Shown>.drawnAgain(pages: (PageId) -> Boolean) =
        mapValues { (page, shown) -> if (pages(page) && shown.source != null) Shown(null) else shown }

    // A chapter run again draws its originals at once, unless its pages stay as they are drawn while its run fills the
    // rest ([Pages.KEEP]); one let go out of reach drops its translations quietly, as the viewer draws them again only
    // when it decodes the page again
    private fun forget(id: Long, pages: Pages) = synchronized(images) {
        running[id]?.let { runOver(id, it) }
        watching.remove(id)?.cancel()
        followed -= id
        plans.update { it - id }
        unasked.update { it - id }
        waiting -= id
        failures.update { it - id }
        answeredBy.update { it - id }
        planneds -= id
        missing -= id
        drawnAny -= id
        short.update { it - id }
        if (pages != Pages.KEEP) spotsAlone.update { all -> all.filterKeys { it.chapterId != id } }
        images.update { all ->
            when (pages) {
                Pages.REDRAW -> all.drawnAgain { it.chapterId == id }
                Pages.DROP -> all.filterKeys { it.chapterId != id }
                Pages.KEEP -> all
            }
        }
    }

    private enum class Pages { REDRAW, DROP, KEEP }

    // A chapter whose pages a change left alone keeps them, its plan's stamp aside: only the reason a chapter served its
    // kept pages gives may move, in place; one ready again to read more runs with its drawn pages still shown; one whose
    // pages it changed draws its originals and runs again. Only the chapters the change reaches are planned, each under
    // its own member; Translate again and Delete translation reach the chapters they name ([Replan.Ended])
    private fun replan(change: Replan) {
        if (change is Replan.Finished) {
            if (change.chapter.type == StoredType.MANGA) rerunIfShort(change.chapter.chapterId)
            return
        }
        if (change is Replan.Ended) {
            change.chapters.filter { it.type == StoredType.MANGA }.forEach { key ->
                val (chapter, manga) = followed[key.chapterId] ?: return@forEach
                rerun(key.chapterId, chapter, manga, Pages.REDRAW)
            }
            return
        }
        for ((id, followedChapter) in followed.toList()) {
            val (chapter, manga) = followedChapter
            if (!change.reaches(EntryId.Manga(manga.id))) continue
            scope.launch {
                val planned = planOf(manga, chapter)
                val held = planneds[id]
                if (followed[id]?.first !== chapter || planned == held) return@launch
                // A model landing or a charge change decides no answer: a chapter whose run ended failed or short, not held back
                // by it, keeps its Retry, or its pages would be asked again under an earlier tap without a new one
                if (change is Replan.Readiness && held != null && endedShort(id, held)) return@launch
                when {
                    held == null || !planned.samePages(held) -> rerun(id, chapter, manga, Pages.REDRAW)
                    !planned.sameRun(held) || planned.draws != held.draws ||
                        (planned.keptOnly == null) != (held.keptOnly == null) -> rerun(id, chapter, manga, Pages.KEEP)
                    else -> {
                        planneds[id] = planned
                        shortUpdated(id)
                    }
                }
            }
        }
    }

    // Whether [id], planned as [held], ended failed or short with nothing a model or charge change moves holding it back
    private fun endedShort(id: Long, held: Planned) =
        id in failures.value && held.keptOnly == null && held.draws && id !in unasked.value

    // A chapter shown short of translated, waiting for Translate or failed, runs again: the queue finished it, so its
    // pages are kept, or a tap queued it, which it now counts as asked
    private fun rerunIfShort(id: Long) {
        val (chapter, manga) = followed[id] ?: return
        if (id in unasked.value || id in failures.value) rerun(id, chapter, manga)
    }

    private fun rerun(id: Long, chapter: ReaderChapter, manga: Manga, pages: Pages = Pages.REDRAW) {
        forget(id, pages)
        followed[id] = chapter to manga
        watching[id] = scope.launch { watch(manga, chapter) }
    }

    // A plan, and why it may only serve what is kept: no page models here, or no engine that can read more. Its pages
    // kept whole are drawn all the same, since drawing a finished page needs neither, and nothing is asked or paid for;
    // with the page models here ([draws]) a page a draw change outdated is drawn again from its record, for free
    private data class Planned(
        val plan: MangaPageTranslator.Plan,
        val keptOnly: TranslationStatus? = null,
        val draws: Boolean = true,
    ) {
        // Whether [other] keeps the same pages: one run's chapter, language and decision. Anything else a run acts on (names,
        // checks, the engines, who pays) asks for a run again, its pages kept on screen
        fun samePages(other: Planned): Boolean {
            val run = plan as? MangaPageTranslator.Plan.Run
            val held = other.plan as? MangaPageTranslator.Plan.Run
            if (run == null || held == null) return sameRun(other)
            return run.chapter == held.chapter && run.to == held.to && run.decision == held.decision
        }

        // Whether [other] plans the same run, the stamp each plan takes aside, which no two plans share
        fun sameRun(other: Planned) = settled(plan) == settled(other.plan)

        private fun settled(plan: MangaPageTranslator.Plan) =
            (plan as? MangaPageTranslator.Plan.Run)?.let { it.copy(text = it.text.stamped(0)) } ?: plan
    }

    private suspend fun planOf(manga: Manga, chapter: ReaderChapter): Planned {
        val (planned, unready) = translator.planOrKept(manga, chapter.chapter)
        val run = planned as? MangaPageTranslator.Plan.Run ?: return Planned(planned)
        // The classic renderer would never show what a run paid for; a chapter the queue was given still translates
        if (!highQuality()) {
            return Planned(
                MangaPageTranslator.Plan.Skip(TranslationStatus.Original(TranslationStatus.Reason.CLASSIC_RENDERER)),
            )
        }
        // The readiness check reads each model file's length, so it stays off the main thread the reader plans on
        val ready = withContext(io) { translator.modelsReady() }
        if (unready != null) return Planned(run, unready, draws = ready)
        if (ready) return Planned(run)
        val reason = when (translator.modelsState.first()) {
            ModelsState.MISSING -> TranslationStatus.Reason.MODELS_MISSING
            ModelsState.FAILED -> TranslationStatus.Reason.MODELS_FAILED
            ModelsState.DOWNLOADING, ModelsState.READY -> TranslationStatus.Reason.DOWNLOADING
        }
        return Planned(run, TranslationStatus.Original(reason), draws = false)
    }

    private suspend fun watch(manga: Manga, chapter: ReaderChapter) {
        val id = chapter.chapter.id
        // Before the plan, so a translation deleted while it is made or its pages load ends what this run may pay
        val plannedAt = asked.now()
        val planned = planOf(manga, chapter)
        val plan = planned.plan
        plans.update { it + (id to plan) }
        planneds[id] = planned
        missing -= id
        drawnAny -= id
        val servesKept = planned.keptOnly
        // Shown until a kept page is drawn, so a reader with nothing kept sees why at once
        shortUpdated(id)
        if (plan !is MangaPageTranslator.Plan.Run) return
        val pages = (chapter.stateFlow.first { it is ReaderChapter.State.Loaded } as ReaderChapter.State.Loaded).pages
        if (pages.isEmpty()) return
        // Pages an engine since changed drew count as kept; while the folder cannot name them none is read anew
        val notes = PageNotes.of(plan, runs)
        if (notes == null) {
            if (plans.value[id] === plan) failures.update { it + (id to TranslationPlanning.FOLDER_UNREADABLE) }
            return
        }
        // The reader recycles its own loader as it likes, which unmaps an archive, so a chapter it read from the device
        // is read only through a loader of the run's own, and one it read online only from its page files in the
        // chapter cache, which a recycle leaves alone; one it already let go is left
        val readerLoader = chapter.pageLoader ?: return
        val onDevice = DeviceChapter { devicePages.open(chapter.chapter, manga) }.takeIf { readerLoader.isLocal }
        // Unasked under a charging engine, only its kept pages are drawn; online pages load only as the reader nears
        // them, so it waits for Translate unless every page turns out kept
        val consent = if (servesKept != null) Consent.KeptOnly else asked.consent(id, plan.payees, plannedAt)
        val mayPay = consent != Consent.KeptOnly
        // Each page fed, by its place, whose kept file its translation is drawn from
        val fed = ConcurrentHashMap<Int, MangaPart>()
        fun show(index: Int, bytes: ByteArray, keptBy: MangaPageTranslator.Plan? = null, held: ByteArray? = null) {
            val part = fed[index] ?: return
            show(id, index, bytes, Source({ shownFile(plan, part) }, keptBy, held))
        }

        // A page the run counts as not kept may be in no file: its bytes are held unless one has them
        fun showUnkept(index: Int, bytes: ByteArray) {
            show(index, bytes, held = bytes)
            val source = images.value[PageId(id, index)]?.source ?: return
            scope.launch {
                source.file().fold({ if (it.contentEquals(bytes)) source.held = null }, {}, {})
            }
        }
        fun drawn(index: Int, bytes: ByteArray) = show(index, bytes, keptBy = plan)
        val looksUp = !mayPay && servesKept == null
        if (looksUp) {
            // Before it is said to wait. On the device every page is looked up now, online one only as it is turned to
            checking.update { if (onDevice != null) it + (id to true) else it - id }
            unasked.update { it + id }
            // Read online its pages come only as they are turned to, so it is found short as it is opened
            if (onDevice == null) found(plan.chapter)
        }
        val current = { scope.isActive && plans.value[id] === plan }
        val caller = TranslationCaller(consent, wanted = current)
        val parts = Channel<MangaPart>(Channel.UNLIMITED)
        val source = SourceHold { onDevice?.recycle() }
        val release = source.take()
        // Served its kept pages with the page models away, it runs nothing: each is drawn from its kept file. With them here
        // it runs asking nothing, so a page a draw change outdated is drawn again from its record, for free
        val run = if (servesKept != null && !planned.draws) {
            null
        } else {
            val subject = translator.subject(
                plan,
                parts.consumeAsFlow(),
                pages.size,
                source,
                // A run a reset or a replan stopped part way lands nothing after it; one a key typed stopped still draws
                shown = { index, bytes -> if (current()) drawn(index, bytes) },
                // Held before Translate again, lettered from a first reading alone, or not stored: counted as no page kept
                shownBefore = { index, bytes -> if (current()) showUnkept(index, bytes) },
                failed = { code -> if (current()) failedPage(id, code, !mayPay) },
            ).let { if (looksUp) it.tellingShort { if (current()) foundShort(id) } else it }
            if (servesKept == null) running[id] = plan
            appScope.async { runs.run(subject, caller) }.also {
                it.invokeOnCompletion {
                    release()
                    runOver(id, plan)
                }
            }
        }

        // A page not kept shows why the chapter is short; a folder that cannot tell fails it, as a run would
        suspend fun serveKept(part: MangaPart) {
            val kept = translator.keptPage(plan, part)
            // The page it held before Translate again, or one of a first reading alone, is shown until it is drawn anew,
            // still counted as not kept
            if (kept == KeptPage.None &&
                current()
            ) {
                translator.previousPage(plan, part).fold({ show(part.index, it) }, {}, {})
            }
            kept.fold(
                kept = { if (current()) drawn(part.index, it) },
                none = { if (current()) notKept(id, part.index) },
                unknown = { if (current()) failures.update { it + (id to TranslationPlanning.FOLDER_UNREADABLE) } },
            )
        }
        fun reading(page: ReaderPage): (suspend () -> ByteArray)? {
            // On the device a page is read by its index, whether the viewer loaded it or not
            if (onDevice != null) {
                return suspend {
                    withContext(io) {
                        onDevice.bytes(page.index, pages.size)
                            ?: throw FileNotFoundException("The chapter's pages are no longer on the device")
                    }
                }
            }
            val stream = page.stream ?: return null
            return suspend { withContext(io) { stream().use { it.readBytes() } } }
        }

        // An archive is walked from its start for each page read, and a strip's page is read for the two beside it too
        val nearby = NearbyImages()
        suspend fun imageOf(page: ReaderPage, read: suspend () -> ByteArray) =
            if (onDevice != null) nearby.of(page.index, read) else read()

        // A few pages' bytes held at once, however many the chapter has ready, so a long one never fills the heap
        val feeding = Semaphore(FEED_AT_ONCE)

        // A strip's page read online waits, its feed slot given back, for the slice beside it to load, through a failure
        // and its retry too: a seam both its pages name alike needs both, never one page with it and one without. On the
        // device every slice is there, so a slice the viewer never loads holds no page back
        suspend fun neighbour(of: ReaderPage, below: Boolean): Neighbour? {
            val other = pages.getOrNull(pages.indexOf(of) + if (below) 1 else -1) ?: return null
            if (onDevice == null && other.statusFlow.value != Page.State.Ready) {
                feeding.release()
                try {
                    other.statusFlow.first { it == Page.State.Ready }
                } finally {
                    withContext(NonCancellable) { feeding.acquire() }
                }
            }
            val read = reading(other) ?: throw FileNotFoundException("A page beside one to translate has no file")
            return Neighbour(imageOf(other, read), read)
        }
        suspend fun feed(page: ReaderPage) {
            val read = reading(page) ?: return
            // A page that cannot be read is left out, so the chapter is not counted whole
            val image = try {
                imageOf(page, read)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.WARN, e) { "A page to translate could not be read" }
                if (servesKept != null && current()) notKept(id, page.index)
                return
            }
            // Nor is one whose neighbour cannot be read, rather than kept with half of a bubble their seam cuts
            val part = try {
                notes.on(translator.part(plan, page.index, image, read) { below -> neighbour(page, below) })
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.WARN, e) { "A page beside one to translate could not be read" }
                if (servesKept != null && current()) notKept(id, page.index)
                return
            }
            fed[part.index] = part
            when {
                run == null -> serveKept(part)
                servesKept == null -> {
                    // Which leaves a chapter already found short as it was
                    if (looksUp && current()) checking.update { mapOf(id to true) + it }
                    parts.send(part)
                }
                else -> {
                    // Run asking nothing, a page with no kept file says so now, and is drawn from its record if it has one
                    if (translator.keptPage(plan, part) == KeptPage.None && current()) notKept(id, part.index)
                    parts.send(part)
                }
            }
        }
        try {
            coroutineScope {
                for (page in pages) {
                    launch {
                        page.statusFlow.first { it == Page.State.Ready }
                        feeding.withPermit { feed(page) }
                    }
                }
            }
        } finally {
            parts.close()
            if (run == null) release()
        }
        if (run == null) return
        val ended = try {
            run.await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logTranslationFailure(e) { "Page translation failed" }
            if (current()) failedPage(id, (e as? TranslationFailure)?.code, !mayPay)
            return
        }
        // Refused because no tap agrees to its engine any more, or a page dropped as its translation was deleted, with no
        // replan on its way: it waits for Translate like any chapter nobody asked for
        val refused = ended.parts.values.any { it is PartResult.Partial && it.reason in WAITS_FOR_TRANSLATE }
        if (mayPay && current() && refused) unasked.update { it + id }
        val result = chapterResultOf(ended.parts.values, pages.size, charges = plan.payees != null)
        // A page that could not be read is in no part, so only the run's end tells of it
        if (looksUp && result !is ChapterTranslationResult.Translated && current()) foundShort(id)
        // Served its kept pages, a run asked nothing: a page short leaves it saying why, never failed
        if (servesKept != null) {
            if (result !is ChapterTranslationResult.Translated && current()) notKept(id, -1)
            return
        }
        if (result is ChapterTranslationResult.Translated) {
            // A page gone since the run kept it still waits for Translate
            synchronized(images) { if (!anyGone(id)) unasked.update { it - id } }
            if (current()) answeredBy.update { it + (id to result.engine) }
        }
        // Ends as the queue would end it: a page left partly blank or failed shows Retry, a failure seen live stands
        val status = TranslationPlanning.statusOf(result, plan.shownFrom, plan.to, plan.mode == PageMode.OVERLAID)
        val unread = TranslationPlanning.isFolderUnreadable(status)
        if (!mayPay && !unread && result !is ChapterTranslationResult.Translated && current()) found(plan.chapter)
        // Asked of no engine, a page that failed leaves the chapter waiting for Translate
        val failedUnasked = !mayPay && !unread && status is TranslationStatus.Original &&
            status.reason == TranslationStatus.Reason.ENGINE_FAILED
        if (status is TranslationStatus.Original && status.reason in SHOWN_FAILED && !failedUnasked && current()) {
            // Retry pays for a page cut off again, so a later page's fault does not stand in its place
            val paidCutOff = plan.payees != null && status.error == ErrorCode.CUT_OFF
            failures.update {
                when {
                    id !in it -> it + (id to status)
                    paidCutOff -> it + (id to failure(ErrorCode.CUT_OFF))
                    else -> it
                }
            }
        }
    }

    // This subject, telling [short] of each part its run leaves without its translation
    private fun <R> TranslationSubject<MangaPart, R>.tellingShort(short: () -> Unit) =
        object : TranslationSubject<MangaPart, R> by this {
            override fun ended(part: MangaPart, result: PartResult) {
                if (result !is PartResult.Whole) short()
            }
        }

    // Short of translated and waiting for Translate
    private fun found(chapter: TranslatedChapter) {
        waiting[chapter.chapterId] = chapter
        reach(chapter.chapterId)
    }

    private fun failure(code: ErrorCode?) =
        TranslationStatus.Original(TranslationStatus.Reason.ENGINE_FAILED, code)

    // [part]'s file as its chapter keeps it now, else the one held before Translate again, as a run shows them
    private suspend fun shownFile(plan: MangaPageTranslator.Plan.Run, part: MangaPart): KeptPage =
        translator.keptPage(plan, part).let { if (it == KeptPage.None) translator.previousPage(plan, part) else it }

    private fun show(chapterId: Long, index: Int, bytes: ByteArray, source: Source) {
        // Hashed before the lock, which the main thread takes too
        val mark = bytes.size to bytes.contentHashCode()
        synchronized(images) {
            show(
                PageId(chapterId, index),
                mark.takeUnless {
                    PageMarks.isAsItWas(bytes)
                },
                source,
                PageMarks.spotsOn(bytes),
            )
            if (source.keptBy != null) drawn(chapterId, index)
        }
    }

    // [mark] null for a page left as it was
    private fun show(page: PageId, mark: Pair<Int, Int>?, source: Source, spots: Int) {
        // A page left as it was is its original: one drawn translated before, an old page held before Translate again, is
        // drawn as its original again
        spotsAlone.update { if (mark == null && spots > 0) it + (page to spots) else it - page }
        if (mark == null) {
            if (images.value[page]?.source != null) images.update { it + (page to Shown(null)) }
            return
        }
        val shown = images.value[page]
        // The same image drawn again would draw the page again for nothing, as a run after the models land re-shows a
        // page; only where it is read from may have changed
        if (shown?.mark == mark) shown.source = source else images.update { it + (page to Shown(source, mark, spots)) }
    }

    // A kept page drawn, which a chapter served its kept pages counts: it says why only while a page is not kept
    private fun drawn(chapterId: Long, index: Int) {
        drawnAny += chapterId
        missing[chapterId]?.remove(index)
        shortUpdated(chapterId)
    }

    private fun notKept(chapterId: Long, index: Int) {
        foundShort(chapterId)
        missing.getOrPut(chapterId) { ConcurrentHashMap.newKeySet() } += index
        shortUpdated(chapterId)
    }

    // A page of a run asking nothing that failed, as a free redraw can: a folder that cannot tell fails the chapter, else a page
    // not kept, the why the chapter gives standing, since no engine was asked; a run that may ask fails as ever
    private fun failedPage(chapterId: Long, code: ErrorCode?, keptOnly: Boolean) = when {
        !keptOnly -> failures.update { it + (chapterId to failure(code)) }
        code == ErrorCode.STORAGE_FAILED -> failures.update {
            it + (chapterId to TranslationPlanning.FOLDER_UNREADABLE)
        }
        else -> notKept(chapterId, -1)
    }

    // A chapter served its kept pages says the current why, read as it is written, until a kept page is drawn and while
    // a page is not kept
    private fun shortUpdated(chapterId: Long) {
        val why = planneds[chapterId]?.keptOnly
        val shows = why != null && (chapterId !in drawnAny || missing[chapterId].orEmpty().isNotEmpty())
        short.update { if (shows && why != null) it + (chapterId to why) else it - chapterId }
    }

    private companion object {
        val WAITS_FOR_TRANSLATE =
            setOf(ChapterTranslationResult.Reason.NOT_ASKED, ChapterTranslationResult.Reason.SETTINGS_CHANGED)

        // Pages read and hashed at once, each its whole image in memory: enough to keep a run fed
        const val FEED_AT_ONCE = 3

        // The run's ends the queue fails; stopped and not asked are shown through [unasked], a settings change replans
        val SHOWN_FAILED = setOf(TranslationStatus.Reason.ENGINE_FAILED, TranslationStatus.Reason.INCOMPLETE)
    }
}
