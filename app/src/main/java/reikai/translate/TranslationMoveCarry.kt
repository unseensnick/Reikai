package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.local.MovedChapterFiles
import reikai.novel.local.LocalNovelSource
import tachiyomi.source.local.LocalSource

/**
 * A local chapter's stored translation, carried wherever a local move takes its rows (Combine, Organize files,
 * Relink, their Undo), for both types: the storage folder finds it by its series' address and its own.
 */
@Inject
@ContributesBinding(AppScope::class)
class TranslationMoveCarry(private val files: TranslationFiles) : MovedChapterFiles {
    override suspend fun carry(type: StoredType, moved: List<MovedChapter>) = files.move(
        moved.map { at(type, it.fromOwner, it.fromSeries, it.fromUrl) to at(type, it.toOwner, it.toSeries, it.toUrl) },
    )

    // Its id and name name no file, so neither is read
    private fun at(type: StoredType, owner: Long, series: String, url: String) = when (type) {
        StoredType.MANGA -> TranslatedSeries.manga(owner, LocalSource.ID, series)
        StoredType.NOVELS -> TranslatedSeries.novel(owner, LocalNovelSource.ID, series)
    }.chapter(0L, "", url)
}
