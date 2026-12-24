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

        val _ = adapter.commitMigration(
            entry,
            target,
            replace = true,
            flags = setOf(MigrationDataFlag.CHAPTER, MigrationDataFlag.REMOVE_DOWNLOAD),
        )

        adapter.migratedWith shouldBe listOf(setOf(MigrationDataFlag.CHAPTER))
    }

    /** What an entry is offered goes by the row the list loaded, which misses Edit info saved while it was open. */
    @Test
    fun `an option that carries the user's data runs though the entry was not offered it`() = runTest {
        val entry = migrationEntry(1L)
        val adapter = FakeMigrationFlowAdapter(listOf(entry), offered = setOf(MigrationDataFlag.CHAPTER))
        val target = checkNotNull(adapter.suggest(entry, "target", MigrationTuning()))
        val carried = MigrationDataFlag.entries.toSet() - MigrationDataFlag.REMOVE_DOWNLOAD

        val _ = adapter.commitMigration(entry, target, replace = true, flags = carried)

        adapter.migratedWith shouldBe listOf(carried)
    }
}
