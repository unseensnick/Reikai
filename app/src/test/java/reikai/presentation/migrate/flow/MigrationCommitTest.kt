package reikai.presentation.migrate.flow

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/** The commit both migration screens run, for either content type. */
class MigrationCommitTest {

    /** Delete downloaded is saved from an earlier migration, and also takes an entry's queued chapters. */
    @Test
    fun `an option the entry was not offered is not carried out`() = runTest {
        val entry = migrationEntry(1L)
        val adapter = FakeMigrationFlowAdapter(listOf(entry), offered = setOf(MigrationDataFlag.CHAPTER))
        val target = checkNotNull(adapter.suggest(entry, "target", MigrationTuning()))

        adapter.commitMigration(
            entry,
            target,
            replace = true,
            flags = setOf(MigrationDataFlag.CHAPTER, MigrationDataFlag.REMOVE_DOWNLOAD),
        )

        adapter.migratedWith shouldBe listOf(setOf(MigrationDataFlag.CHAPTER))
    }
}
