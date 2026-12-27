package reikai.translate

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import eu.kanade.presentation.more.settings.Preference
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.domain.library.StoredType
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.ComposeTestHost
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.presentation.translate.SettingsTranslationScreen
import reikai.translate.engine.AiEngine
import reikai.translate.engine.DeepLEngine
import reikai.translate.engine.EngineRole
import reikai.translate.engine.TranslationEngines
import reikai.translate.page.MangaPageTranslator
import reikai.translate.page.model.PageModel
import reikai.translate.page.model.PageModelWorker
import reikai.translate.page.model.PageModels
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

/**
 * Every place that asks what reads manga pages gets one answer: the plan, the settings rows, the model download and
 * the ask before translating agree for each page reader choice, Check readings on.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class PageReaderSetupTest(private val choice: Choice) {

    @get:Rule
    val compose = createComposeRule()

    enum class Choice(val expected: Agreement) {
        PHONE(Agreement(plan = "phone", planChecks = false, settingsRow = false, downloadsChecks = false)),
        SAME_READS_IMAGES(Agreement(plan = "engine", planChecks = true, settingsRow = true, downloadsChecks = true)),
        SAME_READS_NO_IMAGES(
            Agreement(plan = "none", planChecks = false, settingsRow = false, downloadsChecks = false),
        ),
        OWN(Agreement(plan = "engine", planChecks = true, settingsRow = true, downloadsChecks = true)),
        OWN_NOT_SET_UP(Agreement(plan = "none", planChecks = false, settingsRow = false, downloadsChecks = false)),
    }

    // Every engine here charges, so the ask names a reread exactly when Check readings runs on an engine reader
    data class Agreement(
        val plan: String,
        val planChecks: Boolean,
        val settingsRow: Boolean,
        val downloadsChecks: Boolean,
        val askRereads: Boolean = planChecks,
    )

    private val preferences = TranslationPreferences(EmittingPreferenceStore()).apply {
        enabled().set(true)
        translateMangaPages().set(true)
        targetLanguage().set("en")
        pageCheckReadings().set(true)
        aiApiKey("OPENAI").set("key")
        deepLApiKey().set("key")
        when (choice) {
            Choice.PHONE, Choice.SAME_READS_IMAGES -> engineId().set(AiEngine.ID)
            else -> engineId().set(DeepLEngine.ID)
        }
        pageReader().set(
            when (choice) {
                Choice.PHONE -> TranslationPreferences.PAGE_READER_PHONE
                Choice.SAME_READS_IMAGES, Choice.SAME_READS_NO_IMAGES -> TranslationPreferences.PAGE_READER_SAME
                Choice.OWN -> TranslationPreferences.PAGE_READER_AI
                Choice.OWN_NOT_SET_UP -> TranslationPreferences.PAGE_READER_CLAUDE
            },
        )
    }

    private val context: Context = ApplicationProvider.getApplicationContext()

    // No download is under way: WorkManager is not set up under Robolectric here, and the rows read its runs
    @Before
    fun noDownloads() {
        mockkObject(PageModelWorker.Companion)
        every { PageModelWorker.runs(any()) } returns flowOf(emptyList())
    }

    @After
    fun restoreWorker() = unmockkObject(PageModelWorker.Companion)

    @Test
    fun `the plan, settings, the model download and the ask agree on what reads the pages`() = runTest {
        val engines = TranslationEngines(
            { mockk(relaxed = true) },
            preferences,
            mockk { every { included } returns false },
            mockk { every { included } returns false },
            mockk(),
            backgroundScope,
        )
        val models = PageModels(context, { mockk(relaxed = true) }, preferences)
        val glossary = FakeGlossaryRepository()
        // Check readings' models are here, so an engine reader runs it
        val planning =
            TranslationPlanning(
                preferences,
                engines,
                glossary,
                mockk {
                    every { checksReady() } returns true
                },
                FakeSpellings(),
            )
        val translator = MangaPageTranslator(
            context,
            planning,
            mockk {
                coEvery { matched(any(), any()) } returns
                    SeriesTranslationSettings.Matched.Read(null, 0, SeriesEpochs())
                coEvery { of(any()) } returns null
            },
            mockk<SeriesLanguage> { coEvery { of(any<Manga>(), any(), any()) } returns "ja" },
            mockk(),
            mockk(),
            mockk(relaxed = true),
            glossary,
            mockk(),
            PaidRequests(),
        )
        val manga = mockk<QueueSubject> {
            every { type } returns StoredType.MANGA
            every { roles } returns EngineRole.entries.toSet()
        }
        val actions = TranslationActions(mockk(), mockk(), planning, preferences, listOf(manga))

        val plan = translator.plan(
            Manga.create().copy(id = 1, source = 2, title = "T"),
            Chapter.create().copy(id = 3, name = "C", url = "/c"),
        )

        val reader = planning.global().manga.reader
        Agreement(
            plan = when {
                plan is MangaPageTranslator.Plan.Skip -> "none"
                (plan as MangaPageTranslator.Plan.Run).reader == null -> "phone"
                else -> "engine"
            },
            planChecks = (plan as? MangaPageTranslator.Plan.Run)?.checks == true,
            settingsRow = settingsShowCheckReadings(reader, engines, models),
            downloadsChecks = PageModel.TEXT_RECOGNISER in models.wanted(reader),
            askRereads = actions.billing(StoredType.MANGA)?.rereads == true,
        ) shouldBe choice.expected
    }

    private fun settingsShowCheckReadings(
        reader: TranslationPlanning.PageReaderSetup,
        engines: TranslationEngines,
        models: PageModels,
    ): Boolean {
        var items: List<Preference.PreferenceItem<out Any, out Any>> = emptyList()
        compose.setContent {
            CompositionLocalProvider(LocalContext provides Graphed(context, engines, models)) {
                ComposeTestHost {
                    items = SettingsTranslationScreen.pageReaderItems(preferences, reader, "AI", null)
                }
            }
        }
        compose.waitForIdle()
        return items.single { it.title == "Check page readings" }.visible
    }

    private class Graphed(base: Context, engines: TranslationEngines, models: PageModels) :
        ContextWrapper(base),
        GraphProvider<AppGraph> {
        override val graph: AppGraph = mockk(relaxed = true) {
            every { translationEngines } returns engines
            every { pageModels } returns models
        }

        override fun getApplicationContext(): Context = this
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun choices() = Choice.entries.map { arrayOf<Any>(it) }
    }
}
