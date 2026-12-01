package reikai.data.backup

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.backup.RestoreReviewRow
import reikai.domain.backup.RestoreReviewRows
import reikai.domain.entry.EntryId
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.library.StoredType
import reikai.domain.source.SourceKey
import kotlin.time.Instant

class RestoreReviewReaderTest {

    @Test
    fun `a restored copy and an existing one with the same title and author are a pair`() {
        selectRestoreReviewCandidates(listOf(EXISTING, RESTORED), setOf(RESTORED.id), emptySet()).toList() shouldBe
            listOf(RestoreReviewCandidate(RESTORED.id, EXISTING.id, "Test Series"))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("notPairs")
    internal fun `copies that are not an exact pair are not suggested`(
        case: String,
        entries: List<RestoreReviewEntry>,
        restored: Set<EntryId>,
        blocked: Set<Long>,
    ) {
        selectRestoreReviewCandidates(entries, restored, blocked).toList().shouldBeEmpty()
    }

    // The added ids pick the restored copy; a purge frees the top ids, so one joined after the run ended is not it.
    @ParameterizedTest(name = "{0}")
    @MethodSource("restoredCopies")
    fun `the restore's added ids and end decide which copy is the restored one`(
        case: String,
        favoriteAt: Long?,
        endedAt: Long?,
        paired: Boolean,
    ) = runTest {
        val rows = rows(
            listOf(
                RestoreReviewRow(EXISTING.id.rawId, EXISTING.source, EXISTING.title, EXISTING.author, false, null),
                RestoreReviewRow(
                    RESTORED.id.rawId,
                    RESTORED.source,
                    RESTORED.title,
                    RESTORED.author,
                    false,
                    favoriteAt?.let(Instant::fromEpochMilliseconds),
                ),
            ),
        )

        reader(rows).review(
            mapOf(StoredType.MANGA to 2L..2L),
            endedAt = endedAt?.let(Instant::fromEpochMilliseconds),
        ) shouldBe if (paired) listOf(RestoreReviewCandidate(RESTORED.id, EXISTING.id, "Test Series")) else emptyList()
    }

    @Test
    fun `a row whose title was too long to read is left out`() = runTest {
        val rows = rows(
            listOf(
                RestoreReviewRow(EXISTING.id.rawId, EXISTING.source, null, EXISTING.author, false, null),
                RestoreReviewRow(RESTORED.id.rawId, RESTORED.source, RESTORED.title, RESTORED.author, false, null),
            ),
        )

        reader(rows).review(mapOf(StoredType.MANGA to 2L..2L), endedAt = null) shouldBe emptyList()
    }

    @Test
    fun `the review is unavailable rather than comparing part of a large library`() = runTest {
        val rows = mockk<RestoreReviewRows> {
            coEvery { favorites(StoredType.MANGA, any(), any()) } answers {
                List(secondArg<Long>().toInt()) {
                    RestoreReviewRow(it.toLong(), SourceKey.Manga(1), "T", "A", false, null)
                }
            }
        }

        reader(rows).review(mapOf(StoredType.MANGA to 2L..2L), endedAt = null) shouldBe null
    }

    @Test
    fun `there is no review while series merging is off`() = runTest {
        val rows =
            rows(
                listOf(EXISTING, RESTORED).map {
                    RestoreReviewRow(it.id.rawId, it.source, it.title, it.author, false, null)
                },
            )

        reader(rows, merging = false).review(mapOf(StoredType.MANGA to 2L..2L), endedAt = null) shouldBe emptyList()
    }

    private fun rows(favorites: List<RestoreReviewRow>) = mockk<RestoreReviewRows> {
        coEvery { favorites(StoredType.MANGA, any(), any()) } returns favorites
    }

    private fun reader(rows: RestoreReviewRows, merging: Boolean = true) = RestoreReviewReader(
        rows,
        mockk<ReikaiLibraryPreferences> { every { seriesMergingEnabled.get() } returns merging },
    )

    private companion object {
        val EXISTING = RestoreReviewEntry(EntryId.Manga(1), SourceKey.Manga(41), "test series", " author ")
        val RESTORED = RestoreReviewEntry(EntryId.Manga(2), SourceKey.Manga(42), "  Test Series  ", "Author")

        @JvmStatic
        fun restoredCopies() = listOf(
            Arguments.of("no end known", null, null, true),
            Arguments.of("no library date known", null, 1_000L, true),
            Arguments.of("favourited before the run ended", 999L, 1_000L, true),
            Arguments.of("favourited as the run ended", 1_000L, 1_000L, true),
            Arguments.of("favourited after the run ended", 1_001L, 1_000L, false),
        )

        @JvmStatic
        fun notPairs() = listOf(
            Arguments.of(
                "a third copy makes the title ambiguous, even a hidden one",
                listOf(RESTORED, EXISTING, EXISTING.copy(id = EntryId.Manga(3), source = SourceKey.Manga(43))),
                setOf(RESTORED.id),
                setOf(3L),
            ),
            Arguments.of("a hidden or merged series", listOf(RESTORED, EXISTING), setOf(RESTORED.id), setOf(1L)),
            Arguments.of(
                "two copies from one source",
                listOf(RESTORED, EXISTING.copy(source = RESTORED.source)),
                setOf(RESTORED.id),
                emptySet<Long>(),
            ),
            Arguments.of(
                "a manga and a novel sharing a row id",
                listOf(RESTORED, EXISTING.copy(id = EntryId.Novel(2), source = SourceKey.Novel("plugin"))),
                setOf(RESTORED.id),
                emptySet<Long>(),
            ),
            Arguments.of(
                "a blank author",
                listOf(RESTORED.copy(author = null), EXISTING.copy(author = " ")),
                setOf(RESTORED.id),
                emptySet<Long>(),
            ),
            Arguments.of(
                "two restored copies",
                listOf(RESTORED, EXISTING),
                setOf(RESTORED.id, EXISTING.id),
                emptySet<Long>(),
            ),
            Arguments.of(
                "two copies already on the device",
                listOf(RESTORED, EXISTING),
                emptySet<EntryId>(),
                emptySet<Long>(),
            ),
        )
    }
}
