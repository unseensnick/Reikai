package reikai.presentation.migrate.flow

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga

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

    /** Notes and the reading mode go from the row to the target, and the list can stay open while they are edited. */
    @Test
    fun `an entry edited after the list loaded is migrated as it is stored now`() = runTest {
        val loaded = migrationEntry(1L)
        val stored = loaded.copy(payload = MigrationPayload.OfManga(Manga.create().copy(id = 1L, notes = "Edited")))
        val adapter = FakeMigrationFlowAdapter(listOf(stored))
        val target = checkNotNull(adapter.suggest(loaded, "target", MigrationTuning()))

        val _ = adapter.commitMigration(loaded, target, replace = true, flags = emptySet())

        adapter.migratedEntries shouldBe listOf(stored)
    }
}
