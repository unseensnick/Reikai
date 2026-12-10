package mihon.core.migration.migrations

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.BuildConfig
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import mihon.core.migration.Migrator
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import reikai.data.translate.EntryTranslationSettingsRepositoryImpl
import reikai.domain.library.StoredType
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings

/** The upgrade moves the saved rewrite prompts out of the prompt column, and only those. */
class ImprovePromptColumnMigrationTest {

    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)

    @AfterEach
    fun tearDown() {
        Migrator.release()
        driver.close()
    }

    @Test
    fun `a series' own rewrite prompt becomes its wording and a translating prompt stays`() = runTest {
        Database.Schema.create(driver).await()
        val settings = EntryTranslationSettingsRepositoryImpl(DatabaseBindings.providesDatabase(driver))
        val preferences = TranslationPreferences(EmittingPreferenceStore()).apply {
            prompts().set(TranslationPrompt.BUILT_IN + TranslationPrompt("mine", "Mine", "text", rewrite = true))
        }
        settings.setPrompt(StoredType.MANGA, 1, "mine")
        settings.setPrompt(StoredType.NOVELS, 1, TranslationPrompt.TRANSLATE)

        Migrator.initialize(
            old = 213,
            new = BuildConfig.VERSION_CODE,
            migrations = listOf(ImprovePromptColumnMigration(settings, preferences)),
            onMigrationComplete = {},
        )
        val _ = Migrator.await()

        val manga = settings.settingsOf(StoredType.MANGA, listOf(1L)).getValue(1L)
        val novel = settings.settingsOf(StoredType.NOVELS, listOf(1L)).getValue(1L)
        (manga.promptId to manga.improvePromptId) shouldBe (null to "mine")
        (novel.promptId to novel.improvePromptId) shouldBe (TranslationPrompt.TRANSLATE to null)
    }
}
