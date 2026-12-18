package mihon.core.migration.migrations

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import mihon.core.migration.MigrationContext
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore

/** Custom HTTP's request body moves to its private key, a set one kept whole and an unset one left on the default. */
class CustomHttpTemplatePrivateMigrationTest {

    @ParameterizedTest(name = "plain body {0}: moved {1}")
    @CsvSource(delimiter = '|', value = ["{\"text\": {texts}, \"key\": \"secret\"}|true", "|false"])
    fun `a request body the user set moves to the private key, and the plain one goes`(body: String?, moved: Boolean) =
        runTest {
            val store = EmittingPreferenceStore()
            val plain = store.getString(TranslationPreferences.CUSTOM_HTTP_TEMPLATE_KEY)
            body?.let(plain::set)

            val _ = CustomHttpTemplatePrivateMigration(store)(MigrationContext(dryrun = false, previousVersion = 214))

            val template = TranslationPreferences(store).customHttpTemplate()
            Triple(template.isSet(), template.get().contains("secret"), plain.isSet()) shouldBe
                Triple(moved, moved, false)
        }
}
