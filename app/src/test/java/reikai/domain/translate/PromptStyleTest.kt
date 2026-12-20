package reikai.domain.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class PromptStyleTest {

    // The default choices must leave a prompt byte for byte as it is, since every stored answer is keyed by it
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        nothing picked      | neutral  | general  | false | true  | Translate.
        a tone              | formal   | general  | false | true  | Translate.\n- Write in formal language, even where the original is casual
        what is read        | neutral  | poetic   | false | true  | Translate.\n- This is poetry: keep its rhythm and imagery, and its rhyme where it has any
        the style kept      | neutral  | general  | true  | true  | Translate.\n- Carefully preserve the original's style, voice and narrative techniques
        an unknown choice   | shouting | general  | false | true  | Translate.
        a manga page        | neutral  | poetic   | false | false | Translate.""",
    )
    fun `each choice made adds its rule to the prompt, and none adds nothing`(
        case: String,
        tone: String,
        content: String,
        preserve: Boolean,
        prose: Boolean,
        prompt: String,
    ) {
        PromptStyle(tone, content, preserve).on("Translate.", prose) shouldBe prompt.replace("\\n", "\n")
    }
}
