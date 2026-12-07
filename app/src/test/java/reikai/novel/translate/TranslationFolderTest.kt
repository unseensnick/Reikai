package reikai.novel.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** Which storage-folder files a chapter's delete takes, by name alone. */
class TranslationFolderTest {

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(
        "Chapter 1.en.json, true",
        "Chapter 1.zh-TW.json, true",
        "Chapter 1.en.json_tmp, true",
        "Chapter 1.en.json.old, true",
        "Chapter 1.en.json (2).old, true",
        "Chapter 1.en.json.unreadable, true",
        "Chapter 1.en.pages, true",
        // Another chapter whose name only starts the same
        "Chapter 1.5.en.json, false",
        "Chapter 10.en.json, false",
        "Chapter 1.5.en.pages, false",
        // Not a translation file at all
        "Chapter 1.html, false",
        "Chapter 1.en.json.bak, false",
    )
    fun `a chapter's delete takes its own files and nothing else`(name: String, taken: Boolean) {
        TranslationFolder.isChapterFile("Chapter 1", name) shouldBe taken
    }
}
