package reikai.domain.translate

import kotlinx.coroutines.flow.Flow
import reikai.domain.library.StoredType

/** Translated units by cache key, shared by every surface that translates. */
interface TranslationCacheRepository {
    suspend fun get(keys: Collection<String>): Map<String, String>

    /** Stores [entries] in one transaction and evicts the least recently used past the size cap. */
    suspend fun put(entries: Map<String, String>)

    suspend fun clear()
}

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
) {
    val isUsers get() = !learned || locked
}

interface GlossaryRepository {
    /** The entry whose own terms were put, deleted or carried in; a learned name changes no answer, so never sends. */
    val userTermsChanged: Flow<Pair<StoredType, Long>>

    suspend fun terms(type: StoredType, entryId: Long): List<GlossaryTerm>

    suspend fun put(type: StoredType, entryId: Long, term: GlossaryTerm)

    /** Adds [names] as learned entries where the glossary has none for their source, never changing one. */
    suspend fun learn(type: StoredType, entryId: Long, names: List<GlossaryTerm>)

    suspend fun delete(type: StoredType, entryId: Long, source: String)

    /** Each of [entryIds]' glossary, in one query; an entry with none is absent. */
    suspend fun termsOf(type: StoredType, entryIds: Collection<Long>): Map<Long, List<GlossaryTerm>>

    /** Adds [terms] by [carryGlossary], in one transaction. */
    suspend fun carry(type: StoredType, entryId: Long, terms: List<GlossaryTerm>)
}

interface NovelTranslationSettingsRepository {
    companion object {
        /**
         * A novel's translation epoch until Retranslate makes one, so a reinstall pointed at the same storage folder
         * keys its units as they were written.
         */
        const val FIRST_EPOCH = ""
    }

    /** A new epoch, so every unit of the novel misses and is translated again. */
    suspend fun renewEpoch(novelId: Long): String

    /** A new epoch for each of [novelId]'s chapters at [urls], so every unit of theirs misses and is sent again. */
    suspend fun renewChapterEpochs(novelId: Long, urls: Collection<String>)

    suspend fun settingsOf(novelIds: Collection<Long>): Map<Long, NovelTranslationSettings>

    /** The novel's own prompt, null to use the global one. */
    suspend fun setPrompt(novelId: Long, promptId: String?)

    /** Whether an AI engine learns names from the novel, null to follow the default (on). */
    suspend fun setLearnNames(novelId: Long, learn: Boolean?)

    /** The language [novelId] is in, null to follow the global Translate from. */
    suspend fun setSourceLanguage(novelId: Long, language: String?)

    /** Fills what [novelId] has not set from [settings], as a restore does. */
    suspend fun restore(novelId: Long, settings: NovelTranslationSettings)
}

/** A novel's own translation settings; null follows the global one. */
data class NovelTranslationSettings(
    val promptId: String? = null,
    val learnNames: Boolean? = null,
    val epoch: String? = null,
    /** Chapters' own epochs, by chapter url, made as their translations were deleted. */
    val chapterEpochs: Map<String, String> = emptyMap(),
    /** The language the novel is in, null to follow the global Translate from. */
    val sourceLanguage: String? = null,
)

/**
 * The one way glossary entries move between entries (restore, migration, a local Combine): an entry [into] lacks
 * by source term is added, one it has is kept, except a learned one the user never touched, which a user's own
 * entry replaces. Returns what to write.
 */
fun carryGlossary(from: List<GlossaryTerm>, into: List<GlossaryTerm>): List<GlossaryTerm> {
    val held = into.associateBy { it.source }
    return from.filter { term ->
        val there = held[term.source]
        term.source.isNotBlank() && term.target.isNotBlank() && (there == null || (!there.isUsers && term.isUsers))
    }.distinctBy { it.source }
}
