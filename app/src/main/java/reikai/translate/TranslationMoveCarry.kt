package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.local.MovedChapterFiles

/**
 * A local chapter's stored translation, carried wherever a local move takes its rows (Combine, Organize files,
 * Relink, their Undo), for both types: the storage folder finds it by its series' address and its own. Through
 * [TranslationStorage], so a carry and a delete of the same chapter never meet half made.
 */
@Inject
@ContributesBinding(AppScope::class)
class TranslationMoveCarry(private val storage: TranslationStorage) : MovedChapterFiles {
    override suspend fun carry(type: StoredType, moved: List<MovedChapter>) = storage.carry(type, moved)
}
