package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import reikai.domain.entry.EntryId
import reikai.translate.ChapterTranslationService.Companion.AUTO
import reikai.translate.ChapterTranslationService.Companion.sameLanguage
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat

/**
 * The names of a chapter list translated by themselves, for either type: what is kept of them ([look]), and those that
 * are not asked for many to a request under one tap ([start]). They are kept where a chapter's own run keeps and finds
 * its name, so neither pays for one the other bought. A list may hold chapters of several series, as a merged one's does;
 * each is asked for apart, by its own language, glossary and settings.
 */
@Inject
@SingleIn(AppScope::class)
class ChapterListNames(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val names: ChapterNameTranslation,
    private val storage: TranslationStorage,
    private val echoes: EchoedAnswers,
    private val paid: PaidRequests,
    private val languages: SeriesLanguage,
    private val planning: TranslationPlanning,
) {
    /**
     * [names] translated, by chapter id. [missing] is how many a tap would ask for, two chapters of one name in a series
     * being one. [unread] are the chapters whose name may be kept where it cannot be read now, and [unknown] the series
     * no language can be told for, whose names are not asked for.
     */
    data class Look(
        val names: Map<Long, String> = emptyMap(),
        val missing: Int = 0,
        val unread: Set<Long> = emptySet(),
        val unknown: Set<EntryId> = emptySet(),
    )

    /** How a tap came to its end. */
    sealed interface End {
        /** Every name was asked for, one refused or left out included. */
        data object Done : End

        /** [Run.stop], or Clear translations or a changed engine meanwhile. */
        data object Stopped : End

        /** The engine charges, and the tap did not agree to it. */
        data object NotAgreed : End
        data class NotReady(val status: TranslationStatus) : End
        data class Failed(val code: ErrorCode) : End
    }

    /** [look] as names land, [done] of the [total] names asked for, and the [end] once there is one. */
    data class Progress(val look: Look = Look(), val done: Int = 0, val total: Int = 0, val end: End? = null)

    /** One tap's names being asked for. */
    class Run internal constructor() {
        val progress: StateFlow<Progress>
            field = MutableStateFlow(Progress())

        @Volatile internal var isWanted = true
            private set

        /** Nothing more is sent; a request already out is paid for, so its names are still kept. */
        fun stop() {
            isWanted = false
        }

        internal fun update(change: (Progress) -> Progress) = progress.update(change)
    }

    /** What is kept of [chapters]' names in [to], writing nothing. */
    suspend fun look(chapters: List<TranslatedChapter>, to: String = planning.target()): Look =
        withIOContext { bySeries(chapters).map { read(it, to, afresh = false) }.sum() }

    /**
     * One tap for the names of [chapters] not kept in [to], asked in the order given, a series at a time, as far as
     * [consent] allows. It outlives the screen that starts it, which is to [Run.stop] it as it leaves.
     */
    fun start(chapters: List<TranslatedChapter>, consent: Consent, to: String = planning.target()): Run {
        val run = Run()
        val _ = scope.launch {
            val end = runCatchingCancellable { withIOContext { ask(run, chapters, consent, to) } }.getOrElse { e ->
                logcat(LogPriority.ERROR, e) { "Chapter names could not be translated" }
                End.Failed(ErrorCode.UNKNOWN)
            }
            run.update { it.copy(end = end) }
        }
        return run
    }

    private fun bySeries(chapters: List<TranslatedChapter>) =
        chapters.filter { it.nameLine.isNotBlank() }.groupBy { it.owner }.values

    /** One series' [look] and the names it lacks, asked for in the language [from]: each with the chapters it names. */
    private class Series(
        val look: Look,
        val from: String = AUTO,
        val missing: List<List<ChapterJobSpec>> = emptyList(),
        // Names only the cache holds, which may let them go
        val unfiled: Map<TranslatedChapter, NameAnswer> = emptyMap(),
        val specs: List<ChapterJobSpec> = emptyList(),
    )

    private fun List<Series>.sum() = Look(
        names = flatMap { it.look.names.entries }.associate { it.toPair() },
        missing = sumOf { it.look.missing },
        unread = flatMapTo(HashSet()) { it.look.unread },
        unknown = flatMapTo(HashSet()) { it.look.unknown },
    )

    private suspend fun read(chapters: List<TranslatedChapter>, to: String, afresh: Boolean): Series {
        if (!planning.global().isOn) return Series(Look())
        val ids = chapters.mapTo(HashSet()) { it.chapterId }
        val series = chapters.first().series
        // By the names alone where nothing names it: a source writes its descriptions in the reader's language too
        val from = languages.of(series, chapters.joinToString("\n") { it.nameLine })
        val session = storage.session()
        val specs = names.specs(chapters, from, to) ?: return Series(Look(unread = ids))
        val kept = session.names(chapters, to, afresh) ?: return Series(Look(unread = ids))
        val found = HashMap<TranslatedChapter, String>()
        specs.forEach { spec -> kept.held(spec.chapter, askedOf(spec), apart = true)?.let { found[spec.chapter] = it } }
        val older = specs.filter { it.chapter !in found && it.chapter.chapterId !in kept.since }
        found += recorded(older, kept, to)
        val rows = older.filter { it.chapter !in found }
            .associateWith { ChapterTranslator.unitKey(it, it.chapter.nameLine) }
        val cached = session.plain(rows.mapKeys { it.key.chapter }).filter { (chapter, answer) ->
            ChapterNameTranslation.shown(chapter.nameLine, answer) != null
        }
        found += cached
        val left = specs.filter { it.chapter !in found }
        val missing = if (from == AUTO || sameLanguage(from, to)) emptyList() else names.toTranslate(left)
        val asked = missing.groupBy(::askedOf).values.toList()
        val look = Look(
            names = found.mapNotNull { (chapter, answer) ->
                ChapterNameTranslation.shown(chapter.nameLine, answer)?.let { chapter.chapterId to it }
            }.toMap(),
            missing = asked.size,
            unread = if (kept.isWhole) emptySet() else left.mapTo(HashSet()) { it.chapter.chapterId },
            unknown = if (from == AUTO) setOf(series) else emptySet(),
        )
        val unfiled = rows.filterKeys { it.chapter in cached }.entries.associate { (spec, key) ->
            spec.chapter to NameAnswer(askedOf(spec), cached.getValue(spec.chapter), key, at = 0, apart = true)
        }
        return Series(look, from, asked, unfiled, specs)
    }

    private fun askedOf(spec: ChapterJobSpec) = ChapterNameTranslation.askedOf(spec.chapter.nameLine, spec.terms)

    // Of a chapter the names files know nothing of, the name it was recorded whole with before they kept any; it tells no
    // name its source changed since, nor a spelling the user corrected
    private suspend fun recorded(
        specs: List<ChapterJobSpec>,
        kept: KeptNames,
        to: String,
    ): Map<TranslatedChapter, String> {
        val finished = storage.finished(specs.map { it.chapter }, to).orEmpty()
        return specs.filter { spec ->
            spec.chapter.chapterId !in kept.known &&
                GlossarySwap.listed(listOf(spec.chapter.nameLine), spec.terms.filter { it.isUsers }).isEmpty()
        }.mapNotNull { spec -> finished[spec.chapter.chapterId]?.ifBlank { null }?.let { spec.chapter to it } }.toMap()
    }

    private suspend fun ask(run: Run, chapters: List<TranslatedChapter>, consent: Consent, to: String): End {
        // Before anything is read, so a clear meanwhile ends it
        val session = storage.session()
        val series = bySeries(chapters).map { read(it, to, afresh = true) }
        val look = series.sum()
        series.forEach { own ->
            val stamp = own.specs.firstOrNull()?.stamp ?: return@forEach
            session.writeNames(own.unfiled, to, stamp, alsoDue = own.specs.map { it.chapter })
        }
        run.update { it.copy(look = look, total = look.missing) }
        series.filter { it.missing.isNotEmpty() }.forEach { own ->
            val engine = planning.global().engine?.engine
                ?: return End.NotReady(TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE))
            TranslationPlanning.notReady(engine, own.from, to)?.let { return End.NotReady(it) }
            for (chunk in own.missing.chunked(own.missing.first().first().chunkSize)) {
                Request(session, run, consent, chunk).send()?.let { return it }
                run.update { it.copy(done = it.done + chunk.size) }
            }
        }
        return End.Done
    }

    private fun isOpen(spec: ChapterJobSpec) = !storage.isEnded(spec.chapter, spec.stamp)

    /** One request's worth of names, those of [chunk] whose chapters no delete, move or Translate again ended since. */
    private inner class Request(
        val session: TranslationStorage.Session,
        val run: Run,
        val consent: Consent,
        chunk: List<List<ChapterJobSpec>>,
    ) {
        private val open = chunk.map { it.filter(::isOpen) }.filter { it.isNotEmpty() }
        private val byKey = mutableMapOf<String, List<ChapterJobSpec>>()

        suspend fun send(): End? {
            for (own in open) {
                when (val kept = names.keptApart(own.first())) {
                    is ChapterNameTranslation.Kept.Held -> show(own, kept.answer)
                    ChapterNameTranslation.Kept.None ->
                        byKey[ChapterTranslator.unitKey(own.first(), own.first().chapter.nameLine)] = own
                    // It may be there, so it is not paid for now
                    ChapterNameTranslation.Kept.Unknown ->
                        run.update { it.copy(look = it.look.copy(unread = it.look.unread + idsOf(own))) }
                }
            }
            val spec = byKey.values.firstOrNull()?.first() ?: return null
            val gate = SpendGate(
                isOpen = { run.isWanted && session === storage.session() && byKey.values.flatten().any(::isOpen) },
                keptOnly = consent == Consent.KeptOnly,
                unstored = consent::unstored,
                record = consent.record.at(spec.chapter.owner.address),
            ) { consent.mayPay(it) }
            val asked = withContext(gate) {
                paid.texts(
                    spec.engine,
                    byKey.map { (key, own) -> Ask(own.first().chapter.nameLine, key) },
                    // The names it meets are not asked for, as with them some models keep a title as it was
                    request = { spec.outgoing(it).request.copy(learnNames = false, byName = true) },
                    cached = ::cached,
                    judge = { ask, answer -> spec.usable(echoes, ask.text, ask.text, answer) },
                    store = ::store,
                    under = spec.engineKey,
                )
            }
            asked.answers.forEach { (ask, answer) -> show(byKey.getValue(ask.key), answer) }
            return when (val end = asked.end) {
                null -> null
                // Every chapter of this request was ended meanwhile, which says nothing of the next
                is Asked.End.Stopped -> when {
                    end.notAgreed -> End.NotAgreed
                    run.isWanted && session === storage.session() -> null
                    else -> End.Stopped
                }
                is Asked.End.Failed -> End.Failed(end.error.code)
                Asked.End.SettingsChanged -> End.Stopped
            }
        }

        private fun idsOf(own: List<ChapterJobSpec>) = own.map { it.chapter.chapterId }

        private fun show(own: List<ChapterJobSpec>, answer: String) {
            val name = ChapterNameTranslation.shown(own.first().chapter.nameLine, answer) ?: return
            val shown = idsOf(own.filter(::isOpen)).associateWith { name }
            run.update { it.copy(look = it.look.copy(names = it.look.names + shown)) }
        }

        // One a chapter's own run was asking for meanwhile, which goes to the cache first
        private suspend fun cached(asks: List<Ask>) = asks.mapNotNull { ask ->
            val spec = byKey.getValue(ask.key).first()
            session.get(listOf(ask.key), spec.chapter, spec.to)[ask.key]
                ?.takeIf { TranslationSegments.accepts(ask.text, it) }?.let { ask to it }
        }.toMap()

        // The names files too where the database takes nothing, which is what tells the tap the phone is full
        private suspend fun store(answers: Map<Ask, String>): Boolean {
            val at = System.currentTimeMillis()
            val names = answers.flatMap { (ask, answer) -> byKey.getValue(ask.key).map { it to answer } }
                .associate { (spec, answer) ->
                    val key = ChapterTranslator.unitKey(spec, spec.chapter.nameLine)
                    spec to NameAnswer(askedOf(spec), answer, key, at, apart = true)
                }
            val put = runCatchingCancellable {
                names.map { (spec, name) ->
                    session.put(mapOf(name.key to name.answer), spec.chapter, spec.stamp)
                }.any { it }
            }
            val spec = names.keys.first()
            session.writeNames(names.mapKeys { it.key.chapter }, spec.to, spec.stamp)
            return put.getOrThrow()
        }
    }
}
