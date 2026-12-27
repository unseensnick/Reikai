package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import reikai.domain.translate.GlossaryTerm
import reikai.translate.ChapterListNames.End
import reikai.translate.ChapterTranslationService.Companion.sameLanguage
import reikai.translate.engine.TranslationHttp
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat

/**
 * A details page's own texts of one series: null, and left out of [tags], where the user wrote theirs, which is
 * neither sent nor replaced.
 */
data class PageTexts(
    val series: TranslatedSeries,
    val title: String?,
    val description: String?,
    val tags: List<String>,
) {
    internal val prose get() = listOfNotNull(title, description).filter(String::isNotBlank)

    // A model that declines a description would take a title and tags sent with it along, paid for and lost
    internal fun inRequests(asked: List<String>): List<List<String>> =
        asked.partition { it != description || it == title }.toList().filter { it.isNotEmpty() }

    val all: List<String> get() = (prose + tags.filter(String::isNotBlank)).distinct()
}

/**
 * A details page's title, description and tags translated, for either type: what is kept of them ([look]), and the rest
 * asked for, the description in a request of its own ([ask]). An answer goes to the names files as the
 * series' own ([TranslatedSeries.ownTexts]) and is found there by its text, whichever engine gave it, since the cache
 * may let it go and keys it by engine. Asked as browse asks a title ([TitleTranslator]), so neither pays for the
 * other's.
 */
@Inject
@SingleIn(AppScope::class)
class DetailsTexts(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val titles: TitleTranslator,
    private val storage: TranslationStorage,
    private val languages: SeriesLanguage,
    private val identifier: ChapterLanguage,
    private val planning: TranslationPlanning,
) {
    /**
     * [translations] by text, those that say anything else than it. [missing] are the texts a tap would ask for, in
     * about [requests], none where they cannot be translated now ([unready]) or while what is kept of them cannot be
     * read ([isUnread]). [from] is the language they are in, and [engines] who gave what is kept, where that is known.
     */
    data class Look(
        val translations: Map<String, String> = emptyMap(),
        val missing: List<String> = emptyList(),
        val requests: Int = 0,
        val from: String? = null,
        val isUnread: Boolean = false,
        val unready: TranslationStatus? = null,
        val engines: Set<String> = emptySet(),
    )

    /** What is kept of [texts] in [to]; asks and writes nothing. */
    suspend fun look(texts: PageTexts, to: String = planning.target()): Look =
        withIOContext { read(storage.session(), texts, to, isTap = false).look }

    /**
     * One tap for those of [wanted] not kept in [to], as far as [consent] allows and while [isWanted]. It outlives its
     * caller, as an answer on its way when the page is left is paid for: that one is kept, and nothing more is sent.
     */
    suspend fun ask(
        texts: PageTexts,
        wanted: Collection<String>,
        consent: Consent,
        to: String = planning.target(),
        isWanted: () -> Boolean,
    ): Pair<Look, End> = scope.async {
        runCatchingCancellable {
            withIOContext { Tapped(texts, consent, to, isWanted).run(wanted) }
        }.getOrElse { e ->
            logcat(LogPriority.ERROR, e) { "A details page could not be translated" }
            Look() to End.Failed(ErrorCode.UNKNOWN)
        }
    }.await()

    /** A [look], and the answers only the cache holds, which may let them go. */
    private class Held(val look: Look, val unfiled: Set<NameAnswer> = emptySet())

    private suspend fun read(
        session: TranslationStorage.Session,
        texts: PageTexts,
        to: String,
        isTap: Boolean,
    ): Held {
        val global = planning.global()
        val all = texts.all
        if (!global.isOn || all.isEmpty()) return Held(Look())
        val source = languages.sourceOf(texts.series.series, texts.prose.ifEmpty { all }, to)
        val from = source.from
        val kept = session.names(listOf(texts.series.ownTexts), to, afresh = isTap)
        val filed = all.mapNotNull { text ->
            kept?.byAsked?.get(askedOf(text))?.maxByOrNull { it.at }?.let { text to it }
        }.toMap()
        val reads = global.readsAs
        val cached = titles.cached(all - filed.keys, from, to, reads.key)
        val found = filed.mapValues { it.value.answer } + cached
        val lacked = (all - found.keys).filter { isAsked(it, source, to) }
        val unready = if (lacked.isEmpty()) null else unready(from, to, isTap)
        val missing = lacked.takeIf { unready == null && kept?.isWhole == true }.orEmpty()
        val shown = found.filter { (text, answer) -> ChapterNameTranslation.shown(text, answer) != null }
        val look = Look(
            translations = shown,
            missing = missing,
            requests = texts.inRequests(missing)
                .sumOf { TranslationHttp.batches(it, reads.engine.batchCount, reads.engine.batchChars).size },
            from = from,
            isUnread = kept?.isWhole != true && lacked.isNotEmpty(),
            unready = unready,
            engines = filed.filterKeys(shown::containsKey).values.mapNotNullTo(LinkedHashSet()) { it.engine } +
                listOfNotNull(reads.engine.name.takeIf { cached.keys.any(shown::containsKey) }),
        )
        return Held(look, answersOf(cached, from, to, reads, at = 0))
    }

    private suspend fun isAsked(text: String, source: TextSource, to: String) = when {
        ChapterNameTranslation.nothingToTranslate(text, to) -> false
        source.isMixed || sameLanguage(source.from, to) -> source.isMixed && TargetScripts.foreignTo(text, to)
        else -> !identifier.reads(text, source.from, to)
    }

    // Asked whether it is ready only by a tap, as that starts fetching a language model
    private suspend fun unready(from: String, to: String, isTap: Boolean): TranslationStatus? {
        val engine = planning.global().engine?.engine
            ?: return TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE)
        if (!titles.translates(from, engine) || !engine.supports(from, to)) {
            return TranslationStatus.Original(TranslationStatus.Reason.UNSUPPORTED_LANGUAGE)
        }
        return if (isTap) TranslationPlanning.notReady(engine, from, to) else null
    }

    private fun answersOf(
        answers: Map<String, String>,
        from: String,
        to: String,
        by: TranslationPlanning.SelectedEngine,
        at: Long,
    ): Set<NameAnswer> = answers.mapTo(LinkedHashSet()) { (text, answer) ->
        NameAnswer(askedOf(text), answer, titles.keyOf(text, from, to, by.key), at, apart = true, by.engine.name)
    }

    // Never a chapter name's, or one of the same words would serve a chapter whose translation was deleted
    private fun askedOf(text: String) = Hash.sha256("\u0000details\u0000$text")

    /** One tap's request, planned as it begins. */
    private inner class Tapped(
        val texts: PageTexts,
        val consent: Consent,
        val to: String,
        val isWanted: () -> Boolean,
    ) {
        // Before anything is read, so a clear meanwhile ends it
        private val session = storage.session()
        private val own = texts.series.ownTexts

        suspend fun run(wanted: Collection<String>): Pair<Look, End> {
            val stamp = storage.planStamp()
            val held = read(session, texts, to, isTap = true)
            // An empty one too, for what an earlier write the folder refused left waiting
            session.writeAnswers(mapOf(own to held.unfiled), to, stamp)
            val asked = held.look.missing.filter { it in wanted }
            val by = planning.global().engine
            val from = held.look.from
            if (asked.isEmpty() || by == null || from == null) return held.look to End.Done
            val gate = SpendGate(
                isOpen = {
                    isWanted() && session === storage.session() && planning.target() == to && planning.global().isOn
                },
                keptOnly = consent == Consent.KeptOnly,
                unstored = consent::unstored,
                record = consent.record.ofSideRequests().at(texts.series.address),
            ) { consent.mayPay(it) }
            val names = planning.learnedNamesOf(texts.series.series, to)
            var look = held.look
            val ends = mutableListOf<End>()
            for (request in texts.inRequests(asked)) {
                val answers = try {
                    withContext(gate) {
                        titles.translate(request, from, by.engine, { listedFor(it, names) }) { landed ->
                            val at = System.currentTimeMillis()
                            session.writeAnswers(mapOf(own to answersOf(landed, from, to, by, at)), to, stamp)
                        }
                    }
                } catch (_: Stopped) {
                    return look to End.Stopped
                }
                look = look.copy(translations = look.translations + answers.translations)
                val end = endOf(answers)
                ends += end
                // Refused for what it says, it says nothing of the next; anything else would stop that too
                val goesOn = end == End.Done || end == End.NoneAnswered || (end as? End.Failed)?.code?.isReply == true
                if (!goesOn) return look to end
            }
            return look to (ends.firstOrNull { it is End.Failed } ?: End.Done.takeIf { it in ends } ?: End.NoneAnswered)
        }

        // A title or description elsewhere is nearly always the same work's, so its answer may take this one's names; a
        // tag is any series', so its answer must not depend on whose names were told
        private fun listedFor(sent: List<String>, names: List<GlossaryTerm>): List<Pair<String, String>> =
            GlossarySwap.listed(sent, names) - GlossarySwap.listed(sent.filter { it in texts.tags }, names).toSet()

        private fun endOf(answers: TitleTranslator.Answers): End {
            val end = answers.end
            return when {
                end is Asked.End.Failed -> End.Failed(end.error.code)
                end is Asked.End.Stopped -> End.NotAgreed
                end == Asked.End.SettingsChanged -> End.Stopped
                answers.translations.isEmpty() -> End.NoneAnswered
                else -> End.Done
            }
        }
    }
}
