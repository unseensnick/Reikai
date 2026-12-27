package reikai.translate

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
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
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import kotlin.coroutines.cancellation.CancellationException

/** Which members a series' names are listed by, in whose order, and what is read to do it. */
class MergedSpellingsTest {

    private val glossary = FakeGlossaryRepository()
    private val settings = FakeEntryTranslationSettings()

    // The series each read of the glossaries took
    private val glossaryReads = mutableListOf<List<Long>>()

    // Every list of members ranked; the last stored leads
    private val ranked = mutableListOf<List<Long>>()

    private fun TestScope.merged(type: StoredType, vararg groups: List<Long>): MergedSpellings {
        val content = if (type == StoredType.MANGA) ContentType.MANGA else ContentType.NOVELS
        val memberships = groups.flatMapIndexed { i, ids -> ids.map { it to i + 100L } }.toMap()
        val managers = TestMergeManagers(mapOf(content to memberships), mergingOn = true)
        fun rank(ids: List<Long>) = ids.also { ranked += it }.sortedDescending()
        return MergedSpellings(
            object : GlossaryRepository by glossary {
                override suspend fun termsOf(type: StoredType, entryIds: Collection<Long>) =
                    glossary.termsOf(type, entryIds).also { glossaryReads += entryIds.toList() }
            },
            settings,
            managers.manga,
            managers.novel,
            mockk<MergedChapterProvider> { coEvery { rankedMemberIds(any(), any()) } answers { rank(firstArg()) } },
            mockk<NovelMergedChapterProvider> {
                coEvery { rankedMemberIds(any(), any(), any()) } answers { rank(firstArg()) }
            },
            backgroundScope,
        )
    }

    // As a database that fails, or a run that is stopped, ends a read
    private fun TestScope.broken(with: Exception) = TestMergeManagers(emptyMap(), mergingOn = true).let { managers ->
        MergedSpellings(
            glossary,
            settings,
            mockk { coEvery { computeRelatedIds(any()) } throws with },
            managers.novel,
            mockk(),
            mockk(),
            backgroundScope,
        )
    }

    @Test
    fun `a series whose group cannot be read lists its names as they are`() = runTest {
        val own = listOf(name("Leon").copy(language = "en"))
        glossary.learn(StoredType.MANGA, 1, own + name("León").copy(language = "es"))

        broken(IllegalStateException("disk")).listed(EntryId.Manga(1), "en") shouldBe own
    }

    @Test
    fun `a stopped read of the names stops its caller`() = runTest {
        shouldThrow<CancellationException> { broken(CancellationException()).listed(EntryId.Manga(1), "en") }
    }

    private fun name(target: String) = GlossaryTerm("레온", target, learned = true)

    // What series 1 lists, merged with series 2, each having learned a spelling
    private suspend fun TestScope.listed(
        type: StoredType,
        own: String,
        other: String,
        vararg groups: List<Long>,
    ): List<String> {
        glossary.learn(type, 1, listOf(name(own)))
        glossary.learn(type, 2, listOf(name(other)))
        return merged(type, *groups).listed(EntryId.of(type, 1), "en").map { it.target }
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

        val lists = listOf(merged(type, listOf(1, 2)), merged(type)).map { it.listed(EntryId.of(type, 1), "en") }

        lists shouldBe listOf(listOf(name("Reon")), emptyList())
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `the learned names leave out every one a user spelled, in any member`(type: StoredType) = runTest {
        glossary.learn(type, 1, listOf(name("Reon"), GlossaryTerm("하나", "Hana", learned = true)))
        glossary.put(type, 1, GlossaryTerm("나라", "Nara"))
        glossary.put(type, 2, name("Leon").copy(learned = false))
        glossary.put(type, 2, GlossaryTerm("두리", "Duri"))

        merged(type, listOf(1, 2)).learned(EntryId.of(type, 1), "en").map { it.source } shouldBe listOf("하나")
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `members that agree are not ranked, which reads all their chapters`(type: StoredType) = runTest {
        (listed(type, "Leon", "Leon", listOf(1, 2)) to ranked) shouldBe (listOf("Leon") to emptyList<List<Long>>())
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a series alone keeps its spellings and reads no other glossary`(type: StoredType) = runTest {
        (listed(type, "Leon", "Reon") to glossaryReads) shouldBe (listOf("Leon") to listOf(listOf(1L)))
    }

    // A long chapter asks before every request, and ranking reads every chapter of every member
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a run's requests read the names again only once one was learned or edited, and rank once`(type: StoredType) =
        runTest {
            val series = EntryId.of(type, 1)
            glossary.learn(type, 1, listOf(name("Leon")))
            glossary.learn(type, 2, listOf(name("Reon")))
            val spellings = merged(type, listOf(1, 2))
            runCurrent()
            suspend fun targets() = spellings.listedNow(series, "en").map { it.target }

            val planned = spellings.listed(series, "en").map { it.target }
            val unchanged = List(5) { targets() }.distinct()
            val readsBefore = glossaryReads.size
            spellings.learn(EntryId.of(type, 2), listOf(GlossaryTerm("나라", "Nara", learned = true)))
            val learned = List(5) { targets() }.distinct()
            val _ = glossary.edit(type, 2, listOf("레온"), emptyList(), "en")
            runCurrent()
            val deleted = targets()

            (planned to unchanged) shouldBe (listOf("Reon") to listOf(listOf("Reon")))
            (learned to deleted) shouldBe (listOf(listOf("Reon", "Nara")) to listOf("Leon", "Nara"))
            (readsBefore to glossaryReads.size) shouldBe (1 to 3)
            ranked.size shouldBe 1
        }

    // The user's own and one learned before a language was kept are for every language; the ranked member leads
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a name learned for another language is in no list, nor one a user spelled in the learned ones`(
        type: StoredType,
    ) = runTest {
        glossary.learn(type, 1, listOf(name("Leon").copy(language = "en"), name("León").copy(language = "es")))
        glossary.learn(
            type,
            2,
            listOf(
                name("Léon").copy(language = "fr"),
                GlossaryTerm("하나", "Janá", learned = true, language = "es"),
                GlossaryTerm("두리", "Duri", learned = true),
            ),
        )
        glossary.put(type, 2, GlossaryTerm("나라", "Nara"))
        val spellings = merged(type, listOf(1, 2))
        val series = EntryId.of(type, 1)

        val lists = listOf("en", "es", "en").map { to ->
            listOf(spellings.listed(series, to), spellings.learned(series, to), spellings.listedNow(series, to))
                .map { names -> names.map { it.target } }
        }

        val english = listOf(listOf("Leon", "Nara", "Duri"), listOf("Leon", "Duri"), listOf("Leon", "Nara", "Duri"))
        val spanish = listOf(
            listOf("León", "Nara", "Duri", "Janá"),
            listOf("León", "Duri", "Janá"),
            listOf("León", "Nara", "Duri", "Janá"),
        )
        lists shouldBe listOf(english, spanish, english)
    }

    // A series read in two languages at once, as one run ends its language's chapter while another starts
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `names held for one language are not listed for the other, and neither has the other read again`(
        type: StoredType,
    ) = runTest {
        glossary.learn(type, 1, listOf(name("Leon").copy(language = "en"), name("León").copy(language = "es")))
        val spellings = merged(type)
        runCurrent()

        val lists = List(2) { listOf("en", "es") }.flatten()
            .map { to -> spellings.listedNow(EntryId.of(type, 1), to).map { it.target } }

        lists shouldBe listOf(listOf("Leon"), listOf("León"), listOf("Leon"), listOf("León"))
        glossaryReads.size shouldBe 2
    }

    // Ranking reads every chapter of every member
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `members that differ only between languages are not ranked`(type: StoredType) = runTest {
        glossary.learn(type, 1, listOf(name("Leon").copy(language = "en")))
        glossary.learn(type, 2, listOf(name("León").copy(language = "es")))

        val listed = merged(type, listOf(1, 2)).listed(EntryId.of(type, 1), "en").map { it.target }

        (listed to ranked) shouldBe (listOf("Leon") to emptyList<List<Long>>())
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a series learns names unless it is set not to`(type: StoredType) = runTest {
        val spellings = merged(type)
        val series = EntryId.of(type, 1)
        val unset = spellings.learns(series)
        settings.setLearnNames(type, 1, false)

        (unset to spellings.learns(series)) shouldBe (true to false)
    }
}
