package reikai.domain.translate

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import reikai.data.backup.TranslationBackup
import reikai.domain.db.PassThroughTransactions
import reikai.domain.library.StoredType
import reikai.domain.local.PendingCarries
import reikai.domain.local.PendingCarry
import reikai.domain.translate.CachedChapter
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.KeptNames
import reikai.translate.KeptPage
import reikai.translate.KeptSeries
import reikai.translate.NameAnswer
import reikai.translate.PageWrite
import reikai.translate.SeriesEpochs
import reikai.translate.SeriesTranslationSettings
import reikai.translate.TranslatedChapter
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationFiles

/** Each entry's glossary in memory, by the database's rules: one term of the user's a source, or one a language. */
class FakeGlossaryRepository : GlossaryRepository {
    val stored = mutableMapOf<Pair<StoredType, Long>, List<GlossaryTerm>>()

    override val userTermsChanged = MutableSharedFlow<Pair<StoredType, Long>>(extraBufferCapacity = 64)

    override suspend fun terms(type: StoredType, entryId: Long) = stored[type to entryId].orEmpty()

    override suspend fun put(type: StoredType, entryId: Long, term: GlossaryTerm) {
        val _ = write(type, entryId, emptyList(), listOf(term), term.language)
    }

    override suspend fun learn(type: StoredType, entryId: Long, names: List<GlossaryTerm>) =
        names.filter { name -> terms(type, entryId).none { it.meets(name) } }
            .forEach { name -> stored[type to entryId] = terms(type, entryId) + name.copy(learned = true) }

    /** How many times a change was announced, for a test that one edit announces once. */
    var announced = 0

    override suspend fun edit(
        type: StoredType,
        entryId: Long,
        deletes: Collection<String>,
        puts: List<GlossaryTerm>,
        language: String,
    ): Boolean = write(type, entryId, deletes, puts, language).also { if (it) announced++ }

    private suspend fun write(
        type: StoredType,
        entryId: Long,
        deletes: Collection<String>,
        puts: List<GlossaryTerm>,
        language: String,
    ): Boolean {
        val held = puts.map { it.asStored(language) ?: return false }
        if (deletes.isEmpty() && held.isEmpty()) return true
        val kept = terms(type, entryId).filterNot { it.source in deletes && it.language in setOf("", language) }
        stored[type to entryId] = kept.filter { old -> held.none { it.meets(old) } } + held
        userTermsChanged.tryEmit(type to entryId)
        return true
    }

    // One blank in language applies to every one, so it stands beside no other of its source
    private fun GlossaryTerm.meets(other: GlossaryTerm) = source == other.source &&
        (language.isEmpty() || other.language.isEmpty() || language == other.language)

    override suspend fun termsOf(type: StoredType, entryIds: Collection<Long>) =
        entryIds.associateWith { terms(type, it) }.filterValues { it.isNotEmpty() }

    override suspend fun carry(type: StoredType, entryId: Long, terms: List<GlossaryTerm>, language: String) =
        carryGlossary(terms, terms(type, entryId), language).forEach { put(type, entryId, it) }

    override suspend fun stampLearned(language: String) = stored.replaceAll { _, terms ->
        terms.map { if (it.isUsers || it.language.isNotEmpty()) it else it.copy(language = language) }
    }
}

class FakeEntryTranslationSettings : EntryTranslationSettingsRepository {
    private val byType = mutableMapOf<StoredType, MutableMap<Long, EntryTranslationSettings>>()

    fun stored(type: StoredType): MutableMap<Long, EntryTranslationSettings> = byType.getOrPut(type, ::mutableMapOf)

    /** A novel's, as most tests seed them. */
    val stored: MutableMap<Long, EntryTranslationSettings> get() = stored(StoredType.NOVELS)

    private fun update(type: StoredType, id: Long, change: EntryTranslationSettings.() -> EntryTranslationSettings) {
        stored(type)[id] = (stored(type)[id] ?: EntryTranslationSettings()).change()
    }

    override suspend fun retireEpochs(type: StoredType, id: Long, urls: Collection<String>) = update(type, id) {
        val retired = EntryTranslationSettingsRepository.RETIRED
        copy(
            chapterEpochs = chapterEpochs + urls.associateWith { retired },
            chapterKeyedEpochs = chapterKeyedEpochs + chapterKeyedEpochs.filterKeys {
                it in urls
            }.mapValues { retired },
        )
    }

    override suspend fun setPrompt(type: StoredType, id: Long, promptId: String?) =
        update(type, id) { copy(promptId = promptId) }

    override suspend fun setImprovePrompt(type: StoredType, id: Long, promptId: String?) =
        update(type, id) { copy(improvePromptId = promptId) }

    override suspend fun moveImprovePrompts(rewriteIds: Collection<String>) = Unit

    override suspend fun setLearnNames(type: StoredType, id: Long, learn: Boolean?) =
        update(type, id) { copy(learnNames = learn) }

    override suspend fun setSourceLanguage(type: StoredType, id: Long, language: String?) =
        update(type, id) { copy(sourceLanguage = language) }

    override suspend fun setFixEnglish(type: StoredType, id: Long, fix: Boolean?) =
        update(type, id) { copy(fixEnglish = fix) }

    override suspend fun setPageKinds(type: StoredType, id: Long, kinds: String?) =
        update(type, id) { copy(pageKinds = kinds) }

    override suspend fun setGroupFix(type: StoredType, id: Long, group: String, fix: Boolean?) =
        update(type, id) { copy(groupFix = if (fix == null) groupFix - group else groupFix + (group to fix)) }

    override suspend fun setChapterFix(type: StoredType, id: Long, url: String, fix: Boolean?) =
        update(type, id) { copy(chapterFix = if (fix == null) chapterFix - url else chapterFix + (url to fix)) }

    override suspend fun settingsOf(type: StoredType, ids: Collection<Long>) = stored(type).filterKeys { it in ids }

    override val restored = MutableSharedFlow<Pair<StoredType, Long>>(extraBufferCapacity = 16)

    // No transaction to roll back, so announced at once
    override suspend fun restore(type: StoredType, id: Long, settings: EntryTranslationSettings) {
        doRestore(type, id, settings)
        restored.tryEmit(type to id)
    }

    private fun doRestore(type: StoredType, id: Long, settings: EntryTranslationSettings) = update(type, id) {
        EntryTranslationSettings(
            promptId ?: settings.promptId,
            learnNames ?: settings.learnNames,
            epoch ?: settings.epoch,
            settings.chapterEpochs + chapterEpochs,
            sourceLanguage ?: settings.sourceLanguage,
            fixEnglish ?: settings.fixEnglish,
            settings.groupFix + groupFix,
            settings.chapterFix + chapterFix,
            improvePromptId ?: settings.improvePromptId,
            pageKinds ?: settings.pageKinds,
            settings.chapterKeyedAs + chapterKeyedAs,
            settings.chapterKeyedEpochs + chapterKeyedEpochs,
        )
    }

    /** Series whose storage folder the database marks behind, by type and id. */
    val behind = mutableSetOf<Pair<StoredType, Long>>()

    override suspend fun isFolderBehind(type: StoredType, id: Long) = (type to id) in behind

    override suspend fun foldersBehind(type: StoredType, ids: Collection<Long>) =
        ids.filter { (type to it) in behind }.toSet()

    override suspend fun setFolderBehind(type: StoredType, id: Long, behind: Boolean) {
        if (behind) this.behind += type to id else this.behind -= type to id
    }
}

/** Series' epochs in a storage folder, by series; a null copy could not be read. Nothing else is kept. */
class FakeEpochFiles : TranslationFilesStub() {
    val kept = mutableMapOf<TranslatedSeries, SeriesEpochs?>()

    override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()

    override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true

    override suspend fun readEpochs(series: TranslatedSeries) = if (series in kept) kept[series] else SeriesEpochs()

    // A series with an entry is kept, one whose entry is null cannot be read, one with none is not kept
    override suspend fun keepsSeries(series: TranslatedSeries) = when {
        series !in kept -> KeptSeries.NOTHING
        kept[series] == null -> KeptSeries.UNKNOWN
        kept[series] == SeriesEpochs() -> KeptSeries.NO_EPOCHS
        else -> KeptSeries.EPOCHS
    }
}

/** A translation cache in memory, as the database's keeps it: each row with the chapter it was last stored for. */
class MemoryTranslationCache : TranslationCacheRepository {
    val rows = mutableMapOf<String, String>()
    private val owners = mutableMapOf<String, CachedChapter>()
    private val paid = mutableMapOf<String, Long>()
    val renewed = mutableMapOf<RenewedChapter, Long>()
    private val renewedIds = mutableMapOf<RenewedChapter, MutableSet<String>>()

    /** As on a full phone: reads go on, and storing anything fails. */
    var full = false
    private fun checkRoom() = check(!full) { "database or disk is full" }

    var reads = 0

    override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }.also { reads++ }

    override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) {
        checkRoom()
        rows += entries
        if (chapter != null) entries.keys.forEach { owners[it] = chapter }
    }

    override suspend fun putPaid(entries: Map<String, String>, chapter: CachedChapter?, paidAt: Long) {
        put(entries, chapter)
        entries.keys.forEach { paid[it] = maxOf(paid[it] ?: 0, paidAt) }
    }

    override suspend fun paidSince(keys: Collection<String>, since: Long) =
        rows.filterKeys { it in keys && (paid[it] ?: 0) >= since }

    override suspend fun newestPaid() = paid.values.maxOrNull() ?: 0

    override suspend fun newestRenewal() = renewed.values.maxOrNull() ?: 0

    override suspend fun renew(chapters: Collection<RenewedChapter>, at: Long) = chapters.forEach {
        renewed[it] = at
        renewedIds[it] = mutableSetOf()
    }

    override suspend fun renewedAt(chapter: RenewedChapter) = renewed[chapter]

    override suspend fun renewedAmong(chapter: RenewedChapter, ids: Collection<String>) =
        renewedIds[chapter].orEmpty().filterTo(HashSet()) { it in ids }

    override suspend fun renewedWith(chapter: RenewedChapter, prefix: String) =
        renewedIds[chapter].orEmpty().filterTo(HashSet()) { it.startsWith(prefix) }

    override suspend fun isRenewed(type: StoredType, entryId: Long, url: String) =
        renewed.keys.any { it.type == type && it.entryId == entryId && it.url == url }

    override suspend fun renewedUrls(type: StoredType, entryId: Long, language: String) = renewed.keys
        .filter { it.type == type && it.entryId == entryId && it.language == language }.mapTo(HashSet()) { it.url }

    override suspend fun keepRenewed(
        type: StoredType,
        entryId: Long,
        url: String,
        ids: Collection<String>,
        language: String?,
    ) {
        checkRoom()
        renewed.keys
            .filter {
                it.type == type && it.entryId == entryId && it.url == url &&
                    (language == null || it.language == language)
            }
            .forEach { renewedIds.getOrPut(it, ::mutableSetOf) += ids }
    }

    override suspend fun endRenewal(chapter: RenewedChapter) {
        checkRoom()
        renewed -= chapter
        renewedIds -= chapter
    }

    override suspend fun endRenewals(type: StoredType, entryId: Long, urls: Collection<String>) {
        val gone = renewed.keys.filter { it.type == type && it.entryId == entryId && it.url in urls }
        renewed -= gone.toSet()
        renewedIds -= gone.toSet()
    }

    override suspend fun forget(
        keys: Collection<String>,
        chapters: Collection<CachedChapter>,
    ) {
        val gone = keys.toSet() + owners.filterValues { it in chapters }.keys
        rows -= gone
        owners -= gone
        paid -= gone
    }

    override suspend fun ofChapter(chapter: CachedChapter, prefix: String) =
        rows.filterKeys { it.startsWith(prefix) && owners[it] == chapter }

    override suspend fun forgetRows(chapters: Collection<CachedChapter>, prefix: String) {
        checkRoom()
        forget(chapters.flatMap { ofChapter(it, prefix).keys }, emptyList())
    }

    override suspend fun clear() {
        rows.clear()
        owners.clear()
        paid.clear()
        renewed.clear()
        renewedIds.clear()
    }
}

/** A carry over [glossary] and [settings], read in the device's language. */
fun carryTranslation(
    glossary: GlossaryRepository = FakeGlossaryRepository(),
    settings: EntryTranslationSettingsRepository = FakeEntryTranslationSettings(),
) = CarryTranslation(glossary, settings, TranslationPreferences(EmittingPreferenceStore()))

/** A backup step writing and restoring nothing a test does not seed. */
fun noTranslationBackup() = translationBackup(FakeGlossaryRepository(), FakeEntryTranslationSettings())

/** A backup step over [glossary] and [settings], with series' epochs kept in [files]. */
fun translationBackup(
    glossary: GlossaryRepository,
    settings: EntryTranslationSettingsRepository,
    files: TranslationFiles = FakeEpochFiles(),
    preferences: TranslationPreferences = TranslationPreferences(EmittingPreferenceStore()),
) = TranslationBackup(
    glossary,
    settings,
    SeriesTranslationSettings(settings, files, PassThroughTransactions),
    preferences,
    files,
)

/**
 * A storage folder holding nothing and keeping nothing, each fake overriding only what its test reads: the production
 * interface has no defaults, so a real folder that leaves a method out fails to compile.
 */
abstract class TranslationFilesStub : TranslationFiles {
    override suspend fun untranslatedAddresses(series: TranslatedSeries, urls: Set<String>) = urls

    override suspend fun writeNames(names: Map<TranslatedChapter, Collection<NameAnswer>>, to: String) = true

    override suspend fun readNames(chapters: List<TranslatedChapter>, to: String, afresh: Boolean): KeptNames? =
        KeptNames()

    override suspend fun readPage(chapter: TranslatedChapter, to: String, index: Int, key: String): KeptPage =
        KeptPage.None

    override suspend fun writePage(
        chapter: TranslatedChapter,
        to: String,
        index: Int,
        key: String,
        bytes: ByteArray,
        isCurrent: () -> Boolean,
    ): PageWrite = PageWrite.KEPT

    override suspend fun readUnfinishedPage(
        chapter: TranslatedChapter,
        to: String,
        index: Int,
        key: String,
    ): KeptPage = KeptPage.None

    override suspend fun writeUnfinishedPage(
        chapter: TranslatedChapter,
        to: String,
        index: Int,
        key: String,
        bytes: ByteArray,
        isCurrent: () -> Boolean,
    ): PageWrite = PageWrite.KEPT

    override suspend fun readRecord(chapter: TranslatedChapter, to: String, index: Int, key: String): KeptPage =
        KeptPage.None

    override suspend fun writeRecord(
        chapter: TranslatedChapter,
        to: String,
        index: Int,
        key: String,
        bytes: ByteArray,
        isCurrent: () -> Boolean,
    ): PageWrite = PageWrite.KEPT

    override suspend fun clearAll(): Boolean = true

    override suspend fun delete(chapters: List<TranslatedChapter>): Boolean = true

    override suspend fun storedKeys(chapters: List<TranslatedChapter>): Set<String> = emptySet()

    override suspend fun move(moves: List<Pair<TranslatedChapter, TranslatedChapter>>) = true

    override suspend fun finish(chapter: TranslatedChapter, to: String, name: String?): Boolean = false

    override suspend fun finished(chapters: List<TranslatedChapter>, to: String): Map<Long, String>? = emptyMap()

    override val finishedChanges: Flow<Unit> get() = emptyFlow()

    override suspend fun readEpochs(series: TranslatedSeries): SeriesEpochs? = SeriesEpochs()

    override suspend fun keepsSeries(series: TranslatedSeries): KeptSeries = KeptSeries.UNKNOWN
}

/** No local move carries pending, for a storage whose test moves nothing. */
object NoPendingCarries : PendingCarries {
    override suspend fun all() = emptyList<PendingCarry>()

    override suspend fun drop(carries: List<PendingCarry>) = Unit

    override suspend fun chapterAt(type: StoredType, owner: Long, url: String): Long? = null
}
