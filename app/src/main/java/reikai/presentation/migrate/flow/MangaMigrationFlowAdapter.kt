package reikai.presentation.migrate.flow

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.manga.model.hasCustomCover
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.getNameForMangaInfo
import eu.kanade.tachiyomi.source.isLocalOrStub
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import mihon.domain.migration.models.MigrationFlag
import mihon.domain.migration.usecases.MigrateMangaUseCase
import mihon.domain.source.interactor.UpdateMangaFromRemote
import mihon.feature.migration.list.search.SmartSourceSearchEngine
import reikai.data.manga.toSourceChapters
import reikai.domain.character.CharacterRepository
import reikai.domain.entry.EntryId
import reikai.domain.entry.GetEntryCustomInfo
import reikai.domain.library.ContentType
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaMergeManager
import reikai.domain.migration.forMigration
import reikai.domain.source.EnabledMangaSources
import reikai.domain.source.listedManga
import reikai.domain.translate.CarryTranslation
import reikai.presentation.migrate.PickMember
import reikai.util.runCatchingCancellable
import tachiyomi.domain.chapter.interactor.GetChapterSummaryByMangaId
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.asMangaCover
import tachiyomi.domain.source.model.Source
import tachiyomi.domain.source.service.SourceManager
import java.lang.ref.WeakReference

/** The manga candidate: a stored row from search time on, since networkToLocalManga inserts every hit. */
data class MangaCandidateHandle(val manga: Manga, val listed: WeakReference<List<Chapter>>? = null) : MigrationHandle

/** The manga half of the migration seam: Mihon's smart-search engines, sources and migrate use case. */
@Inject
@SingleIn(AppScope::class)
class MangaMigrationFlowAdapter(
    private val sourceManager: SourceManager,
    private val sourcePreferences: SourcePreferences,
    private val getManga: GetManga,
    private val getChaptersByMangaId: GetChaptersByMangaId,
    private val getChapterSummaryByMangaId: GetChapterSummaryByMangaId,
    private val networkToLocalManga: NetworkToLocalManga,
    private val coverCache: CoverCache,
    private val characters: CharacterRepository,
    private val carryTranslation: CarryTranslation,
    private val downloadManager: DownloadManager,
    private val migrateManga: MigrateMangaUseCase,
    private val mergeManager: MangaMergeManager,
    private val getFavorites: GetFavorites,
    private val updateMangaFromRemote: UpdateMangaFromRemote,
    private val getEntryCustomInfo: GetEntryCustomInfo,
) : MigrationFlowAdapter {

    override val contentType = ContentType.MANGA

    override suspend fun enabledSources(): List<MigrationSourceUi> {
        val enabled = EnabledMangaSources(sourcePreferences)
        return sourceManager.getAll()
            .filterNot { it.isLocalOrStub() }
            .filter(enabled::isEnabled)
            .map { source ->
                MigrationSourceUi(
                    key = "${source.id}",
                    name = source.name,
                    lang = source.lang,
                    icon = MigrationSourceIcon.MangaSource(
                        Source(
                            id = source.id,
                            lang = source.lang,
                            name = source.name,
                            supportsLatest = false,
                            isStub = false,
                        ),
                    ),
                )
            }
            .sortedWith(migrationSourceOrder)
    }

    override fun savedSelection(): List<String> = sourcePreferences.migrationSources.get().map { "$it" }

    override fun persistSelection(keys: List<String>) {
        sourcePreferences.migrationSources.set(
            keys.map { key ->
                requireNotNull(key.toLongOrNull()) { "manga source keys are numeric ids, got '$key'" }
            },
        )
    }

    override fun pinnedKeys(): Set<String> = sourcePreferences.pinnedSources.get()

    override suspend fun mergeGroupMembers(ids: List<Long>): List<PickMember>? =
        mergeGroupPickMembers(ids, mergeManager.relatedIdsOf(ids), getManga::await) { manga ->
            PickMember(
                id = manga.id,
                title = manga.title,
                coverData = manga.asMangaCover(),
                payload = MigrationPayload.OfManga(manga),
                sourceName = sourceDisplayName(manga.source.toString()),
                chapterCount = getChapterSummaryByMangaId.await(manga.id).chapterCount.toInt(),
            )
        }

    override fun readTuning(): MigrationTuning = MigrationTuning(
        deepSearch = sourcePreferences.migrationDeepSearchMode.get(),
        prioritizeByChapters = sourcePreferences.migrationPrioritizeByChapters.get(),
        hideUnmatched = sourcePreferences.migrationHideUnmatched.get(),
        hideWithoutUpdates = sourcePreferences.migrationHideWithoutUpdates.get(),
    )

    override fun persistTuning(tuning: MigrationTuning) {
        sourcePreferences.migrationDeepSearchMode.set(tuning.deepSearch)
        sourcePreferences.migrationPrioritizeByChapters.set(tuning.prioritizeByChapters)
        sourcePreferences.migrationHideUnmatched.set(tuning.hideUnmatched)
        sourcePreferences.migrationHideWithoutUpdates.set(tuning.hideWithoutUpdates)
    }

    override suspend fun sourceDisplayName(sourceKey: String): String {
        // With its language once more than one is enabled, as Mihon's migration rows named it.
        return sourceKey.toLongOrNull()?.let { sourceManager.getOrStub(it).getNameForMangaInfo(sourcePreferences) }
            ?: sourceKey
    }

    override fun favorites(sourceKey: String): Flow<List<MigrationFavorite>> {
        val sourceId = sourceKey.toLongOrNull() ?: return flowOf(emptyList())
        return getFavorites.subscribe(sourceId).map { list ->
            list.map { manga ->
                MigrationFavorite(
                    id = EntryId.Manga(manga.id),
                    title = manga.title,
                    cover = manga.asMangaCover(),
                    payload = MigrationPayload.OfManga(manga),
                )
            }
        }
    }

    override suspend fun loadEntries(ids: List<Long>): List<MigrationEntry> {
        val customInfo = getEntryCustomInfo.awaitAll()
        return ids.mapNotNull { id ->
            val manga = getManga.await(id) ?: return@mapNotNull null
            val custom = customInfo[EntryId.Manga(id)]
            val summary = getChapterSummaryByMangaId.await(id)
            MigrationEntry(
                id = EntryId.Manga(id),
                title = manga.title,
                sourceKey = "${manga.source}",
                sourceName = sourceDisplayName("${manga.source}"),
                chapterCount = summary.chapterCount.toInt(),
                latestChapter = shownLatestChapter(summary.latestChapterNumber),
                cover = manga.asMangaCover(),
                payload = MigrationPayload.OfManga(manga),
                otherTitles = migrationOtherTitles(
                    manga.title,
                    custom,
                    migrationMemberTitles(id, manga.title, mergeManager.computeRelatedIds(id)) {
                        getManga.await(it)?.title
                    },
                ),
                hasCustomInfo = custom != null,
            )
        }
    }

    override suspend fun suggest(
        entry: MigrationEntry,
        sourceKey: String,
        tuning: MigrationTuning,
    ): MigrationCandidate? {
        val source = catalogueSource(sourceKey) ?: return null
        val engine = SmartSourceSearchEngine(tuning.extraQuery)
        val match = searchPrimaryThenFallback(
            entry.title,
            entry.otherTitles,
            single = { if (tuning.deepSearch) engine.deepSearch(source, it) else engine.regularSearch(source, it) },
            multi = { engine.multiTitleSearch(source, it, tuning.deepSearch) },
        ) ?: return null
        // The entry's own source stays searchable, but its identical listing is never a target.
        if (entry.isOwnListing(sourceKey, match.url)) return null
        val local = networkToLocalManga(listOf(match)).firstOrNull() ?: return null
        // Chapters, and only chapters: this source's match still has to be ranked against the other
        // sources' matches by chapter count, but a details fetch here would run for every probed
        // source. That top-up belongs to resolve, which runs once, on the target being committed.
        val _ = runCatchingCancellable { updateMangaFromRemote(local, fetchChapters = true).getOrThrow() }
        val chapters = getChaptersByMangaId.await(local.id)
        return local.toCandidate(sourceKey).withChapterCounts(chapters) { it.chapterNumber }
    }

    override suspend fun candidates(
        entry: MigrationEntry,
        query: String,
        sourceKey: String,
    ): List<MigrationCandidate> {
        val source = catalogueSource(sourceKey) ?: return emptyList()
        // Filtered before the store, which heals a stored row's cover even on a favourite: a search must
        // never write the entry's own row.
        val found = source.getSearchManga(1, query, source.getFilterList()).listedManga(source.id)
            .filterNot { entry.isOwnListing(sourceKey, it.url) }
        return networkToLocalManga(found).map { it.toCandidate(sourceKey) }
    }

    override suspend fun resolve(candidate: MigrationCandidate): ResolvedTarget? {
        val manga = (candidate.handle as? MangaCandidateHandle)?.manga ?: return null
        // A candidate straight from candidates() has no chapters locally, so counts would read as
        // unknown and the commit would migrate onto an unfetched row; a suggestion already has them
        // and skips the fetch. Best-effort: a failure still resolves, and the use case fetches again.
        var chapters = getChaptersByMangaId.await(manga.id)
        val fetched = chapters.isEmpty()
        if (fetched) {
            val _ = runCatchingCancellable { updateMangaFromRemote(manga, fetchChapters = true) }
            chapters = getChaptersByMangaId.await(manga.id)
        }
        // Neither a listing nor a chapter fetch carries the author, description and genres. Apart from the
        // chapters, so a details page that fails cannot cost the target its chapter list. Read again, since the
        // candidate may be older than the row and the update writes back what it is given.
        val current = getManga.await(manga.id) ?: manga
        if (!current.initialized || current.thumbnailUrl == null) {
            val _ = runCatchingCancellable { updateMangaFromRemote(current, fetchDetails = true) }
        }
        val refreshed = getManga.await(manga.id) ?: manga
        return ResolvedTarget(
            candidate = refreshed.toCandidate(candidate.sourceKey).withChapterCounts(chapters) { it.chapterNumber },
            // A fetch that produced nothing is not a sync: claiming it would make the engine skip
            // its compensating refresh and migrate onto an empty row when the source flaked here.
            syncedNow = fetched && chapters.isNotEmpty(),
        )
    }

    override suspend fun peekCounts(candidate: MigrationCandidate): MigrationCandidate? {
        val manga = (candidate.handle as? MangaCandidateHandle)?.manga ?: return null
        // Display only, and bounded to one read, which is what the seam asks of a peek and what the
        // novel side already does. Never resolve() here: merely tapping a candidate would cost two
        // network round trips AND permanently write chapter rows for an entry the user had not
        // committed to, multiplied by the row count on a bulk accept.
        val stored = getChaptersByMangaId.await(manga.id)
        if (stored.isNotEmpty()) return candidate.withChapterCounts(stored) { it.chapterNumber }
        val listed = listedChapters(candidate) ?: return null
        return candidate.copy(handle = MangaCandidateHandle(manga, WeakReference(listed)))
            .withChapterCounts(listed) { it.chapterNumber }
    }

    private suspend fun listedChapters(candidate: MigrationCandidate): List<Chapter>? {
        val handle = candidate.handle as MangaCandidateHandle
        handle.listed?.get()?.let { return it }
        val manga = handle.manga
        // Nothing stored yet: read the source's chapter list and count it, without writing any of it
        // back. The commit's own resolve() still does the fetch that has to persist.
        val source = catalogueSource(candidate.sourceKey) ?: return null
        val fetched = runCatchingCancellable {
            source.getMangaUpdate(manga.toSManga(), emptyList(), fetchDetails = false, fetchChapters = true).chapters
        }.getOrNull()
        return fetched?.toSourceChapters(manga, source)?.takeIf { it.isNotEmpty() }
    }

    override suspend fun previewChapters(pairs: List<Pair<MigrationEntry, MigrationCandidate>>) =
        pairs.migrationPreview(
            targetId = { (it.handle as MangaCandidateHandle).manga.id },
            load = getChaptersByMangaId::awaitMany,
            listed = { (it.handle as MangaCandidateHandle).listed?.get() },
            language = { sourceManager.getOrStub(it.toLong()).lang },
            convert = Chapter::forMigration,
        )

    override suspend fun storedCandidate(id: Long): MigrationCandidate? {
        val manga = getManga.await(id) ?: return null
        val chapters = getChaptersByMangaId.await(id)
        return manga.toCandidate("${manga.source}").withChapterCounts(chapters) { it.chapterNumber }
    }

    override fun savedFlags(): Set<MigrationDataFlag> {
        return sourcePreferences.migrationFlags.get().mapTo(HashSet()) { it.toNeutral() }
    }

    override fun persistFlags(flags: Set<MigrationDataFlag>) {
        sourcePreferences.migrationFlags.set(flags.mapTo(HashSet()) { it.toMangaFlag() })
    }

    override suspend fun applicableFlags(entries: List<MigrationEntry>): Set<MigrationDataFlag> {
        val withCustomInfo = entries.filter { it.hasCustomInfo }.mapTo(HashSet()) { it.id.rawId }
        // One query each for the batch: the notes option carries the character sheet, the glossary and the
        // translation settings too
        val ids = entries.map { it.id.rawId }
        val withSheet = characters.entriesWithSheet(StoredType.MANGA, ids)
        val withTranslation = carryTranslation.entriesWithAny(StoredType.MANGA, ids)
        return applicableFlagsOf(
            entries.mapNotNull { (it.payload as? MigrationPayload.OfManga)?.manga },
            hasCustomCover = { it.hasCustomCover(coverCache) },
            hasNotes = { it.notes.isNotBlank() || it.id in withSheet || it.id in withTranslation },
            hasDownloads = { downloadManager.getDownloadCount(it) > 0 },
            hasCustomInfo = { it.id in withCustomInfo },
        )
    }

    override suspend fun migrate(
        entry: MigrationEntry,
        target: MigrationCandidate,
        replace: Boolean,
        flags: Set<MigrationDataFlag>,
        targetJustSynced: Boolean,
    ) {
        val current = (entry.payload as? MigrationPayload.OfManga)?.manga ?: error("manga entry payload missing")
        val targetManga = (target.handle as? MangaCandidateHandle)?.manga ?: error("manga target handle missing")
        migrateManga(
            current,
            targetManga,
            replace,
            flags.mapTo(HashSet()) { it.toMangaFlag() },
            skipTargetRefresh = targetJustSynced,
        )
    }

    private suspend fun catalogueSource(key: String): CatalogueSource? {
        return key.toLongOrNull()?.let { sourceManager.get(it) } as? CatalogueSource
    }

    private fun Manga.toCandidate(sourceKey: String) = MigrationCandidate(
        sourceKey = sourceKey,
        title = title,
        chapterCount = null,
        key = "$sourceKey:$url",
        cover = asMangaCover(),
        inLibrary = favorite,
        handle = MangaCandidateHandle(this),
    )

    // Mapped by when, as the novel adapter does, so a flag an upstream sync adds fails the build here.
    private fun MigrationFlag.toNeutral(): MigrationDataFlag = when (this) {
        MigrationFlag.CHAPTER -> MigrationDataFlag.CHAPTER
        MigrationFlag.CATEGORY -> MigrationDataFlag.CATEGORY
        MigrationFlag.CUSTOM_COVER -> MigrationDataFlag.CUSTOM_COVER
        MigrationFlag.NOTES -> MigrationDataFlag.NOTES
        MigrationFlag.REMOVE_DOWNLOAD -> MigrationDataFlag.REMOVE_DOWNLOAD
        MigrationFlag.CUSTOM_INFO -> MigrationDataFlag.CUSTOM_INFO
    }

    private fun MigrationDataFlag.toMangaFlag(): MigrationFlag = when (this) {
        MigrationDataFlag.CHAPTER -> MigrationFlag.CHAPTER
        MigrationDataFlag.CATEGORY -> MigrationFlag.CATEGORY
        MigrationDataFlag.CUSTOM_COVER -> MigrationFlag.CUSTOM_COVER
        MigrationDataFlag.NOTES -> MigrationFlag.NOTES
        MigrationDataFlag.REMOVE_DOWNLOAD -> MigrationFlag.REMOVE_DOWNLOAD
        MigrationDataFlag.CUSTOM_INFO -> MigrationFlag.CUSTOM_INFO
    }
}
