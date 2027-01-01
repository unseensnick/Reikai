package eu.kanade.tachiyomi.data.backup.models

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.backup.ReleaseInfo

/** What a chapter in a backup says of its own number, which decides which copies match it. */
class BackupReleaseEvidenceTest {

    /** Mihon turns "Part 1" into a letter itself, and every copy read from its name then looked like another part. */
    @ParameterizedTest
    @CsvSource(
        "Chapter 5 Part 1, 5a, false, ",
        "Chapter 5a, 5a, false, 5a",
        "Chapter 5, 5, false, 5",
        "Chapter 5 Part 1, 5a, true, 5a",
    )
    fun `a letter only Mihon read into the number is not the source's`(
        name: String,
        number: String,
        fromReikai: Boolean,
        expected: String?,
    ) {
        val chapter = BackupChapter("/c", name, release = ReleaseInfo("key").takeIf { fromReikai })
        chapter.number = number

        chapter.evidence().number shouldBe expected
    }
}
