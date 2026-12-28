package reikai.domain.chapter

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class ChapterCoverageTest {
    @ParameterizedTest
    @ValueSource(strings = ["0:0:1:2", "45:45:3:3", "45:46:1:1", "9999999:9999999:1000:1000"])
    fun `parts and ranges have a stable backup spelling`(raw: String) {
        chapterCoverage(raw)?.encoded shouldBe raw
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", "1:2:1", "1:2:1:1:1", "1:2:1:x", "-1:1:1:1", "4:3:1:1", "1:1:1:1", "1:1:3:2", "1:1:0:2",
            "1:2:1:2", "1:2:2:1", "01:2:1:1", "1:1001:1:1", "1:1:1:1001", "9999999:10000000:1:1",
        ],
    )
    fun `malformed or unbounded coverage cannot advance progress`(raw: String) {
        chapterCoverage(raw) shouldBe null
    }
}
