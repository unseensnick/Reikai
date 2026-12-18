package mihon.core.migration.migrations

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import reikai.domain.translate.TranslationPreferences
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

/**
 * Moves Custom HTTP's request body to a private key, so a key typed into it no longer travels in every backup; only
 * one the user set moves, so an unset one keeps following the default.
 */
@Inject
@ContributesIntoSet(AppScope::class)
class CustomHttpTemplatePrivateMigration(private val store: PreferenceStore) : Migration {
    override val version: Float = 215f

    override suspend fun invoke(migrationContext: MigrationContext): Boolean {
        val plain = store.getString(TranslationPreferences.CUSTOM_HTTP_TEMPLATE_KEY)
        if (plain.isSet()) {
            store.getString(Preference.privateKey(TranslationPreferences.CUSTOM_HTTP_TEMPLATE_KEY)).set(plain.get())
            plain.delete()
        }
        return true
    }
}
