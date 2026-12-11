package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.library.StoredType

/**
 * An engine that charges per use translates only a manga chapter asked for on that engine, by a tap in the reader or
 * one that queued it; a free one translates any, and a tap while nothing charged agrees to no engine.
 */
class AskedChaptersTest {

    @ParameterizedTest(name = "{0} bills, asked by {1} on {2} for {3} chapter {4}: manga chapter 7 translates {5}")
    @CsvSource(
        ", nobody, , MANGA, 7, true",
        "Claude, nobody, , MANGA, 7, false",
        "Claude, the reader, Claude, MANGA, 8, false",
        "Claude, the reader, Claude, MANGA, 7, true",
        "Claude, the reader, DeepL, MANGA, 7, false",
        "Claude, the reader, , MANGA, 7, false",
        "Claude, the queue, Claude, MANGA, 7, true",
        "Claude, the queue, DeepL, MANGA, 7, false",
        "Claude, the queue, Claude, NOVELS, 7, false",
        "Claude, the reader, Claude + DeepL, MANGA, 7, true",
    )
    fun `a chapter is translated by a free engine, and by one that charges once asked for on it`(
        billing: String?,
        askedBy: String,
        askedOn: String?,
        type: StoredType,
        askedFor: Long,
        translates: Boolean,
    ) {
        val queued = MutableStateFlow(emptyMap<ChapterKey, String>())
        val chapters = AskedChapters(StoredType.MANGA, queued) { askedOn }
        when (askedBy) {
            "the reader" -> chapters.ask(askedFor)
            "the queue" -> queued.value = mapOf(ChapterKey(type, askedFor) to askedOn!!)
        }

        chapters.mayTranslate(7, billing) shouldBe translates
    }
}
