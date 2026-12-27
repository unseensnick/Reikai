package reikai.data.translate

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.MutableSharedFlow
import reikai.data.MAX_SQL_IDS_PER_QUERY
import reikai.data.readInChunks
import reikai.data.toDbValue
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.EntryTranslationSettingsRepository
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.RenewedChapter
import reikai.domain.translate.RisingClock
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.carryGlossary
import tachiyomi.core.common.util.lang.toLong
import tachiyomi.data.Database

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class TranslationCacheRepositoryImpl(
    private val database: Database,
    private val used: RisingClock = RisingClock(),
    private val capBytes: Long = CAP_BYTES,
) : TranslationCacheRepository {

    private val queries = database.translationQueries

    @Volatile private var sawUsed = false

    // When a row used now was, later than every use before, or a clock set back would have the cap drop it first. The
    // newest one stored is read once: every later one is handed out here
    private suspend fun usedNow(): Long {
        if (!sawUsed) {
            used.saw(queries.newestUsed().awaitAsOneOrNull() ?: 0)
            sawUsed = true
        }
        return used.after(0)
    }

    private suspend fun touch(keys: List<String>) {
        if (keys.isEmpty()) return
        val now = usedNow()
        keys.chunked(MAX_SQL_IDS_PER_QUERY).forEach { queries.touch(now, it) }
    }

    override suspend fun get(keys: Collection<String>): Map<String, String> {
        if (keys.isEmpty()) return emptyMap()
        val found = readInChunks(keys) { queries.segments(it).awaitAsList() }
        touch(found.map { it.key })
        return found.associate { it.key to it.translation }
    }

    override suspend fun put(entries: Map<String, String>, chapter: CachedChapter?) = store(
        entries,
        chapter,
        paidAt = 0,
    )

    override suspend fun putPaid(entries: Map<String, String>, chapter: CachedChapter?, paidAt: Long) =
        store(entries, chapter, paidAt)

    override suspend fun paidSince(keys: Collection<String>, since: Long): Map<String, String> =
        readInChunks(keys) { queries.paidSince(it, since).awaitAsList() }
            .associate { it.key to it.translation }

    override suspend fun newestPaid(): Long = queries.newestPaid().awaitAsOne()

    override suspend fun newestRenewal(): Long = queries.newestRenewal().awaitAsOne()

    override suspend fun renew(chapters: Collection<RenewedChapter>, at: Long) = database.transaction {
        chapters.forEach { queries.renew(it.type.toDbValue(), it.entryId, it.url, it.language, at).await() }
    }

    override suspend fun renewedAt(chapter: RenewedChapter): Long? =
        queries.renewal(chapter.type.toDbValue(), chapter.entryId, chapter.url, chapter.language).awaitAsOneOrNull()

    override suspend fun renewedAmong(chapter: RenewedChapter, ids: Collection<String>): Set<String> =
        readInChunks(ids) {
            queries.renewedAmong(chapter.type.toDbValue(), chapter.entryId, chapter.url, chapter.language, it)
                .awaitAsList()
        }.toSet()

    override suspend fun renewedWith(chapter: RenewedChapter, prefix: String): Set<String> =
        queries.renewedWith(chapter.type.toDbValue(), chapter.entryId, chapter.url, chapter.language, prefix)
            .awaitAsList().toSet()

    override suspend fun isRenewed(type: StoredType, entryId: Long, url: String): Boolean =
        queries.isRenewed(type.toDbValue(), entryId, url).awaitAsOne() > 0

    override suspend fun renewedUrls(type: StoredType, entryId: Long, language: String): Set<String> =
        queries.renewedUrls(type.toDbValue(), entryId, language).awaitAsList().toSet()

    override suspend fun keepRenewed(
        type: StoredType,
        entryId: Long,
        url: String,
        ids: Collection<String>,
        language: String?,
    ) = database.transaction { ids.forEach { queries.keepRenewed(it, type.toDbValue(), entryId, url, language) } }

    override suspend fun endRenewal(chapter: RenewedChapter) = database.transaction {
        queries.endRenewal(chapter.type.toDbValue(), chapter.entryId, chapter.url, chapter.language).await()
    }

    override suspend fun endRenewals(type: StoredType, entryId: Long, urls: Collection<String>) =
        database.transaction {
            urls.chunked(MAX_SQL_IDS_PER_QUERY).forEach { queries.endRenewals(type.toDbValue(), entryId, it).await() }
        }

    private suspend fun store(entries: Map<String, String>, chapter: CachedChapter?, paidAt: Long) {
        if (entries.isEmpty()) return
        database.transaction {
            queries.ensureTotal()
            val now = usedNow()
            entries.forEach { (key, translation) ->
                queries.putSegment(
                    key,
                    translation,
                    (key.length + translation.toByteArray().size).toLong(),
                    now,
                    chapter?.type?.toDbValue(),
                    chapter?.entryId,
                    chapter?.chapterId,
                    paidAt,
                )
            }
            while (queries.total().awaitAsOne() > capBytes) queries.evictOldest(EVICT_BATCH)
        }
    }

    override suspend fun forget(
        keys: Collection<String>,
        chapters: Collection<CachedChapter>,
    ) = database.transaction {
        keys.chunked(MAX_SQL_IDS_PER_QUERY).forEach { queries.forgetSegments(it) }
        chapters.groupBy { it.type to it.entryId }.forEach { (owner, own) ->
            own.map { it.chapterId }.chunked(MAX_SQL_IDS_PER_QUERY).forEach {
                queries.forgetChapterSegments(owner.first.toDbValue(), owner.second, it)
            }
        }
    }

    override suspend fun ofChapter(chapter: CachedChapter, prefix: String): Map<String, String> {
        val found = queries
            .chapterSegments(chapter.type.toDbValue(), chapter.entryId, chapter.chapterId, prefix)
            .awaitAsList()
        touch(found.map { it.key })
        return found.associate { it.key to it.translation }
    }

    override suspend fun forgetRows(chapters: Collection<CachedChapter>, prefix: String) = database.transaction {
        chapters.groupBy { it.type to it.entryId }.forEach { (owner, own) ->
            own.map { it.chapterId }.chunked(MAX_SQL_IDS_PER_QUERY).forEach {
                queries.forgetChapterSegmentsWith(owner.first.toDbValue(), owner.second, it, prefix)
            }
        }
    }

    override suspend fun clear() = database.transaction {
        queries.clearSegments()
        queries.clearRenewals().await()
    }

    private companion object {
        const val CAP_BYTES = 64L * 1024 * 1024
        const val EVICT_BATCH = 200L
    }
}

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class GlossaryRepositoryImpl(private val database: Database) : GlossaryRepository {

    private val queries = database.translationQueries

    override val userTermsChanged = MutableSharedFlow<Pair<StoredType, Long>>(extraBufferCapacity = CHANGES_BUFFER)

    override suspend fun terms(type: StoredType, entryId: Long): List<GlossaryTerm> =
        termsOf(type, listOf(entryId))[entryId].orEmpty()

    override suspend fun put(type: StoredType, entryId: Long, term: GlossaryTerm) {
        val _ = edit(type, entryId, emptyList(), listOf(term), term.language)
    }

    // Announced once the enclosing transaction commits, so a carry a restore rolls back announces nothing. Every write
    // of an entry, whoever sends it, goes through GlossaryTerm.asStored here or in learn
    override suspend fun edit(
        type: StoredType,
        entryId: Long,
        deletes: Collection<String>,
        puts: List<GlossaryTerm>,
        language: String,
    ): Boolean {
        val stored = puts.map { it.asStored(language) ?: return false }
        if (deletes.isEmpty() && stored.isEmpty()) return true
        database.transaction {
            deletes.forEach { queries.deleteTerm(type.toDbValue(), entryId, it, language) }
            stored.forEach { term ->
                queries.putTerm(
                    contentType = type.toDbValue(),
                    entryId = entryId,
                    source = term.source,
                    language = term.language,
                    target = term.target,
                    kind = term.kind,
                    origin = term.learned.toLong(),
                    locked = term.locked.toLong(),
                    uses = term.uses?.toLong(),
                ).await()
            }
            afterCommit { userTermsChanged.tryEmit(type to entryId) }
        }
        return true
    }

    override suspend fun learn(type: StoredType, entryId: Long, names: List<GlossaryTerm>) {
        val stored = names.filter { it.isStorable }
        if (stored.isEmpty()) return
        database.transaction {
            stored.forEach {
                queries.learnTerm(
                    contentType = type.toDbValue(),
                    entryId = entryId,
                    source = it.source,
                    target = it.target,
                    kind = it.kind,
                    language = it.language,
                )
            }
        }
    }

    override suspend fun termsOf(type: StoredType, entryIds: Collection<Long>): Map<Long, List<GlossaryTerm>> {
        if (entryIds.isEmpty()) return emptyMap()
        return queries.glossaryOf(type.toDbValue(), entryIds).awaitAsList().groupBy({ it.entry_id }) {
            GlossaryTerm(
                it.source,
                it.target,
                it.kind,
                learned = it.origin == 1L,
                locked = it.locked == 1L,
                uses = it.uses?.toInt(),
                language = it.language,
            )
        }
    }

    override suspend fun carry(type: StoredType, entryId: Long, terms: List<GlossaryTerm>, language: String) {
        if (terms.isEmpty()) return
        database.transaction {
            val puts = carryGlossary(terms, terms(type, entryId), language)
            val _ = edit(type, entryId, emptyList(), puts, language)
        }
    }

    override suspend fun stampLearned(language: String) {
        queries.stampLearned(language)
    }
}

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class EntryTranslationSettingsRepositoryImpl(private val database: Database) : EntryTranslationSettingsRepository {

    private val queries = database.translationQueries

    override suspend fun retireEpochs(type: StoredType, id: Long, urls: Collection<String>) = database.transaction {
        val retired = EntryTranslationSettingsRepository.RETIRED
        urls.forEach { queries.retireChapterEpoch(type.toDbValue(), id, it, retired) }
    }

    override suspend fun setPrompt(type: StoredType, id: Long, promptId: String?) = database.transaction {
        queries.ensureSeries(type.toDbValue(), id)
        queries.setPrompt(promptId, type.toDbValue(), id)
    }

    override suspend fun setImprovePrompt(type: StoredType, id: Long, promptId: String?) = database.transaction {
        queries.ensureSeries(type.toDbValue(), id)
        queries.setImprovePrompt(promptId, type.toDbValue(), id)
    }

    override suspend fun moveImprovePrompts(rewriteIds: Collection<String>) {
        queries.moveImprovePrompts(rewriteIds)
    }

    override suspend fun setLearnNames(type: StoredType, id: Long, learn: Boolean?) = database.transaction {
        queries.ensureSeries(type.toDbValue(), id)
        queries.setLearnNames(learn?.toLong(), type.toDbValue(), id)
    }

    override suspend fun setSourceLanguage(type: StoredType, id: Long, language: String?) = database.transaction {
        queries.ensureSeries(type.toDbValue(), id)
        queries.setSourceLanguage(language, type.toDbValue(), id)
    }

    override suspend fun setFixEnglish(type: StoredType, id: Long, fix: Boolean?) = database.transaction {
        queries.ensureSeries(type.toDbValue(), id)
        queries.setFixEnglish(fix?.toLong(), type.toDbValue(), id)
    }

    override suspend fun setPageKinds(type: StoredType, id: Long, kinds: String?) = database.transaction {
        queries.ensureSeries(type.toDbValue(), id)
        queries.setPageKinds(kinds, type.toDbValue(), id)
    }

    override suspend fun setGroupFix(type: StoredType, id: Long, group: String, fix: Boolean?) =
        setFix(type, id, GROUP, group, fix)

    override suspend fun setChapterFix(type: StoredType, id: Long, url: String, fix: Boolean?) =
        setFix(type, id, CHAPTER, url, fix)

    private suspend fun setFix(type: StoredType, id: Long, scope: Long, key: String, fix: Boolean?) {
        if (fix == null) {
            queries.deleteFix(type.toDbValue(), id, scope, key)
        } else {
            queries.setFix(type.toDbValue(), id, scope, key, fix.toLong())
        }
    }

    override suspend fun settingsOf(type: StoredType, ids: Collection<Long>): Map<Long, EntryTranslationSettings> {
        if (ids.isEmpty()) return emptyMap()
        val stored = type.toDbValue()
        val settings = queries.seriesOf(stored, ids).awaitAsList().associate { row ->
            row.entry_id to EntryTranslationSettings(
                row.prompt_id,
                row.learn_names?.let { it == 1L },
                row.epoch,
                sourceLanguage = row.source_language,
                fixEnglish = row.fix_english?.let { it == 1L },
                improvePromptId = row.improve_prompt_id,
                pageKinds = row.page_kinds,
            )
        }
        val chaptersBySeries = queries.chapterEpochsOf(stored, ids).awaitAsList().groupBy { it.entry_id }
        // An empty epoch is a row kept only for where the chapter was keyed
        val epochsBySeries = chaptersBySeries.mapValues { (_, rows) ->
            rows.filter { it.epoch.isNotEmpty() }.associate { it.chapter_url to it.epoch }
        }
        val keyedBySeries = chaptersBySeries.mapValues { (_, rows) ->
            rows.mapNotNull { row -> row.keyed_as?.let { row.chapter_url to it } }.toMap()
        }
        val keyedEpochsBySeries = chaptersBySeries.mapValues { (_, rows) ->
            rows.mapNotNull { row -> row.keyed_epoch?.let { row.chapter_url to it } }.toMap()
        }
        val fixesBySeries = queries.fixesOf(stored, ids) { seriesId, scope, key, fix ->
            Fix(seriesId, scope, key, fix == 1L)
        }.awaitAsList().groupBy { it.seriesId }
        fun fixesOf(id: Long, scope: Long) =
            fixesBySeries[id].orEmpty().filter { it.scope == scope }.associate { it.key to it.fix }
        // A series with chapter epochs or fixes alone has no settings row
        return (settings.keys + epochsBySeries.keys + fixesBySeries.keys).associateWith { id ->
            (settings[id] ?: EntryTranslationSettings()).copy(
                chapterEpochs = epochsBySeries[id].orEmpty(),
                chapterKeyedAs = keyedBySeries[id].orEmpty(),
                chapterKeyedEpochs = keyedEpochsBySeries[id].orEmpty(),
                groupFix = fixesOf(id, GROUP),
                chapterFix = fixesOf(id, CHAPTER),
            )
        }
    }

    override val restored = MutableSharedFlow<Pair<StoredType, Long>>(extraBufferCapacity = CHANGES_BUFFER)

    override suspend fun restore(type: StoredType, id: Long, settings: EntryTranslationSettings) =
        database.transaction {
            afterCommit { restored.tryEmit(type to id) }
            val stored = type.toDbValue()
            settings.chapterEpochs.forEach { (url, epoch) -> queries.restoreChapterEpoch(stored, id, url, epoch) }
            (settings.chapterKeyedAs.keys + settings.chapterKeyedEpochs.keys).forEach { url ->
                queries.fillKeyedAs(stored, id, url, settings.chapterKeyedAs[url], settings.chapterKeyedEpochs[url])
            }
            val fixes = settings.groupFix.map { Triple(GROUP, it.key, it.value) } +
                settings.chapterFix.map { Triple(CHAPTER, it.key, it.value) }
            fixes.forEach { (scope, key, on) -> queries.restoreFix(stored, id, scope, key, on.toLong()) }
            queries.restoreSeries(
                stored,
                id,
                settings.promptId,
                settings.learnNames?.toLong(),
                settings.epoch,
                settings.sourceLanguage,
                settings.fixEnglish?.toLong(),
                settings.improvePromptId,
                settings.pageKinds,
            )
        }

    override suspend fun isFolderBehind(type: StoredType, id: Long): Boolean =
        queries.folderBehind(type.toDbValue(), id).awaitAsOneOrNull() == 1L

    override suspend fun foldersBehind(type: StoredType, ids: Collection<Long>): Set<Long> =
        if (ids.isEmpty()) emptySet() else queries.foldersBehind(type.toDbValue(), ids).awaitAsList().toSet()

    override suspend fun setFolderBehind(type: StoredType, id: Long, behind: Boolean) {
        queries.setFolderBehind(type.toDbValue(), id, behind.toLong())
    }

    private class Fix(val seriesId: Long, val scope: Long, val key: String, val fix: Boolean)

    private companion object {
        // The fix table's scope column
        const val GROUP = 0L
        const val CHAPTER = 1L
    }
}

// Unbounded: a restore batch's commit announces up to a chunk's worth of series at once, and a listener acts on each
// series named, so a full buffer would drop one it then never replans; it holds one entry per series written
private const val CHANGES_BUFFER = Int.MAX_VALUE
