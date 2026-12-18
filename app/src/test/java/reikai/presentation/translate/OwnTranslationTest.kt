package reikai.presentation.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.TranslationPrompt
import reikai.translate.TranslationPlanning

/**
 * The glossary page shows a series' prompt and Improve as translating resolves them: a deleted or missing choice falls
 * back to the global one, a deleted global prompt to Translate, and each picker marks exactly the row now in force.
 */
class OwnTranslationTest {

    @ParameterizedTest(name = "{0}; {1}")
    @MethodSource("cases")
    fun `the page shows and marks what translating would use`(prompt: PromptRow, improve: ImproveRow) {
        val global = TranslationPlanning.Global(
            isOn = true,
            translateNovels = true,
            engine = null,
            backup = null,
            target = "en",
            prompts = prompts,
            promptId = prompt.globalId,
            chunkSize = 20,
            contextUnits = 3,
            sourceLanguage = "auto",
            improveEnglish = improve.globalId,
        )
        val held = EntryTranslationSettings(
            promptId = prompt.seriesId,
            fixEnglish = improve.seriesOn,
            improvePromptId = improve.seriesId,
        )

        val own = ownTranslation(global, held)

        own.prompt shouldBe prompt.shown
        own.promptChoices.first().shown shouldBe OwnAnswer(prompt.globalName, follows = true)
        own.promptChoices.single { it.selected }.promptId shouldBe prompt.selected
        own.improve shouldBe improve.shown
        own.improveChoices.first().shown shouldBe OwnAnswer(improve.globalName, follows = true)
        own.improveChoices.single { it.selected }.let { it.promptId to it.on } shouldBe improve.selected
    }

    /** The global prompt by id and its name, the series' own id, what shows and the row marked (null for Default). */
    data class PromptRow(
        val label: String,
        val globalId: String,
        val globalName: String,
        val seriesId: String?,
        val shown: OwnAnswer,
        val selected: String?,
    ) {
        override fun toString() = label
    }

    /** Improve's global wording id (blank off) and its name, the series' own state, what shows and the row marked. */
    data class ImproveRow(
        val label: String,
        val globalId: String,
        val globalName: String?,
        val seriesOn: Boolean?,
        val seriesId: String?,
        val shown: OwnAnswer,
        val selected: Pair<String?, Boolean?>,
    ) {
        override fun toString() = label
    }

    companion object {
        private const val MINE = "mine"
        private const val SERIES = "series"
        private const val REWRITE = "mine-rewrite"
        private val prompts = TranslationPrompt.BUILT_IN + listOf(
            TranslationPrompt(MINE, "My prompt", "text"),
            TranslationPrompt(SERIES, "Series prompt", "text"),
            TranslationPrompt(REWRITE, "My rewrite", "text", rewrite = true),
        )

        private val promptRows = listOf("translate" to "Translate", MINE to "My prompt", "deleted" to "Translate")
            .flatMap { (globalId, globalName) ->
                val follows = OwnAnswer(globalName, follows = true)
                listOf(
                    PromptRow("global $globalId, series none", globalId, globalName, null, follows, null),
                    PromptRow(
                        "global $globalId, series own",
                        globalId,
                        globalName,
                        SERIES,
                        OwnAnswer("Series prompt", follows = false),
                        SERIES,
                    ),
                    PromptRow("global $globalId, series deleted", globalId, globalName, "gone", follows, null),
                    // A rewrite prompt never translates, so the series follows the global one
                    PromptRow("global $globalId, series a rewrite", globalId, globalName, REWRITE, follows, null),
                )
            } + listOf("translate" to "Translate", MINE to "My prompt").map { (id, name) ->
            // The series' own choice, though the same prompt, is its own and shown so
            PromptRow("global $id, series the same", id, name, id, OwnAnswer(name, follows = false), id)
        }

        private val improveRows = listOf(
            ImproveRow("follows, global off", "", null, null, null, OwnAnswer(null, follows = true), null to null),
            ImproveRow(
                "follows, global on",
                TranslationPrompt.POLISH,
                "Smooth everything",
                null,
                null,
                OwnAnswer("Smooth everything", follows = true),
                null to null,
            ),
            ImproveRow(
                "series off",
                TranslationPrompt.POLISH,
                "Smooth everything",
                false,
                null,
                OwnAnswer(null, follows = false),
                null to false,
            ),
            ImproveRow(
                "series on, own wording",
                TranslationPrompt.POLISH,
                "Smooth everything",
                true,
                REWRITE,
                OwnAnswer("My rewrite", follows = false),
                REWRITE to true,
            ),
            ImproveRow(
                "series on, no own wording",
                TranslationPrompt.POLISH,
                "Smooth everything",
                true,
                null,
                OwnAnswer("Smooth everything", follows = false),
                TranslationPrompt.POLISH to true,
            ),
            ImproveRow(
                "series on, own wording deleted",
                TranslationPrompt.POLISH,
                "Smooth everything",
                true,
                "gone",
                OwnAnswer("Smooth everything", follows = false),
                TranslationPrompt.POLISH to true,
            ),
        )

        @JvmStatic
        fun cases() = promptRows.flatMap { prompt -> improveRows.map { Arguments.of(prompt, it) } }
    }
}
