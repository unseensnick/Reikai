package reikai.data.backup

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.entry.EntryId
import reikai.domain.library.FakeLibraryHiddenRepository
import reikai.domain.library.LibraryHiddenRepository
import reikai.domain.library.StoredType

class RestoreHiddenEntriesTest {

    // The count is the behaviour: keep runs after every restore batch, so it must not rewrite every hide each time.
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `keep writes only the device hides a batch cleared`(
        case: String,
        stillHidden: Set<Long>,
        written: List<Long>,
    ) = runTest {
        val repository = RecordingHidden(FakeLibraryHiddenRepository(stillHidden.mapTo(HashSet()) { manga(it) }))

        RestoreHiddenEntries(repository).keep(StoredType.MANGA, setOf(1L, 2L, 3L))

        repository.written shouldBe written
        repository.subscribeNow() shouldBe setOf(1L, 2L, 3L)
    }

    private class RecordingHidden(private val fake: FakeLibraryHiddenRepository) : LibraryHiddenRepository by fake {
        val written = mutableListOf<Long>()

        override suspend fun hide(type: StoredType, ids: List<Long>) {
            written += ids
            fake.hide(type, ids)
        }

        fun subscribeNow() = fake.rows.value.mapTo(HashSet()) { it.rawId }
    }

    companion object {
        private fun manga(id: Long) = EntryId.of(StoredType.MANGA, id)

        @JvmStatic
        fun cases() = listOf(
            Arguments.of("none cleared", setOf(1L, 2L, 3L), emptyList<Long>()),
            Arguments.of("one cleared", setOf(1L, 3L), listOf(2L)),
            Arguments.of("all cleared", emptySet<Long>(), listOf(1L, 2L, 3L)),
        )
    }
}
