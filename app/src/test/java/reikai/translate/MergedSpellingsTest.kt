package reikai.translate

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.entry.EntryId
import reikai.domain.library.ContentType
import reikai.domain.library.StoredType
import reikai.domain.manga.MergedChapterProvider
import reikai.domain.merge.TestMergeManagers
import reikai.domain.novel.NovelMergedChapterProvider
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm

/** Which members a series' names are settled among, by whose order, and what is read to do it. */
class MergedSpellingsTest {

    private val glossary = FakeGlossaryRepository()
    private var glossaryReads = 0

    // Every list of members ranked; the last stored leads
    private val ranked = mutableListOf<List<Long>>()

    private fun merged(type: StoredType, vararg groups: List<Long>): MergedSpellings {
        val content = if (type == StoredType.MANGA) ContentType.MANGA else ContentType.NOVELS
        val memberships = groups.flatMapIndexed { i, ids -> ids.map { it to i + 100L } }.toMap()
        val managers = TestMergeManagers(mapOf(content to memberships), mergingOn = true)
        fun rank(ids: List<Long>) = ids.also { ranked += it }.sortedDescending()
        return MergedSpellings(
            object : GlossaryRepository by glossary {
                override suspend fun termsOf(type: StoredType, entryIds: Collection<Long>) =
                    glossary.termsOf(type, entryIds).also { glossaryReads++ }
            },
            managers.manga,
            managers.novel,
            mockk<MergedChapterProvider> { coEvery { rankedMemberIds(any(), any()) } answers { rank(firstArg()) } },
            mockk<NovelMergedChapterProvider> {
                coEvery { rankedMemberIds(any(), any(), any()) } answers { rank(firstArg()) }
            },
        )
    }

    private suspend fun learned(type: StoredType, id: Long, target: String) =
        glossary.learn(type, id, listOf(GlossaryTerm("레온", target, learned = true)))

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a name is spelled as the best ranked member's, not the first stored one's`(type: StoredType) = runTest {
        learned(type, 1, "Leon")
        learned(type, 2, "Reon")

        val spellings = merged(type, listOf(1, 2))

        spellings.of(EntryId.of(type, 1)).replaced shouldBe mapOf("Leon" to "Reon")
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `members that agree are not ranked, which reads all their chapters`(type: StoredType) = runTest {
        learned(type, 1, "Leon")
        learned(type, 2, "Leon")

        val found = merged(type, listOf(1, 2)).of(listOf(EntryId.of(type, 1)))

        (found to ranked) shouldBe (emptyMap<EntryId, Any>() to emptyList<List<Long>>())
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a series alone keeps its spellings and reads no glossary`(type: StoredType) = runTest {
        learned(type, 1, "Leon")
        learned(type, 2, "Reon")

        val found = merged(type).of(listOf(EntryId.of(type, 1)))

        (found to glossaryReads) shouldBe (emptyMap<EntryId, Any>() to 0)
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `many series are settled in one read of their glossaries, each group once`(type: StoredType) = runTest {
        listOf(1L to "Leon", 2L to "Reon", 3L to "Leon", 4L to "Lion").forEach { (id, target) ->
            learned(type, id, target)
        }

        val found = merged(type, listOf(1, 2), listOf(3, 4)).of((1L..4L).map { EntryId.of(type, it) })

        found.mapValues { it.value.replaced }.filterValues { it.isNotEmpty() }.keys.map { it.rawId }.toSet() shouldBe
            setOf(1L, 2L, 3L, 4L)
        (glossaryReads to ranked.size) shouldBe (1 to 2)
    }
}
