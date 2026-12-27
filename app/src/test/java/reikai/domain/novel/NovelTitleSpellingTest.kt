package reikai.domain.novel

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class NovelTitleSpellingTest {

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            // Letters that look alike
            "lsland of Glass|Island of Glass",
            "Hidden Lsland|Hidden Island",
            "The aIley Cat|The Alley Cat",
            "World War ll|World War II",
            "\u0422h\u0435 T\u043ew\u0435r|The Tower",
            // Spaces
            "TheGlass Garden|The Glass Garden",
            // One word misspelled
            "Harvest Festval|Harvest Festival",
            "Quite Harbour|Quiet Harbour",
            // Cut short, or carrying a note
            "The Last Boa|The Last Boat",
            "The Lantern (Edited! Refresh to clear errors)|The Lantern",
            "The Lantern [2] (Vote please)|The Lantern [2]",
        ],
    )
    fun `one title spelled, cut or annotated differently is one title`(a: String, b: String) {
        NovelTitleSpelling.isOneTitle("Chapter 5: $a", "Chapter 5: $b") shouldBe true
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "The Lantern (30)|The Lantern (31)",
            "Level 1 1|Level 11",
            "The Lantern II|The Lantern III",
            "The Lantern! ll|The Lantern! lll",
            "Trial part one|Trial part two",
            "Seventh Floor|Seventeenth Floor",
            "The Eight|The Eighth",
            "Before Dawn|After Dawn",
            "The Lantern|The Lantern (Part Two)",
            "The Lantern|The Lantern (END)",
            "The Lantern (Past)|The Lantern (Present)",
            "The Wife|The Life",
            "The Wife|TheLife",
            "The Long Night|The Long Light",
            "The Fail|The Fall",
            "Supper Time|Feeding the Beast",
        ],
    )
    fun `titles a word or a number tells apart are two`(a: String, b: String) {
        NovelTitleSpelling.isOneTitle("Chapter 5: $a", "Chapter 5: $b") shouldBe false
    }
}
