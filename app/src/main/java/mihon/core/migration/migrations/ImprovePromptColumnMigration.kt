package mihon.core.migration.migrations

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import reikai.domain.translate.EntryTranslationSettingsRepository
import reikai.domain.translate.TranslationPreferences

/**
 * Moves a series' Improve English wording saved before it had a column of its own out of the prompt column, where
 * 99.sqm copied it. Only the saved prompts' rewrite flag tells the two apart, so SQL alone cannot.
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
