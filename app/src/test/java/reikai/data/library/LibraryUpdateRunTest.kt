package reikai.data.library

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.data.task.AppTask
import reikai.data.task.AppTaskProgress
import reikai.data.task.BannerShown
import reikai.data.task.BannerTask
import reikai.data.task.bannerTask
import reikai.domain.download.SourceContacts
import reikai.domain.library.ContentType
import reikai.domain.library.LibraryHiddenRepository
import reikai.domain.library.StoredType
import reikai.domain.library.contentType
import reikai.domain.merge.ChapterCopyRow
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.MergedChapterUnitRepository
import reikai.domain.merge.NewChapterDownloads
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.merge.TestMergeManagers
import reikai.domain.merge.testNewChapterDownloads
import reikai.domain.source.SourceKey
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences
import java.io.IOException

/**
 * One update run's bookkeeping, for both content types: the jobs differ only in what fills the ledger
 * and in how they announce, count and queue, all of which are recorded here.
 */
class LibraryUpdateRunTest {

    private data class Entry(val id: Long)

    private data class Row(val id: Long)

    private val first = Entry(1)
    private val second = Entry(2)

    /** Group 7 over entries 1 and 2: chapters 10 and 20 are one merged chapter, 11 is another. */
    private val stitch = listOf(
        ChapterUnit(chapterId = 10, unit = 0, copyOrder = 0),
        ChapterUnit(chapterId = 20, unit = 0, copyOrder = 1),
        ChapterUnit(chapterId = 11, unit = 1, copyOrder = 0),
    )

    private val events = mutableListOf<String>()
    private val announced = mutableListOf<List<Pair<Entry, List<Row>>>>()
    private var badge = 0
    private var hiddenIds = emptySet<Long>()
    private var hiddenRead: () -> Set<Long> = { hiddenIds }
    private val queued = mutableListOf<Long>()

    private var now = 0L
    private val contacts = SourceContacts { now }

    @Test
    fun `an update checks several sources at once, up to five`() = runTest {
        var running = 0
        var most = 0

        updateBySource((1..8).toList(), sourceOf = { SourceKey.Manga(it.toLong()) }, contacts) {
            most = maxOf(most, ++running)
            delay(1)
            running--
        }

        most shouldBe 5
    }

    @Test
    fun `an update checks one entry of a source at a time, in order`() = runTest {
        val checked = mutableListOf<Int>()
        var running = 0
        var most = 0

        updateBySource(listOf(1, 2, 3), sourceOf = { SourceKey.Novel("only") }, contacts) {
            most = maxOf(most, ++running)
            delay(1)
            checked += it
            running--
        }

        (most to checked) shouldBe (1 to listOf(1, 2, 3))
    }

    @Test
    fun `an update starts on the source with the most entries`() = runTest {
        val checked = mutableListOf<Int>()

        updateBySource(listOf(1, 2, 3), sourceOf = {
            SourceKey.Novel(
                if (it ==
                    1
                ) {
                    "small"
                } else {
                    "big"
                },
            )
        }, contacts) { checked += it }

        checked.first() shouldBe 2
    }

    @Test
    fun `an entry's check marks its source reached as the check ends`() = runTest {
        updateBySource(listOf(1), sourceOf = { SourceKey.Manga(7L) }, contacts) { now = 4_000L }

        contacts.waitBefore(SourceKey.Manga(7L), floorMs = 10_000L) shouldBe 10_000L
    }

    @Test
    fun `a check that fails still marks its source reached`() = runTest {
        shouldThrow<IOException> {
            updateBySource(listOf(1), sourceOf = { SourceKey.Novel("s") }, contacts) { throw IOException("down") }
        }

        contacts.waitBefore(SourceKey.Novel("s"), floorMs = 10_000L) shouldBe 10_000L
    }

    private suspend fun update(
        announce: suspend (List<Pair<Entry, List<Row>>>) -> Unit = { announced += it },
        run: suspend (UpdateRunLedger<Entry, Row>) -> Unit,
    ) = runLibraryUpdate(
        afterPass = { pass ->
            try {
                pass()
            } finally {
                events += "reconciled"
            }
        },
        entryId = { it.id },
        chapterId = { it.id },
        memberships = { mapOf(1L to 7L, 2L to 7L) },
        copiesOf = {
            events += "stitch read"
            stitch
        },
        announce = announce,
        hidden = { hiddenRead() },
        countArrivals = { badge += it },
        queueDownloads = { downloads ->
            // Suspends, as the real queue does, so only a non-cancellable finish reaches the end.
            yield()
            downloads.flatMapTo(queued) { (_, chapters) -> chapters.map { it.id } }
        },
        report = { _, _ -> },
        run = run,
    )

    private suspend fun UpdateRunLedger<Entry, Row>.bothSourcesGainChapterTen(eligible: Boolean = true) {
        arrived(first, listOf(Row(10)), if (eligible) listOf(Row(10)) else emptyList())
        arrived(second, listOf(Row(20)), listOf(Row(20)))
    }

    /** Starts a run that stops at [run]'s or [announce]'s suspension, then cancels it there. */
    private fun TestScope.cancelMidRun(
        announce: suspend (List<Pair<Entry, List<Row>>>) -> Unit = { announced += it },
        run: suspend (UpdateRunLedger<Entry, Row>) -> Unit = {
            it.bothSourcesGainChapterTen()
            awaitCancellation()
        },
    ) {
        val job = launch { update(announce, run) }
        runCurrent()
        job.cancel()
        runCurrent()
    }

    @Test
    fun `a finished run announces one copy per merged chapter`() = runTest {
        update { it.bothSourcesGainChapterTen() }

        announced.flatten().flatMap { (_, rows) -> rows.map { it.id } } shouldBe listOf(10L)
    }

    @Test
    fun `the copy downloaded is one the run found eligible, not the one announced`() = runTest {
        update { it.bothSourcesGainChapterTen(eligible = false) }

        queued shouldBe listOf(20L)
    }

    @Test
    fun `a finished run counts what it announced`() = runTest {
        update { it.bothSourcesGainChapterTen() }

        badge shouldBe 1
    }

    @Test
    fun `a hidden series' arrivals are not counted on the badge`() = runTest {
        hiddenIds = setOf(3L)

        update {
            it.arrived(Entry(3), listOf(Row(30)), listOf(Row(30)))
            it.arrived(Entry(4), listOf(Row(40)), listOf(Row(40)))
        }

        badge shouldBe 1
    }

    @Test
    fun `a run whose hidden read fails still queues its downloads and counts every arrival`() = runTest {
        hiddenRead = { error("database closed") }

        update { it.bothSourcesGainChapterTen() }

        (queued to badge) shouldBe (listOf(10L, 20L) to 1)
    }

    @Test
    fun `a cancelled run does not count a hidden series' arrivals on the badge`() = runTest {
        hiddenIds = setOf(1L, 2L)

        cancelMidRun()

        badge shouldBe 0
    }

    @Test
    fun `the stitch is read after the run is reconciled`() = runTest {
        update { it.bothSourcesGainChapterTen() }

        events shouldBe listOf("reconciled", "stitch read")
    }

    @Test
    fun `a cancelled run still counts everything it fetched`() = runTest {
        cancelMidRun()

        badge shouldBe 2
    }

    @Test
    fun `a cancelled run still queues everything it fetched`() = runTest {
        cancelMidRun()

        queued shouldBe listOf(10L, 20L)
    }

    @Test
    fun `a run cancelled while announcing counts one per merged chapter`() = runTest {
        cancelMidRun(announce = { awaitCancellation() }, run = { it.bothSourcesGainChapterTen() })

        badge shouldBe 1
    }

    @Test
    fun `a run with nothing to check announces nothing`() = runTest {
        update { }

        announced shouldBe emptyList()
    }

    @Test
    fun `arrivals that were all copies of chapters the group had announce nothing`() = runTest {
        update { it.arrived(second, listOf(Row(20)), listOf(Row(20))) }

        announced shouldBe emptyList()
    }

    /**
     * Each content type reads its own memberships and copies, or a group would not collapse. A copy the user cannot
     * see, an excluded scanlator's, is no reason to keep quiet.
     */
    @ParameterizedTest(name = "{0}, other copy shown {1}")
    @MethodSource("otherCopyCases")
    fun `with series merging on a copy of a chapter the group shows is not announced`(
        type: StoredType,
        otherCopyShown: Boolean,
        expected: List<Long>,
    ) = runTest {
        val managers = TestMergeManagers(mapOf(type.contentType to mapOf(1L to 7L, 2L to 7L)), mergingOn = true)
        val run = LibraryUpdateRun(
            ReconcileMergedChapters(mockk(), stitchers = emptySet()),
            managers.manga,
            managers.novel,
            mockk<MergedChapterUnitRepository> {
                coEvery { getStitch(any(), any()) } returns stitch
                every { getCopiesAsFlow(any(), any()) } returns flowOf(emptyMap())
                every { getCopiesAsFlow(type.contentType, listOf(20L)) } returns
                    flowOf(mapOf(20L to stitch.filter { it.chapterId == 20L || otherCopyShown }.map(::copyRow)))
            },
            LibraryPreferences(InMemoryPreferenceStore()),
            AppTaskProgress(),
            NoHiddenEntries,
            testNewChapterDownloads(),
        )

        run<Entry, Row>(
            type,
            entryId = { it.id },
            chapterId = { it.id },
            announce = { announced += it },
            queueDownloads = {},
        ) { it.arrived(second, listOf(Row(20)), emptyList()) }

        announced.flatten().flatMap { (_, rows) -> rows.map { it.id } } shouldBe expected
    }

    private fun copyRow(unit: ChapterUnit) = ChapterCopyRow(20L, unit, "", "", "", null, "")

    /** Both jobs run through [LibraryUpdateRun], so each shows as the one library update banner. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a run's progress reaches the app-state banner while it runs`(type: StoredType) = runTest {
        val tasks = AppTaskProgress()
        var shown: BannerTask? = null

        bannerRun(type, tasks)<Entry, Row>(
            type,
            entryId = { it.id },
            chapterId = { it.id },
            announce = {},
            queueDownloads = {},
        ) {
            it.progressed(1, 4)
            shown =
                bannerTask(tasks.running.value, BannerShown(true, true, true, true))
        }

        shown shouldBe BannerTask.Updating(0.25f)
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a run that fails leaves the app-state banner`(type: StoredType) = runTest {
        val tasks = AppTaskProgress()

        shouldThrow<IOException> {
            bannerRun(type, tasks)<Entry, Row>(
                type,
                entryId = { it.id },
                chapterId = { it.id },
                announce = {},
                queueDownloads = {},
            ) { throw IOException("down") }
        }

        tasks.running.value shouldBe emptyMap()
    }

    /** The banner merges both update kinds, so only the running map tells which one a run marked. */
    @ParameterizedTest
    @CsvSource("MANGA, MANGA_UPDATE", "NOVELS, NOVEL_UPDATE")
    fun `a run marks its own type's update as running`(type: StoredType, task: AppTask) = runTest {
        val tasks = AppTaskProgress()
        var running = emptySet<AppTask>()

        bannerRun(type, tasks)<Entry, Row>(
            type,
            entryId = { it.id },
            chapterId = { it.id },
            announce = {},
            queueDownloads = {},
        ) { running = tasks.running.value.keys }

        running shouldBe setOf(task)
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a run leaves off the badge only its own type's hidden series`(type: StoredType) = runTest {
        val preferences = LibraryPreferences(InMemoryPreferenceStore())
        // Entry 3 is hidden under this run's type alone; entry 4 is hidden under neither.
        val runType = type
        val hidden = object : LibraryHiddenRepository by NoHiddenEntries {
            override fun subscribe(type: StoredType) = flowOf(setOf(3L).takeIf { type == runType }.orEmpty())
        }

        bannerRun(type, AppTaskProgress(), preferences, hidden)<Entry, Row>(
            type,
            entryId = { it.id },
            chapterId = { it.id },
            announce = {},
            queueDownloads = {},
        ) {
            it.arrived(Entry(3), listOf(Row(30)), listOf(Row(30)))
            it.arrived(Entry(4), listOf(Row(40)), listOf(Row(40)))
        }

        preferences.newUpdatesCount.get() shouldBe 1
    }

    /** Entries 3 and 4 are one merged series and only 3 is hidden: the library hides both while merging is on. */
    @ParameterizedTest
    @MethodSource("mergedHideBadgeCases")
    fun `a merged series with a hidden member follows the library's hiding on the badge`(
        type: StoredType,
        mergingOn: Boolean,
        expected: Int,
    ) = runTest {
        val preferences = LibraryPreferences(InMemoryPreferenceStore())
        val hidden = object : LibraryHiddenRepository by NoHiddenEntries {
            override fun subscribe(type: StoredType) = flowOf(setOf(3L))
        }
        val memberships = mapOf(3L to 9L, 4L to 9L)

        bannerRun(type, AppTaskProgress(), preferences, hidden, memberships, mergingOn)<Entry, Row>(
            type,
            entryId = { it.id },
            chapterId = { it.id },
            announce = {},
            queueDownloads = {},
        ) {
            it.arrived(Entry(3), listOf(Row(30)), emptyList())
            it.arrived(Entry(4), listOf(Row(40)), emptyList())
        }

        preferences.newUpdatesCount.get() shouldBe expected
    }

    private fun bannerRun(
        type: StoredType,
        tasks: AppTaskProgress,
        preferences: LibraryPreferences = LibraryPreferences(InMemoryPreferenceStore()),
        hidden: LibraryHiddenRepository = NoHiddenEntries,
        memberships: Map<Long, Long> = emptyMap(),
        mergingOn: Boolean = true,
        newChapterDownloads: NewChapterDownloads = testNewChapterDownloads(),
    ): LibraryUpdateRun {
        val managers = TestMergeManagers(mapOf(type.contentType to memberships), mergingOn = mergingOn)
        return LibraryUpdateRun(
            ReconcileMergedChapters(mockk(), stitchers = emptySet()),
            managers.manga,
            managers.novel,
            mockk<MergedChapterUnitRepository> { every { getCopiesAsFlow(any(), any()) } returns flowOf(emptyMap()) },
            preferences,
            tasks,
            hidden,
            newChapterDownloads,
        )
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a run queues only the new chapters no other source holds`(type: StoredType) = runTest {
        val asked = mutableListOf<Pair<Entry, List<Row>>>()

        bannerRun(type, AppTaskProgress(), newChapterDownloads = testNewChapterDownloads { it != 20L })<Entry, Row>(
            type,
            entryId = { it.id },
            chapterId = { it.id },
            announce = {},
            queueDownloads = { asked += it },
        ) { it.arrived(second, listOf(Row(20), Row(21)), listOf(Row(20), Row(21))) }

        asked shouldBe listOf(second to listOf(Row(21)))
    }

    /** These chapters are never new again, so losing them to a failed read would lose them for good. */
    @Test
    fun `a run queues every new chapter when what is held cannot be read`() = runTest {
        val asked = mutableListOf<Pair<Entry, List<Row>>>()

        val unreadable = testNewChapterDownloads { error("no database") }

        bannerRun(StoredType.MANGA, AppTaskProgress(), newChapterDownloads = unreadable)<Entry, Row>(
            StoredType.MANGA,
            entryId = { it.id },
            chapterId = { it.id },
            announce = {},
            queueDownloads = { asked += it },
        ) { it.arrived(second, listOf(Row(20)), listOf(Row(20))) }

        asked shouldBe listOf(second to listOf(Row(20)))
    }

    @Test
    fun `an entry is on the progress list only while it runs`() = runTest {
        val shown = mutableListOf<Triple<List<String>, Int, Int>>()
        val progress = UpdateProgressList<String>(2) { updating, done, total -> shown += Triple(updating, done, total) }

        progress.around("a") { progress.around("b") {} }

        shown shouldBe listOf(
            Triple(listOf("a"), 0, 2),
            Triple(listOf("a", "b"), 0, 2),
            Triple(listOf("a"), 1, 2),
            Triple(emptyList(), 2, 2),
        )
    }

    /** With merging off every source is its own card, so a stored group collapses nothing. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `with series merging off a copy of a chapter the group had is announced`(type: StoredType) = runTest {
        val managers = TestMergeManagers(mapOf(type.contentType to mapOf(1L to 7L, 2L to 7L)), mergingOn = false)
        val run = LibraryUpdateRun(
            ReconcileMergedChapters(mockk(), stitchers = emptySet()),
            managers.manga,
            managers.novel,
            mockk(),
            LibraryPreferences(InMemoryPreferenceStore()),
            AppTaskProgress(),
            NoHiddenEntries,
            testNewChapterDownloads(),
        )

        run<Entry, Row>(
            type,
            entryId = { it.id },
            chapterId = { it.id },
            announce = { announced += it },
            queueDownloads = {},
        ) { it.arrived(second, listOf(Row(20)), emptyList()) }

        announced.flatten().flatMap { (_, rows) -> rows.map { it.id } } shouldBe listOf(20L)
    }

    companion object {
        @JvmStatic
        fun otherCopyCases() = StoredType.entries.flatMap {
            listOf(Arguments.of(it, true, emptyList<Long>()), Arguments.of(it, false, listOf(20L)))
        }

        @JvmStatic
        fun mergedHideBadgeCases() = listOf(StoredType.MANGA, StoredType.NOVELS).flatMap {
            listOf(Arguments.of(it, true, 0), Arguments.of(it, false, 1))
        }
    }
}

/** No entry hidden, for the runs whose badge this test does not look at. */
private object NoHiddenEntries : LibraryHiddenRepository {
    override fun subscribe(type: StoredType) = flowOf(emptySet<Long>())
    override suspend fun isHidden(type: StoredType, id: Long) = false
    override suspend fun hide(type: StoredType, ids: List<Long>) = Unit
    override suspend fun unhide(type: StoredType, ids: List<Long>) = Unit
}
