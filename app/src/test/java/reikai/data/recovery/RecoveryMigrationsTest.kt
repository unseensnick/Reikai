package reikai.data.recovery

import io.kotest.matchers.shouldBe
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import mihon.core.migration.Migration
import mihon.core.migration.migrations.ChapterNameFoldMigration
import mihon.core.migration.migrations.CustomHttpTemplatePrivateMigration
import mihon.core.migration.migrations.ImprovePromptColumnMigration
import mihon.core.migration.migrations.LearnedNameLanguageMigration
import mihon.core.migration.migrations.LocalSeriesLanguageMigration
import mihon.core.migration.migrations.MergedDuplicateCarryMigration
import mihon.core.migration.migrations.MergedGroupCategoriesMigration
import mihon.core.migration.migrations.MergedViewerFlagsMigration
import mihon.core.migration.migrations.MigrateNovelCustomCoverKeysMigration
import mihon.core.migration.migrations.NovelDownloadRekeyMigration
import org.junit.jupiter.api.Test
import reikai.data.ChapterNameFoldBackfill
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.core.common.preference.Preference

class RecoveryMigrationsTest {

    private val preferences = EmittingPreferenceStore()
    private val backfill = mockk<ChapterNameFoldBackfill>(relaxUnitFun = true)
    private val fold = ChapterNameFoldMigration(backfill, preferences)
    private val flags = MergedViewerFlagsMigration(mockk())
    private val categories = MergedGroupCategoriesMigration(mockk())
    private val languages = LocalSeriesLanguageMigration(mockk(), mockk(), mockk(), mockk(), mockk(), preferences)
    private val http = CustomHttpTemplatePrivateMigration(preferences)
    private val setup = Migration.of(Migration.ALWAYS) { true }
    private val steps = setOf(
        categories,
        flags,
        Migration.of(flags.version) { true },
        fold,
        languages,
        ImprovePromptColumnMigration(mockk(), mockk()),
        http,
        LearnedNameLanguageMigration(mockk(), mockk()),
        setup,
    )

    @Test
    fun `replay only conversions based on saved rows and leave the live backfill flag alone`() = runTest {
        val replay = RecoveryMigrations(current = 217, saved = 199, target = 217, all = steps)
        replay.old shouldBe 199
        replay.migrations shouldBe listOf(categories, flags, languages)
        val owed = preferences.getBoolean(Preference.appStateKey("chapter_name_fold_owed"), false)
        replay.rebuild?.rebuildIndex()
        owed.isSet() shouldBe false
        owed.set(true)
        replay.rebuild?.rebuildIndex()
        owed.get() shouldBe true
        coVerify(exactly = 2) { backfill.run() }
    }

    @Test
    fun `a real upgrade still runs new preference changes and setup once`() {
        val replay = RecoveryMigrations(current = 214, saved = 206, target = 215, all = steps)
        replay.migrations shouldBe listOf(flags, http, setup)
        replay.rebuild shouldBe fold
        val restart = RecoveryMigrations(current = 215, saved = 215, target = 215, all = steps)
        restart.migrations.isEmpty() shouldBe true
        restart.rebuild shouldBe null
    }

    @Test
    fun `an upgrade after recovery still uses the normal pending backfill`() {
        val replay = RecoveryMigrations(current = 212, saved = 212, target = 213, all = steps)
        replay.migrations shouldBe listOf(fold, setup)
        replay.rebuild shouldBe null
    }

    @Test
    fun `no eligible steps still reaches the explicit marker completion path`() {
        val replay = RecoveryMigrations(current = 217, saved = 209, target = 217, all = steps - languages)
        replay.old shouldBe 217
        replay.migrations.isEmpty() shouldBe true
        replay.rebuild shouldBe fold
    }

    @Test
    fun `missing markers cannot authorize an external change`() {
        val missingSnapshot = RecoveryMigrations(current = 206, saved = 0, target = 217, all = steps)
        missingSnapshot.migrations.isEmpty() shouldBe true
        missingSnapshot.rebuild shouldBe fold
        val missingLive = RecoveryMigrations(current = 0, saved = 206, target = 217, all = steps)
        missingLive.migrations shouldBe listOf(flags, languages)
        missingLive.rebuild shouldBe fold
    }

    @Test
    fun `a restored row id cannot prove ownership of a cover or download even during upgrade`() {
        val files = setOf(
            NovelDownloadRekeyMigration(mockk(), mockk(), mockk(), mockk(), mockk(), mockk()),
            MigrateNovelCustomCoverKeysMigration(mockk(), mockk()),
            MergedDuplicateCarryMigration(mockk(), mockk()) { error("unexpected download access") },
        )
        val replay = RecoveryMigrations(current = 181, saved = 181, target = 217, all = files)
        replay.migrations.isEmpty() shouldBe true
    }
}
