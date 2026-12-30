package reikai.domain.chapter

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.reader.removeDuplicateChapters
import tachiyomi.domain.chapter.service.ChapterRecognition
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/** What a chapter a sync adds arrives as, for manga and novels alike. */
class ChapterArrivalsTest {

    private fun arrive(
        added: ArrivingChapter,
        stored: List<StoredChapter> = emptyList(),
        markDuplicateAsRead: Boolean = true,
    ) = chapterArrivals(listOf(added), stored, markDuplicateAsRead, now = NOW).single()

    @Test
    fun `a listed chapter from a float backup still matches a decimal copy`() {
        val arrival = arrive(
            ArrivingChapter(10.1, name = "Chapter 10.1"),
            stored = listOf(StoredChapter(10.1f.toDouble(), read = true, name = "Chapter 10.1")),
        )

        arrival.read shouldBe true
    }

    @ParameterizedTest
    @CsvSource("[S2] Episode 1", "Season 2 Chapter 1", "Season 2 Chapter 1: Gate", "Vol.2 Chapter 1")
    fun `a season that starts over beside the first arrives unread and announced`(name: String) {
        val first = (1..3).map { StoredChapter(it.toDouble(), read = true, name = "Episode $it") }

        val arrival = arrive(ArrivingChapter(1.0, name = name), first)

        (arrival.read to arrival.isChangedOrDuplicate) shouldBe (false to false)
    }

    @Test
    fun `a repost that adds the volume is still a copy`() {
        val first = (1..9).map { StoredChapter(it.toDouble(), read = true, name = "Ch.$it", scanlator = "A") }

        arrive(ArrivingChapter(4.0, name = "Vol.2 Ch.4", scanlator = "B"), first).read shouldBe true
    }

    @ParameterizedTest
    @CsvSource(
        "1.5a, 1.5b, false",
        "19a, 19.1, false",
        "19a, 19a, true",
        "19a, 20, false",
    )
    fun `compare refresh with reader and download decisions for the same two releases`(
        first: String,
        second: String,
        isCopy: Boolean,
    ) {
        val read = StoredChapter(ChapterRecognition.toDouble(first), true, "Ch. $first", "A")
        val incoming = StoredChapter(ChapterRecognition.toDouble(second), false, "Ch. $second", "B")
        val releases = listOf(read, incoming)
        val idOf: (StoredChapter) -> Long = { releases.indexOf(it).toLong() }

        val arrival = arrive(
            ArrivingChapter(incoming.number, name = incoming.name, scanlator = incoming.scanlator),
            stored = listOf(read),
        )
        arrival.read shouldBe isCopy
        arrival.isChangedOrDuplicate shouldBe isCopy

        val reader = releases.removeDuplicateChapters(
            read,
            { 0 },
            StoredChapter::number,
            StoredChapter::name,
            idOf,
            StoredChapter::scanlator,
            { 1L },
            StoredChapter::mark,
        )
        val downloads = listOf(incoming).withoutReadCopies(
            listOf(read),
            StoredChapter::read,
            StoredChapter::number,
            StoredChapter::name,
            StoredChapter::scanlator,
            { 1L },
            idOf,
            StoredChapter::mark,
        )
        reader.contains(read) shouldBe true
        reader.contains(incoming) shouldBe !isCopy
        downloads.contains(incoming) shouldBe !isCopy
    }

    @ParameterizedTest
    @CsvSource(
        "1.5, Ch. 1.5j, Ch. 1.5k",
        "1.5, Group 2 Chapter 1.5a, Group 2 Chapter 1.5b",
        "1.5, Group #2 Ch. 1.5a, Group #2 Ch. 1.5b",
        "1.0, Ch. 1.0001, Ch. 1.0002",
        "1.0, Vol. 1 Ch. 1, Vol. 2 Ch. 1",
    )
    fun `a numeric collision cannot mark another release read`(number: Double, old: String, new: String) {
        val arrival = arrive(
            ArrivingChapter(number, name = new, scanlator = "B"),
            stored = listOf(StoredChapter(number, read = true, name = old, scanlator = "A")),
        )

        arrival.read shouldBe false
        arrival.isChangedOrDuplicate shouldBe false
    }

    @Test
    fun `an unread volume also rules out marking a bare number read`() {
        val first = StoredChapter(1.0, read = true, name = "Vol. 1 Ch. 1")
        val second = StoredChapter(1.0, read = false, name = "Vol. 2 Ch. 1")
        val bare = ArrivingChapter(1.0, name = "Ch. 1")

        arrive(bare, listOf(first, second)).read shouldBe false
        arrive(bare, listOf(second, first)).read shouldBe false
        arrive(bare.copy(name = first.name), listOf(first, second)).read shouldBe true
        val incoming = bare.copy(name = second.name)
        chapterArrivals(listOf(bare, incoming), listOf(first), true, NOW).map { it.read } shouldBe listOf(false, false)
    }

    @Test
    fun `an arriving interlude numbered like a read chapter does not arrive read`() {
        val interlude = ArrivingChapter(5.0, name = "Interlude 5")

        arrive(interlude, stored = listOf(StoredChapter(5.0, read = true, name = "Chapter 5"))).read shouldBe false
    }

    @Test
    fun `a new chapter numbered like a read one arrives read and held back as a duplicate`() {
        val arrival = arrive(ArrivingChapter(5.0), stored = listOf(StoredChapter(5.0, read = true)))

        (arrival.read to arrival.isChangedOrDuplicate) shouldBe (true to true)
    }

    @Test
    fun `a new chapter the user marked Never skip stays unread beside a read copy`() {
        arrive(ArrivingChapter(5.0, mark = CopyMark.NeverSkip), stored = listOf(StoredChapter(5.0, read = true)))
            .read shouldBe false
    }

    @Test
    fun `a read chapter the user marked Never skip marks no copy of it read`() {
        arrive(ArrivingChapter(5.0), stored = listOf(StoredChapter(5.0, read = true, mark = CopyMark.NeverSkip)))
            .read shouldBe false
    }

    @Test
    fun `grouping by hand overrides a conflicting written suffix`() {
        val mark = CopyMark.Group(2L)
        arrive(
            ArrivingChapter(1.5, name = "Ch. 1.5b", mark = mark),
            stored = listOf(StoredChapter(1.5, read = true, name = "Ch. 1.5a", mark = mark)),
        ).read shouldBe true
    }

    @Test
    fun `a new chapter grouped by hand with a read one arrives read whatever its number`() {
        val grouped = CopyMark.Group(1L)

        arrive(
            ArrivingChapter(7.0, name = "Side A", mark = grouped),
            stored = listOf(StoredChapter(3.0, read = true, name = "Other", mark = grouped)),
        ).read shouldBe true
    }

    @Test
    fun `a new chapter numbered like a read one stays unread with the setting off`() {
        arrive(ArrivingChapter(5.0), stored = listOf(StoredChapter(5.0, read = true)), markDuplicateAsRead = false)
            .read shouldBe false
    }

    @Test
    fun `an unnumbered read chapter does not mark a new unnumbered chapter read`() {
        arrive(ArrivingChapter(-1.0), stored = listOf(StoredChapter(-1.0, read = true))).read shouldBe false
    }

    @Test
    fun `a first fetch finds no release`() {
        foundRelease(hadChapters = false, listOf(arrive(ArrivingChapter(1.0)))) shouldBe false
    }

    @Test
    fun `a new chapter on an entry that had chapters is a release`() {
        foundRelease(hadChapters = true, listOf(arrive(ArrivingChapter(6.0)))) shouldBe true
    }

    @Test
    fun `a sync that added nothing finds no release`() {
        foundRelease(hadChapters = true, emptyList()) shouldBe false
    }

    @Test
    fun `a genuinely new chapter keeps its own state and is not held back`() {
        arrive(ArrivingChapter(1.0, read = false, bookmark = true)) shouldBe
            Arrival(read = false, bookmark = true, dateFetch = NOW + 1.milliseconds, dateUpload = NOW, false)
    }

    @Test
    fun `fetch dates count down in source order so the newest listed sorts first`() {
        val arrivals = chapterArrivals(
            listOf(ArrivingChapter(3.0), ArrivingChapter(2.0), ArrivingChapter(1.0)),
            stored = emptyList(),
            markDuplicateAsRead = true,
            now = NOW,
        )

        arrivals.map { it.dateFetch } shouldBe listOf(NOW + 3.milliseconds, NOW + 2.milliseconds, NOW + 1.milliseconds)
    }

    @Test
    fun `an undated arrival takes the latest date listed before it, or now when none was`() {
        val arrivals = chapterArrivals(
            listOf(ArrivingChapter(4.0), ArrivingChapter(3.0, dateUpload = at(500L)), ArrivingChapter(2.0)),
            stored = emptyList(),
            markDuplicateAsRead = true,
            now = NOW,
        )

        arrivals.map { it.dateUpload } shouldBe listOf(NOW, at(500L), at(500L))
    }

    private fun at(millis: Long) = Instant.fromEpochMilliseconds(millis)

    private companion object {
        val NOW = Instant.fromEpochMilliseconds(10_000L)
    }
}
