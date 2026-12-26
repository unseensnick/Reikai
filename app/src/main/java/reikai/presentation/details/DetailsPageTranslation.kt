package reikai.presentation.details

import androidx.compose.runtime.Immutable
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import reikai.domain.library.LabelledTag
import reikai.domain.library.tagKey
import reikai.domain.reader.ChapterTitleFormat
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.reader.chapterRowFormat
import reikai.translate.Billing
import reikai.translate.ChapterListNames
import reikai.translate.ChapterListNames.End
import reikai.translate.ChapterTranslationService.Companion.AUTO
import reikai.translate.ChapterTranslationService.Companion.sameLanguage
import reikai.translate.Consent
import reikai.translate.DetailsTexts
import reikai.translate.PageTexts
import reikai.translate.Tap
import reikai.translate.TranslatedChapter
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationStatus
import reikai.translate.TranslationStatus.Reason
import reikai.translate.TranslationStorage
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.TranslationResult.ErrorCode

/** The one line a details page says its translation on, each state with the one thing to do about it. */
@Immutable
sealed interface DetailsTranslationLine {
    /** Nothing is translated: Translate. [from] is the language the page is in, null where it cannot be told. */
    data class Untranslated(val from: String?) : DetailsTranslationLine

    /** What is kept shows, and more can be asked for: Translate. */
    data object Partly : DetailsTranslationLine

    /** Tapped on an engine that charges before the list came, so the ask cannot say how many names yet: Cancel. */
    data object Waiting : DetailsTranslationLine

    /** On its way, [done] of [total] chapter names, no names asked for where that is 0: Stop. */
    data class Translating(val done: Int, val total: Int) : DetailsTranslationLine

    /** Whole, by the [engines] that are known: Show original. */
    data class Translated(val engines: Set<String>) : DetailsTranslationLine

    /** Shown as it was, by Show original: Show translation. */
    data object Original : DetailsTranslationLine

    /** The last tap came to this: Retry, but while a language model is on its way. */
    data class Failed(val status: TranslationStatus.Original) : DetailsTranslationLine
}

/** What a yes to translating a page on an engine that charges covers: its own [texts], and [names] chapter names. */
@Immutable
data class DetailsAsk(
    val billing: Billing,
    val texts: List<String>,
    val names: Int,
    val textRequests: Int,
    val nameRequests: Int,
)

/** A details page's translation as it shows: its texts by the text they translate, and its rows' names by row. */
@Immutable
data class DetailsPageShown(
    val line: DetailsTranslationLine? = null,
    val texts: Map<String, String> = emptyMap(),
    val names: Map<Long, String> = emptyMap(),
    /** Show original was tapped, which the finished chapters' names follow too. */
    val isOriginal: Boolean = false,
    /** Whether the overflow menu offers Show original, as the line's one button is another. */
    val offersOriginal: Boolean = false,
    val ask: DetailsAsk? = null,
)

/** Where a page's translation stands, all its [line] is decided by. */
internal data class DetailsLineFacts(
    val hasKept: Boolean = false,
    val hasMissing: Boolean = false,
    val isUnread: Boolean = false,
    val from: String? = null,
    val engines: Set<String> = emptySet(),
    val running: DetailsTranslationLine.Translating? = null,
    val isWaiting: Boolean = false,
    val isOriginal: Boolean = false,
    val failure: TranslationStatus.Original? = null,
) {
    /** Null where nothing is there to translate or to show, translation being off among it. */
    val line: DetailsTranslationLine?
        get() = when {
            running != null -> running
            isWaiting -> DetailsTranslationLine.Waiting
            isOriginal && hasKept -> DetailsTranslationLine.Original
            failure != null -> DetailsTranslationLine.Failed(failure)
            hasMissing && hasKept -> DetailsTranslationLine.Partly
            hasMissing -> DetailsTranslationLine.Untranslated(from)
            isUnread -> DetailsTranslationLine.Failed(UNREAD)
            hasKept -> DetailsTranslationLine.Translated(engines)
            else -> null
        }

    private companion object {
        val UNREAD = TranslationStatus.Original(Reason.ENGINE_FAILED, ErrorCode.STORAGE_FAILED)
    }
}

/** What a loaded page has to translate: its own [texts], its rows as shown, and whether more of them are coming. */
internal data class DetailsPage(val texts: PageTexts?, val rows: List<Long>, val isLoading: Boolean)

/** Makes each details page its [DetailsPageTranslation], for either type. */
@Inject
class DetailsPageTranslations(
    internal val texts: DetailsTexts,
    internal val names: ChapterListNames,
    internal val planning: TranslationPlanning,
    internal val storage: TranslationStorage,
    internal val engines: EngineSelection,
    internal val preferences: TranslationPreferences,
) {
    fun of(scope: CoroutineScope, chapters: Flow<List<Pair<Long, TranslatedChapter>>>) =
        DetailsPageTranslation(this, scope, chapters)
}

/**
 * One open details page's translation, manga and novels alike: what is kept of its texts and chapter names shows by
 * itself, whatever engine is picked now, and more is asked for by a tap, or by itself on an engine that costs nothing
 * with the setting on. It lives as long as the page's own model, so a rotation asks nothing again, and its run ends
 * with the page: what is on its way then is kept ([ChapterListNames.start], [DetailsTexts.ask]).
 */
class DetailsPageTranslation internal constructor(
    private val from: DetailsPageTranslations,
    private val scope: CoroutineScope,
    private val chapters: Flow<List<Pair<Long, TranslatedChapter>>>,
) {
    /** What an ask, a run or a failure is about: once the page shows another, the ask and the failure go. */
    private data class Subject(val series: TranslatedSeries?, val to: String, val engine: Pair<Long, String>?)

    /** One look at a page, with what a tap would cost as it was taken. */
    private data class Looked(
        val page: DetailsPage,
        val of: Subject,
        val rows: List<Pair<Long, TranslatedChapter>>,
        val texts: DetailsTexts.Look,
        val names: ChapterListNames.Look,
        val billing: Billing?,
    ) {
        val to get() = of.to
        val hasMissing get() = texts.missing.isNotEmpty() || names.missing > 0

        // A list the reader reads as it is misses nothing by its names not being readable
        val isUnread get() = texts.isUnread || (names.unread.isNotEmpty() && texts.from?.let(::isForeign) != false)

        fun isForeign(from: String) = !sameLanguage(from, to)
    }

    /** One tap's run; stopped, it sends nothing more, and a request already out is still kept. */
    private class Run {
        @Volatile var isWanted = true
            private set

        @Volatile private var names: ChapterListNames.Run? = null

        fun follow(run: ChapterListNames.Run) {
            names = run
            if (!isWanted) run.stop()
        }

        fun stop() {
            isWanted = false
            names?.stop()
        }
    }

    private data class Running(
        val run: Run,
        val of: Subject,
        val line: DetailsTranslationLine.Translating,
        val texts: Map<String, String> = emptyMap(),
        val names: Map<Long, String> = emptyMap(),
    )

    private sealed interface Asking {
        /** Until the chapter list is here. */
        data object Waiting : Asking

        data class Open(val ask: DetailsAsk, val of: Looked) : Asking
    }

    private val page = MutableStateFlow<DetailsPage?>(null)
    private val looked = MutableStateFlow<Looked?>(null)
    private val running = MutableStateFlow<Running?>(null)
    private val asking = MutableStateFlow<Asking?>(null)
    private val isOriginal = MutableStateFlow(false)
    private val failure = MutableStateFlow<TranslationStatus.Original?>(null)

    // What was asked for by itself, or found with nothing to ask, so a deleted translation is not made again unasked,
    // nor what an engine refuses asked in a loop
    private val seen = mutableSetOf<Pair<String, Any>>()

    // Stop was tapped, so nothing is asked for by itself for the rest of the visit
    @Volatile private var isStopped = false

    /** Followed while the page shows; nothing is looked at, or asked for by itself, while it does not. */
    val state: Flow<DetailsPageShown> = channelFlow {
        // A language model that landed while the page was hidden told nobody
        retryDownloaded()
        launch { from.engines.modelsChanged.collect { retryDownloaded() } }
        launch { follow() }
        combine(looked, running, asking, isOriginal, failure) { look, run, ask, original, failed ->
            shown(look, run, ask, original, failed)
        }.distinctUntilChanged().collect { send(it) }
    }

    /** The page as it is now, told by the mapping that draws it. */
    internal fun show(now: DetailsPage) {
        page.value = now
    }

    private suspend fun follow() = combine(
        page.filterNotNull(),
        chapters.distinctUntilChanged(),
        from.planning.setup,
        from.storage.finishedChanges.onStart { emit(Unit) },
    ) { page, chapters, _, _ -> page to chapters }
        .mapLatest { (page, chapters) -> look(page, chapters) }
        .collect {
            onLooked(it)
        }

    private suspend fun look(page: DetailsPage, chapters: List<Pair<Long, TranslatedChapter>>): Looked {
        val byRow = chapters.toMap()
        // Only the rows the list shows, in its order, as those are what the ask counts
        val rows = page.rows.mapNotNull { row -> byRow[row]?.let { row to it } }
        val to = from.planning.target()
        val global = from.planning.global()
        return Looked(
            page = page,
            of = Subject(page.texts?.series, to, global.engine?.let { it.engine.id to it.key }),
            rows = rows,
            texts = page.texts?.let { from.texts.look(it, to) } ?: DetailsTexts.Look(),
            names = from.names.look(rows.map { it.second }, to),
            billing = global.billed(setOf(EngineRole.TEXT)),
        )
    }

    private fun shown(
        look: Looked?,
        run: Running?,
        ask: Asking?,
        original: Boolean,
        failed: TranslationStatus.Original?,
    ): DetailsPageShown {
        if (look == null) return DetailsPageShown()
        val texts = look.texts.translations + run?.texts.orEmpty()
        val names = byRow(look, look.names) + run?.names.orEmpty()
        val hasKept = texts.isNotEmpty() || names.isNotEmpty()
        val line = DetailsLineFacts(
            hasKept = hasKept,
            hasMissing = look.hasMissing,
            isUnread = look.isUnread,
            from = look.texts.from?.takeIf { it != AUTO && look.isForeign(it) },
            engines = look.texts.engines + look.names.engines,
            running = run?.line,
            isWaiting = ask == Asking.Waiting,
            isOriginal = original,
            failure = failed,
        ).line
        return DetailsPageShown(
            line = line,
            texts = if (original) emptyMap() else texts,
            names = if (original) emptyMap() else names,
            isOriginal = original && hasKept,
            offersOriginal = !original && hasKept && line !is DetailsTranslationLine.Translated,
            ask = (ask as? Asking.Open)?.ask,
        )
    }

    private fun byRow(look: Looked, names: ChapterListNames.Look): Map<Long, String> =
        look.rows.mapNotNull { (row, chapter) -> names.names[chapter.chapterId]?.let { row to it } }.toMap()

    @Synchronized
    private fun onLooked(now: Looked) {
        if (looked.value?.of != now.of) {
            failure.value = null
            asking.value = null
        }
        looked.value = now
        if (asking.value == Asking.Waiting && !now.page.isLoading) ask(now)
        translateByItself(now)
    }

    // Never on an engine that charges, nor over a page the user put back in the original, and only what is new
    private fun translateByItself(now: Looked) {
        if (now.billing != null || isOriginal.value || isStopped || running.value != null) return
        if (!from.preferences.translateDetailsPages().get()) return
        val cannot = now.isUnread || now.texts.unready != null || now.names.unready.isNotEmpty()
        if (cannot && !now.hasMissing) return
        val texts = now.page.texts?.all.orEmpty().filter { seen.add(now.to to it) }
        val rows = now.rows.filter { (_, chapter) -> seen.add(now.to to (chapter.key to chapter.chapterName)) }
        start(
            now.copy(rows = rows),
            now.texts.missing.filter { it in texts },
            minOf(now.names.missing, rows.size),
            Consent.FREE,
        )
    }

    /** The line's Translate and Retry: at once on an engine that costs nothing, else through the ask. */
    @Synchronized
    fun translate() {
        val now = looked.value ?: return
        if (running.value != null) return
        if (failure.value?.reason == Reason.LANGUAGE_MODEL_FAILED) from.engines.retryModels()
        failure.value = null
        isOriginal.value = false
        when {
            now.billing != null && now.page.isLoading -> asking.value = Asking.Waiting
            !now.hasMissing -> scope.launch { lookAgain() }
            else -> ask(now)
        }
    }

    // Nor is an engine that costs nothing asked about, nor names that take no request
    private fun ask(now: Looked) {
        val (texts, names) = now.texts to now.names
        val ask = now.billing?.takeIf { texts.missing.isNotEmpty() || names.requests > 0 }
            ?.let { DetailsAsk(it, texts.missing, names.missing, texts.requests, names.requests) }
        asking.value = ask?.takeIf { now.hasMissing }?.let { Asking.Open(it, now) }
        if (ask == null) {
            start(now, texts.missing, names.missing, if (now.billing == null) Consent.FREE else Consent.KeptOnly)
        }
    }

    /** Cancel, while the list is waited for or the ask is open. */
    fun cancelAsk() {
        asking.value = null
    }

    /** A yes to the ask, one tap for the page's own [texts] and its chapter [names] together. */
    @Synchronized
    fun agree(texts: Boolean, names: Boolean) {
        val (ask, now) = asking.value as? Asking.Open ?: return
        asking.value = null
        start(
            now,
            if (texts) ask.texts else emptyList(),
            if (names) ask.names else 0,
            Consent.Agreed(Tap()) { ask.billing.payees },
        )
    }

    /** The line's Stop: nothing more is sent, and what is on its way is still kept as it lands. */
    fun stop() {
        isStopped = true
        val run = running.value?.run ?: return
        run.stop()
        val _ = scope.launch {
            // Before the run's own answers go from the page
            lookAgain()
            running.update { it?.takeIf { now -> now.run !== run } }
        }
    }

    fun showOriginal(original: Boolean) {
        isOriginal.value = original
    }

    // The page's own texts first, then the names in the order the list shows them
    private fun start(now: Looked, texts: List<String>, limit: Int, consent: Consent) {
        if (texts.isEmpty() && limit == 0) return
        val run = Run()
        running.value = Running(run, now.of, DetailsTranslationLine.Translating(0, limit))
        val _ = scope.launch(Dispatchers.Default) {
            try {
                val failed = translate(run, now, texts, limit, consent)
                lookAgain()
                ended(run, failed)
            } finally {
                run.stop()
            }
        }
    }

    private suspend fun translate(
        run: Run,
        now: Looked,
        texts: List<String>,
        limit: Int,
        consent: Consent,
    ): TranslationStatus.Original? {
        var failed: TranslationStatus.Original? = null
        val own = now.page.texts
        if (own != null && texts.isNotEmpty()) {
            val (look, end) = from.texts.ask(own, texts, consent, now.to) { run.isWanted }
            update(run) { it.copy(texts = look.translations) }
            failed = failureOf(end, look.unready)
            // An answer of no use says nothing of the names; anything else would stop them too
            val goesOn = failed == null || failed.error?.isReply == true
            if (!goesOn || end == End.Stopped || end == End.NotAgreed) return failed
        }
        if (limit == 0 || !run.isWanted) return failed
        val names = from.names.start(now.rows.map { it.second }, consent, limit, now.to)
        run.follow(names)
        val ended = names.progress.first { progress ->
            update(run) {
                it.copy(
                    line = it.line.copy(
                        done = progress.done,
                        total = if (progress.total >
                            0
                        ) {
                            progress.total
                        } else {
                            limit
                        },
                    ),
                    names = byRow(now, progress.look),
                )
            }
            progress.end != null
        }
        return failureOf(ended.end, ended.look.unready.values.firstOrNull()) ?: failed
    }

    private fun update(run: Run, change: (Running) -> Running) =
        running.update { if (it?.run === run) change(it) else it }

    private fun failureOf(end: End?, unready: TranslationStatus?): TranslationStatus.Original? = when (end) {
        is End.Failed -> TranslationStatus.Original(Reason.ENGINE_FAILED, end.code)
        End.NoneAnswered -> TranslationStatus.Original(Reason.ENGINE_FAILED, ErrorCode.BAD_ANSWER)
        else -> unready as? TranslationStatus.Original
    }

    // One stopped, or followed by another tap's, says nothing more on the line
    @Synchronized
    private fun ended(run: Run, failed: TranslationStatus.Original?) {
        val now = looked.value ?: return
        running.value?.takeIf { it.run === run }?.let {
            failure.value = failed.takeIf { _ -> it.of == now.of }
            running.value = null
        }
        translateByItself(now)
    }

    // Over what is kept now, unless the page moved on meanwhile, which looks for itself
    private suspend fun lookAgain() {
        val before = looked.value ?: return
        val after = look(before.page, before.rows)
        val _ = looked.compareAndSet(before, after)
    }

    // Goes on with the tap that waited for the model, but not over the original nor to an ask no one tapped for
    @Synchronized
    private fun retryDownloaded() {
        if (failure.value?.reason != Reason.DOWNLOADING) return
        failure.value = null
        if (looked.value?.billing == null && !isOriginal.value) translate()
    }
}

/**
 * What a page has of its own to translate: nothing the user wrote or labelled, which is theirs, so a [title] or
 * [description] not its [source]'s is left out, and so are [tags] of theirs ([hasOwnTags]) and each tag an alias names.
 */
internal fun pageTexts(
    series: TranslatedSeries,
    title: SourcedText,
    description: SourcedText,
    tags: List<LabelledTag>?,
    hasOwnTags: Boolean,
) = PageTexts(
    series,
    title.unedited,
    description.unedited,
    tags.orEmpty().takeUnless { hasOwnTags }.orEmpty()
        .filter { tagKey(it.label) == tagKey(it.spelling) }.map { it.label },
)

/** A text as the page shows it, and as its source gave it. */
internal class SourcedText(shown: String?, source: String?) {
    val unedited: String? = shown?.takeIf { it == source }
}

/** This page with [shown] laid over it: the fields its originals are searched, shared and sorted by stay as they are. */
internal fun EntryDetailsScreenState.withTranslation(shown: DetailsPageShown): EntryDetailsScreenState {
    if (this !is EntryDetailsScreenState.Loaded || shown == DetailsPageShown()) return this
    val own = pageTexts
    val tags = own?.tags.orEmpty().toSet()
    val items = if (shown.names.isEmpty() && !shown.isOriginal) {
        chapters.items
    } else {
        chapters.items.map { item ->
            if (item !is EntryChapterListItem.Chapter) return@map item
            item.copy(
                listName = shown.names[item.id],
                // Blank, it still marks the chapter as translated
                translatedName = if (shown.isOriginal) item.translatedName?.let { "" } else item.translatedName,
            )
        }
    }
    return copy(
        details = details.copy(
            header = details.header.copy(translatedTitle = own?.title?.let(shown.texts::get)),
            translatedDescription = own?.description?.let(shown.texts::get),
            tags = details.tags?.map { tag ->
                if (tag.label !in tags) return@map tag
                shown.texts[tag.label]?.let { tag.copy(shown = it) } ?: tag
            },
        ),
        chapters = chapters.copy(items = items),
        translation = shown,
    )
}

/** What this page has to translate, its rows as it shows them, a picked volume's first, but those shown by number. */
internal fun EntryDetailsScreenState.Loaded.toTranslate() = DetailsPage(
    texts = pageTexts,
    rows = (volumeViews.items.orEmpty() + chapters.items).filterIsInstance<EntryChapterListItem.Chapter>()
        .filter { chapterRowFormat(it.chapterNumber, showChapterNumberOnly) == ChapterTitleFormat.NAME }
        .map { it.id }.distinct(),
    isLoading = isRefreshing || capabilities.novelPageSelector?.isPageLoading == true,
)
