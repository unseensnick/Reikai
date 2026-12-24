package eu.kanade.domain.chapter.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.domain.download.interactor.DeleteDownload
import logcat.LogPriority
import reikai.domain.entry.EntryId // RK
import reikai.domain.manga.DropUnreadProgress // RK
import reikai.domain.track.source.ChapterWrite // RK
import reikai.domain.track.source.SourceTrackerDispatcher // RK
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository

@Inject
class SetReadStatus(
    private val downloadPreferences: DownloadPreferences,
    private val deleteDownload: DeleteDownload,
    private val mangaRepository: MangaRepository,
    private val chapterRepository: ChapterRepository,
    private val sourceTracker: SourceTrackerDispatcher, // RK
    private val dropUnreadProgress: DropUnreadProgress, // RK
) {

    private val mapper = { chapter: Chapter, read: Boolean ->
        ChapterUpdate(chapter.id) {
            this.read = read
            if (!read) lastPageRead = 0
        }
    }

    // RK --> keepDownloaded: chapters the reader has open, whose pages may still load from their download, are
    // not removed
    suspend fun await(
        read: Boolean,
        vararg chapters: Chapter,
        keepDownloaded: Set<Long> = emptySet(),
    ): Result {
        // RK <--
        val chaptersToUpdate = chapters.filter {
            when (read) {
                true -> !it.read
                false -> it.read || it.lastPageRead > 0
            }
        }
        if (chaptersToUpdate.isEmpty()) {
            return Result.NoChapters
        }

        try {
            chapterRepository.updateAll(
                chaptersToUpdate.map { mapper(it, read) },
            )
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            return Result.InternalError(e)
        }

        // RK: an extension that syncs to its own site hears which chapters changed
        sourceTracker.readStateWritten(
            read,
            chaptersToUpdate.map {
                ChapterWrite(EntryId.Manga(it.mangaId), it.id, it.read)
            },
        )
        // RK: as novels do; a chapter merely started was never sent to a tracker
        if (!read) dropUnreadProgress.launch(chaptersToUpdate.filter { it.read })

        if (read && downloadPreferences.removeAfterMarkedAsRead.get()) {
            chaptersToUpdate
                .filter { it.id !in keepDownloaded } // RK
                // Chapters here still carry their pre-update read state; downstream
                // deletion filtering (excluded categories) relies on the new state.
                .map { it.copy(read = true) }
                .groupBy { it.mangaId }
                .forEach { (mangaId, chapters) ->
                    deleteDownload.awaitAll(
                        manga = mangaRepository.getMangaById(mangaId),
                        chapters = chapters.toTypedArray(),
                    )
                }
        }

        return Result.Success
    }

    suspend fun await(mangaId: Long, read: Boolean): Result =
        await(
            read = read,
            chapters = chapterRepository
                .getChapterByMangaId(mangaId)
                .toTypedArray(),
        )

    suspend fun await(manga: Manga, read: Boolean) =
        await(manga.id, read)

    sealed interface Result {
        data object Success : Result
        data object NoChapters : Result
        data class InternalError(val error: Throwable) : Result
    }
}
