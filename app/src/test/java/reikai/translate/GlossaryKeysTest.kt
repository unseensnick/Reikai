package reikai.translate

import eu.kanade.tachiyomi.util.lang.Hash
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.domain.translate.TranslationSwitch
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.Readiness
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationEngine
import reikai.translate.page.MangaPageTranslator
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

/**
 * What a series with names of every sort is kept and paid under, pinned as it was stored before a learned name held a
 * language, so an update, its stamping and another language's names each ask for nothing again.
 */
class GlossaryKeysTest {

    private val engine = mockk<TranslationEngine>(relaxed = true, moreInterfaces = arrayOf(ReadsImages::class)) {
        every { cacheKey } returns "9:model"
        every { takesPrompt } returns true
        coEvery { readiness(any(), any()) } returns Readiness.READY
    }
    private val preferences = TranslationPreferences(EmittingPreferenceStore()).apply {
        enabled().set(true)
        targetLanguage().set("en")
        translateMangaPages().set(true)
    }
    private val glossary = FakeGlossaryRepository()
    private val spellings = FakeSpellings(glossary)
    private val planning = TranslationPlanning(
        preferences,
        object : EngineSelection {
            override fun selected() = engine

            override fun imageReader() = engine
        },
        glossary,
        mockk(relaxed = true),
        spellings,
    )

    private val held = listOf(
        GlossaryTerm("레온", "Leon", "character"),
        GlossaryTerm("미라", "Mira", learned = true, locked = true),
        GlossaryTerm("카이", "Kai", learned = true),
        // Spelled as the user's own name, whose kept spelling an English rewrite would list for both
        GlossaryTerm("레", "Leon", learned = true),
        GlossaryTerm("가온", "Leon", learned = true),
    )

    /** [held] as it was stored, once each learned name has its language, and beside another language's own names. */
    enum class Names(val of: (List<GlossaryTerm>) -> List<GlossaryTerm>) {
        AS_THEY_WERE({ it }),
        STAMPED(::stamped),

        // First, where one spelled as the user's own would be the one a rewrite lists
        BESIDE_ANOTHER_LANGUAGES({ terms ->
            listOf("마르" to "Leon", "카이" to "Kái")
                .map { (source, target) -> GlossaryTerm(source, target, learned = true, language = "es") } +
                stamped(terms)
        }),
    }

    @ParameterizedTest(name = "{0}, the names {1}")
    @MethodSource("pins")
    fun `what a series is kept and paid under stays what it was`(what: String, names: Names, pinned: String) =
        runTest {
            StoredType.entries.forEach { glossary.stored[it to 1L] = names.of(held) }

            val keys = when (what) {
                "a novel's text" -> textKeys(rewrite = false)
                "a novel's rewrite" -> textKeys(rewrite = true)
                "a page read on the phone" -> pageKeys(TranslationPreferences.PAGE_READER_PHONE, "ja")
                "a page read by an engine" -> pageKeys(TranslationPreferences.PAGE_READER_AI, "ja")
                else -> pageKeys(TranslationPreferences.PAGE_READER_AI, "en")
            }

            Hash.sha256(keys.joinToString("\n")).take(16) shouldBe pinned
        }

    private suspend fun textKeys(rewrite: Boolean): List<String?> {
        val global = planning.global()
        val units = listOf("레온 왔다", "미라 카이", "Leon Mira Kai", "가온 레")
        val spec = planning.spec(
            global,
            global.readsAs,
            TranslatedSeries.novel(1, "src", "/n").chapter(10, "레온 카이", "/c"),
            units + "레온 카이",
            if (rewrite) "en" else "ko",
            "en",
            null,
            global.prompts.first { it.rewrite == rewrite },
            rewrite,
            SeriesEpochs("1"),
        )
        return units.map { ChapterTranslator.unitKey(spec, it) } +
            units.map { ChapterTranslator.legacyKey(spec, it) } + spec.askedName + spec.jobKey
    }

    private suspend fun pageKeys(reader: String, language: String): List<String?> {
        preferences.pageReader().set(reader)
        preferences.pageBubbles().set(TranslationPreferences.BUBBLES_MODEL)
        preferences.improveEnglish().set(TranslationPrompt.FIX)
        val translator = MangaPageTranslator(
            mockk(),
            planning,
            mockk {
                coEvery { of(any()) } returns null
                coEvery { matched(any(), any()) } returns
                    SeriesTranslationSettings.Matched.Read(null, 0, SeriesEpochs("1"))
            },
            mockk { coEvery { of(any<Manga>(), any(), any()) } returns language },
            mockk(),
            mockk { coEvery { isGone(any()) } returns false },
            mockk(relaxed = true),
            glossary,
            spellings,
            PaidRequests(),
        )
        val run = translator.plan(
            Manga.create()
                .copy(id = 1, source = 2, url = "/m", title = "T", viewerFlags = TranslationSwitch.flagOf(true)),
            Chapter.create().copy(id = 3, name = "레온 카이", url = "/c"),
        ) as MangaPageTranslator.Plan.Run
        // The text's keys as each bubble of the page is asked under
        return listOf(run.decision, run.readDecision, run.readKey, run.legacyDecision, run.legacyReadDecision) +
            listOf("레온 왔다", "Leon Kai").map { ChapterTranslator.unitKey(run.text, it) }
    }

    private companion object {
        val PINNED = mapOf(
            "a novel's text" to "04ca2a8fb04852f7",
            "a novel's rewrite" to "972694dd680be3b5",
            "a page read on the phone" to "29704e110a96b495",
            "a page read by an engine" to "07888affa301a4f1",
            "a cleaned page rewritten" to "26ffe8982ca90213",
        )

        @JvmStatic
        fun pins() = PINNED.flatMap { (what, pin) -> Names.entries.map { Arguments.of(what, it, pin) } }

        fun stamped(terms: List<GlossaryTerm>) = terms.map { if (it.isUsers) it else it.copy(language = "en") }
    }
}
