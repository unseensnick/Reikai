package mihon.core.migration.migrations

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.TranslationPreferences

/**
 * Gives names learned before 110.sqm kept their language the one read in, which only the app knows. Until it has run,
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
