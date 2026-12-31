package reikai.novel.host

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** A log can be shared, and a plugin's error can quote what the user reads, so only plain frames reach it. */
class PluginFramesTest {

    @Test
    fun `the frames of a plugin error are kept and any other text is dropped`() {
        val stack = "    at parseChapter (<evaluate>:12:7)\n    at call (native)\n    at <anonymous>\n" +
            "TypeError: secret title\n    at a secret title (x:1)\n    at 暇つぶし\n    at https://site.example/novel?key=1"

        pluginFrames(stack) shouldBe "\n\tat parseChapter (<evaluate>:12:7)\n\tat call (native)\n\tat <anonymous>"
    }

    @Test
    fun `an error with no stack adds nothing`() {
        pluginFrames(null) shouldBe ""
    }
}
