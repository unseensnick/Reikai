package eu.kanade.domain.chapter.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.domain.manga.interactor.GetExcludedScanlators
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import kotlinx.coroutines.NonCancellable // RK
import kotlinx.coroutines.withContext // RK
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import reikai.data.manga.toSourceChapters
import reikai.domain.chapter.ArrivingChapter
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.ChapterRecovery
import reikai.domain.chapter.ChapterRefreshDeferred
import reikai.domain.chapter.HiddenChapterCarry
import reikai.domain.chapter.LocalChapterTombstones
import reikai.domain.chapter.RecoveryPreferences
import reikai.domain.chapter.RemoteRefresh
import reikai.domain.chapter.StoredChapter
import reikai.domain.chapter.SyncedChapter
import reikai.domain.chapter.appliedTo
import reikai.domain.chapter.applyArrivals
import reikai.domain.chapter.chapterArrivals
import reikai.domain.chapter.commitRefresh
import reikai.domain.chapter.confirmLocalRemovals
import reikai.domain.chapter.foundRelease
import reikai.domain.chapter.groupsExcluded
import reikai.domain.chapter.prepareRefresh
import reikai.domain.library.ReleaseInterval
import reikai.domain.library.StoredType
import reikai.translate.TranslationLinks
import reikai.translate.around
import tachiyomi.domain.chapter.interactor.ShouldUpdateDbChapter
import tachiyomi.domain.chapter.interactor.tellsMoreThan // RK
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterRemoteUpdate
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.source.local.isLocal
import kotlin.time.Clock
import kotlin.time.Instant

@Inject
class SyncChaptersWithSource(
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val chapterRepository: ChapterRepository,
    private val shouldUpdateDbChapter: ShouldUpdateDbChapter,
    private val updateManga: UpdateManga,
    private val getExcludedScanlators: GetExcludedScanlators,
    private val libraryPreferences: LibraryPreferences,
    private val chapterNumberOverrides: ChapterNumberOverrideRepository, // RK
    private val chapterCopyMarks: ChapterCopyMarkRepository, // RK
    private val localTombstones: LocalChapterTombstones, // RK
    private val hiddenCarry: HiddenChapterCarry, // RK
    private val recovery: (() -> ChapterRecovery)? = null, // RK
    private val recoveryPreferences: (() -> RecoveryPreferences)? = null, // RK
    private val translationLinks: (() -> TranslationLinks)? = null, // RK
) {

    /**
     * Method to synchronize db chapters with source ones
     *
     * @param rawSourceChapters the chapters from the source.
     * @param manga the manga the chapters belong to.
     * @param source the source the manga belongs to.
     * @return Newly added chapters
     */
    suspend fun await(
        rawSourceChapters: List<SChapter>,
        manga: Manga,
        source: Source,
        manualFetch: Boolean = false,
        fetchWindow: ClosedRange<LocalDate>? = null,
        beforeWrite: suspend () -> Manga? = { null }, // RK: commit details only after admission, and hand back the row
    ): List<Chapter> {
        if (rawSourceChapters.isEmpty() && !source.isLocal()) {
            throw NoChaptersException()
        }

        val timeZone = TimeZoneContext.System.currentTimeZone()
        val now = Clock.System.now().toLocalDateTime(timeZone)
        val nowInstant = now.toInstant(timeZone)

        // RK --> the prepare hook, both url dedupes and number recognition run in toSourceChapters, the
        // list as a sync stores it, which the migration count peek reads too. A number the user corrected
        // replaces the source's, by the rule the novel sync applies too.
        val overrides = chapterNumberOverrides.getByOwner(StoredType.MANGA, manga.id)
        val dbChapters = chapterRepository.getChapterByMangaId(manga.id)
        val dbChaptersByUrl = dbChapters.associateBy { it.url }
        val isLocal = source.isLocal()
        val conflicts = mutableSetOf<String>()
        val listed = rawSourceChapters.toSourceChapters(
            manga,
            source,
            conflicts.takeIf { !isLocal },
            stored = { isLocal || it in dbChaptersByUrl },
        )
        val overridden = overrides.appliedTo(
            listed,
            urlOf = { it.url },
            numberOf = { it.chapterNumber },
            withNumber = { chapter, number -> chapter.copy(chapterNumber = number) },
        )
        val sourceChapters = overridden.chapters
        val sourceUrls = sourceChapters.mapTo(mutableSetOf()) { it.url }
        // Local group members whose folder is inaccessible keep their rows.
        if (listed.isEmpty() && conflicts.isNotEmpty()) throw ChapterRefreshDeferred()
        val unlisted = dbChapters.filterNot { it.url in sourceUrls || it.url in conflicts }
        val remote = overridden.prepareRefresh(
            isLocal, recovery, StoredType.MANGA, manga.id, manga.source.toString(), manga.url, true,
            unlisted, dbChaptersByUrl, overrides,
            { it.id }, { it.url }, { it.name }, { it.chapterNumber }, { it.scanlators }, { it.sourceOrder },
            credit = { it.scanlator },
            match = { it.match },
            recoveryPreferences = recoveryPreferences.takeIf { conflicts.isEmpty() },
        )
        val removedChapters = localTombstones.confirmLocalRemovals(
            StoredType.MANGA,
            isLocal,
            manga.url,
            unlisted,
            sourceUrls,
        ) { it.toSyncedChapter() }
        // A new series title has just moved the download folder.
        val stored = beforeWrite() ?: manga
        val corrections = overridden.moved.filterNot {
            remote?.skip(it.url) == true || remote?.replace(it.url) == true ||
                // Its number is read from the label that lost a part of it
                remote?.keepLabel(it.url) == true
        }
        // Learned apart from the changes below, or the first refresh after an update would mark every series as updated
        val supplied = buildMap {
            for (chapter in sourceChapters) {
                val number = chapter.suppliedNumber ?: continue
                if (remote?.holds(chapter.url) == true) continue
                if (dbChaptersByUrl[chapter.url]?.suppliedNumber != number) put(chapter.url, number)
            }
        }
        // RK <--

        val newChapters = mutableListOf<Chapter>()
        val updatedChapters = mutableListOf<ChapterRemoteUpdate>()
        val downloadRenames = mutableListOf<Pair<Chapter, Chapter>>() // RK

        for (incoming in sourceChapters) { // RK: already prepared and recognized
            if (remote?.skip(incoming.url) == true) continue // RK
            val dbChapter = dbChaptersByUrl[incoming.url]?.takeUnless { remote?.replace(incoming.url) == true }
            // RK --> Missing credits on a partial listing must not rename downloads or change exclusions.
            val sourceNumber = remote?.sourceNumber(incoming.url)
            val chapter = if (sourceNumber != null) {
                incoming.copy(chapterNumber = sourceNumber)
            } else if (dbChapter != null && remote?.keepLabel(incoming.url) == true) {
                dbChapter.copy(
                    sourceOrder = incoming.sourceOrder,
                    dateUpload =
                    incoming.dateUpload ?: dbChapter.dateUpload,
                    match = dbChapter.match.copy(language = incoming.match.language ?: dbChapter.match.language),
                    details = incoming.details,
                    memo = incoming.memo,
                )
            } else if (incoming.scanlators.isEmpty() && dbChapter?.scanlator != null) {
                incoming.copy(scanlator = dbChapter.scanlator, scanlators = dbChapter.scanlators)
            } else {
                incoming
            }
            // RK <--

            if (dbChapter == null) {
                newChapters.add(chapter) // RK: chapterArrivals fills a missing upload date
            } else {
                if (shouldUpdateDbChapter.await(dbChapter, chapter)) {
                    val shouldRenameChapter = downloadProvider.isChapterDirNameChanged(dbChapter, chapter) &&
                        downloadManager.isChapterDownloaded(
                            dbChapter.name,
                            dbChapter.scanlator,
                            dbChapter.url,
                            stored.title, // RK
                            manga.source,
                        )

                    if (shouldRenameChapter) {
                        // RK: recovery must claim the original names before a rename can reuse them.
                        downloadRenames += dbChapter to chapter.copy(id = dbChapter.id, mangaId = manga.id)
                    }

                    updatedChapters.add(
                        ChapterRemoteUpdate(
                            id = dbChapter.id,
                            name = chapter.name,
                            chapterNumber = chapter.chapterNumber,
                            scanlator = chapter.scanlator, // RK: display credit
                            scanlators = chapter.scanlators,
                            sourceOrder = chapter.sourceOrder,
                            dateUpload = chapter.dateUpload,
                            memo = chapter.memo,
                            // RK -->
                            details = chapter.details,
                            language = chapter.match.language,
                            // RK <--
                        ),
                    )
                }
            }
        }

        // The source no longer lists these, so their queued downloads could only fail
        removedChapters.mapNotNull { downloadManager.getQueuedDownloadOrNull(it.id) }
            .takeIf { it.isNotEmpty() }
            ?.let { downloadManager.cancelQueuedDownloads(it) }

        // Return if there's nothing to add, delete, or update to avoid unnecessary db transactions.
        // RK --> Retaining or restoring a release is itself a change.
        if (newChapters.isEmpty() && removedChapters.isEmpty() && updatedChapters.isEmpty() &&
            remote?.changed != true
        ) {
            chapterNumberOverrides.updateSourceNumbers(StoredType.MANGA, manga.id, corrections)
            chapterRepository.keepSuppliedNumbers(manga.id, supplied)
            // RK <--
            // RK: the re-predict rule is ReleaseInterval's, which the novel sync calls too
            if (ReleaseInterval.needsPrediction(manualFetch, manga.fetchInterval, manga.nextUpdate, fetchWindow)) {
                updateManga.awaitUpdateFetchInterval(
                    manga,
                    timeZone,
                    now,
                    fetchWindow,
                )
            }
            return emptyList()
        }

        // RK --> the arrival rules are a kernel the novel sync calls too
        val markDuplicateAsRead = libraryPreferences.markDuplicateReadChapterAsRead.get()
            .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_NEW)
        // The user's copy marks bend the rule as they do in the reader; read only when the rule runs.
        val marks = if (markDuplicateAsRead) {
            chapterCopyMarks.loadedMarks(StoredType.MANGA, manga.id)
        } else {
            emptyMap()
        }
        // Sources MUST return the chapters from most to less recent, which the fetch dates rely on.
        val arrivals = chapterArrivals(
            added = newChapters.map {
                ArrivingChapter(
                    it.chapterNumber,
                    it.read || (markDuplicateAsRead && marks[it.url] == null && remote?.carryRead(it.url) == true),
                    it.bookmark,
                    it.dateUpload,
                    it.name,
                    it.scanlator,
                    marks[it.url],
                    allowDuplicate = remote?.keepUnread(it.url) != true,
                    quiet = remote?.quiet(it.url) == true,
                    match = it.match,
                )
            },
            stored = sourceChapters.mapNotNull {
                if (remote?.skip(it.url) == true || remote?.replace(it.url) == true) return@mapNotNull null
                val existing = dbChaptersByUrl[it.url] ?: return@mapNotNull null
                val label = if (remote?.keepLabel(it.url) == true) existing else it
                StoredChapter(
                    label.chapterNumber,
                    existing.read,
                    name = label.name,
                    scanlator = it.scanlator ?: existing.scanlator,
                    mark = marks[it.url],
                    match = existing.match,
                )
            },
            markDuplicateAsRead = markDuplicateAsRead,
            now = nowInstant,
        )
        val changedOrDuplicateReadUrls = mutableSetOf<String>()
        val toAdd = newChapters.applyArrivals(arrivals, changedOrDuplicateReadUrls, Chapter::url) { chapter, arrival ->
            chapter.copy(
                dateFetch = arrival.dateFetch,
                dateUpload = arrival.dateUpload,
                read = arrival.read,
                bookmark = arrival.bookmark,
            )
        }
        // RK <--

        // RK --> a local series keeps a removed chapter's reading state and gives it back when the chapter
        // returns, in the write's own transaction; a chapter that came back is not new, as the novel sync rules
        val revived = withContext(NonCancellable) {
            val result = translationLinks.around(StoredType.MANGA, manga.id) {
                localTombstones.around(
                    StoredType.MANGA,
                    manga.id,
                    isLocal,
                    removed = removedChapters.map { it.toSyncedChapter() },
                    arriving = toAdd.map { it.toSyncedChapter() },
                ) {
                    remote.commitRefresh { held ->
                        changedOrDuplicateReadUrls += held
                        chapterNumberOverrides.updateSourceNumbers(StoredType.MANGA, manga.id, corrections)
                        chapterRepository.updateFromRemote(
                            removedIds = removedChapters.map { it.id },
                            added = if (held.isEmpty()) {
                                toAdd
                            } else {
                                toAdd + sourceChapters.filter { it.url in held }.map {
                                    it.copy(
                                        dateFetch = nowInstant,
                                        read = false,
                                        bookmark = false,
                                        chapterNumber = remote?.sourceNumber(it.url) ?: it.chapterNumber,
                                    )
                                }
                            },
                            updated = updatedChapters + remote.sourceDataOfMoved(manga.id, sourceChapters, held),
                        )
                    }
                }
            }
            hiddenCarry.revived(StoredType.MANGA, manga.source.toString(), result.origins)
            downloadRenames.forEach { (old, next) -> downloadManager.renameChapter(source, stored, old, next) }
            result
        }
        val added = revived.result
        chapterRepository.keepSuppliedNumbers(manga.id, supplied)
        changedOrDuplicateReadUrls += revived.urls
        // RK <--

        val excludedScanlators = getExcludedScanlators.await(manga.id).toHashSet()

        // RK: the found-release rule is ChapterArrivals' foundRelease, which the novel sync calls too
        val foundRelease = foundRelease(
            hadChapters = dbChapters.isNotEmpty(),
            arrivals = newChapters.zip(arrivals)
                .filter { (chapter, _) ->
                    // RK: same unknown and joint groups as the chapter list
                    !groupsExcluded(chapter.scanlators, chapter.match.language, excludedScanlators) &&
                        chapter.url !in revived.urls &&
                        remote?.quiet(chapter.url) != true
                }
                .map { (_, arrival) -> arrival },
        )

        // Set this manga as updated since chapters were changed
        // Note that last_update actually represents last time the chapter list changed at all
        updateManga.awaitUpdateFetchIntervalAndLastUpdate(manga, timeZone, now, fetchWindow, foundRelease)

        return added.filterNot {
            // RK: notifications and downloads use the same rule
            it.url in changedOrDuplicateReadUrls || groupsExcluded(it.scanlators, it.match.language, excludedScanlators)
        }
    }

    private fun Chapter.toSyncedChapter() = SyncedChapter(id, url) // RK

    // RK --> a chapter moved to a new link keeps its row, but the source's own data belongs to the link
    private suspend fun RemoteRefresh?.sourceDataOfMoved(
        mangaId: Long,
        listed: List<Chapter>,
        held: Set<String>,
    ): List<ChapterRemoteUpdate> {
        val moved = listed.filter { this?.moved(it.url) == true && it.url !in held }.associateBy { it.url }
        if (moved.isEmpty()) return emptyList()
        return chapterRepository.getChapterByMangaId(mangaId).mapNotNull { row ->
            val listing = moved[row.url]?.takeIf { it.memo != row.memo || it.tellsMoreThan(row) }
                ?: return@mapNotNull null
            ChapterRemoteUpdate(
                id = row.id,
                name = row.name,
                scanlator = row.scanlator,
                chapterNumber = row.chapterNumber,
                dateUpload = row.dateUpload,
                sourceOrder = row.sourceOrder,
                memo = listing.memo,
                scanlators = row.scanlators,
                details = listing.details,
                language = listing.match.language,
            )
        }
    }
    // RK <--
}
