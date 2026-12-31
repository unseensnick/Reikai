package reikai.domain.merge

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ChapterLabelTest {

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        nullValues = ["none"],
        value = [
            "Chapter 12|12",
            "Chapter 307: Aro Vs Azalea 1 (Side Azalea)|307",
            "Chapter 500 500. Moment Gap|500",
            "685 Chapter 685|685",
            "Ch.5.5 Extra|5.5",
            "Vol.1 Ch.14: Arrival|14",
            "S2 Ch.14: Arrival|14",
            "Глава 12: Возвращение|12",
            "Том 1. Глава 5|5",
            "[S2] Ep. 5 (ch. 85)|85",
            "[S2] Ep. 5 (ch. 85a)|none",
            "第12章 归来|12",
            "番外 第1章|none",
            "Chapter 527 452: Return|none",
            "Chapter 45 Part 2|none",
            "Chapter 2 (2)|none",
            "Chapter 12: Return (2)|12",
            "Chapter v11ex2: Extra|none",
            "Volume 3|none",
            "7 Deadly Sins|none",
            "Story of Chapter 9|none",
        ],
    )
    fun `a name gives a chapter number only when its label states one plainly`(name: String, number: Double?) {
        ChapterLabel.chapterNumber(name) shouldBe number
    }
}
