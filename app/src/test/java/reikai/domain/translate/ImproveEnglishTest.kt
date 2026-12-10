package reikai.domain.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ImproveEnglishTest {

    @ParameterizedTest(name = "chapter {0}, group {1}, series {2}, global ''{3}'': {4}")
    @CsvSource(
        "true, false, false, '', true",
        ", false, true, '', false",
        ", , true, '', true",
        ", , false, fix, false",
        ", , , fix, true",
        ", , , '', false",
    )
    fun `the chapter's own setting wins, then its group's, the series' and the global one`(
        chapter: Boolean?,
        group: Boolean?,
        series: Boolean?,
        global: String,
        on: Boolean,
    ) {
        val own = EntryTranslationSettings(
            fixEnglish = series,
            groupFix = listOfNotNull(group?.let { "Group" to it }).toMap() + ("Other" to true),
            chapterFix = listOfNotNull(chapter?.let { "/c" to it }).toMap() + ("/other" to true),
        )

        ImproveEnglish.isOn(global, own, "/c", "Group") shouldBe on
    }

    @ParameterizedTest(name = "series prompt {0}, global ''{1}'': {2}")
    @CsvSource("polish, '', polish", "translate, polish, polish", "translate, '', fix", ", mine, fix")
    fun `the wording is the series' rewrite prompt, else the global one, else Fix broken lines`(
        own: String?,
        global: String,
        wording: String,
    ) {
        val prompts = TranslationPrompt.BUILT_IN + TranslationPrompt("mine", "Mine", "text")

        ImproveEnglish.wording(prompts, global, EntryTranslationSettings(improvePromptId = own)).id shouldBe wording
    }
}
