package mihon.core.migration.migrations

import eu.kanade.tachiyomi.BuildConfig
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import mihon.core.migration.Migrator
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import reikai.domain.library.StoredType
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore

/** The upgrade reads names learned before their language was kept as learned for the one read in. */
class LearnedNameLanguageMigrationTest {

    @AfterEach
    fun tearDown() = Migrator.release()

    @Test
    fun `an upgrade gives learned names the language read in, and the user's own none`() = runTest {
        val glossary = FakeGlossaryRepository().apply {
            stored[StoredType.MANGA to 1L] =
                listOf(GlossaryTerm("레온", "León", learned = true), GlossaryTerm("미라", "Mira"))
        }
        val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { targetLanguage().set("es") }

        Migrator.initialize(
            old = 216,
            new = BuildConfig.VERSION_CODE,
            migrations = listOf(LearnedNameLanguageMigration(glossary, preferences)),
            onMigrationComplete = {},
        )
        val _ = Migrator.await()

        glossary.terms(StoredType.MANGA, 1).map { it.language } shouldBe listOf("es", "")
    }
}
