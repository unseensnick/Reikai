package reikai.presentation.details

import androidx.lifecycle.ViewModel
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.presentation.MainDispatcherExtension
import reikai.util.virtualDispatchers

/** The details adapters' shared state pipeline: never mapped where it is asked for, and stopped with its screen. */
class NeutralDetailsStateTest {

    @JvmField
    @RegisterExtension
    val main = MainDispatcherExtension()

    private val source = MutableStateFlow(1)

    private val duplicates = MutableStateFlow(Unit)

    private val model = main.track(object : ViewModel() {})

    private val noVolumes = DetailsVolumeInputs(noVolumePicking(), StoredType.MANGA)

    private fun neutral(value: Int): EntryDetailsScreenState = loadedDetails().copy(
        entryId = EntryId.Manga(value.toLong()),
    )

    private fun mappedOnTheSpot(value: Int): EntryDetailsScreenState = error("mapped where it was asked for")

    // The mapper runs on Dispatchers.Default, which this puts on the test scheduler beside Main.
    @BeforeEach
    fun setUp() {
        virtualDispatchers(UnconfinedTestDispatcher())
    }

    // Main stays set, so the extension can stop the model on it before it resets Main.
    @AfterEach
    fun tearDown() = unmockkStatic(Dispatchers::class)

    /** The mapping walks every chapter row, and asking for the state happens on Main, in composition. */
    @Test
    fun `a first open starts from Loading rather than mapping the model on the spot`() {
        model.neutralDetailsState(source, duplicates, noVolumes, noTagAliases(), flowOf(emptyMap())) { value, _, _ ->
            mappedOnTheSpot(value)
        }.value shouldBe
            EntryDetailsScreenState.Loading
    }

    /** Each re-entry to the screen asks again, and a second adapter would leave its sharing coroutine behind. */
    @Test
    fun `a screen entered again over the same model gets what it was given the first time`() {
        val first = model.keptForScreen(KEY) { Any() }

        model.keptForScreen(KEY) { Any() } shouldBeSameInstanceAs first
    }

    @Test
    fun `the mapper stops when the last collector leaves`() = runTest {
        val state = model.neutralDetailsState(source, duplicates, noVolumes, noTagAliases(), flowOf(emptyMap())) {
                value,
                _,
                _,
            ->
            neutral(value)
        }
        val collector = backgroundScope.launch { state.collect {} }
        source.subscriptionCount.first { it == 1 }

        collector.cancel()

        source.subscriptionCount.first { it == 0 } shouldBe 0
    }

    /** The copies filter is a pass over every row, so it is built with the rest of the state, off Main. */
    @Test
    fun `Only copies narrows the rows in the state itself`() = runTest {
        val copies = listOf(1L, 2L)
        val rows = loadedDetails(
            items = listOf(
                detailsChapter(1L, "Copy one", 1.0),
                detailsChapter(2L, "Copy two", 1.0),
                detailsChapter(3L, "Other", 2.0),
            ),
            duplicates = DuplicateMarks(copies = copies.associateWith { copies }, marks = emptyMap()),
        )
        val state = model.neutralDetailsState(
            MutableStateFlow(rows),
            duplicates,
            noVolumes,
            noTagAliases(),
            flowOf(emptyMap()),
        ) {
                value,
                _,
                _,
            ->
            value
        }
        val collector = backgroundScope.launch { state.collect {} }
        state.first { it is EntryDetailsScreenState.Loaded }

        noVolumes.setOnlyCopies(true)

        val shown = state.first {
            (it as? EntryDetailsScreenState.Loaded)?.volumeViews?.onlyCopies == true
        } as EntryDetailsScreenState.Loaded

        shown.volumeViews.items.orEmpty().map { (it as EntryChapterListItem.Chapter).id } shouldBe copies
        collector.cancel()
    }

    @Test
    fun `the rows of chapters translated whole carry their name translated, blank for one with none`() = runTest {
        val rows = loadedDetails(
            items = listOf(
                detailsChapter(1L, "One", 1.0),
                detailsChapter(2L, "Two", 2.0),
                detailsChapter(3L, "Three", 3.0),
            ),
        )
        val finished = flowOf(mapOf(1L to "Uno", 2L to ""))
        val state = model.neutralDetailsState(MutableStateFlow(rows), duplicates, noVolumes, noTagAliases(), finished) {
                value,
                _,
                _,
            ->
            value
        }
        val collector = backgroundScope.launch { state.collect {} }

        val shown = state.first { it is EntryDetailsScreenState.Loaded } as EntryDetailsScreenState.Loaded

        shown.chapters.items.map { (it as EntryChapterListItem.Chapter).translatedName } shouldBe
            listOf("Uno", "", null)
        collector.cancel()
    }

    // The volume views copy the rows, so the marks are put on the rows first or the copies never show them
    @Test
    fun `rows shown through Only copies carry their translated names too`() = runTest {
        val copies = listOf(1L, 2L)
        val rows = loadedDetails(
            items = listOf(detailsChapter(1L, "Copy one", 1.0), detailsChapter(2L, "Copy two", 1.0)),
            duplicates = DuplicateMarks(copies = copies.associateWith { copies }, marks = emptyMap()),
        )
        noVolumes.setOnlyCopies(true)
        val state = model.neutralDetailsState(
            MutableStateFlow(rows),
            duplicates,
            noVolumes,
            noTagAliases(),
            flowOf(mapOf(1L to "Uno")),
        ) { value, _, _ -> value }
        val collector = backgroundScope.launch { state.collect {} }

        val shown = state.first {
            (it as? EntryDetailsScreenState.Loaded)?.volumeViews?.onlyCopies == true
        } as EntryDetailsScreenState.Loaded

        shown.volumeViews.items.orEmpty().map { (it as EntryChapterListItem.Chapter).translatedName } shouldBe
            listOf("Uno", null)
        collector.cancel()
    }

    private companion object {
        const val KEY = "test"
    }
}
