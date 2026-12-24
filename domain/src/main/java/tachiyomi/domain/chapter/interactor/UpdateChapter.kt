package tachiyomi.domain.chapter.interactor

import dev.zacsweers.metro.Inject
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.repository.ChapterRepository

@Inject
class UpdateChapter(
    private val chapterRepository: ChapterRepository,
) {

    // RK --> both answer whether the write landed, which a finish in the reader rests its tracker push on
    @IgnorableReturnValue
    suspend fun await(chapterUpdate: ChapterUpdate): Boolean {
        try {
            chapterRepository.update(chapterUpdate)
            return true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            return false
        }
    }

    @IgnorableReturnValue
    suspend fun awaitAll(chapterUpdates: List<ChapterUpdate>): Boolean {
        try {
            chapterRepository.updateAll(chapterUpdates)
            return true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            return false
        }
    }
    // RK <--
}
