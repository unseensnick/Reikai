package mihon.core.migration.migrations

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import reikai.domain.translate.EntryTranslationSettingsRepository
import reikai.domain.translate.TranslationPreferences

/**
 * Older settings can store Improve English wording in the translation prompt column.
 * Only the saved prompt's rewrite flag tells the two apart.
 */
@Inject
@ContributesIntoSet(AppScope::class)
class ImprovePromptColumnMigration(
    private val settings: EntryTranslationSettingsRepository,
    private val preferences: TranslationPreferences,
) : Migration {
    override val version: Float = 214f

    override suspend fun invoke(migrationContext: MigrationContext): Boolean {
        settings.moveImprovePrompts(preferences.prompts().get().filter { it.rewrite }.map { it.id })
        return true
    }
}
