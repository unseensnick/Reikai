package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.library.StoredType

/**
 * An engine that charges per use translates only a manga chapter asked for, by a tap in the reader or one that queued
 * it; a free one translates any.
 */
class AskedChaptersTest {

    @ParameterizedTest(name = "paid {0}, asked by {1} for {2} chapter {3}: manga chapter 7 translates {4}")
    @CsvSource(
        "false, nobody, MANGA, 7, true",
        "true, nobody, MANGA, 7, false",
        "true, the reader, MANGA, 8, false",
        "true, the reader, MANGA, 7, true",
        "true, the queue, MANGA, 7, true",
        "true, the queue, NOVELS, 7, false",
    )
    fun `a chapter is translated by a free engine, and by one that charges once asked for`(
        paid: Boolean,
        askedBy: String,
        type: StoredType,
        askedFor: Long,
        translates: Boolean,
    ) {
        val queued = MutableStateFlow(emptySet<ChapterKey>())
        val chapters = AskedChapters(StoredType.MANGA, queued)
        when (askedBy) {
            "the reader" -> chapters.ask(askedFor)
            "the queue" -> queued.value = setOf(ChapterKey(type, askedFor))
        }

        chapters.mayTranslate(7, paid) shouldBe translates
    }
}
