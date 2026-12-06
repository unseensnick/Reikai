package reikai.novel.content

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** Each preset removes what it names and stops at its paragraph, since a chapter can be one line of markup. */
class NovelCleanupPresetTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    fun `a preset removes its text and leaves the next paragraph`(preset: NovelCleanupPreset, junk: String) {
        val chapter = "<p>Before.</p><p>$junk</p><p>Read on, the story continues here.</p>"
        val rules = NovelRegexRules.encode(listOf(preset.rule("Preset")))

        NovelRegexReplacements.apply(chapter, rules) shouldBe
            "<p>Before.</p><p></p><p>Read on, the story continues here.</p>"
    }

    companion object {
        @JvmStatic
        fun samples() = listOf(
            Arguments.of(NovelCleanupPreset.NAVIGATION, "Use arrow keys (or A / D) to PREV/NEXT chapter"),
            Arguments.of(NovelCleanupPreset.PROMOTIONS, "Read more at novelsite dot com for the latest"),
            Arguments.of(NovelCleanupPreset.TRANSLATOR_NOTES, "[TL: a pun on his name]"),
            Arguments.of(NovelCleanupPreset.WATERMARKS, "Stolen from a translation site, read it there"),
        )
    }
}
