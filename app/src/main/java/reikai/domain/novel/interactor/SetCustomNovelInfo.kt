package reikai.domain.novel.interactor

import dev.zacsweers.metro.Inject
import reikai.domain.entry.restoredCustomInfo
import reikai.domain.entry.saveOrClear
import reikai.domain.entry.toCustomNovelInfo
import reikai.domain.novel.model.CustomNovelInfo
import reikai.domain.novel.repository.CustomNovelInfoRepository

@Inject
class SetCustomNovelInfo(
    private val repository: CustomNovelInfoRepository,
) {

    /**
     * Persist the override, or clear it when nothing is set (Reset to source). Suspends until the write
     * lands; the observing flow then re-emits and the screen updates on its own.
     */
    suspend fun set(info: CustomNovelInfo) {
        info.saveOrClear(write = { repository.set(info) }, clear = { repository.delete(info.novelId) })
    }

    /** A backup's row folded under the device's by [restoredCustomInfo], pinned by BackupCustomInfoConformanceTest. */
    suspend fun restore(info: CustomNovelInfo) {
        set(restoredCustomInfo(info, repository.getByNovelId(info.novelId)).toCustomNovelInfo(info.novelId))
    }
}
