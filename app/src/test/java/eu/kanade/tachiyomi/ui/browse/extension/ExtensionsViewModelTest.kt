package eu.kanade.tachiyomi.ui.browse.extension

import androidx.lifecycle.viewModelScope
import eu.kanade.domain.extension.interactor.GetExtensionsByType
import eu.kanade.domain.extension.model.Extensions
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mihon.domain.extension.interactor.GetExtensionStoreCountAsFlow
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.data.extension.ExtensionUpdateRun
import reikai.data.extension.ExtensionUpdateTask
import reikai.data.extension.idleUpdateRun
import reikai.data.task.AppTask
import reikai.data.task.AppTaskProgress
import reikai.data.task.TaskCount
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

class ExtensionsViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    /** Replaying them would draw "No repos yet" over a store added while the screen was away. */
    @Test
    fun `a model no screen watched past the stop timeout replays no stale answer`() = runTest(dispatcher) {
        withModel(idleUpdateRun()) { model ->
            val screen = launch { combine(model.extensions, model.hasRepos) { _, _ -> }.collect {} }
            advanceUntilIdle()
            check(model.extensions.value != null && !model.hasRepos.value)
            screen.cancel()
            advanceUntilIdle()

            model.extensions.value.shouldBeNull()
            model.hasRepos.value shouldBe true
        }
    }

    @ParameterizedTest
    @CsvSource("a, true", "e, false")
    fun `cancelling an update-all row leaves the other updates running`(
        key: String,
        active: Boolean,
    ) = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val banner = AppTaskProgress()
        val run = ExtensionUpdateRun(this, banner, { emptyMap() }, testScheduler.timeSource)
        val completed = mutableSetOf<String>()
        val cancelled = mutableSetOf<String>()
        val keys = setOf("a", "b", "c", "d", "e")
        val updates = keys.map { id ->
            ExtensionUpdateTask(
                key = id,
                sources = emptySet(),
                install = { onStep ->
                    onStep(InstallStep.Downloading)
                    gate.await()
                    completed += id
                    InstallStep.Installed
                },
                cancel = { cancelled += id },
            )
        }
        val extension = mockk<Extension.Loaded> { every { pkgName } returns key }

        withModel(run) { model ->
            run.start(updates)
            runCurrent()
            model.cancelInstallUpdateExtension(extension)
            runCurrent()
            val count = banner.running.value[AppTask.EXTENSION_UPDATE]
            val cancelledStep = run.steps.value[key]
            gate.complete(Unit)
            advanceUntilIdle()

            completed shouldBe keys - key
            (key in cancelled) shouldBe active
            cancelledStep shouldBe null
            count shouldBe TaskCount(0, 4)
            run.progress.value shouldBe null
        }
    }

    @Test
    fun `cancelling a standalone update stops it before a listing can arrive`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val run = ExtensionUpdateRun(this, AppTaskProgress(), { emptyMap() }, testScheduler.timeSource)
        var installed = false
        val extension = mockk<Extension.Loaded> { every { pkgName } returns "standalone" }
        val manager = mockk<ExtensionManager>(relaxed = true) {
            every { updateExtension(extension) } returns flow {
                emit(InstallStep.Pending)
                gate.await()
                installed = true
                emit(InstallStep.Installed)
            }
        }

        withModel(run, manager) { model ->
            model.updateExtension(extension)
            runCurrent()
            val pending = model.currentDownloads.value[extension.pkgName]
            model.cancelInstallUpdateExtension(extension)
            gate.complete(Unit)
            advanceUntilIdle()

            pending shouldBe InstallStep.Pending
            installed shouldBe false
            model.currentDownloads.value shouldBe emptyMap()
        }
    }

    @ParameterizedTest
    @CsvSource("true", "false")
    fun `a sibling can retry once the installer reports an error or idle`(error: Boolean) = runTest(dispatcher) {
        val first = mockk<Extension.Available> { every { pkgName } returns "test.package" }
        val sibling = mockk<Extension.Available> { every { pkgName } returns "test.package" }
        val state = MutableStateFlow<InstallStep>(InstallStep.Downloading)
        val retry = MutableStateFlow<InstallStep>(InstallStep.Installing)
        val manager = mockk<ExtensionManager>(relaxed = true) {
            every { installExtension(first) } returns state
            every { installExtension(sibling) } returns retry
        }
        val run = ExtensionUpdateRun(this, AppTaskProgress(), { emptyMap() }, testScheduler.timeSource)
        withModel(run, manager) { model ->
            model.installExtension(first)
            model.installExtension(sibling)
            runCurrent()
            retry.subscriptionCount.value shouldBe 0
            state.value = if (error) InstallStep.Error("failed") else InstallStep.Idle
            runCurrent()
            state.subscriptionCount.value shouldBe 0
            model.currentDownloads.value[first.pkgName] shouldBe if (error) state.value else null

            model.installExtension(sibling)
            runCurrent()
            model.currentDownloads.value[first.pkgName] shouldBe InstallStep.Installing
            retry.value = InstallStep.Installed
            runCurrent()
            retry.subscriptionCount.value shouldBe 0
            model.currentDownloads.value shouldBe emptyMap()
        }
    }

    private suspend fun TestScope.withModel(
        updateRun: ExtensionUpdateRun,
        manager: ExtensionManager = mockk(relaxed = true),
        block: suspend (ExtensionsViewModel) -> Unit,
    ) {
        val getExtensions = mockk<GetExtensionsByType> {
            every { subscribe(any()) } returns flowOf(Extensions(emptyList(), emptyList(), emptyList(), emptyList()))
        }
        val storeCount = mockk<GetExtensionStoreCountAsFlow> { every { this@mockk.invoke() } returns flowOf(0) }
        virtualDispatchers(dispatcher)
        try {
            val model =
                ExtensionsViewModel(
                    mockk(relaxed = true),
                    manager,
                    getExtensions,
                    storeCount,
                    updateRun,
                )
            try {
                block(model)
            } finally {
                // Clear before restoring the dispatchers so the model cannot resume on a missing Main.
                model.viewModelScope.coroutineContext.job.cancelAndJoin()
            }
        } finally {
            resetVirtualDispatchers()
        }
    }
}
