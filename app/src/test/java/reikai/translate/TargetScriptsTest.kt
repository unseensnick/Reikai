package reikai.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class TargetScriptsTest {

    @ParameterizedTest(name = "{0}, {1} to {2}: {3}")
    @CsvSource(
        "Chapter 1, ja, en, true",
        "Chapter 1, ko, en, true",
        "Chapter 1, zh-Hans, en, true",
        "12, ja, en, true",
        "第3話, en, ja, true",
        // Written in the source's letters, some of them or all
        "第1話, ja, en, false",
        "Chapter 1 出会い, ja, en, false",
        // One language's letters say nothing of the other's words
        "Chapitre 1, fr, en, false",
        "Глава 1, ru, uk, false",
        "第1話, ja, zh, false",
        "Poglavlje 1, sr, en, false",
        // The source is not known, or the letters are not the target's
        "Chapter 1, auto, en, false",
        "第3話, auto, ja, false",
        "Chapter 1, ja, ru, false",
        "Глава 1, ja, en, false",
    )
    fun `a name reads already only in the target's letters, which the source is not written in`(
        text: String,
        from: String,
        to: String,
        reads: Boolean,
    ) {
        TargetScripts.readsAlready(text, from, to) shouldBe reads
    }
}
