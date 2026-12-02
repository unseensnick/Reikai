package mihon.core.migration.migrations

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import mihon.core.migration.MigrationContext
import org.junit.jupiter.api.Test
import reikai.data.ChapterNameFoldBackfill
import reikai.presentation.recents.EmittingPreferenceStore

/** The migration only marks the backfill owed; each launch runs it until one run finishes. */
class ChapterNameFoldMigrationTest {

    private val preferences = EmittingPreferenceStore()
    private var runs = 0
    private var killed = true
    private val backfill = mockk<ChapterNameFoldBackfill> {
        coEvery { run() } coAnswers {
            runs++
            if (killed) {
                killed = false
                throw IllegalStateException("process killed")
            }
        }
    }
    private val migration = ChapterNameFoldMigration(backfill, preferences)

    @Test
    fun `a backfill cut off part way runs again at the next launch`() = runTest {
        val _ = migration(MigrationContext(dryrun = false, previousVersion = 205))
        shouldThrow<IllegalStateException> { migration.resumeBackfill() }

        ChapterNameFoldMigration(backfill, preferences).resumeBackfill()

        runs shouldBe 2
    }

    @Test
    fun `a finished backfill does not run at a later launch`() = runTest {
        killed = false
        val _ = migration(MigrationContext(dryrun = false, previousVersion = 205))
        migration.resumeBackfill()

        ChapterNameFoldMigration(backfill, preferences).resumeBackfill()

        runs shouldBe 1
    }
}
