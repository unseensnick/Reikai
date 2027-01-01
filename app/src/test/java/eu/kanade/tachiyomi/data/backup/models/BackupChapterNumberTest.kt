package eu.kanade.tachiyomi.data.backup.models

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class BackupChapterNumberTest {

    /** Widened as it stands it reads 10.100000381, which a tracker that takes two decimals refuses. */
    @Test
    fun `an older backup's single precision number reads as it was written`() {
        BackupChapter("/c", "Chapter 10.1", chapterNumber = 10.1f).toChapterImpl().chapterNumber shouldBe 10.1
    }
}
