package tachiyomi.domain.manga.interactor

import dev.zacsweers.metro.Inject
import reikai.domain.entry.restoredCustomInfo
import reikai.domain.entry.saveOrClear
import reikai.domain.entry.toCustomMangaInfo
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.repository.CustomMangaInfoRepository

@Inject
class SetCustomMangaInfo(
    private val repository: CustomMangaInfoRepository,
) {

    /**
     * Persist the override, or clear it when nothing is set (Reset to source). Suspends until the write
     * lands so an edit survives an immediate process death; the observing flow then re-emits and the
     * screen updates on its own (no manual state poke, no `mangas`-row bump).
     */
    suspend fun set(info: CustomMangaInfo) {
        info.saveOrClear(write = { repository.set(info) }, clear = { repository.delete(info.mangaId) })
    }

    /** A backup's row folded under the device's by [restoredCustomInfo], pinned by BackupCustomInfoConformanceTest. */
    suspend fun restore(info: CustomMangaInfo) {
        set(restoredCustomInfo(info, repository.getByMangaId(info.mangaId)).toCustomMangaInfo(info.mangaId))
    }
}
