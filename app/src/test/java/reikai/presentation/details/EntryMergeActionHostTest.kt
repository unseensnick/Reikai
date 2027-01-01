package reikai.presentation.details

import android.content.Context
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.util.system.toast
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.data.local.CombinableSeries
import reikai.data.local.CombineLocalVolumes
import reikai.data.local.LocalMoveResult
import reikai.data.local.LocalVolumeMove
import reikai.domain.library.EntryLibraryRemoval
import reikai.domain.library.FakeLibraryHiddenRepository
import reikai.domain.library.StoredType
import reikai.domain.merge.EntryMergeManager
import reikai.domain.merge.GroupSnapshot
import reikai.domain.merge.MergeManager
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.core.common.i18n.stringResource
import java.util.Collections
import kotlin.time.Instant

/**
 * Manage sources' remove, over a removal in memory: nothing is deleted while the Undo can still put the
 * sources back, and leaving the screen closes that window as surely as the snackbar does.
 */
class EntryMergeActionHostTest {

    private val scope = CoroutineScope(SupervisorJob())
    private val removal = MemoryRemoval()
    private val snackbarShown = CompletableDeferred<Unit>()
    private val snackbarResult = CompletableDeferred<SnackbarResult>()
    private val offered = CompletableDeferred<List<Long>>()
    private val restoredGroup = CompletableDeferred<GroupSnapshot>()
    private val undoStarted = CompletableDeferred<Unit>()
    private val undoGate = CompletableDeferred<Unit>().apply { complete(Unit) }
    private val writeStarted = CompletableDeferred<Unit>()
    private val combineTidied = CompletableDeferred<Unit>()

    private val host = host(scope)

    private fun host(
        screen: CoroutineScope,
        undoGate: CompletableDeferred<Unit> = this.undoGate,
        splitGate: CompletableDeferred<Unit>? = null,
        restoreGate: CompletableDeferred<Unit>? = null,
    ) = EntryMergeActionHost(
        scope = screen,
        appScope = scope,
        snackbarHostState = mockk<SnackbarHostState> {
            every { currentSnackbarData } returns null
            coEvery { showSnackbar(any(), any(), any(), any()) } coAnswers {
                snackbarShown.complete(Unit)
                snackbarResult.await()
            }
        },
        context = mockk(relaxed = true),
        group = EntryMergeGroupHost(
            mergeManager = mockk<EntryMergeManager> { coEvery { computeRelatedIds(any()) } returns longArrayOf(3L) },
            initialIds = longArrayOf(1L, 2L, 3L),
            anchorChanges = emptyFlow(),
            onSourceChange = { _, _ -> },
        ) { emptyList() },
        anchorId = { 3L },
        mergeManager = mockk<MergeManager>(relaxed = true) {
            coEvery { captureGroup(any()) } returns GROUP
            coEvery { removeFromGroup(any()) } coAnswers {
                splitGate?.let {
                    writeStarted.complete(Unit)
                    it.await()
                }
            }
            coEvery { restoreGroup(any()) } coAnswers {
                restoreGate?.let {
                    writeStarted.complete(Unit)
                    it.await()
                }
                restoredGroup.complete(firstArg())
            }
        },
        dismissDialog = {},
        removal = removal,
        offerToDeleteDownloads = { offered.complete(it) },
        volumes = mockk<CombineLocalVolumes> {
            coEvery { series(any(), any()) } returns listOf(1L, 2L, 3L).map { CombinableSeries(it, "S$it", "S$it") }
            coEvery { combine(any(), any(), any()) } returns LocalVolumeMove(
                MOVED,
                {
                    undoStarted.complete(Unit)
                    undoGate.await()
                    MOVED
                },
                { combineTidied.complete(Unit) },
                scope,
            )
        },
    )

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
        mockkStatic(LOCALIZE, TOAST)
        every { any<Context>().stringResource(any()) } returns "localized"
        every { any<Context>().toast(any<StringResource>(), any(), any()) } returns mockk(relaxed = true)
        every { any<Context>().stringResource(any(), *anyVararg()) } returns "localized"
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(LOCALIZE, TOAST)
        resetVirtualDispatchers()
    }

    @Test
    fun `the covers wait for the undo window`() = runTest {
        host.removeSourcesFromLibrary(SOURCES)
        snackbarShown.await()

        removal.coversDropped shouldBe emptyList()
    }

    @Test
    fun `a closed undo window drops the covers`() = runTest {
        host.removeSourcesFromLibrary(SOURCES)
        snackbarResult.complete(SnackbarResult.Dismissed)
        offered.await()

        removal.coversDropped shouldBe SOURCES
    }

    @Test
    fun `a closed undo window offers the sources' downloads`() = runTest {
        host.removeSourcesFromLibrary(SOURCES)
        snackbarResult.complete(SnackbarResult.Dismissed)

        offered.await() shouldBe SOURCES
    }

    @Test
    fun `an undo puts each source back with the date it joined`() = runTest {
        host.removeSourcesFromLibrary(SOURCES)
        snackbarResult.complete(SnackbarResult.ActionPerformed)
        removal.restored.await()

        removal.favoriteAt shouldBe
            mapOf(1L to Instant.fromEpochMilliseconds(100L), 2L to Instant.fromEpochMilliseconds(200L))
    }

    /** Rejoining the library shows a group, which an Undo of a removal from Hidden entries never asked for. */
    @Test
    fun `an undo hides a hidden series again`() = runTest {
        removal.hidden.hide(StoredType.MANGA, SOURCES)
        host.removeSourcesFromLibrary(SOURCES)
        removal.takenOut.await()
        removal.hidden.unhide(StoredType.MANGA, SOURCES)
        snackbarResult.complete(SnackbarResult.ActionPerformed)
        removal.restored.await()

        removal.hidden.subscribe(StoredType.MANGA).first { it.isNotEmpty() } shouldBe SOURCES.toSet()
    }

    @Test
    fun `an undo whose write fails finishes the removal it leaves standing`() = runTest {
        removal.failRestore = true
        host.removeSourcesFromLibrary(SOURCES)
        snackbarResult.complete(SnackbarResult.ActionPerformed)

        removal.allCoversDropped.await()
        removal.coversDropped.sorted() shouldBe SOURCES
    }

    @Test
    fun `an undo keeps the covers`() = runTest {
        host.removeSourcesFromLibrary(SOURCES)
        snackbarResult.complete(SnackbarResult.ActionPerformed)
        removal.restored.await()

        removal.coversDropped shouldBe emptyList()
    }

    @Test
    fun `leaving the screen during the undo window drops the covers`() = runTest {
        val screen = CoroutineScope(SupervisorJob())
        val closing = host(screen)
        closing.removeSourcesFromLibrary(SOURCES)
        snackbarShown.await()
        screen.coroutineContext.job.cancelAndJoin()
        removal.allCoversDropped.await()

        removal.coversDropped.sorted() shouldBe SOURCES
    }

    @Test
    fun `an undone combine as volumes merges the local series again`() = runTest {
        host.combineAsVolumes()
        snackbarResult.complete(SnackbarResult.ActionPerformed)

        restoredGroup.await() shouldBe GROUP
    }

    @Test
    fun `a combine undone as its screen closes still merges the local series again`() = runTest {
        val screen = CoroutineScope(SupervisorJob())
        val gate = CompletableDeferred<Unit>()
        val closing = host(screen, gate)
        closing.combineAsVolumes()
        snackbarResult.complete(SnackbarResult.ActionPerformed)
        undoStarted.await()
        screen.coroutineContext.job.cancel()
        gate.complete(Unit)

        restoredGroup.await() shouldBe GROUP
    }

    @Test
    fun `a combine its screen closes on part way still tidies up`() = runTest {
        val screen = CoroutineScope(SupervisorJob())
        val gate = CompletableDeferred<Unit>()
        val closing = host(screen, splitGate = gate)
        closing.combineAsVolumes()
        writeStarted.await()
        screen.coroutineContext.job.cancel()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        combineTidied.isCompleted shouldBe true
    }

    @Test
    fun `a removal its screen closes on part way still takes the sources out`() = runTest {
        val screen = CoroutineScope(SupervisorJob())
        val gate = CompletableDeferred<Unit>()
        val closing = host(screen, splitGate = gate)
        closing.removeSourcesFromLibrary(SOURCES)
        writeStarted.await()
        screen.coroutineContext.job.cancel()
        gate.complete(Unit)
        removal.takenOut.await()

        removal.favoriteAt shouldBe mapOf(1L to null, 2L to null)
    }

    @Test
    fun `a removal its screen closes on part way still finishes`() = runTest {
        val screen = CoroutineScope(SupervisorJob())
        val gate = CompletableDeferred<Unit>()
        val closing = host(screen, splitGate = gate)
        closing.removeSourcesFromLibrary(SOURCES)
        writeStarted.await()
        screen.coroutineContext.job.cancel()
        gate.complete(Unit)
        removal.allCoversDropped.await()

        removal.coversDropped.sorted() shouldBe SOURCES
    }

    @Test
    fun `an undo its screen closes on part way still puts the sources back`() = runTest {
        val screen = CoroutineScope(SupervisorJob())
        val gate = CompletableDeferred<Unit>()
        val closing = host(screen, restoreGate = gate)
        closing.removeSourcesFromLibrary(SOURCES)
        snackbarResult.complete(SnackbarResult.ActionPerformed)
        writeStarted.await()
        screen.coroutineContext.job.cancel()
        gate.complete(Unit)
        removal.restored.await()

        removal.favoriteAt shouldBe
            mapOf(1L to Instant.fromEpochMilliseconds(100L), 2L to Instant.fromEpochMilliseconds(200L))
    }

    private class MemoryRemoval(val hidden: FakeLibraryHiddenRepository = FakeLibraryHiddenRepository()) :
        EntryLibraryRemoval(mockk(relaxed = true), mockk(relaxed = true), hidden, { mockk(relaxed = true) }) {
        override val storedType = StoredType.MANGA

        val favoriteAt: MutableMap<Long, Instant?> = Collections.synchronizedMap(
            mutableMapOf<Long, Instant?>(
                1L to Instant.fromEpochMilliseconds(100L),
                2L to Instant.fromEpochMilliseconds(200L),
            ),
        )
        val coversDropped: MutableList<Long> = Collections.synchronizedList(mutableListOf())
        val restored = CompletableDeferred<Unit>()
        val takenOut = CompletableDeferred<Unit>()
        val allCoversDropped = CompletableDeferred<Unit>()
        var failRestore = false

        override suspend fun favoritesAt(ids: List<Long>) =
            ids.mapNotNull { id -> favoriteAt[id]?.let { id to it } }.toMap()

        override suspend fun writeFavoriteAt(favoriteAt: Map<Long, Instant?>): Boolean {
            if (failRestore && favoriteAt.values.all { it != null }) return false
            this.favoriteAt.putAll(favoriteAt)
            if (favoriteAt.values.all { it != null }) restored.complete(Unit)
            if (favoriteAt.values.all { it == null }) takenOut.complete(Unit)
            return true
        }

        override suspend fun deleteCovers(ids: List<Long>) {
            coversDropped += ids
            if (coversDropped.size == SOURCES.size) allCoversDropped.complete(Unit)
        }
    }

    private companion object {
        val SOURCES = listOf(1L, 2L)
        val GROUP = GroupSnapshot(listOf(1L, 2L, 3L), overrideSourceRanking = true)
        val MOVED = LocalMoveResult.Moved
        const val LOCALIZE = "tachiyomi.core.common.i18n.LocalizeKt"
        const val TOAST = "eu.kanade.tachiyomi.util.system.ToastExtensionsKt"
    }
}
