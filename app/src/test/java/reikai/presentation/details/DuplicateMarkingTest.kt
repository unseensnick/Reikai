package reikai.presentation.details

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.chapter.ChapterCopyMark
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.isApart
import reikai.domain.library.ContentType
import reikai.domain.library.StoredType
import reikai.domain.merge.MergedChapterUnitRepository
import reikai.domain.merge.MergedGroupStitcher
import reikai.domain.merge.ReconcileMergedChapters
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.core.common.preference.InMemoryPreferenceStore

/** A screen builds a marking per composition entry over the model's scope, which outlives each one. */
class DuplicateMarkingTest {

    private val repository = InMemoryChapterCopyMarks()
    private val store = InMemoryPreferenceStore()
    private var reconcile = ReconcileMergedChapters(mockk(relaxed = true), emptySet())

    @Test
    fun `the marks stop being read when the last collector leaves`() = runTest {
        val marking = DuplicateMarking(
            StoredType.MANGA,
            repository,
            store.getBoolean("show_skipped_duplicates", true),
            store.getBoolean("skip_dupe", true),
            backgroundScope,
            backgroundScope,
            reconcile,
            reread = {},
            offerUndo = { false },
        )
        val collector = backgroundScope.launch { marking.marks.collect {} }
        runCurrent()
        repository.marks(StoredType.MANGA).subscriptionCount.first { it == 1 }

        collector.cancel()
        runCurrent()

        repository.marks(StoredType.MANGA).subscriptionCount.value shouldBe 0
    }

    /** With either switch off the reader skips no copies, so the list marks none. */
    @ParameterizedTest(name = "show {0}, reader skips {1}")
    @CsvSource("true, false, false", "false, true, false", "true, true, true")
    fun `the list marks copies only while it shows them and the reader skips them`(
        show: Boolean,
        skip: Boolean,
        marked: Boolean,
    ) = runTest {
        val marking = DuplicateMarking(
            StoredType.MANGA,
            repository,
            store.getBoolean("show_skipped_duplicates", show),
            store.getBoolean("skip_dupe", skip),
            backgroundScope,
            backgroundScope,
            reconcile,
            reread = {},
            offerUndo = { false },
        )
        backgroundScope.launch { marking.marks.collect {} }
        runCurrent()

        (marking.marks.value != null) shouldBe marked
    }

    /** The marks as they stood each time the list was told to read itself again. */
    private val reread = mutableListOf<CopyMarks>()

    private val a = MarkableChapter(ownerId = 1L, url = "/a")
    private val b = MarkableChapter(ownerId = 2L, url = "/b")

    /** Runs [act] on a marking whose Undo is answered with [undo], and returns the marks it leaves. */
    private suspend fun TestScope.marksAfter(
        undo: Boolean,
        beforeUndo: suspend () -> Unit = {},
        act: DuplicateMarking.(List<MarkableChapter>) -> Unit,
    ): Map<MarkableChapter, CopyMark?> {
        virtualDispatchers(StandardTestDispatcher(testScheduler))
        try {
            val marking = DuplicateMarking(
                StoredType.MANGA,
                repository,
                store.getBoolean("show_skipped_duplicates", true),
                store.getBoolean("skip_dupe", true),
                backgroundScope,
                this,
                reconcile,
                reread = { reread += repository.loadedMarks(StoredType.MANGA) },
                offerUndo = {
                    beforeUndo()
                    undo
                },
            )
            marking.act(listOf(a, b))
            runCurrent()
            return marking.marksOf(listOf(a, b))
        } finally {
            resetVirtualDispatchers()
        }
    }

    private suspend fun separate(vararg chapters: MarkableChapter) =
        repository.set(StoredType.MANGA, chapters.map { ChapterCopyMark(it.ownerId, it.url, CopyMark.KeepSeparate) })

    @Test
    fun `chapters of two sources marked the same share one group`() = runTest {
        val marks = marksAfter(undo = false, act = SAME)

        marks.values.distinct().single().shouldBeInstanceOf<CopyMark.Group>().isApart shouldBe false
    }

    /** Under a new key, a backup from before the third chapter was added would restore as a second group. */
    @Test
    fun `a group keeps its key as chapters are added`() = runTest {
        repository.set(StoredType.MANGA, listOf(ChapterCopyMark(a.ownerId, a.url, CopyMark.Group(5L))))

        marksAfter(undo = false, act = SAME).values.toSet() shouldBe setOf(CopyMark.Group(5L))
    }

    /** Or the rule that wrongly matched them with a third chapter would do it again. */
    @Test
    fun `chapters kept separate and then joined still match nothing else`() = runTest {
        separate(a, b)

        val marks = marksAfter(undo = false, act = SAME)

        marks.values.distinct().single().shouldBeInstanceOf<CopyMark.Group>().isApart shouldBe true
    }

    @Test
    fun `undo puts back what each chapter had`() = runTest {
        separate(a)

        marksAfter(undo = true, act = SAME) shouldBe mapOf(a to CopyMark.KeepSeparate, b to null)
    }

    /** Messages queue, so the first one's Undo can be tapped after a second change. */
    @Test
    fun `undo leaves a chapter marked again since as it is`() = runTest {
        marksAfter(undo = true, beforeUndo = { separate(b) }, act = SAME) shouldBe
            mapOf(a to null, b to CopyMark.KeepSeparate)
    }

    /** The list watches chapters, which a mark leaves alone. */
    @Test
    fun `the list is read again once the marks are stored`() = runTest {
        val _ = marksAfter(undo = false, act = DuplicateMarking::keepSeparate)

        reread shouldBe listOf(repository.loadedMarks(StoredType.MANGA))
        reread.single().keys shouldBe setOf(a.ownerId, b.ownerId)
    }

    /** Read in the model, so a turn of the phone between the tap and the answer keeps the dialog. */
    @Test
    fun `the copies dialog's lines are held until it is closed`() = runTest {
        separate(a)
        val copies = listOf(a, b).mapIndexed { index, it ->
            ChapterCopy(index + 1L, it, "Chapter 1", sourceName = null, scanlator = null)
        }

        lateinit var marking: DuplicateMarking
        val _ = marksAfter(undo = false) {
            marking = this
            showCopies(selected = 1, duplicates = emptySet()) { copies }
        }

        marking.openCopies.value shouldBe
            copyLines(copies, mapOf(a to CopyMark.KeepSeparate, b to null), selected = 1, duplicates = emptySet())
        marking.closeCopies()
        marking.openCopies.value shouldBe null
    }

    /** A merged list is stored, so a mark no rebuild follows would change nothing the user sees. */
    @Test
    fun `a merged series is rebuilt with the new marks before the list is read again`() = runTest {
        val claimed = mutableListOf<CopyMarks>()
        val units = mockk<MergedChapterUnitRepository>(relaxed = true) {
            coEvery { claimPendingGroups(any()) } answers {
                claimed += repository.marks(StoredType.MANGA).value
                emptyList()
            }
        }
        val stitcher = mockk<MergedGroupStitcher>(relaxed = true) {
            every { contentType } returns ContentType.MANGA
            every { hiddenChapters } returns InMemoryPreferenceStore().getStringSet("hidden", emptySet())
        }
        reconcile = ReconcileMergedChapters(units, setOf(stitcher))

        val _ = marksAfter(undo = false, act = DuplicateMarking::keepSeparate)

        claimed.last().keys shouldBe setOf(a.ownerId, b.ownerId)
    }

    @Test
    fun `joining a chapter brings along the ones it was joined to`() = runTest {
        val earlier = MarkableChapter(ownerId = 1L, url = "/earlier")
        repository.set(
            StoredType.MANGA,
            listOf(a, earlier).map {
                ChapterCopyMark(it.ownerId, it.url, CopyMark.Group(7L))
            },
        )

        val marks = marksAfter(undo = false, act = SAME)

        repository.loadedMarks(StoredType.MANGA, earlier.ownerId)[earlier.url] shouldBe marks.getValue(b)
    }

    @Test
    fun `matching automatically clears the marks`() = runTest {
        separate(a, b)

        marksAfter(undo = false, act = DuplicateMarking::matchAutomatically) shouldBe mapOf(a to null, b to null)
    }

    private companion object {
        val SAME: DuplicateMarking.(List<MarkableChapter>) -> Unit = { chapters -> markSame { chapters } }
    }
}
