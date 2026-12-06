package reikai.data.translate

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.MutableSharedFlow
import reikai.domain.library.StoredType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.EntryTranslationSettingsRepository
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.carryGlossary
import tachiyomi.data.Database
import java.util.UUID

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class TranslationCacheRepositoryImpl(private val database: Database) : TranslationCacheRepository {

    private val queries = database.translationQueries

    override suspend fun get(keys: Collection<String>): Map<String, String> {
        if (keys.isEmpty()) return emptyMap()
        val found = keys.chunked(MAX_VARIABLES).flatMap { chunk -> queries.segments(chunk).awaitAsList() }
        found.map { it.key }.chunked(MAX_VARIABLES).forEach { queries.touch(System.currentTimeMillis(), it) }
        return found.associate { it.key to it.translation }
    }

    override suspend fun put(entries: Map<String, String>) {
        if (entries.isEmpty()) return
        database.transaction {
            queries.ensureTotal()
            val now = System.currentTimeMillis()
            entries.forEach { (key, translation) ->
                queries.putSegment(key, translation, (key.length + translation.toByteArray().size).toLong(), now)
            }
            while (queries.total().awaitAsOne() > CAP_BYTES) queries.evictOldest(EVICT_BATCH)
        }
    }

    override suspend fun clear() {
        queries.clearSegments()
    }

    private companion object {
        const val CAP_BYTES = 64L * 1024 * 1024
        const val EVICT_BATCH = 200L

        // The bundled SQLite takes 32,766 variables; a chapter's units come nowhere near it
        const val MAX_VARIABLES = 10_000
    }
}

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class GlossaryRepositoryImpl(private val database: Database) : GlossaryRepository {

    private val queries = database.translationQueries

    override val userTermsChanged = MutableSharedFlow<Pair<StoredType, Long>>(extraBufferCapacity = CHANGES_BUFFER)

    private val toTerm = { source: String, target: String, kind: String, origin: Long, locked: Long ->
        GlossaryTerm(source, target, kind, learned = origin == 1L, locked = locked == 1L)
    }

    override suspend fun terms(type: StoredType, entryId: Long): List<GlossaryTerm> = when (type) {
        StoredType.MANGA -> queries.mangaGlossary(entryId, toTerm)
        StoredType.NOVELS -> queries.novelGlossary(entryId, toTerm)
    }.awaitAsList()

    override suspend fun put(type: StoredType, entryId: Long, term: GlossaryTerm) {
        val origin = if (term.learned) 1L else 0L
        val locked = if (term.locked) 1L else 0L
        when (type) {
            StoredType.MANGA -> queries.putMangaTerm(entryId, term.source, term.target, term.kind, origin, locked)
            StoredType.NOVELS -> queries.putNovelTerm(entryId, term.source, term.target, term.kind, origin, locked)
        }
        userTermsChanged.tryEmit(type to entryId)
    }

    override suspend fun learn(type: StoredType, entryId: Long, names: List<GlossaryTerm>) {
        if (names.isEmpty()) return
        database.transaction {
            names.forEach {
                when (type) {
                    StoredType.MANGA -> queries.learnMangaTerm(entryId, it.source, it.target, it.kind)
                    StoredType.NOVELS -> queries.learnNovelTerm(entryId, it.source, it.target, it.kind)
                }
            }
        }
    }

    override suspend fun delete(type: StoredType, entryId: Long, source: String) {
        when (type) {
            StoredType.MANGA -> queries.deleteMangaTerm(entryId, source)
            StoredType.NOVELS -> queries.deleteNovelTerm(entryId, source)
        }
        userTermsChanged.tryEmit(type to entryId)
    }

    override suspend fun termsOf(type: StoredType, entryIds: Collection<Long>): Map<Long, List<GlossaryTerm>> {
        if (entryIds.isEmpty()) return emptyMap()
        val toEntry = { entryId: Long, source: String, target: String, kind: String, origin: Long, locked: Long ->
            entryId to toTerm(source, target, kind, origin, locked)
        }
        return when (type) {
            StoredType.MANGA -> queries.mangaGlossaryOf(entryIds, toEntry)
            StoredType.NOVELS -> queries.novelGlossaryOf(entryIds, toEntry)
        }.awaitAsList().groupBy({ it.first }, { it.second })
    }

    override suspend fun carry(type: StoredType, entryId: Long, terms: List<GlossaryTerm>) {
        if (terms.isEmpty()) return
        database.transaction {
            carryGlossary(terms, terms(type, entryId)).forEach { put(type, entryId, it) }
        }
    }

    private companion object {
        // Listeners only count changes, so a burst past the buffer loses nothing they need
        const val CHANGES_BUFFER = 64
    }
}

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class EntryTranslationSettingsRepositoryImpl(private val database: Database) : EntryTranslationSettingsRepository {

    private val queries = database.translationQueries

    override suspend fun renewEpoch(type: StoredType, id: Long): String = database.transactionWithResult {
        val epoch = UUID.randomUUID().toString()
        ensure(type, id)
        when (type) {
            StoredType.MANGA -> queries.setMangaEpoch(epoch, id)
            StoredType.NOVELS -> queries.setNovelEpoch(epoch, id)
        }
        epoch
    }

    override suspend fun renewChapterEpochs(type: StoredType, id: Long, urls: Collection<String>) =
        database.transaction {
            urls.forEach {
                val epoch = UUID.randomUUID().toString()
                when (type) {
                    StoredType.MANGA -> queries.setMangaChapterEpoch(id, it, epoch)
                    StoredType.NOVELS -> queries.setChapterEpoch(id, it, epoch)
                }
            }
        }

    override suspend fun setPrompt(type: StoredType, id: Long, promptId: String?) = database.transaction {
        ensure(type, id)
        when (type) {
            StoredType.MANGA -> queries.setMangaPrompt(promptId, id)
            StoredType.NOVELS -> queries.setNovelPrompt(promptId, id)
        }
    }

    override suspend fun setLearnNames(type: StoredType, id: Long, learn: Boolean?) = database.transaction {
        ensure(type, id)
        val stored = learn?.let { if (it) 1L else 0L }
        when (type) {
            StoredType.MANGA -> queries.setMangaLearnNames(stored, id)
            StoredType.NOVELS -> queries.setNovelLearnNames(stored, id)
        }
    }

    override suspend fun setSourceLanguage(type: StoredType, id: Long, language: String?) = database.transaction {
        ensure(type, id)
        when (type) {
            StoredType.MANGA -> queries.setMangaSourceLanguage(language, id)
            StoredType.NOVELS -> queries.setNovelSourceLanguage(language, id)
        }
    }

    override suspend fun settingsOf(type: StoredType, ids: Collection<Long>): Map<Long, EntryTranslationSettings> {
        if (ids.isEmpty()) return emptyMap()
        val row = { seriesId: Long, promptId: String?, learnNames: Long?, epoch: String?, language: String? ->
            seriesId to
                EntryTranslationSettings(promptId, learnNames?.let { it == 1L }, epoch, sourceLanguage = language)
        }
        val (settings, chapterEpochs) = when (type) {
            StoredType.MANGA -> queries.mangaSettingsOf(ids, row).awaitAsList().toMap() to
                queries.mangaChapterEpochsOf(ids).awaitAsList().map { Triple(it.manga_id, it.chapter_url, it.epoch) }
            StoredType.NOVELS -> queries.novelSettingsOf(ids, row).awaitAsList().toMap() to
                queries.chapterEpochsOf(ids).awaitAsList().map { Triple(it.novel_id, it.chapter_url, it.epoch) }
        }
        val epochsBySeries = chapterEpochs.groupBy({
            it.first
        }, { it.second to it.third }).mapValues { it.value.toMap() }
        // A series with chapter epochs alone has no settings row
        return (settings.keys + epochsBySeries.keys).associateWith { id ->
            (settings[id] ?: EntryTranslationSettings()).copy(chapterEpochs = epochsBySeries[id].orEmpty())
        }
    }

    override suspend fun restore(type: StoredType, id: Long, settings: EntryTranslationSettings) =
        database.transaction {
            val learn = settings.learnNames?.let { if (it) 1L else 0L }
            when (type) {
                StoredType.MANGA -> {
                    settings.chapterEpochs.forEach { (url, epoch) -> queries.restoreMangaChapterEpoch(id, url, epoch) }
                    queries.restoreMangaSettings(id, settings.promptId, learn, settings.epoch, settings.sourceLanguage)
                }
                StoredType.NOVELS -> {
                    settings.chapterEpochs.forEach { (url, epoch) -> queries.restoreChapterEpoch(id, url, epoch) }
                    queries.restoreNovelSettings(id, settings.promptId, learn, settings.epoch, settings.sourceLanguage)
                }
            }
        }

    private suspend fun ensure(type: StoredType, id: Long) = when (type) {
        StoredType.MANGA -> queries.ensureMangaSettings(id)
        StoredType.NOVELS -> queries.ensureNovelSettings(id)
    }
}
