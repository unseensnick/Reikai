package reikai.translate

import io.kotest.matchers.shouldBe
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.ParameterizedRobolectricTestRunner.Parameters

/** What an answer to a line of speech reads as, in the marks Android's own locale data gives the reading language. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class SpeechAnswerTest(
    private val line: String,
    private val answer: String,
    private val to: String,
    private val read: String,
) {
    @Test
    fun `an answer takes the reading language's marks where its line had marks, in place of the model's own`() {
        SpeechMarks.onto(answer, line, "auto", to) shouldBe read
    }

    companion object {
        @JvmStatic
        @Parameters(name = "{0} answered {1} into {2}")
        fun cases() = listOf(
            arrayOf("はい", "“Yes.”", "en", "“Yes.”"),
            arrayOf("「はい」", "Yes.", "en", "“Yes.”"),
            arrayOf("「はい", "Yes.", "en", "“Yes."),
            arrayOf("はい」", "Yes.", "en", "Yes.”"),
            arrayOf("„Tak.”", "“Yes.”", "en", "“Yes.”"),
            arrayOf("「はい」", "Oui.", "fr", "«Oui.»"),
            arrayOf("「はい」", "是。", "zh-Hans", "“是。”"),
            arrayOf("「はい」", "是。", "zh-Hant", "「是。」"),
            arrayOf("“是。”", "はい。", "ja", "「はい。」"),
            arrayOf("「はい」", "Ja.", "sv", "”Ja.”"),
            arrayOf("「はい」", "Ja.", "nn", "«Ja.»"),
            arrayOf("「はい」", "Sim.", "pt-PT", "«Sim.»"),
            arrayOf("「はい」", "”Kyllä.”", "fi", "”Kyllä.”"),
            arrayOf("「はい」", "»Ja.«", "de", "„Ja.“"),
            arrayOf("「はい」", "„Tak.”", "pl", "„Tak.”"),
            arrayOf("「はい」", "\"Yes.\"", "en", "“Yes.”"),
            arrayOf("「はい」", "‘It’s the dogs’ bowl.’", "en", "“It’s the dogs’ bowl.”"),
            arrayOf("「はい」", "“She said “no.””", "en", "“She said “no.””"),
            arrayOf("「はい」", "“A,” he said, “B”", "en", "““A,” he said, “B””"),
            // A mark at one end pairs with none round the answer
            arrayOf("「はい」", "“A” or B”", "en", "““A” or B””"),
            arrayOf("「はい」", "“A,” he said, ‘B.’", "en", "““A,” he said, ‘B.’”"),
            arrayOf("「はい」", "'Tis nothin'", "en", "“'Tis nothin'”"),
            arrayOf("<i1>「はい」</i1>", "<i1>Yes.</i1>", "en", "<i1>“Yes.”</i1>"),
            arrayOf("「<b1>は</b1>い」", "<b1>Ye</b1>s.", "en", "<b1>“Ye</b1>s.”"),
            arrayOf("「Rudeus！」", "Rudeus！", "en", "“Rudeus！”"),
            arrayOf("「……」", "……", "en", "“……”"),
        )
    }
}
