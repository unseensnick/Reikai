package reikai.presentation.translate

import androidx.lifecycle.viewModelScope
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.translate.ChapterKey
import reikai.translate.ModelsState
import reikai.translate.QueueEntry
import reikai.translate.QueueSubject
import reikai.translate.SeriesRow
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationQueue
import reikai.util.resetVirtualDispatchers
import reikai.util.restubDefaultDispatcher
import reikai.util.virtualDispatchers

/** The queue screen names each series and chapter through its own type's subject, a manga and a novel of one id apart. */
class TranslationQueueRowsTest {

    private var model: TranslationQueueScreenModel? = null

    @AfterEach
    fun tearDown() {
        model?.viewModelScope?.cancel()
        resetVirtualDispatchers()
    }

    @Test
    fun `each queued series and chapter is named by its own type, though a manga and a novel share an id`() {
        val shown = shownFor(
            listOf(QueueEntry(1, 1, 11, 1, StoredType.NOVELS), QueueEntry(2, 1, 11, 1, StoredType.MANGA)),
            listOf(subject(StoredType.NOVELS, "Novel"), subject(StoredType.MANGA, "Manga")),
        )

        shown shouldBe listOf(
            "Novel 1" to listOf(ChapterKey(StoredType.NOVELS, 11) to "Novel chapter 11"),
            "Manga 1" to listOf(ChapterKey(StoredType.MANGA, 11) to "Manga chapter 11"),
        )
    }

    @Test
    fun `a merged series' member is listed under the series its group is listed as, though that one is not queued`() {
        val shown = shownFor(
            listOf(QueueEntry(1, 3, 11, 1, StoredType.NOVELS)),
            listOf(subject(StoredType.NOVELS, "Novel", listed = mapOf(3L to 2L))),
        )

        shown shouldBe listOf("Novel 2" to listOf(ChapterKey(StoredType.NOVELS, 11) to "Novel chapter 11"))
    }

    // Each series the queue model shows, by title, with its chapters by key and name
    private fun shownFor(queued: List<QueueEntry>, subjects: List<QueueSubject>): List<Pair<String, Any>> {
        virtualDispatchers()
        var shown: List<Pair<String, Any>> = emptyList()
        runTest {
            val queue = mockk<TranslationQueue>(relaxed = true) {
                every { this@mockk.queued } returns MutableStateFlow(queued)
                every { running } returns MutableStateFlow(emptySet())
                every { failed } returns MutableStateFlow(emptyList())
                every { paused } returns MutableStateFlow(false)
            }
            restubDefaultDispatcher()
            val model = TranslationQueueScreenModel(
                queue,
                subjects,
                mockk(),
                mockk(relaxed = true) { every { state } returns MutableStateFlow(ModelsState.READY) },
                this,
            ).also { model = it }
            val collecting = launch { model.state.collect {} }
            advanceUntilIdle()

            shown = model.state.value.series.map { series ->
                series.title to series.chapters.map { it.key to it.name }
            }
            collecting.cancel()
        }
        return shown
    }

    private fun subject(type: StoredType, word: String, listed: Map<Long, Long> = emptyMap()) = mockk<QueueSubject> {
        every { this@mockk.type } returns type
        coEvery { rows(any()) } answers {
            firstArg<Collection<Long>>().map { id ->
                SeriesRow(TranslatedSeries(EntryId.of(type, id), "src", "/$id"), 0, "$word $id")
            }
        }
        coEvery { chapterNames(any()) } returns mapOf(11L to "$word chapter 11")
        every { mergeManager } returns mockk {
            coEvery { relatedIdsOf(any()) } answers {
                firstArg<List<Long>>().associateWith { id -> listOfNotNull(listed[id], id) }
            }
        }
    }
}
