package reikai.data.local

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import reikai.domain.chapter.changeHidden
import reikai.domain.chapter.hiddenChapterKey
import reikai.domain.chapter.movingHidden
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.local.MovedChapterFiles
import reikai.domain.manga.MangaPreferences
import reikai.domain.novel.NovelPreferences
import reikai.novel.local.LocalNovelSource
import reikai.translate.TranslationMoveCarry
import tachiyomi.source.local.LocalSource

/** Everything kept for a local chapter outside the database that a move carries: its hidden mark and its translation. */
@Inject
@ContributesBinding(AppScope::class)
class MovedChapterCarry(
    private val translation: TranslationMoveCarry,
    private val mangaPreferences: MangaPreferences,
    private val novelPreferences: NovelPreferences,
) : MovedChapterFiles by translation {

    override suspend fun landed(type: StoredType, moved: List<MovedChapter>) {
        val (hidden, source) = when (type) {
            StoredType.MANGA -> mangaPreferences.hiddenChapters() to LocalSource.ID.toString()
            StoredType.NOVELS -> novelPreferences.hiddenChapters() to LocalNovelSource.ID
        }
        val landing = moved.filter { it.fromUrl != it.toUrl }
            .associate { hiddenChapterKey(source, it.fromUrl) to hiddenChapterKey(source, it.toUrl) }
        hidden.changeHidden { it.movingHidden(landing) }
    }
}
