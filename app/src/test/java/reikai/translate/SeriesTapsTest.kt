@file:OptIn(EngineTransport::class)

package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest

/** A tap that counts for chapters to come pays for that many of its series, on the engine it named, and no more. */
class SeriesTapsTest {

    private class Store : SeriesTapStore {
        var saved = emptyList<SeriesTap>()
        var fails = false

        override fun load() = saved
        override fun save(taps: List<SeriesTap>): Boolean {
            if (fails) return false
            saved = taps
            return true
        }
    }

    private object Paid : TranslationEngine {
        override val id = 1L
        override val name = "Claude"
        override val requiresApiKey = false
        override val isOffline = false
        override val chargesPerUse = true
        override val tags = TagHandling.NONE
        override val cacheKey = "claude"
        override suspend fun translate(request: TranslationRequest) = error("never asked")
    }

    private val store = Store()
    private var taps = SeriesTaps(store)
    private val claude = Payees("Claude")

    private fun chapter(type: StoredType, id: Long, url: String = "/s") =
        TranslatedChapter(EntryId.of(type, 1), id, "src", url, "Chapter $id", "/c$id")

    private fun address(type: StoredType, url: String = "/s") = chapter(type, 0, url).owner.address

    private fun agree(type: StoredType, more: Int, vararg series: String = arrayOf("/s")) =
        taps.agree(chapter(type, 1), series.mapTo(HashSet()) { address(type, it) }, claude, more)

    private suspend fun left(type: StoredType, url: String = "/s") = taps.left(type, address(type, url)).first()

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `each chapter reached takes one, until none is left`(type: StoredType) = runTest {
        val _ = agree(type, more = 2)

        (2L..4L).map { (taps.take(chapter(type, it), claude) != null) to left(type) } shouldBe
            listOf(true to 1, true to 0, false to 0)
    }

    // The chapter tapped is paid for by the tap itself, so opened again it takes none of those after it
    @ParameterizedTest(name = "chapter {0}, at its end {1}: a tap {2}, left {3}")
    @CsvSource("1, false, true, 2", "1, true, false, 2", "2, false, true, 1", "2, true, false, 1")
    fun `a chapter is counted once, and is given no other tap once it is at its end`(
        id: Long,
        over: Boolean,
        given: Boolean,
        left: Int,
    ) = runTest {
        val _ = agree(StoredType.MANGA, more = 2)
        val _ = taps.take(chapter(StoredType.MANGA, id), claude)
        if (over) taps.over(StoredType.MANGA, setOf(id))

        ((taps.take(chapter(StoredType.MANGA, id), claude) != null) to left(StoredType.MANGA)) shouldBe (given to left)
    }

    // As after the library is restored, which gives its rows new ids
    @Test
    fun `a row that is another chapter now is counted as one, not as the chapter begun`() = runTest {
        val _ = agree(StoredType.MANGA, more = 1)

        val other = chapter(StoredType.MANGA, 1).copy(chapterUrl = "/c9")

        ((taps.take(other, claude) != null) to left(StoredType.MANGA)) shouldBe (true to 0)
    }

    @ParameterizedTest(name = "{0}, series {1}: {2}")
    @CsvSource("NOVELS, /s, false", "MANGA, /other, false", "MANGA, /merged, true", "MANGA, /s, true")
    fun `only a chapter of the series tapped, whichever member it is of, is counted`(
        type: StoredType,
        url: String,
        counted: Boolean,
    ) = runTest {
        val _ = agree(StoredType.MANGA, more = 1, "/s", "/merged")

        (taps.take(chapter(type, 2, url), claude) != null) shouldBe counted
    }

    @Test
    fun `another tap on the series replaces the one before`() = runTest {
        val _ = agree(StoredType.NOVELS, more = 25)
        val _ = agree(StoredType.NOVELS, more = 5)

        (left(StoredType.NOVELS) to store.saved.size) shouldBe (5 to 1)
    }

    // A chapter begun goes on after a restart, as one left halfway does, though it was the last
    @ParameterizedTest(name = "at its end {0}: given a tap {1}")
    @CsvSource("false, true", "true, false")
    fun `after a restart a chapter begun goes on uncounted, and those left still count`(
        over: Boolean,
        given: Boolean,
    ) = runTest {
        val _ = agree(StoredType.MANGA, more = 2)
        val _ = taps.take(chapter(StoredType.MANGA, 2), claude)
        if (over) taps.over(StoredType.MANGA, setOf(2))

        taps = SeriesTaps(store)
        taps.restore()

        val again = taps.take(chapter(StoredType.MANGA, 2), claude) != null
        val next = taps.take(chapter(StoredType.MANGA, 3), claude) != null
        listOf(again, next, left(StoredType.MANGA) == 0) shouldBe listOf(given, true, true)
    }

    // A chapter a failure ended waits for Retry, which is a tap of its own
    @ParameterizedTest(name = "{0}: {1} left")
    @CsvSource("its tap closed, 1", "its translation whole, 1", "Clear, 0")
    fun `a chapter's tap is not given again after a restart once it ended, on`(how: String, left: Int) = runTest {
        val running = TranslationTaps(taps)
        val _ = agree(StoredType.MANGA, more = 2)
        val tap = taps.take(chapter(StoredType.MANGA, 2), claude)!!

        when (how) {
            "its tap closed" -> tap.close("place", null)
            "its translation whole" -> running.over(listOf(ChapterKey(StoredType.MANGA, 2)))
            "Clear" -> running.allOver()
        }
        taps = SeriesTaps(store)

        taps.take(chapter(StoredType.MANGA, 2), claude) shouldBe null
        left(StoredType.MANGA) shouldBe left
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(
        strings = [
            "another engine", "no engine that charges", "two cut-off answers", "a refused key", "an answer not kept",
            "Stop", "Clear",
        ],
    )
    fun `it ends for good, saved, on`(how: String) = runTest {
        val _ = agree(StoredType.MANGA, more = 5)
        val first = taps.take(chapter(StoredType.MANGA, 2), claude)!!
        val second = taps.take(chapter(StoredType.MANGA, 3), claude)!!

        when (how) {
            "another engine" -> taps.endOthers(StoredType.MANGA, Payees("DeepL"))
            "no engine that charges" -> taps.endOthers(StoredType.MANGA, null)
            // One in each of two chapters, as a novel chapter ends at its first
            "two cut-off answers" -> listOf(first, second).forEach { it.cutOff(Paid) }
            "a refused key" -> first.keyRefused()
            "an answer not kept" -> first.unstored = true
            "Stop" -> taps.stop(StoredType.MANGA, address(StoredType.MANGA))
            "Clear" -> taps.clear()
        }

        val next = taps.take(chapter(StoredType.MANGA, 4), claude)
        Triple(next, left(StoredType.MANGA), store.saved) shouldBe Triple(null, 0, emptyList())
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["one cut-off answer", "a chapter at its end", "another type's engine"])
    fun `it goes on after`(what: String) = runTest {
        val _ = agree(StoredType.MANGA, more = 5)
        val first = taps.take(chapter(StoredType.MANGA, 2), claude)!!

        when (what) {
            "one cut-off answer" -> first.cutOff(Paid)
            "a chapter at its end" -> first.close("place", null)
            "another type's engine" -> taps.endOthers(StoredType.NOVELS, Payees("DeepL"))
        }

        left(StoredType.MANGA) shouldBe 4
    }

    @Test
    fun `a chapter whose engine changed as it is reached is given no tap`() = runTest {
        val _ = agree(StoredType.NOVELS, more = 5)

        val given = taps.take(chapter(StoredType.NOVELS, 2), Payees("DeepL"))

        (given to store.saved) shouldBe (null to emptyList())
    }

    // A count nothing saved would be paid for again after a restart
    @Test
    fun `a chapter that cannot be saved as counted is given no tap, nor any after it`() = runTest {
        val _ = agree(StoredType.NOVELS, more = 5)
        store.fails = true

        val given = taps.take(chapter(StoredType.NOVELS, 2), claude)
        store.fails = false

        (given to taps.take(chapter(StoredType.NOVELS, 3), claude)) shouldBe (null to null)
    }

    @Test
    fun `a tap that cannot be saved counts for no chapter to come`() = runTest {
        store.fails = true

        agree(StoredType.NOVELS, more = 5) shouldBe null
        left(StoredType.NOVELS) shouldBe 0
    }

    @Test
    fun `the last chapter counted leaves nothing saved once it is at its end`() = runTest {
        val _ = agree(StoredType.MANGA, more = 1)
        val _ = taps.take(chapter(StoredType.MANGA, 2), claude)

        taps.over(StoredType.MANGA, setOf(1, 2))

        store.saved shouldBe emptyList()
    }
}
