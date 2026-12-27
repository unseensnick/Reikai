package reikai.domain.translate

import kotlinx.coroutines.flow.Flow
import reikai.domain.library.StoredType

/** Translated units by cache key, shared by every surface that translates. */
interface TranslationCacheRepository {
    suspend fun get(keys: Collection<String>): Map<String, String>

    /**
     * Stores [entries] in one transaction, as [chapter]'s where one is named, and evicts the least recently used past
     * the size cap.
     */
    suspend fun put(entries: Map<String, String>, chapter: CachedChapter? = null)

    /** [put] for answers an engine was paid for at [paidAt], new to a chapter given Translate again before then. */
    suspend fun putPaid(entries: Map<String, String>, chapter: CachedChapter?, paidAt: Long) = put(entries, chapter)

    /** Of [keys], the rows an engine was paid for at [since] or later; none in a cache that keeps no such time. */
    suspend fun paidSince(keys: Collection<String>, since: Long): Map<String, String> = emptyMap()

    /** When any row was last paid for, 0 where none was. */
    suspend fun newestPaid(): Long = 0

    /** When any chapter was last given Translate again, 0 where none is marked. */
    suspend fun newestRenewal(): Long = 0

    /** Removes [keys] and every row last stored for one of [chapters]. */
    suspend fun forget(keys: Collection<String>, chapters: Collection<CachedChapter>)

    /** The rows last stored for [chapter] whose keys start [prefix], which holds no wildcard; none in a cache that keeps no chapters. */
    suspend fun ofChapter(chapter: CachedChapter, prefix: String): Map<String, String> = emptyMap()

    /** Removes the rows [ofChapter] gives for each of [chapters]. */
    suspend fun forgetRows(chapters: Collection<CachedChapter>, prefix: String) = Unit

    /** Clears every row, and every chapter given Translate again ([renew]). */
    suspend fun clear()

    /** Marks [chapters] as given Translate again at [at], each in its language, with nothing answered since. */
    suspend fun renew(chapters: Collection<RenewedChapter>, at: Long) = Unit

    /** When [chapter] was given Translate again, null where it is not marked; none in a cache that keeps no marks. */
    suspend fun renewedAt(chapter: RenewedChapter): Long? = null

    /** Of [ids], those [chapter] was answered since its mark. */
    suspend fun renewedAmong(chapter: RenewedChapter, ids: Collection<String>): Set<String> = emptySet()

    /** Of what [chapter] was answered since its mark, the ids starting [prefix]. */
    suspend fun renewedWith(chapter: RenewedChapter, prefix: String): Set<String> = emptySet()

    /** Whether [type]'s series row [entryId]'s chapter at [url] is marked in any language. */
    suspend fun isRenewed(type: StoredType, entryId: Long, url: String): Boolean = false

    /** The urls of [entryId]'s chapters marked in [language], one read for a whole series. */
    suspend fun renewedUrls(type: StoredType, entryId: Long, language: String): Set<String> = emptySet()

    /**
     * Records [ids] as answered since under the mark in [language] of [type]'s series row [entryId]'s chapter at [url], or
     * under every mark it has when null.
     */
    suspend fun keepRenewed(
        type: StoredType,
        entryId: Long,
        url: String,
        ids: Collection<String>,
        language: String? = null,
    ) = Unit

    /** Ends [chapter]'s mark: translated whole into its language. */
    suspend fun endRenewal(chapter: RenewedChapter) = Unit

    /** Ends every mark of the chapters at [urls]: deleted. */
    suspend fun endRenewals(type: StoredType, entryId: Long, urls: Collection<String>) = Unit
}

/** A chapter's Translate again mark: its content type, series row and address, and the language translated into. */
data class RenewedChapter(val type: StoredType, val entryId: Long, val url: String, val language: String)

/** The chapter a cache row was stored for, by content type, series row and chapter row. */
data class CachedChapter(val type: StoredType, val entryId: Long, val chapterId: Long)

/**
 * A glossary entry: the term in the source text and the spelling chosen for it. A learned entry the user has not
 * edited or locked is not the user's own ([isUsers]), so it stays out of the cache key.
 */
data class GlossaryTerm(
    val source: String,
    val target: String,
    val kind: String = "",
    val learned: Boolean = false,
    val locked: Boolean = false,
    /** Which uses the name applies to, as bits; null applies it to all. */
    val uses: Int? = null,
    /**
     * The language a learned name was learned translating into; blank for the user's own, which apply to every one, and
     * for one learned before this was kept, which still does.
     */
    val language: String = "",
) {
    val isUsers get() = !learned || locked

    /**
     * Whether a name an engine learned may be held: every later prompt for the series lists it as a `source = target`
     * line and an export as one line a name, so a field holding a line break would add lines to both, and a passage
     * would ride along in every request.
     */
    val isStorable
        get() = source.length in MIN_SOURCE..MAX_SOURCE && target.isNotBlank() && target.length <= MAX_TARGET &&
            kind.length <= MAX_SOURCE && listOf(source, target, kind).none { field -> field.any(::breaksLine) }

    /**
     * This entry as the glossary holds it, null when it may not: the user's own takes no bound (ruled), only put on one
     * line, and is refused only when blank, while one learned is held only if [isStorable], for its own language or,
     * where it names none, [readIn]. The one rule every write applies.
     */
    fun asStored(readIn: String = ""): GlossaryTerm? = if (isUsers) {
        copy(source = oneLine(source), target = oneLine(target), kind = oneLine(kind), language = "")
            .takeIf { it.source.isNotEmpty() && it.target.isNotEmpty() }
    } else {
        takeIf { it.isStorable }?.copy(language = language.ifEmpty { readIn })
    }

    companion object {
        /** The shortest source term the swap takes, since a single character matches inside too many words. */
        const val MIN_SOURCE = 2

        /** The longest: a name, not a passage, which would be swapped through every chapter. */
        const val MAX_SOURCE = 40

        // Flat, not a multiple of the source: a two-character title can take a long spelling (魔王, the Demon King)
        const val MAX_TARGET = 2 * MAX_SOURCE

        private fun breaksLine(c: Char) = c.isISOControl() || c == '\u2028' || c == '\u2029'

        private fun oneLine(field: String) = field.map { if (breaksLine(it)) ' ' else it }.joinToString("").trim()
    }
}

/** The entries that apply to a text read in [language]: the user's own, and what was learned translating into it. */
fun List<GlossaryTerm>.readInto(language: String): List<GlossaryTerm> =
    filter { it.language.isEmpty() || it.language == language }

/**
 * A source of an entry has either one term of the user's or what each language learned for it, never both, so putting
 * the user's own removes the learned ones and nothing is learned beside it.
 */
interface GlossaryRepository {
    /** The entry whose own terms were put, deleted or carried in; a learned name changes no answer, so never sends. */
    val userTermsChanged: Flow<Pair<StoredType, Long>>

    /** Every language's; what is shown or sent for one is [readInto] it. */
    suspend fun terms(type: StoredType, entryId: Long): List<GlossaryTerm>

    suspend fun put(type: StoredType, entryId: Long, term: GlossaryTerm)

    /** Adds [names] as learned entries where the glossary has none for their source and language, changing none. */
    suspend fun learn(type: StoredType, entryId: Long, names: List<GlossaryTerm>)

    /**
     * One edit of the user's: [deletes] by source, then [puts], in one transaction announced once, so a save that
     * renames, a merge or an import is never seen half done and readers recompute once. False, and nothing written,
     * when a put may not be held ([GlossaryTerm.asStored]), so a rename never deletes a name it then refuses. It is of
     * the list read in [language]: a delete leaves what other languages learned, which the user was not shown, and a
     * name put back to learned is that language's.
     */
    suspend fun edit(
        type: StoredType,
        entryId: Long,
        deletes: Collection<String>,
        puts: List<GlossaryTerm>,
        language: String,
    ): Boolean

    /** Each of [entryIds]' glossary, in one query; an entry with none is absent. */
    suspend fun termsOf(type: StoredType, entryIds: Collection<Long>): Map<Long, List<GlossaryTerm>>

    /** Adds [terms] by [carryGlossary], in one transaction. */
    suspend fun carry(type: StoredType, entryId: Long, terms: List<GlossaryTerm>, language: String)

    /** Gives every learned name that names no language [language], so a second run changes nothing. */
    suspend fun stampLearned(language: String)
}

/** A series' own translation settings, by type and the series' row id. */
interface EntryTranslationSettingsRepository {
    companion object {
        /**
         * A series' translation epoch until Retranslate makes one, so a reinstall pointed at the same storage folder
         * keys its units as they were written.
         */
        const val FIRST_EPOCH = ""

        /** An epoch whose answers Translate again or Delete translation ended, so none is looked up under it. */
        const val RETIRED = "retired"

        /**
         * The epoch a chapter's answers were keyed under before keys were made from what is sent, its series' [seriesEpoch]
         * and its own [chapterEpoch] composed as a plan built it then; null where a retirement ended its lookup.
         */
        fun legacyEpochOf(seriesEpoch: String?, chapterEpoch: String?): String? {
            val series = seriesEpoch ?: FIRST_EPOCH
            if (series == RETIRED) return null
            val own = chapterEpoch?.takeIf { it.isNotEmpty() } ?: return series
            return if (own == RETIRED) null else "$series/$own"
        }
    }

    /**
     * Ends the lookup of answers stored under the series' epochs for its chapters at [urls], so a translation deleted
     * stays deleted where only the cache still holds it.
     */
    suspend fun retireEpochs(type: StoredType, id: Long, urls: Collection<String>)

    suspend fun settingsOf(type: StoredType, ids: Collection<Long>): Map<Long, EntryTranslationSettings>

    /** The series' own prompt, null to use the global one. */
    suspend fun setPrompt(type: StoredType, id: Long, promptId: String?)

    /** The rewrite prompt Improve English uses for the series, null to use the global one; apart from [setPrompt]. */
    suspend fun setImprovePrompt(type: StoredType, id: Long, promptId: String?)

    /**
     * Moves each series' prompt that is one of [rewriteIds] to its Improve English wording where it has none, as that
     * wording was kept in the prompt before it had its own.
     */
    suspend fun moveImprovePrompts(rewriteIds: Collection<String>)

    /** Whether an AI engine learns names from the series, null to follow the default (on). */
    suspend fun setLearnNames(type: StoredType, id: Long, learn: Boolean?)

    /** The language the series is in, null to follow the global Translate from. */
    suspend fun setSourceLanguage(type: StoredType, id: Long, language: String?)

    /** Whether the series' broken English is fixed, null to follow the global setting. */
    suspend fun setFixEnglish(type: StoredType, id: Long, fix: Boolean?)

    /** The kinds of manga page text the series letters, as [EntryTranslationSettings.pageKinds] stores them. */
    suspend fun setPageKinds(type: StoredType, id: Long, kinds: String?)

    /** Whether one scanlation group's English is fixed in the series, null to follow the series. */
    suspend fun setGroupFix(type: StoredType, id: Long, group: String, fix: Boolean?)

    /** Whether one chapter's English is fixed, null to follow its group and the series. */
    suspend fun setChapterFix(type: StoredType, id: Long, url: String, fix: Boolean?)

    /** Fills what the series has not set from [settings], as a restore does. */
    suspend fun restore(type: StoredType, id: Long, settings: EntryTranslationSettings)

    /** A series [restore] filled, once its transaction commits, so a rolled-back restore announces nothing. */
    val restored: Flow<Pair<StoredType, Long>>

    /** Whether the storage folder may lack the series' epochs here, which a restore marks and nothing clears. */
    suspend fun isFolderBehind(type: StoredType, id: Long): Boolean

    /** Which of [ids] have their folder marked behind, in one query, for a backup. */
    suspend fun foldersBehind(type: StoredType, ids: Collection<Long>): Set<Long>

    /** Marks the folder behind, for a restore whose epochs were newer than its folder's. */
    suspend fun setFolderBehind(type: StoredType, id: Long, behind: Boolean)
}

/** A series' own translation settings; null follows the global one. */
data class EntryTranslationSettings(
    val promptId: String? = null,
    val learnNames: Boolean? = null,
    val epoch: String? = null,
    /** Chapters' own epochs by chapter url, made as their translations were deleted, before keys were what was sent. */
    val chapterEpochs: Map<String, String> = emptyMap(),
    /** The language the series is in, null to follow the global Translate from. */
    val sourceLanguage: String? = null,
    /** Whether broken English is fixed, null to follow the global setting. */
    val fixEnglish: Boolean? = null,
    /** Fix broken English by scanlation group name, over [fixEnglish]. */
    val groupFix: Map<String, Boolean> = emptyMap(),
    /** Fix broken English by chapter url, over [groupFix]. */
    val chapterFix: Map<String, Boolean> = emptyMap(),
    /** The rewrite prompt fixing broken English uses, null for the global one. */
    val improvePromptId: String? = null,
    /**
     * The kinds of manga page text lettered, as stored (`RegionKind` names comma-joined, empty for none), null to
     * follow the global Text to translate.
     */
    val pageKinds: String? = null,
    /**
     * The series address each chapter's answers were keyed under, by chapter url, where a local move carried it from
     * another series: its old answers are found under it, and an AI engine's stay keyed by it.
     */
    val chapterKeyedAs: Map<String, String> = emptyMap(),
    /** The epoch those answers were keyed under, composed in the series a local move carried the chapter from. */
    val chapterKeyedEpochs: Map<String, String> = emptyMap(),
)

/**
 * The one way glossary entries move between entries (restore, migration, a local Combine): the user's own is added
 * where [into] has none of theirs for its source, over anything learned there; a learned one, of [language] where it
 * names none, only where [into] has neither an entry for every language nor one for its own. What may not be held
 * ([GlossaryTerm.asStored]) is dropped. Returns what to write.
 */
fun carryGlossary(from: List<GlossaryTerm>, into: List<GlossaryTerm>, language: String): List<GlossaryTerm> {
    val (users, learned) = from.mapNotNull { it.asStored(language) }.partition { it.isUsers }
    val (usersThere, learnedThere) = into.partition { it.isUsers }
    val held = usersThere.mapTo(HashSet()) { it.source }
    val own = users.filter { it.source !in held }.distinctBy { it.source }
    val everywhere = held + own.map { it.source } + learnedThere.filter { it.language.isEmpty() }.map { it.source }
    val perLanguage = learnedThere.mapTo(HashSet()) { it.source to it.language }
    return own + learned.filter { it.source !in everywhere && (it.source to it.language) !in perLanguage }
        .distinctBy { it.source to it.language }
}
