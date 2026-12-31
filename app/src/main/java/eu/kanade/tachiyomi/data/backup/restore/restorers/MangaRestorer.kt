package eu.kanade.tachiyomi.data.backup.restore.restorers

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupCustomInfo
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupMangaMergeGroup
import eu.kanade.tachiyomi.data.backup.models.BackupMangaSourceRef
import eu.kanade.tachiyomi.data.backup.models.BackupSearchMetadata
import eu.kanade.tachiyomi.data.backup.models.customInfo
import eu.kanade.tachiyomi.data.backup.models.evidence
import eu.kanade.tachiyomi.data.backup.models.toUrlReadingSession
import eu.kanade.tachiyomi.data.backup.models.withoutFallbackLanguage
import exh.metadata.metadata.base.FlatMetadata
import exh.metadata.sql.models.SearchMetadata
import exh.metadata.sql.models.SearchTag
import exh.metadata.sql.models.SearchTitle
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.toLocalDateTime
import reikai.data.backup.TranslationBackup
import reikai.data.backup.backedUpByOrder
import reikai.data.backup.backupCategoryIds
import reikai.data.backup.restoreCharacters
import reikai.data.backup.restoreLocalVolumes
import reikai.data.backup.restoredManualOrder
import reikai.domain.backup.ReleaseInput
import reikai.domain.backup.RestoredChapterState
import reikai.domain.backup.restoredNextUpdate
import reikai.domain.category.CategoryContentType
import reikai.domain.chapter.LocalVolumeRepository
import reikai.domain.chapter.LooseFiles
import reikai.domain.chapter.VolumePickRepository
import reikai.domain.character.CharacterRepository
import reikai.domain.entry.EntryId
import reikai.domain.entry.toCustomMangaInfo
import reikai.domain.library.ContentType
import reikai.domain.library.StoredType
import reikai.domain.merge.PrefEraGrouping
import reikai.domain.merge.RestoreMergeGroups
import reikai.translate.TranslatedSeries
import tachiyomi.domain.backup.model.RestoredHistory
import tachiyomi.domain.backup.model.RestoredManga
import tachiyomi.domain.backup.repository.RestoreRepository
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.manga.interactor.SetCustomMangaInfo
import kotlin.time.Clock

@Inject
class MangaRestorer(
    private val restoreRepository: RestoreRepository,
    private val getCategories: GetCategories,
    private val fetchInterval: FetchInterval,
    // RK --> the merge groups and older custom info a backup carries outside its entries
    private val getMangaByUrlAndSourceId: GetMangaByUrlAndSourceId,
    private val restoreMergeGroups: RestoreMergeGroups,
    private val setCustomMangaInfo: SetCustomMangaInfo,
    private val localVolumes: LocalVolumeRepository,
    private val volumePicks: VolumePickRepository,
    private val getFavorites: GetFavorites,
    private val characters: CharacterRepository,
    private val translationBackup: TranslationBackup,
    // RK <--
) {

    private val timeZone = TimeZoneContext.System.currentTimeZone()
    private val now = Clock.System.now().toLocalDateTime(timeZone)
    private val currentFetchWindow = fetchInterval.getWindow(now.date, timeZone)

    /**
     * Restores [backupMangas] all together, so either every one of them is restored or none is.
     */
    suspend fun restore(
        backupMangas: List<BackupManga>,
        backupCategories: List<BackupCategory>,
        keepLibraryCategories: Boolean = false, // RK
        reportConflicts: (Int) -> Unit = {}, // RK
        chapterLinks: (source: Long, links: Map<String, String>) -> Unit = { _, _ -> }, // RK
    ) {
        // RK: through the kernel the novel restore calls, since a universal row may share a manga row's name
        val categoryIdOf = backupCategoryIds(backupCategories.backedUpByOrder(), getCategories.await())

        val entries = backupMangas.map { backupManga ->
            // RK --> preserve positions until we know which addresses are still safe
            val encoded = (backupManga.chapters + backupManga.separateChapters).withoutFallbackLanguage()
            val chapters = encoded.map { it.toChapterImpl() }
            // RK <--
            RestoredManga(
                manga = backupManga.getMangaImpl(),
                chapters = chapters, // RK
                categoryIds = backupManga.categories.mapNotNull(categoryIdOf), // RK
                keepLibraryCategories = keepLibraryCategories, // RK
                history = backupManga.history.map {
                    val history = it.getHistoryImpl()
                    RestoredHistory(it.url, history.readAt, history.readDuration)
                },
                tracks = backupManga.tracking.map { it.getTrackImpl(timeZone) },
                excludedScanlators = backupManga.excludedScanlators,
                // RK --> adult gallery metadata and custom info, keyed to the restored id in the repository
                searchMetadata = (backupManga.searchMetadata ?: backupManga.flatMetadata?.toSearchMetadata())
                    ?.toFlatMetadata(),
                customInfo = backupManga.customInfo?.toCustomMangaInfo(mangaId = 0L),
                releases = chapters.mapIndexed { index, chapter ->
                    ReleaseInput(
                        chapter.url,
                        encoded[index].evidence(index >= backupManga.chapters.size),
                        RestoredChapterState(chapter.read, chapter.bookmark, chapter.lastPageRead.toLong()),
                        chapter.chapterNumber,
                        name = chapter.name,
                        pageCount = chapter.pageCount,
                        groups = chapter.scanlators,
                    )
                }.let {
                    translationBackup.checkAddresses(TranslatedSeries.manga(0, backupManga.source, backupManga.url), it)
                },
                activity = backupManga.releaseActivity,
                reportConflicts = reportConflicts,
                chapterLinks = { chapterLinks(backupManga.source, it) },
                readingSessions = backupManga.readingSessions.map { it.toUrlReadingSession() },
                manualOrder = backupManga.restoredManualOrder(categoryIdOf),
                chapterTombstones = backupManga.chapterTombstones.map { it.toChapterTombstone(Int.MAX_VALUE.toLong()) },
                // RK <--
            )
        }

        restoreRepository.restoreManga(entries) { manga ->
            fetchInterval.withFetchInterval(manga, now, timeZone, currentFetchWindow).apply {
                // RK: a next update still ahead is kept by the kernel the novel restore calls too
                nextUpdate = restoredNextUpdate(manga.nextUpdate, nextUpdate, currentFetchWindow)
            }
        }
        // RK --> a local series' volume order and names, by its folder, as the novel restore keeps them, and its
        // Loose files mode unless the device chose one of its own (the default stores no row)
        // Read only when a series carries a mode, since this runs once per restored series.
        val deviceLoose = if (backupMangas.any { it.looseFiles != null }) {
            localVolumes.loadedLooseFiles()
        } else {
            emptyMap()
        }
        backupMangas.forEach {
            it.restoreLocalVolumes(StoredType.MANGA, localVolumes, volumePicks, it.url)
            val mode = it.looseFiles
            if (mode != null && it.url !in deviceLoose) localVolumes.setLooseFiles(it.url, LooseFiles.of(mode))
        }
        // The character sheet and translation glossary and settings, by the restored id (restoreManga returns none)
        backupMangas.filter { it.characters.isNotEmpty() || translationBackup.carries(it) }.forEach {
            restoredId(it.source, it.url)?.let { id ->
                it.restoreCharacters(StoredType.MANGA, characters, id)
                translationBackup.restore(it, TranslatedSeries.manga(id, it.source, it.url))
            }
        }
        // RK <--
    }

    // RK --> merge groups and custom info restore

    /**
     * RK: materialize the backup's manga merge groups into the merge_group tables once the manga have
     * been restored (their ids differ from the source device). Members resolve from the backup's stable
     * {url, source} refs; the shared [RestoreMergeGroups] decides the rest. Call this AFTER the manga
     * loop completes. [ranked] groups, another app's merges, keep their member order as the user's own.
     */
    suspend fun restoreMerges(
        merges: List<BackupMangaMergeGroup>,
        prefEra: PrefEraGrouping<BackupMangaSourceRef>?,
        ranked: List<List<BackupMangaSourceRef>> = emptyList(),
    ) {
        restoreMergeGroups.fromBackup(ContentType.MANGA, merges.map { it.refs }, prefEra, ranked) {
            restoredId(it.source, it.url)
        }
    }

    // RK: the manga in this device's library, whose categories a restore keeping them leaves alone
    suspend fun libraryIds(): Set<Long> = getFavorites.await().mapTo(HashSet()) { it.id }

    // RK: the restored row a backup ref names, for the steps that run once every entry is back
    suspend fun restoredId(source: Long, url: String): Long? = getMangaByUrlAndSourceId.await(url, source)?.id

    // RK: an older root-list row for a series the backup does not list, applied when the device has it
    suspend fun restoreCustomInfo(source: Long, url: String, info: BackupCustomInfo) {
        getMangaByUrlAndSourceId.await(url, source)?.let { setCustomMangaInfo.restore(info.toCustomMangaInfo(it.id)) }
    }

    // RK: the id is a placeholder; the repository writes the rows under the restored entry's own
    private fun BackupSearchMetadata.toFlatMetadata() = FlatMetadata(
        metadata = SearchMetadata(
            mangaId = 0L,
            uploader = uploader,
            extra = extra,
            indexedExtra = indexedExtra,
            extraVersion = extraVersion,
        ),
        tags = tags.map {
            SearchTag(id = null, mangaId = 0L, namespace = it.namespace, name = it.name, type = it.type)
        },
        titles = titles.map { SearchTitle(id = null, mangaId = 0L, title = it.title, type = it.type) },
    )
    // RK <--
}
