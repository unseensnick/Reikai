package reikai.domain.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class PromptChoicesTest {

    enum class Edit(val apply: (PromptChoices, TranslationPrompt) -> PromptChoices) {
        DELETE({ choices, prompt -> choices.delete(prompt) }),
        UNTICK({ choices, prompt -> choices.save(prompt.copy(text = "edited", rewrite = false)) }),
        TICK({ choices, prompt -> choices.save(prompt.copy(text = "edited", rewrite = true)) }),
    }

    private val prompts = TranslationPrompt.BUILT_IN + TranslationPrompt("mine", "Mine", "text")

    @ParameterizedTest(name = "{1} {0} from ''{2}'' / ''{3}'': rewrite {4}, ''{5}'' / ''{6}''")
    @CsvSource(
        "translate, DELETE, translate, fix, false, translate, fix",
        "translate, UNTICK, translate, fix, false, translate, fix",
        "translate, TICK, translate, fix, false, translate, fix",
        "fix, DELETE, translate, fix, true, translate, fix",
        "fix, UNTICK, translate, fix, true, translate, fix",
        "fix, TICK, translate, fix, true, translate, fix",
        "polish, DELETE, translate, polish, , translate, fix",
        "polish, UNTICK, translate, polish, false, translate, fix",
        "polish, TICK, translate, polish, true, translate, polish",
        "mine, DELETE, mine, '', , translate, ''",
        "mine, UNTICK, mine, '', false, mine, ''",
        "mine, TICK, mine, '', true, translate, ''",
    )
    fun `an edit keeps the required prompts and their kind and resets a choice left on a gone or other-kind prompt`(
        id: String,
        edit: Edit,
        translateId: String,
        improveId: String,
        rewrite: Boolean?,
        translateAfter: String,
        improveAfter: String,
    ) {
        val choices = PromptChoices(prompts, translateId, improveId)

        val after = edit.apply(choices, prompts.first { it.id == id })

        after.prompts.firstOrNull { it.id == id }?.rewrite shouldBe rewrite
        after.translateId shouldBe translateAfter
        after.improveId shouldBe improveAfter
    }

    // Another prompt edited in between keeps its edit, and a choice the deleted one never held stays put
    @ParameterizedTest(name = "{0} deleted, picked ''{1}'' / ''{2}''")
    @CsvSource("mine, mine, polish", "polish, mine, polish", "polish, translate, ''", "mine, translate, fix")
    fun `a deleted prompt comes back in its place and picked where it was`(
        id: String,
        translate: String,
        improve: String,
    ) {
        val before = PromptChoices(prompts + TranslationPrompt("last", "Last", "text"), translate, improve)
        val deleted = before.prompts.first { it.id == id }
        val edited = TranslationPrompt("last", "Last", "edited")

        val after = before.delete(deleted).save(edited).undelete(deleted, before)

        after shouldBe before.save(edited)
    }

    // Only its kind is held: the user's own wording of a required prompt is what it says from then on
    @ParameterizedTest(name = "{0}")
    @CsvSource("translate", "fix")
    fun `a required prompt saves its edited name and text, though not a change of kind`(id: String) {
        val prompt = prompts.first { it.id == id }

        val after = PromptChoices(prompts, "translate", "fix")
            .save(prompt.copy(name = "Mine", text = "edited", rewrite = !prompt.rewrite))

        after.prompts.first { it.id == id } shouldBe prompt.copy(name = "Mine", text = "edited")
    }

    @ParameterizedTest(name = "{0}: rewrite {1}")
    @CsvSource("translate, false", "fix, true", "polish, false")
    fun `decoding a hand-edited list corrects the kind of the required prompts only`(id: String, rewrite: Boolean) {
        val saved = TranslationPrompt.encode(
            listOf(
                TranslationPrompt(TranslationPrompt.TRANSLATE, "Translate", "text", rewrite = true),
                TranslationPrompt(TranslationPrompt.FIX, "Fix", "text", rewrite = false),
                TranslationPrompt(TranslationPrompt.POLISH, "Smooth", "text", rewrite = false),
            ),
        )

        TranslationPrompt.decode(saved).first { it.id == id }.rewrite shouldBe rewrite
    }
}
