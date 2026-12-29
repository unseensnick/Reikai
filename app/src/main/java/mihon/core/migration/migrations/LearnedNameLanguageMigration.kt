package mihon.core.migration.migrations

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.TranslationPreferences

/**
 * Assigns older learned names the reading language, which only the app knows. Until this runs,
 * or where it could not, such a name applies to every language, as it always did.
 */
@Inject
@ContributesIntoSet(AppScope::class)
class LearnedNameLanguageMigration(
    private val glossary: GlossaryRepository,
    private val preferences: TranslationPreferences,
) : Migration {
    override val version: Float = 217f

    override suspend fun invoke(migrationContext: MigrationContext): Boolean {
        glossary.stampLearned(preferences.targetOrDevice())
        return true
    }
}
