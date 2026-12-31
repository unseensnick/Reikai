package mihon.domain.source.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.domain.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.domain.manga.model.hasCustomCover
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.datetime.LocalDate
import logcat.LogPriority
import mihon.domain.source.models.RemoteMangaUpdate
import reikai.domain.entry.sourceDetails
import reikai.domain.library.StoredType
import reikai.domain.local.LocalSeriesBlockedException
import reikai.domain.local.LocalSeriesLocks
import reikai.domain.local.lockedAtCurrentAddress
import reikai.domain.source.keptCover
import reikai.domain.source.keptDescription
import reikai.domain.source.keptDetail
import reikai.domain.source.keptGenres
import reikai.domain.source.keptStatus
import reikai.domain.source.refreshedCover
import reikai.domain.source.refreshedTitle
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaRemoteUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.isLocal
import kotlin.time.Clock
import kotlin.time.Instant

@Inject
class UpdateMangaFromRemote(
    private val sourceManager: SourceManager,
    private val chapterRepository: ChapterRepository,
    private val mangaRepository: MangaRepository,
    private val syncChaptersWithSource: SyncChaptersWithSource,
    private val coverCache: CoverCache,
    private val libraryPreferences: LibraryPreferences,
    private val downloadManager: DownloadManager,
    private val seriesLocks: LocalSeriesLocks, // RK
) {
    suspend operator fun invoke(
        manga: Manga,
        fetchDetails: Boolean = false,
        fetchChapters: Boolean = false,
        manualFetch: Boolean = false,
        fetchWindow: ClosedRange<LocalDate>? = null,
    ): Result<RemoteMangaUpdate> {
        val source = sourceManager.getOrStub(manga.source)
        return invoke(
            source = source,
            manga = manga,
            fetchDetails = fetchDetails,
            fetchChapters = fetchChapters,
            manualFetch = manualFetch,
            fetchWindow = fetchWindow,
        )
    }

    suspend operator fun invoke(
        source: Source,
        manga: Manga,
        fetchDetails: Boolean = false,
        fetchChapters: Boolean = false,
        manualFetch: Boolean = false,
        fetchWindow: ClosedRange<LocalDate>? = null,
        updateDetails: Boolean = fetchDetails, // RK: migration probes still fetch only chapters
        // RK --> a local series' listing and its row sync run under the series' lock as one, so a move of its
        // files cannot land between them and have the sync write rows for files that moved; the body below is
        // upstream's but for its own islands
    ): Result<RemoteMangaUpdate> = underSeriesLock(source, manga) { current ->
        refresh(source, current, fetchDetails, fetchChapters, manualFetch, fetchWindow, updateDetails)
    }

    private suspend fun refresh(
        source: Source,
        given: Manga,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
        manualFetch: Boolean,
        fetchWindow: ClosedRange<LocalDate>?,
        updateDetails: Boolean,
    ): Result<RemoteMangaUpdate> = withIOContext {
        try {
            // A library update may hold an old row. Keep the latest stored details when only chapters should change.
            val manga = mangaRepository.getMangaById(given.id)
            // RK <--
            val chapters = chapterRepository.getChapterByMangaId(manga.id)
                .sortedBy { it.sourceOrder }
            val update = source.getMangaUpdate(
                manga = manga.toSManga(),
                chapters = chapters.map(Chapter::toSChapter),
                fetchDetails = fetchDetails,
                fetchChapters = fetchChapters,
            )

            // Each asks the source, so each is read once, and both have to arrive before anything is written
            val (remoteManga, sourceChapters) = coroutineScope {
                val listed = async { update.chapters() }
                update.manga() to listed.await()
            }

            // RK --> Keep details-only and empty-list responses independent. For a real list, check
            // the chapters before changing a title, moving its folder or advancing the source cursor.
            suspend fun storeDetails() {
                if (updateDetails) {
                    awaitUpdateFromSource(manga, remoteManga, manualFetch)
                } else if (remoteManga.memo != manga.memo) {
                    mangaRepository.updateRemoteMemo(manga.id, remoteManga.memo)
                }
            }
            if (!fetchChapters || sourceChapters.isEmpty()) storeDetails()
            val newChapters = if (fetchChapters) {
                syncChaptersWithSource.await(
                    rawSourceChapters = sourceChapters,
                    manga = manga,
                    source = source,
                    manualFetch = manualFetch,
                    fetchWindow = fetchWindow,
                    beforeWrite = {
                        if (sourceChapters.isNotEmpty()) storeDetails()
                        mangaRepository.getMangaById(manga.id)
                    },
                )
            } else {
                emptyList()
            }
            // RK <--
            val updatedManga = mangaRepository.getMangaById(manga.id)

            Result.success(RemoteMangaUpdate(manga = updatedManga, newChapters = newChapters))
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            Result.failure(e)
        } catch (e: LinkageError) { // RK
            // RK: an extension built against a class or method the app no longer ships throws a
            //     LinkageError, which the catch above misses. Wrapped as an Exception because every
            //     caller handles failures that way, so a broken extension fails its series, not the app.
            logcat(LogPriority.ERROR, e)
            Result.failure(Exception(e.toString(), e))
        }
    }

    // RK --> the series is the folder the manga's url names, its address read again once its lock is held, since an
    // organize or relink it waited behind may have moved it; any other source holds nothing on disk. A series waiting for an
    // organize's repair fails its refresh, as an unreadable folder does.
    private suspend fun underSeriesLock(
        source: Source,
        manga: Manga,
        refresh: suspend (Manga) -> Result<RemoteMangaUpdate>,
    ): Result<RemoteMangaUpdate> = if (source.isLocal()) {
        try {
            lockedAtCurrentAddress(
                manga,
                Manga::url,
                { held ->
                    mangaRepository.getMangaById(held.id).url.takeIf { it != held.url }?.let { held.copy(url = it) }
                        ?: held
                },
                { url, block -> seriesLocks.withSeries(StoredType.MANGA, url, block) },
                refresh,
            )
        } catch (e: LocalSeriesBlockedException) {
            Result.failure(e)
        }
    } else {
        refresh(manga)
    }
    // RK <--

    @IgnorableReturnValue
    private suspend fun awaitUpdateFromSource(
        localManga: Manga,
        remoteManga: SManga,
        manualFetch: Boolean,
    ): Boolean {
        val remoteTitle = remoteManga.title

        // if the manga isn't a favorite (or 'update titles' preference is enabled), set its title from source and update in db
        // RK: the rule is shared with the novel refresh
        val title = refreshedTitle(remoteTitle, localManga.favorite, libraryPreferences.updateMangaTitles.get())

        val thumbnailUrl = keptCover(null, remoteManga.thumbnail_url) // RK: nor a placeholder

        // RK --> the rule is shared with the novel refresh
        val cover = refreshedCover(localManga.thumbnailUrl, thumbnailUrl, manualFetch, localManga.isLocal()) {
            localManga.hasCustomCover(coverCache)
        }
        if (cover.deletesCachedFile) coverCache.deleteFromCache(localManga, false)
        val coverLastModified = Clock.System.now().takeIf { cover.stamps }
        // RK <--

        suspend fun write(title: String?) = mangaRepository.updateRemote( // RK
            MangaRemoteUpdate(
                id = localManga.id,
                title = title,
                coverLastModified = coverLastModified,
                // RK --> a blank detail or an unknown status keeps the stored one, the rule novels follow
                author = keptDetail(null, remoteManga.author),
                artist = keptDetail(null, remoteManga.artist),
                description = keptDescription(
                    localManga.description,
                    remoteManga.description,
                    remoteManga.sourceDetails(),
                ),
                genre = keptGenres(null, remoteManga.genres),
                thumbnailUrl = thumbnailUrl,
                status = keptStatus(localManga.status, remoteManga.status.toLong()),
                // RK <--
                updateStrategy = remoteManga.update_strategy,
                initialized = true,
                memo = remoteManga.memo,
                details = remoteManga.sourceDetails().over(localManga.details), // RK
            ),
        )
        // RK --> defer just the title when a retained download needs the existing folder
        if (title == null || title == localManga.title) return write(title)
        return downloadManager.renameManga(localManga, title) { write(title) } ?: write(null)
        // RK <--
    }
}
