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
import reikai.domain.translate.NameSpellings
import reikai.translate.ChapterTranslationService.Companion.AUTO
import reikai.translate.ChapterTranslationService.Companion.sameLanguage
import reikai.translate.engine.Spending
import reikai.translate.engine.TranslationHttp
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat

/**
 * The names of a chapter list translated by themselves, for either type: what is kept of them ([look]), and those that
 * are not asked for many to a request under one tap ([start]). They are kept where a chapter's own run keeps and finds
 * its name, so neither pays for one the other bought. The backup engine is not asked: a name left out shows its original
 * until the next tap, where a second engine would be one more to agree to pay. A list may hold chapters of several
 * series, as a merged one's does; each is asked for apart, by its own language, glossary and settings.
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
     * no language can be told for, and [unready] those the engine cannot translate now and why, whose names are not
     * asked for. [requests] is about how many the missing would take, none for one the app writes itself, and [engines]
     * who gave the names, where kept.
     */
    data class Look(
        val names: Map<Long, String> = emptyMap(),
        val missing: Int = 0,
        val unread: Set<Long> = emptySet(),
        val unknown: Set<EntryId> = emptySet(),
        val unready: Map<EntryId, TranslationStatus> = emptyMap(),
        val requests: Int = 0,
        val engines: Set<String> = emptySet(),
    )

    /** How a tap came to its end. */
    sealed interface End {
        /** Every name was asked for, one refused or left out included. */
        data object Done : End

        /** [Run.stop], or Clear translations or a change to what the names are asked by meanwhile. */
        data object Stopped : End

        /** The engine charges, and the tap did not agree to it. */
        data object NotAgreed : End

        /** A request's names came back with no answer of use, as the rest would, so no more are paid for. */
        data object NoneAnswered : End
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

        // Names answered since one last had an answer of use
        internal val untied = mutableSetOf<String>()

        /** Nothing more is sent; a request already out is paid for, so its names are still kept. */
        fun stop() {
            isWanted = false
        }

        internal fun update(change: (Progress) -> Progress) = progress.update(change)
    }

    /** What is kept of [chapters]' names in [to], writing nothing. */
    suspend fun look(chapters: List<TranslatedChapter>, to: String = planning.target()): Look = withIOContext {
        val session = storage.session()
        bySeries(chapters).map { read(session, it, to, isTap = false) }.sum()
    }

    /**
     * One tap for the names of [chapters] not kept in [to], asked in the order given, a series at a time, as far as
     * [consent] allows and no more than [limit], the [Look.missing] the user was told. It outlives the
     * screen that starts it, which is to [Run.stop] it as it leaves.
     */
    fun start(
        chapters: List<TranslatedChapter>,
        consent: Consent,
        limit: Int,
        to: String = planning.target(),
    ): Run {
        val run = Run()
        val _ = scope.launch {
            val end = runCatchingCancellable {
                withIOContext { ask(run, chapters, consent, limit, to) }
            }.getOrElse { e ->
                logcat(LogPriority.ERROR, e) { "Chapter names could not be translated" }
                End.Failed(ErrorCode.UNKNOWN)
            }
            run.update { it.copy(end = end) }
        }
        return run
    }

    private fun bySeries(chapters: List<TranslatedChapter>) =
        chapters.filter { it.nameLine.isNotBlank() }.groupBy { it.owner }.values

    /** One series' [look] and the names it lacks, each with the chapters it names, as they are to be asked for. */
    private class Series(
        val look: Look,
        val missing: List<List<ChapterJobSpec>> = emptyList(),
        // Names only the cache holds, which may let them go
        val unfiled: Map<TranslatedChapter, NameAnswer> = emptyMap(),
        // Names filed for other chapters alone, which a delete of those would take
        val served: Map<TranslatedChapter, NameAnswer> = emptyMap(),
        // Those that are only a number, which a tap writes itself
        val numbered: List<List<ChapterJobSpec>> = emptyList(),
        val specs: List<ChapterJobSpec> = emptyList(),
        val terms: Terms? = null,
        // For the names as they show, never those filed
        val spellings: NameSpellings = NameSpellings(),
    )

    private fun List<Series>.sum() = Look(
        names = flatMap { it.look.names.entries }.associate { it.toPair() },
        missing = sumOf { it.look.missing },
        unread = flatMapTo(HashSet()) { it.look.unread },
        unknown = flatMapTo(HashSet()) { it.look.unknown },
        unready = flatMap { it.look.unready.entries }.associate { it.toPair() },
        requests = sumOf { it.look.requests },
        engines = flatMapTo(LinkedHashSet()) { it.look.engines },
    )

    private suspend fun sourceOf(chapters: List<TranslatedChapter>, to: String): TextSource =
        languages.sourceOf(chapters.first().series, chapters.map { it.nameLine }, to)

    private suspend fun read(
        session: TranslationStorage.Session,
        chapters: List<TranslatedChapter>,
        to: String,
        isTap: Boolean,
    ): Series {
        if (!planning.global().isOn) return Series(Look())
        val ids = chapters.mapTo(HashSet()) { it.chapterId }
        val series = chapters.first().series
        val source = sourceOf(chapters, to)
        val from = source.from
        val specs = names.specs(chapters, from, to) ?: return Series(Look(unread = ids))
        val kept = session.names(chapters, to, afresh = isTap) ?: return Series(Look(unread = ids))
        val held = specs.mapNotNull { spec ->
            kept.held(spec.chapter, askedOf(spec), apart = true)?.let { spec.chapter to it }
        }.toMap()
        val found = held.mapValuesTo(HashMap()) { it.value.answer }
        val older = specs.filter { it.chapter !in found && it.chapter.chapterId !in kept.since }
        found += recorded(older, kept, to)
        // Nor where its own entry there does not count, as a row may be from before that
        val rows = older.filter { it.chapter !in found && !kept.hasOwn(it) }
            .associateWith { ChapterTranslator.unitKey(it, it.chapter.nameLine) }
        val cached = session.plain(rows.mapKeys { it.key.chapter }).filter { (chapter, answer) ->
            ChapterNameTranslation.shown(chapter.nameLine, answer) != null
        }
        found += cached
        val left = specs.filter { it.chapter !in found }
        val isUnknown = from == AUTO && !source.isMixed
        val lacked = if (isUnknown || sameLanguage(from, to)) {
            emptyList()
        } else {
            names.toTranslate(
                left.filter { !source.isMixed || TargetScripts.foreignTo(it.chapter.nameLine, to) },
            ).groupBy(::askedOf).values.toList()
        }
        val unready = if (lacked.isEmpty()) null else unready(from, to, isTap)
        val (labelled, missing) = (if (unready == null) lacked else emptyList())
            .partition { ChapterNameTranslation.labelOf(it.first()) != null }
        // One bought may be in the file that cannot be read
        val numbered = labelled.takeIf { kept.isWhole }.orEmpty()
        val spellings = planning.spellings.of(series)
        val spaced = TranslationSegments.isSpaced(to)
        val shown = found.mapNotNull { (chapter, answer) ->
            ChapterNameTranslation.shown(chapter.nameLine, answer)
                ?.let { chapter.chapterId to spellings.respell(it, spaced) }
        }.toMap()
        val look = Look(
            names = shown,
            missing = missing.size + numbered.size,
            unread = if (kept.isWhole) emptySet() else left.mapTo(HashSet()) { it.chapter.chapterId },
            unknown = if (isUnknown) setOf(series) else emptySet(),
            unready = unready?.let { mapOf(series to it) }.orEmpty(),
            requests = missing.requests(),
            engines = held.filterKeys { it.chapterId in shown }.values.mapNotNullTo(LinkedHashSet()) { it.engine } +
                specs.first().engine.name.takeIf { cached.isNotEmpty() }.let(::listOfNotNull),
        )
        val unfiled = rows.filterKeys { it.chapter in cached }.entries.associate { (spec, key) ->
            spec.chapter to
                NameAnswer(askedOf(spec), cached.getValue(spec.chapter), key, at = 0, apart = true, spec.engine.name)
        }
        val served = held.filter { (chapter, name) -> name.asked !in kept.own[chapter.chapterId].orEmpty() }
        return Series(look, missing, unfiled, served, numbered, specs, termsOf(specs.first()), spellings)
    }

    // As [ask] sends them: a chunk at a time, each in as many as the engine's limits make of it
    private fun List<List<ChapterJobSpec>>.requests(): Int {
        val spec = firstOrNull()?.first() ?: return 0
        return map { it.first().chapter.nameLine }.chunked(spec.chunkSize)
            .sumOf { TranslationHttp.batches(it, spec.engine.batchCount, spec.engine.batchChars).size }
    }

    // Asked whether it is ready only by a tap, as that starts fetching a language model
    private suspend fun unready(from: String, to: String, isTap: Boolean): TranslationStatus? {
        val engine = planning.global().engine?.engine
            ?: return TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE)
        if (!engine.supports(from, to)) return TranslationStatus.Original(TranslationStatus.Reason.UNSUPPORTED_LANGUAGE)
        return if (isTap) TranslationPlanning.notReady(engine, from, to) else null
    }

    private suspend fun TranslationStorage.Session.file(
        names: Map<TranslatedChapter, NameAnswer>,
        of: Series,
        to: String,
        alsoDue: List<TranslatedChapter> = emptyList(),
    ) {
        if (names.isNotEmpty() || alsoDue.isNotEmpty()) writeNames(names, to, of.specs.first().stamp, alsoDue)
    }

    /** What names are asked by, which a tap agreed to and a run is to stop at a change of. */
    private data class Terms(
        val payee: String,
        val from: String,
        val target: String,
        val prompt: String?,
        val glossary: List<Pair<String, String>>,
    )

    private fun termsOf(spec: ChapterJobSpec) = Terms(
        Spending.payee(spec.engine),
        spec.from,
        planning.target(),
        spec.prompt,
        spec.terms.filter { it.isUsers }.map { it.source to it.target },
    )

    // Null while translation is off, no engine is picked or the series cannot be read
    private suspend fun termsNow(chapters: List<TranslatedChapter>, to: String): Terms? {
        if (planning.global().engine == null) return null
        return names.specs(chapters.take(1), sourceOf(chapters, to).from, to)?.let { termsOf(it.single()) }
    }

    private fun KeptNames.hasOwn(spec: ChapterJobSpec) = askedOf(spec) in own[spec.chapter.chapterId].orEmpty()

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
            spec.chapter.chapterId !in kept.own &&
                GlossarySwap.listed(listOf(spec.chapter.nameLine), spec.terms.filter { it.isUsers }).isEmpty()
        }.mapNotNull { spec -> finished[spec.chapter.chapterId]?.ifBlank { null }?.let { spec.chapter to it } }.toMap()
    }

    private suspend fun ask(
        run: Run,
        chapters: List<TranslatedChapter>,
        consent: Consent,
        limit: Int,
        to: String,
    ): End {
        // Before anything is read, so a clear meanwhile ends it
        val session = storage.session()
        val series = bySeries(chapters).map { read(session, it, to, isTap = true) }
        val look = series.sum()
        series.forEach { session.file(it.unfiled + it.served, it, to, alsoDue = it.specs.map { spec -> spec.chapter }) }
        run.update { it.copy(look = look, total = minOf(look.missing, limit)) }
        var left = limit
        series.forEach { own ->
            // Nothing of these is sent, but they were counted in what was agreed to
            val numbered = own.numbered.take(left).ifEmpty { return@forEach }
            left -= numbered.size
            for (chunk in numbered.chunked(numbered.first().first().chunkSize)) {
                if (!run.isWanted) return End.Stopped
                Request(session, run, consent, own, chunk).send()?.let { return it }
                run.update { it.copy(done = it.done + chunk.size) }
            }
        }
        series.forEach { own ->
            val asked = own.missing.take(left).ifEmpty { return@forEach }
            left -= asked.size
            for (chunk in asked.chunked(asked.first().first().chunkSize)) {
                Request(session, run, consent, own, chunk).send()?.let { return it }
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
        val series: Series,
        chunk: List<List<ChapterJobSpec>>,
    ) {
        private val open = chunk.map { it.filter(::isOpen) }.filter { it.isNotEmpty() }
        private val byKey = mutableMapOf<String, List<ChapterJobSpec>>()
        private var isChanged = false

        // Read once for all its names, as a list may be asked beside a folder that is slow to read
        private var held: KeptNames? = null

        suspend fun send(): End? {
            val first = open.firstOrNull()?.first() ?: return null
            held = session.names(open.flatten().map { it.chapter }, first.to)
            val older = mutableMapOf<TranslatedChapter, NameAnswer>()
            for (own in open.flatMap(::byItself)) {
                val label = ChapterNameTranslation.labelOf(own.first())
                val kept = held?.let { names.keptApart(own.first(), it) } ?: ChapterNameTranslation.Kept.Unknown
                when (kept) {
                    is ChapterNameTranslation.Kept.Held -> {
                        show(own, kept.answer)
                        older += own.filter { held?.held(it.chapter, askedOf(it), apart = true) == null }
                            .associate { it.chapter to ChapterNameTranslation.foundAs(it, kept.answer, held) }
                    }
                    ChapterNameTranslation.Kept.None -> {
                        val key = ChapterTranslator.unitKey(own.first(), own.first().chapter.nameLine)
                        if (label == null) {
                            byKey.merge(key, own) { a, b -> a + b }
                        } else {
                            show(own, label)
                            older += own.associate { it.chapter to ChapterNameTranslation.foundAs(it, label, held) }
                        }
                    }
                    // It may be there, so it is not paid for now
                    ChapterNameTranslation.Kept.Unknown ->
                        run.update { it.copy(look = it.look.copy(unread = it.look.unread + idsOf(own))) }
                }
            }
            // Where a look finds it, or it would count as missing for good
            if (older.isNotEmpty()) session.writeNames(older, first.to, first.stamp)
            val spec = byKey.values.firstOrNull()?.first() ?: return null
            val gate = SpendGate(
                isOpen = {
                    run.isWanted && !isChanged && session === storage.session() &&
                        byKey.values.flatten().any(::isOpen) &&
                        (run.untied.size <= 1 || Spending.mayAskAgain(spec.engine))
                },
                keptOnly = consent == Consent.KeptOnly,
                unstored = consent::unstored,
                held = { isChanged = differs() },
                record = consent.record.ofSideRequests().at(spec.chapter.owner.address),
            ) { consent.mayPay(it) }
            val asked = withContext(gate) {
                paid.texts(
                    spec.engine,
                    byKey.map { (key, own) -> Ask(own.first().chapter.nameLine, key) },
                    // The names it meets are not asked for, as with them some models keep a title as it was
                    request = { spec.outgoing(it).request.copy(learnNames = false, byName = true) },
                    cached = ::cached,
                    judge = { ask, answer ->
                        spec.usable(echoes, ask.text, ask.text, answer)?.also { run.untied.clear() }
                    },
                    store = ::store,
                    under = spec.engineKey,
                    // Not as they are sent: the gate is read again then, and would refuse the request its own names
                    answered = { run.untied += it },
                )
            }
            asked.answers.forEach { (ask, answer) -> show(byKey.getValue(ask.key), answer) }
            val end = asked.end
            return when {
                end is Asked.End.Failed -> End.Failed(end.error.code)
                // Two at least, as a model may spell the one name of a request its own way
                run.untied.size > 1 ->
                    if (run.isWanted && session === storage.session() && !differs()) End.NoneAnswered else End.Stopped
                end == null -> null
                end == Asked.End.SettingsChanged || isChanged -> End.Stopped
                // Every chapter of this request was ended meanwhile, which says nothing of the next
                run.isWanted && session === storage.session() ->
                    if ((end as? Asked.End.Stopped)?.notAgreed == true) End.NotAgreed else null
                else -> End.Stopped
            }
        }

        private suspend fun differs() =
            termsNow(series.specs.map { it.chapter }, open.first().first().to) != series.terms

        // Each given Translate again alone, as what the others keep of the name may be from before
        private fun byItself(own: List<ChapterJobSpec>): List<List<ChapterJobSpec>> {
            val (renewed, others) = own.partition { it.chapter.chapterId in held?.since.orEmpty() }
            return listOf(others).filter { it.isNotEmpty() } + renewed.map(::listOf)
        }

        private fun idsOf(own: List<ChapterJobSpec>) = own.map { it.chapter.chapterId }

        private fun show(own: List<ChapterJobSpec>, answer: String) {
            val spec = own.first()
            val name = ChapterNameTranslation.shown(spec.chapter.nameLine, answer)
                ?.let { series.spellings.respell(it, TranslationSegments.isSpaced(spec.to)) } ?: return
            val shown = idsOf(own.filter(::isOpen)).associateWith { name }
            run.update { it.copy(look = it.look.copy(names = it.look.names + shown)) }
        }

        // One a chapter's own run was asking for meanwhile, which goes to the cache first, and no older than its own entry
        private suspend fun cached(asks: List<Ask>) = asks.mapNotNull { ask ->
            val spec = byKey.getValue(ask.key).first()
            val over = held?.own?.get(spec.chapter.chapterId)?.get(askedOf(spec))
            session.get(listOf(ask.key), spec.chapter, spec.to)[ask.key]
                ?.takeIf { over == null || ask.key in session.paidSince(listOf(ask.key), spec.chapter, spec.to, over) }
                ?.takeIf { TranslationSegments.accepts(ask.text, it) }?.let { ask to it }
        }.toMap()

        // The names files too where the database takes nothing, which is what tells the tap the phone is full
        private suspend fun store(answers: Map<Ask, String>): Boolean {
            val at = System.currentTimeMillis()
            val names = answers.flatMap { (ask, answer) -> byKey.getValue(ask.key).map { it to answer } }
                .associate { (spec, answer) ->
                    val key = ChapterTranslator.unitKey(spec, spec.chapter.nameLine)
                    spec to NameAnswer(askedOf(spec), answer, key, at, apart = true, spec.engine.name)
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
