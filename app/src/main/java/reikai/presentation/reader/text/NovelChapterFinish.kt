package reikai.presentation.reader.text

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.track.service.TrackPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import mihon.core.metro.AppCoroutineScope
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.library.StoredType
import reikai.domain.merge.ChapterUnit
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelCompletionLatch
import reikai.domain.novel.interactor.SetNovelReadStatus
import reikai.domain.novel.interactor.duplicatesOfFinished
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.track.TrackNovelChapter
import reikai.domain.reader.ChapterIncognito
import reikai.domain.reader.duplicatesOfRead
import reikai.domain.track.TrackedChapterNumber
import tachiyomi.domain.library.service.LibraryPreferences

/**
 * Finishing a chapter in a novel reader or read aloud, once ([NovelCompletionLatch]): the mark, what "mark
 * duplicate read" reaches, the tracker push, then the caller's trim behind the reader. Every novel
 * reader finishes through this one instance, so the readers cannot drift; manga's twin,
 * `ReaderViewModel.updateChapterProgressOnComplete`, is pinned to it by [duplicatesOfRead]. Keyed on
 * the chapter's own novel: a merged session reads several, and a fling finishes chapters of another
 * source than the one it lands on.
 */
@SingleIn(AppScope::class)
@Inject
class NovelChapterFinish(
    private val chapterRepo: NovelChapterRepository,
    private val setNovelReadStatus: SetNovelReadStatus,
    private val libraryPreferences: LibraryPreferences,
    private val trackPreferences: TrackPreferences,
    private val trackNovelChapter: TrackNovelChapter,
    private val trackedChapterNumber: TrackedChapterNumber,
    private val copyMarks: ChapterCopyMarkRepository,
    private val completion: NovelCompletionLatch,
    @AppCoroutineScope private val scope: CoroutineScope,
    private val context: Context,
) {

    /** Held for as long as the caller can finish chapters, see [NovelCompletionLatch.hold]. */
    fun hold(): AutoCloseable = completion.hold()

    /** [memberIds] are the merge group's novels, the chapter's own alone when ungrouped, and [stitch]
     *  the group's stored stitch. [incognito] is the caller's, which caches per source. [trimBehind]
     *  runs after the mark, so the chapter it retires is read. [readFromStart] says the reader went through it, which
     *  a tracker following rereads needs to tell one from a look back at how the last chapter ended. */
    suspend fun finish(
        chapter: NovelChapter,
        memberIds: List<Long>,
        stitch: List<ChapterUnit>,
        incognito: ChapterIncognito,
        readFromStart: Boolean = false,
        trimBehind: suspend () -> Unit,
    ) {
        if (!completion.claim(chapter.id)) return
        var marked = false
        try {
            val duplicates = chapterRepo.duplicatesOfFinished(
                chapter,
                memberIds,
                stitch,
                libraryPreferences,
                incognito,
                copyMarks.loadedMarks(StoredType.NOVELS),
            )
            // Without "delete after marked as read", as in Mihon's reader: the trim behind is the reader's rule.
            marked = setNovelReadStatus.awaitFinishedInReader(listOf(chapter) + duplicates) !is
                SetNovelReadStatus.Result.InternalError
        } finally {
            // Still unread here, so the next report of the end may finish it, and no tracker is told of it
            if (!marked) completion.release(listOf(chapter.id))
        }
        if (!marked) return
        // Launched, as manga's is: a finish runs under the reader's write lock, which crossings share.
        // A sibling's copy (a source chip, a History resume) sends the trunk's number.
        if (trackPreferences.autoUpdateTrack.get()) {
            scope.launch {
                val number = trackedChapterNumber.ofNovels(listOf(chapter)).single()
                val _ = trackNovelChapter.await(
                    context,
                    chapter.novelId,
                    number,
                    listOf(chapter),
                    finishedInReader = readFromStart,
                )
            }
        }
        trimBehind()
    }
}
