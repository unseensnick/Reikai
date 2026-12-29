package reikai.presentation.migrate.flow

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

class MigrationPreviewTest {
    private val entry = migrationEntry(1)
    private val fake = FakeMigrationFlowAdapter(listOf(entry))
    private var requests = 0
    private val adapter = object : MigrationFlowAdapter by fake {
        override suspend fun previewChapters(pairs: List<Pair<MigrationEntry, MigrationCandidate>>): Nothing {
            requests++
            awaitCancellation()
        }
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @Test
    fun `a batch can commit without requesting chapter counts`() = runTest(virtualDispatchers()) {
        val model = EntryMigrationListViewModel(listOf(1L), adapter)
        advanceUntilIdle()
        model.acceptAll()
        model.showConfirm(replace = true)
        advanceUntilIdle()

        val dialog = model.state.value.dialog.shouldBeInstanceOf<EntryMigrationListViewModel.Dialog.Confirm>()
        dialog.loadingFlags shouldBe false
        requests shouldBe 0
        model.commit(replace = true, flags = emptySet())
        advanceUntilIdle()
        fake.migrated shouldBe listOf(entry.id)
    }

    @Test
    fun `a single migration does not wait for a chapter preview`() = runTest(virtualDispatchers()) {
        val target = adapter.candidates(entry, "q", "target").single()
        val model = EntryMigrateDialogViewModel(adapter)
        model.load(target.key, entry, target)
        advanceUntilIdle()

        model.state.value.loadingFlags shouldBe false
        requests shouldBe 0
        model.migrate(entry, target, replace = true)
        advanceUntilIdle()
        fake.migrated shouldBe listOf(entry.id)
    }
}
