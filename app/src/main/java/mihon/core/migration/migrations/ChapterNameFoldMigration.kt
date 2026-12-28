package mihon.core.migration.migrations

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import reikai.data.ChapterNameFoldBackfill
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

/**
 * Folds the names of chapters stored before 88.sqm, so the library's `chapter:` search finds them in any case.
 * The migration only marks the backfill owed, since startup waits on the chain and a library of non-ASCII names
 * takes seconds; App runs [resumeBackfill] after the chain at every launch, and the mark clears only once the
 * backfill finishes, so a kill part way reruns it. A row it has not reached yet is searched as before.
 */
@Inject
@ContributesIntoSet(AppScope::class)
class ChapterNameFoldMigration(
    private val backfill: ChapterNameFoldBackfill,
    preferenceStore: PreferenceStore,
) : Migration {
    override val version: Float = 213f

    private val owed = preferenceStore.getBoolean(Preference.appStateKey("chapter_name_fold_owed"), false)

    override suspend fun invoke(migrationContext: MigrationContext): Boolean {
        owed.set(true)
        return true
    }

    internal suspend fun rebuildIndex() = backfill.run()

    suspend fun resumeBackfill() {
        if (!owed.get()) return
        rebuildIndex()
        owed.set(false)
    }
}
