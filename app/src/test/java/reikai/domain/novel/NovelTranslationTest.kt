package reikai.domain.novel

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.novel.model.setNovelFlag

/** A novel keeps its own translation switch in its viewer flags, beside its other reader choices. */
class NovelTranslationTest {

    @ParameterizedTest
    @ValueSource(strings = ["true", "false", "null"])
    fun `a novel's own switch reads back from its flags, beside its other choices`(value: String) {
        val own = value.toBooleanStrictOrNull()
        val others = 0x18L or NovelRenderingMode.MASK or NovelPageLayout.MASK

        val flags = setNovelFlag(others, NovelTranslation.flagOf(own), NovelTranslation.MASK)

        (NovelTranslation.ofFlags(flags) to (flags and NovelTranslation.MASK.inv())) shouldBe (own to others)
    }
}
