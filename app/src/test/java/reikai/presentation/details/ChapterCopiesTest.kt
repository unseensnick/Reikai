package reikai.presentation.details

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.chapter.ChapterCopyMark
import reikai.domain.chapter.ChapterCoverage
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.library.StoredType
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.source.SourceKey
import reikai.presentation.ComposeTestHost
import reikai.presentation.components.DownloadProgress
import reikai.util.mockIoDispatcher
import reikai.util.resetIoDispatcher
import tachiyomi.core.common.preference.InMemoryPreferenceStore

/** What a merged series' page offers when its sources were matched wrongly, as the reader reaches it. */
@RunWith(RobolectricTestRunner::class)
class ChapterCopiesTest {

    @get:Rule
    val compose = createComposeRule()

    private val repository = InMemoryChapterCopyMarks()
    private val marks get() = repository.marks(StoredType.MANGA).value
    private var opened: Pair<Long, Long>? = null
    private var managed = false
    private var dismissed = false

    private fun marking(): DuplicateMarking {
        val store = InMemoryPreferenceStore()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        return DuplicateMarking(
            StoredType.MANGA,
            repository,
            store.getBoolean("show_skipped_duplicates", false),
            store.getBoolean("skip_dupe", false),
            scope,
            scope,
            ReconcileMergedChapters(mockk(relaxed = true), emptySet()),
            reread = {},
            offerUndo = { false },
        )
    }

    /** A page over sources Alpha (1) and Beta (2), whose [selected] rows are copies of each other's. */
    private fun show(selected: Set<Long>, warnedSource: String? = null) {
        val state = MutableStateFlow(
            loadedDetails(items = listOf(detailsChapter(1L, "Row 1", 1.0), detailsChapter(2L, "Row 2", 2.0))).copy(
                mergeSources = listOf(EntryMergeSource(1L, "Alpha"), EntryMergeSource(2L, "Beta")),
                selection = selected,
                capabilities = EntryCapabilities(mismatchedSourceName = warnedSource),
            ),
        )
        val copies = selected.flatMap { id ->
            listOf(copyOf(owner = 1L, id = id, source = "Alpha"), copyOf(owner = 2L, id = id + 10, source = "Beta"))
        }
        val marking = marking()
        val behavior = mockk<EntryDetailsBehavior>(relaxed = true).also { fake ->
            fake.servesThroughVolumeViews(state, noVolumePicking())
            every { fake.downloadProgress(any()) } returns DownloadProgress.Unsupported
            every { fake.duplicateMarking } returns marking
            every { fake.copiesOfSelected(any()) } returns { copies }
            every { fake.showManageSourcesDialog() } answers { managed = true }
            every { fake.dismissMismatchedSource() } answers { dismissed = true }
        }
        val nav = EntryDetailsNavigation(
            navigateUp = {},
            onOpenChapter = {},
            onOpenCopy = { owner, chapter -> opened = owner to chapter },
            viewedSource = DetailsViewedSource(SourceKey.Manga(1L), browsable = true),
            onOpenFilterSettings = {},
        )
        compose.setContent { ComposeTestHost { DetailsContentHost(behavior, nav = nav).Content() } }
    }

    private fun copyOf(owner: Long, id: Long, source: String) =
        ChapterCopy(id, MarkableChapter(owner, "/$owner/$id"), "$source chapter $id", source, scanlator = null)

    private fun chooseInMenu(action: String) {
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText(action).performClick()
        compose.waitForIdle()
    }

    @Test
    fun `one source's copy can be opened from the copies of a chapter`() {
        show(selected = setOf(1L))

        chooseInMenu("Show copies")
        compose.onNodeWithText("Beta chapter 11").assertExists()
        compose.onAllNodesWithText("Open")[1].performClick()

        opened shouldBe (2L to 11L)
    }

    @Test
    fun `a combined release changes only the chosen copy and keeps its manual group`() = runTest {
        mockIoDispatcher(UnconfinedTestDispatcher(testScheduler))
        try {
            val prior = repository.coverage(StoredType.MANGA, 2L, 11L, "/2/11")
            val mark = CopyMark.Group(50L)
            repository.set(StoredType.MANGA, listOf(ChapterCopyMark(2L, "/2/11", mark)))
            show(selected = setOf(1L))
            chooseInMenu("Show copies")
            compose.onAllNodesWithText("Parts and ranges")[1].performClick()
            compose.onNodeWithText("Combined chapters").performClick()
            compose.onAllNodes(hasSetTextAction())[0].performTextInput("45")
            compose.onNodeWithText("Save").assertIsNotEnabled()
            compose.onAllNodes(hasSetTextAction())[1].performTextInput("46")
            compose.onNodeWithText("Save").performClick()
            compose.waitForIdle()

            repository.coverage(prior.type, prior.ownerId, prior.chapterId, prior.url).coverage shouldBe
                ChapterCoverage(45, 46, 1, 1)
            marks shouldBe mapOf(2L to mapOf("/2/11" to mark))
        } finally {
            resetIoDispatcher()
        }
    }

    @Test
    fun `keeping one source separate splits every selected chapter of it`() {
        show(selected = setOf(1L, 2L))

        chooseInMenu("Show copies")
        compose.onAllNodesWithText("Keep separate")[1].performClick()
        compose.waitForIdle()

        marks shouldBe mapOf(2L to mapOf("/2/11" to CopyMark.KeepSeparate, "/2/12" to CopyMark.KeepSeparate))
    }

    /** Two rows of one source the rule matches with each other have no copy outside the selection. */
    @Test
    fun `selected rows that are copies of each other can be kept separate`() {
        val rows = listOf(copyOf(owner = 1L, id = 1L, source = "Alpha"), copyOf(owner = 1L, id = 2L, source = "Alpha"))

        copyLines(rows, emptyMap(), selected = 2, duplicates = setOf(1L, 2L)).single().canKeepSeparate shouldBe true
        copyLines(rows, emptyMap(), selected = 2, duplicates = emptySet()).single().canKeepSeparate shouldBe false
    }

    @Test
    fun `marking rows the same chapter joins every source's copy of them`() {
        show(selected = setOf(1L, 2L))

        chooseInMenu("Same chapter")

        marks.values.flatMap { it.values }.groupingBy { it }.eachCount().values.toList() shouldBe listOf(4)
    }

    @Test
    fun `the numbering warning opens Manage sources and can be closed`() {
        show(selected = emptySet(), warnedSource = "Alpha")
        compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasText("Dismiss"))

        compose.onNodeWithText("Manage sources").performClick()
        (managed to dismissed) shouldBe (true to false)
        compose.onNodeWithText("Dismiss").performClick()

        dismissed shouldBe true
    }
}
