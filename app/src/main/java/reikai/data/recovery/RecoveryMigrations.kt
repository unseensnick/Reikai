package reikai.data.recovery

import mihon.core.migration.Migration
import mihon.core.migration.migrations.ChapterNameFoldMigration
import mihon.core.migration.migrations.LocalSeriesLanguageMigration
import mihon.core.migration.migrations.MergedDuplicateCarryMigration
import mihon.core.migration.migrations.MergedGroupCategoriesMigration
import mihon.core.migration.migrations.MergedViewerFlagsMigration
import mihon.core.migration.migrations.MigrateNovelCustomCoverKeysMigration
import mihon.core.migration.migrations.NovelDownloadRekeyMigration

/** Restoring a database rewinds neither preferences nor files. Only replay work based on the saved rows alone. */
internal class RecoveryMigrations(
    current: Int,
    saved: Int,
    target: Int,
    all: Set<Migration>,
) {
    private val upgrade = current in 1 until target && saved in 1..current

    val migrations = all.filter { step ->
        val version = step.version.toInt()
        when {
            step.isAlways -> upgrade
            saved <= 0 || version !in (saved + 1)..target -> false
            // The restored ids cannot establish which files still belong to these rows.
            step is MergedDuplicateCarryMigration || step is MigrateNovelCustomCoverKeysMigration ||
                step is NovelDownloadRekeyMigration -> false
            // The last only marks the languages to read from the files again, as older rows name none.
            step is MergedGroupCategoriesMigration || step is MergedViewerFlagsMigration ||
                step is LocalSeriesLanguageMigration -> true
            else -> upgrade && version > current
        }
    }

    // The no-op strategy has no completion callback. App persists its marker explicitly.
    val old = if (migrations.isEmpty() && saved <= target) target else saved

    // A derived index is safe to rebuild even with a missing marker. The recovery marker owns the retry,
    // so a replay must neither set nor clear the preference used by a normal upgrade.
    val rebuild = all.filterIsInstance<ChapterNameFoldMigration>().singleOrNull()?.takeIf {
        it.version.toInt() in (saved + 1)..target && it !in migrations
    }
}
