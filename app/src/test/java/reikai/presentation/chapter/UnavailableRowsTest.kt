package reikai.presentation.chapter

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.data.chapter.UnavailableChapter
import reikai.domain.entry.EntryId
import reikai.domain.library.ContentType
import reikai.domain.library.StoredType

class UnavailableRowsTest {
    private val chapter = UnavailableChapter(1, 10, "Book", "7", "Old", 900, false, true, 5)

    @Test
    fun `Advanced follows Content shown without confusing overlapping ids`() = runTest {
        val shown = MutableStateFlow(ContentType.ALL)
        val reviews = unavailableRows(
            null,
            shown,
            related = { error("No group in global review") },
            observe = { type, owners ->
                owners shouldBe null
                flowOf(listOf(chapter.copy(since = 900L + type.ordinal)))
            },
            sourceName = { type, _ -> type.name },
        ).onEach { shown.value = ContentType.MANGA }.take(2).toList()

        reviews.first().map { it.entry } shouldBe listOf(EntryId.Novel(1), EntryId.Manga(1))
        reviews.first().map { it.sourceName } shouldBe listOf("NOVELS", "MANGA")
        reviews.last().single().entry shouldBe EntryId.Manga(1)
    }

    @Test
    fun `a hidden title never becomes a global search`() = runTest {
        unavailableRows(
            EntryId.Novel(1),
            flowOf(ContentType.MANGA),
            related = { error("Hidden title") },
            observe = { _, _ -> error("Hidden rows") },
            sourceName = { _, _ -> error("Hidden source") },
        ).first() shouldBe emptyList()
    }

    @Test
    fun `a departing member disappears and repeated sources resolve once per list`() = runTest {
        val members = MutableStateFlow(listOf(1L, 2L))
        var calls = 0
        val lists = unavailableRows(
            EntryId.Novel(1),
            flowOf(ContentType.ALL),
            related = { members },
            observe = { type, owners ->
                type shouldBe StoredType.NOVELS
                flowOf(checkNotNull(owners).map { chapter.copy(owner = it, id = it) })
            },
            sourceName = { _, _ ->
                calls++
                "Source"
            },
        ).onEach { members.value = listOf(1L) }.take(2).toList()

        lists.first().map { it.entry } shouldBe listOf(EntryId.Novel(1), EntryId.Novel(2))
        lists.last().single().entry shouldBe EntryId.Novel(1)
        calls shouldBe 2
    }
}
