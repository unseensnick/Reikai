package reikai.presentation.browse

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import mihon.core.navigation.MangaRoute
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import reikai.novel.host.NovelItem
import reikai.presentation.novel.browse.NovelAddFlow
import reikai.presentation.novel.details.NovelRoute
import tachiyomi.domain.manga.model.Manga
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Instant

/**
 * The long-press add flow, pinned once for both content types over the real adders. The shared
 * dialogs dismiss before they confirm, so what a verb acts on has to outlive the dismiss; and a list
 * can be drawn before an add made elsewhere, so the decision reads the stored row.
 * Background: docs/dev/subsystems/browse-and-sources.md.
 */
class EntryAddFlowConformanceTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a long press on an entry added since it was listed offers removal`(probe: AddFlowProbe) = runTest {
        probe.storeEntry(inLibrary = true)

        probe.pressEntry()

        probe.flow.dialog.value.shouldBeInstanceOf<EntryAddDialog.Remove>()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a confirm after the dialog is dismissed still acts`(probe: AddFlowProbe) = runTest {
        probe.storeEntry(inLibrary = true)
        probe.pressEntry()

        probe.flow.dismiss()
        probe.act { flow.confirmRemove() }

        probe.entryInLibrary() shouldBe false
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `adding anyway asks for categories, then files there`(probe: AddFlowProbe) = runTest {
        val _ = probe.storeDuplicate()
        probe.storeEntry(inLibrary = false)
        probe.pressEntry()

        probe.act { flow.confirmAddDuplicate() }
        probe.act { flow.confirmCategories(listOf(PICKED_CATEGORY)) }

        probe.entryCategories() shouldBe listOf(PICKED_CATEGORY)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a group add with no default files with the uncategorized group without asking`(probe: AddFlowProbe) =
        runTest {
            val duplicate = probe.storeDuplicate()
            probe.storeEntry(inLibrary = false)
            probe.pressEntry()

            probe.act { flow.addToGroup(listOf(duplicate)) }

            probe.entryCategories() shouldBe emptyList()
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a group add puts the pressed entry in the library`(probe: AddFlowProbe) = runTest {
        val duplicate = probe.storeDuplicate()
        probe.storeEntry(inLibrary = false)
        probe.pressEntry()

        probe.act { flow.addToGroup(listOf(duplicate)) }

        probe.entryInLibrary() shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `migrating from a duplicate asks to move it onto the pressed entry`(probe: AddFlowProbe) = runTest {
        val duplicate = probe.storeDuplicate()
        probe.storeEntry(inLibrary = false)
        probe.pressEntry()

        probe.act { flow.startMigrate(duplicate) }

        probe.flow.dialog.value shouldBe EntryAddDialog.Migrate(currentId = duplicate, targetId = probe.entryId())
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a new long press replaces what the last one raised`(probe: AddFlowProbe) = runTest {
        probe.storeEntry(inLibrary = true)
        probe.storeOther(inLibrary = true)
        probe.pressEntry()
        probe.pressOther()

        probe.flow.dismiss()
        probe.act { flow.confirmRemove() }

        probe.otherInLibrary() shouldBe false
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a duplicate card opens that duplicate`(probe: AddFlowProbe) = runTest {
        val duplicate = probe.storeDuplicate()
        probe.storeEntry(inLibrary = false)
        probe.pressEntry()

        probe.openedDuplicate(duplicate) shouldBe probe.expectedDuplicate
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `the duplicate prompt keeps its groups and the grouping offer`(probe: AddFlowProbe) = runTest {
        val duplicate = probe.storeDuplicate()
        probe.storeEntry(inLibrary = false)
        probe.pressEntry()

        val prompt = probe.flow.dialog.value as EntryAddDialog.AddDuplicate
        (prompt.groupIdByEntryId to prompt.suggestGroup) shouldBe (mapOf(duplicate to DUPLICATE_GROUP) to true)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a picker confirm whose favorite write fails says the add failed`(probe: AddFlowProbe) = runTest {
        val failures = probe.watchFailures(this)
        probe.storeEntry(inLibrary = false)
        probe.refuseFavoriteWrites()
        probe.pressEntry()

        probe.act { flow.confirmCategories(listOf(PICKED_CATEGORY)) }

        failures.get() shouldBe 1
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `an add that lands says nothing`(probe: AddFlowProbe) = runTest {
        val failures = probe.watchFailures(this)
        probe.storeEntry(inLibrary = false)
        probe.pressEntry()

        probe.act { flow.confirmCategories(listOf(PICKED_CATEGORY)) }

        failures.get() shouldBe 0
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a step that throws says the add failed rather than crashing`(probe: AddFlowProbe) = runTest {
        val failures = probe.watchFailures(this)
        probe.storeEntry(inLibrary = false)
        probe.failFiling()
        probe.pressEntry()

        probe.act { flow.confirmCategories(listOf(PICKED_CATEGORY)) }

        (failures.get() to probe.crashes.get()) shouldBe (1 to 0)
    }

    // The step's writes run on the app scope, so leaving the screen while the picker's confirm is
    // still filing does not cut the add off halfway.
    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a confirm still files once the screen has closed`(probe: AddFlowProbe) = runTest {
        probe.storeEntry(inLibrary = false)
        probe.pressEntry()
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        probe.holdFiling {
            held.complete(Unit)
            release.await()
        }

        probe.flow.confirmCategories(listOf(PICKED_CATEGORY))
        held.await()
        probe.closeScreen()
        release.complete(Unit)
        probe.awaitAppScope()

        probe.entryCategories() shouldBe listOf(PICKED_CATEGORY)
    }

    companion object {
        const val PICKED_CATEGORY = 3L
        const val DUPLICATE_GROUP = 70L
        const val DUPLICATE_TITLE = "duplicate entry"

        @JvmStatic
        fun probes() = listOf(MangaAddFlowProbe(), NovelAddFlowProbe())
    }
}

/**
 * One content type's flow over its fake library, with one user category and "always ask" as the
 * default, so every add that has no group to follow raises the picker. The duplicate is grouped and
 * grouping is offered.
 */
abstract class AddFlowProbe {
    private val job = SupervisorJob()

    /** Throws that escaped the flow to its scope's handler, which in the app crashes a debug build. */
    val crashes = AtomicInteger()
    protected val scope = CoroutineScope(job + CoroutineExceptionHandler { _, _ -> crashes.incrementAndGet() })

    // Apart from the screen's, so a case can close the screen and still see what the app scope finishes.
    private val appJob = SupervisorJob()
    protected val appScope = CoroutineScope(appJob + CoroutineExceptionHandler { _, _ -> crashes.incrementAndGet() })

    fun closeScreen() = job.cancel()

    suspend fun awaitAppScope() = appJob.children.toList().joinAll()

    abstract val flow: EntryAddFlow<*>

    abstract fun storeEntry(inLibrary: Boolean)
    abstract fun storeOther(inLibrary: Boolean)

    /** The database refuses the entry's favorite write, as a failed update does. */
    abstract fun refuseFavoriteWrites()

    /** The entry's category write throws, as a database or file failure does. */
    abstract fun failFiling()

    /** Runs [hold] just before the entry's category write. */
    abstract fun holdFiling(hold: suspend () -> Unit)

    /** Stores a library entry the duplicate lookup lists, answering its id. */
    abstract fun storeDuplicate(): Long

    /** Presses the entry as a list drew it before anything was added: out of the library. */
    protected abstract fun longPressEntry()
    protected abstract fun longPressOther()

    abstract fun entryInLibrary(): Boolean
    abstract fun otherInLibrary(): Boolean
    abstract fun entryId(): Long
    abstract fun entryCategories(): List<Long>?

    /** What the duplicate card's screen addresses, and what it should. */
    abstract fun openedDuplicate(duplicateId: Long): Any?
    abstract val expectedDuplicate: Any

    /**
     * Counts the flow's failures from now on. Unconfined, so the count moves on the emitting thread
     * before the step [act] waits for has finished.
     */
    fun watchFailures(test: TestScope): AtomicInteger {
        val count = AtomicInteger()
        test.backgroundScope.launch(UnconfinedTestDispatcher(test.testScheduler)) {
            flow.failures.collect { count.incrementAndGet() }
        }
        return count
    }

    suspend fun pressEntry() = act { longPressEntry() }
    suspend fun pressOther() = act { longPressOther() }

    /** Runs [verb], then waits for the one step it launched. */
    suspend fun act(verb: AddFlowProbe.() -> Unit) {
        verb()
        job.children.toList().joinAll()
    }
}

class MangaAddFlowProbe : AddFlowProbe() {
    private val library = FakeMangaLibrary(
        userCategories = listOf(libraryCategory(EntryAddFlowConformanceTest.PICKED_CATEGORY)),
        mergeManager = fakeGrouping(mapOf(DUPLICATE to EntryAddFlowConformanceTest.DUPLICATE_GROUP), suggest = true),
    )
    override val flow = MangaAddFlow(library.adder, scope, appScope)

    override fun toString() = "manga"

    private fun listed(id: Long) =
        Manga.create().copy(id = id, url = "/$id", source = FakeMangaLibrary.SOURCE_ID, title = "entry $id")

    override fun storeEntry(inLibrary: Boolean) {
        library.insert(listed(ENTRY).copy(favoriteAt = Instant.fromEpochMilliseconds(100L).takeIf { inLibrary }))
    }

    override fun storeOther(inLibrary: Boolean) {
        library.insert(listed(OTHER).copy(favoriteAt = Instant.fromEpochMilliseconds(100L).takeIf { inLibrary }))
    }

    override fun refuseFavoriteWrites() {
        library.refusedFavoriteWrites += ENTRY
    }

    override fun failFiling() {
        library.beforeFiling = { throw IOException("database gone") }
    }

    override fun holdFiling(hold: suspend () -> Unit) {
        library.beforeFiling = hold
    }

    override fun storeDuplicate(): Long {
        library.insert(
            library.put(DUPLICATE, favorite = true).copy(title = EntryAddFlowConformanceTest.DUPLICATE_TITLE),
        )
        library.duplicateIds += DUPLICATE
        return DUPLICATE
    }

    override fun longPressEntry() = flow.onLongClick(listed(ENTRY))
    override fun longPressOther() = flow.onLongClick(listed(OTHER))

    override fun entryInLibrary() = library.rows[ENTRY]?.favorite == true
    override fun otherInLibrary() = library.rows[OTHER]?.favorite == true
    override fun entryId() = ENTRY
    override fun entryCategories() = library.filed[ENTRY]

    override fun openedDuplicate(duplicateId: Long) = (flow.duplicateScreen(duplicateId) as? MangaRoute)?.mangaId
    override val expectedDuplicate: Any = DUPLICATE

    private companion object {
        const val ENTRY = 1L
        const val OTHER = 2L
        const val DUPLICATE = 10L
    }
}

class NovelAddFlowProbe : AddFlowProbe() {
    private val library = FakeNovelLibrary(
        userCategories = listOf(libraryCategory(EntryAddFlowConformanceTest.PICKED_CATEGORY)),
        mergeManager = fakeGrouping(mapOf(DUPLICATE to EntryAddFlowConformanceTest.DUPLICATE_GROUP), suggest = true),
    )
    override val flow = NovelAddFlow(library.adder, scope, appScope)

    override fun toString() = "novel"

    private val entry = NovelItem(name = "entry", path = "/entry", cover = null)
    private val other = NovelItem(name = "other", path = "/other", cover = null)

    // Unfiled, as the manga probe's insert leaves it, so a case reading its categories sees only what the add wrote.
    override fun storeEntry(inLibrary: Boolean) {
        library.put(ENTRY, entry.path, favorite = inLibrary)
        library.filed.remove(ENTRY)
    }

    override fun storeOther(inLibrary: Boolean) {
        library.put(OTHER, other.path, favorite = inLibrary)
    }

    override fun refuseFavoriteWrites() {
        library.refusedFavoriteWrites += ENTRY
    }

    override fun failFiling() {
        library.beforeFiling = { throw IOException("database gone") }
    }

    override fun holdFiling(hold: suspend () -> Unit) {
        library.beforeFiling = hold
    }

    override fun storeDuplicate(): Long {
        library.rows[DUPLICATE] =
            library.put(
                DUPLICATE,
                DUPLICATE_PATH,
                favorite = true,
            ).copy(title = EntryAddFlowConformanceTest.DUPLICATE_TITLE)
        library.duplicateIds += DUPLICATE
        return DUPLICATE
    }

    override fun longPressEntry() = flow.onLongClick(entry, FakeNovelLibrary.SOURCE_ID)
    override fun longPressOther() = flow.onLongClick(other, FakeNovelLibrary.SOURCE_ID)

    private fun stored(item: NovelItem) = library.rows.values.firstOrNull { it.url == item.path }

    override fun entryInLibrary() = stored(entry)?.favorite == true
    override fun otherInLibrary() = stored(other)?.favorite == true
    override fun entryId() = stored(entry)!!.id
    override fun entryCategories() = library.filed[entryId()]

    override fun openedDuplicate(duplicateId: Long) = (flow.duplicateScreen(duplicateId) as? NovelRoute)?.novelId
    override val expectedDuplicate: Any = DUPLICATE

    private companion object {
        const val ENTRY = 1L
        const val OTHER = 2L
        const val DUPLICATE = 10L
        const val DUPLICATE_PATH = "/duplicate"
    }
}
