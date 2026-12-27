package reikai.translate

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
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
import kotlin.coroutines.cancellation.CancellationException

/** Which members a series' names are listed by, in whose order, and what is read to do it. */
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

    // As a database that fails, or a run that is stopped, ends a read
    private fun broken(with: Exception) = TestMergeManagers(emptyMap(), mergingOn = true).let { managers ->
        MergedSpellings(
            glossary,
            mockk { coEvery { computeRelatedIds(any()) } throws with },
            managers.novel,
            mockk(),
            mockk(),
        )
    }

    @Test
    fun `a series whose group cannot be read lists its names as they are`() = runTest {
        val own = listOf(name("Leon"))

        broken(IllegalStateException("disk")).listed(EntryId.Manga(1), own) shouldBe own
    }

    @Test
    fun `a stopped read of the names stops its caller`() = runTest {
        shouldThrow<CancellationException> { broken(CancellationException()).listed(EntryId.Manga(1), emptyList()) }
    }

    private fun name(target: String) = GlossaryTerm("레온", target, learned = true)

    // What series 1 lists, merged with series 2, each having learned a spelling
    private suspend fun listed(type: StoredType, own: String, other: String, vararg groups: List<Long>): List<String> {
        glossary.learn(type, 1, listOf(name(own)))
        glossary.learn(type, 2, listOf(name(other)))
        return merged(type, *groups).listed(EntryId.of(type, 1), listOf(name(own))).map { it.target }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a name is spelled as the best ranked member's, not the first stored one's`(type: StoredType) = runTest {
        listed(type, "Leon", "Reon", listOf(1, 2)) shouldBe listOf("Reon")
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a name only another member knows is listed, by its own series alone once unmerged`(
        type: StoredType,
    ) = runTest {
        glossary.learn(type, 2, listOf(name("Reon")))

        val lists = listOf(merged(type, listOf(1, 2)), merged(type)).map { it.listed(EntryId.of(type, 1), emptyList()) }

        lists shouldBe listOf(listOf(name("Reon")), emptyList())
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `members that agree are not ranked, which reads all their chapters`(type: StoredType) = runTest {
        (listed(type, "Leon", "Leon", listOf(1, 2)) to ranked) shouldBe (listOf("Leon") to emptyList<List<Long>>())
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a series alone keeps its spellings and reads no other glossary`(type: StoredType) = runTest {
        (listed(type, "Leon", "Reon") to glossaryReads) shouldBe (listOf("Leon") to 0)
    }
}
