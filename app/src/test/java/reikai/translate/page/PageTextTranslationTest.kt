package reikai.translate.page

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.novel.translate.ChapterTranslator
import reikai.novel.translate.EchoedAnswers
import reikai.novel.translate.SeriesTranslationSettings
import reikai.novel.translate.TranslatedChapter
import reikai.novel.translate.TranslationFiles
import reikai.novel.translate.TranslationPlanning
import reikai.novel.translate.TranslationStorage
import reikai.novel.translate.engine.EngineSelection
import reikai.novel.translate.engine.Readiness
import reikai.novel.translate.engine.TagHandling
import reikai.novel.translate.engine.TranslationEngine
import reikai.novel.translate.engine.TranslationRequest
import reikai.novel.translate.engine.TranslationResult
import reikai.presentation.recents.EmittingPreferenceStore

/** A manga page's lettering through the chapter jobs novels use. */
class PageTextTranslationTest {

    private class Engine : TranslationEngine {
        override val name = "Engine"
        override val cacheKey = "9"
        override val id = 9L
        override val requiresApiKey = false
        override val isRateLimited = false
        override val isOffline = false
        override val tags = TagHandling.AS_WRITTEN
        override val takesPrompt = true
        val sent = mutableListOf<String>()
        val prompts = mutableListOf<String?>()
        override suspend fun readiness(from: String, to: String) = Readiness.READY

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            sent += request.texts
            prompts += request.prompt
            return TranslationResult.Success(request.texts.map { "EN $it" })
        }
    }

    private class Cache : TranslationCacheRepository {
        val rows = mutableMapOf<String, String>()
        override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
        override suspend fun put(entries: Map<String, String>) = rows.putAll(entries)
        override suspend fun clear() = rows.clear()
    }

    private class Folder : TranslationFiles {
        override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = Unit
    }

    private val engine = Engine()
    private val settings = FakeEntryTranslationSettings()
    private val glossary = FakeGlossaryRepository()
    private val preferences = TranslationPreferences(EmittingPreferenceStore()).apply {
        enabled().set(true)
        targetLanguage().set("en")
    }
    private val chapter = TranslatedChapter(EntryId.Manga(1L), 10L, "2", "Manga", "Chapter 1", "/c/1")

    private fun TestScope.pages() = PageTextTranslation(
        TranslationPlanning(
            preferences,
            object : EngineSelection {
                override fun selected() = engine

                override fun backup() = null
            },
            glossary,
        ),
        SeriesTranslationSettings(settings),
        ChapterTranslator(this, TranslationStorage(Cache(), Folder()), glossary, EchoedAnswers { null }),
    )

    private fun region(text: String) = PageRegion(PageBox(0f, 0f, 1f, 1f), text, lettering = "", letterBox = null)

    @Test
    fun `each region is lettered with its translation, a line said twice sent once`() = runTest {
        val regions = listOf(region("ダメ"), region("おはよう"), region("ダメ"))

        val page = pages().translate(chapter, regions, from = "ja", mayTranslate = true, wanted = { true })

        page.regions.map { it.lettering } shouldBe listOf("EN ダメ", "EN おはよう", "EN ダメ")
        engine.sent shouldBe listOf("ダメ", "おはよう")
    }

    @Test
    fun `two pages of one chapter translated at once each get their own lines`() = runTest {
        val pages = pages()

        val first =
            async { pages.translate(chapter, listOf(region("ダメ")), "ja", mayTranslate = true, wanted = { true }) }
        val second =
            async { pages.translate(chapter, listOf(region("はい")), "ja", mayTranslate = true, wanted = { true }) }

        (first.await().regions + second.await().regions).map { it.lettering } shouldBe listOf("EN ダメ", "EN はい")
    }

    @Test
    fun `a series' own rewrite prompt gives way to the translate prompt, as a page is never polished`() = runTest {
        settings.setPrompt(StoredType.MANGA, 1L, TranslationPrompt.POLISH)

        pages().translate(chapter, listOf(region("ダメ")), from = "ja", mayTranslate = true, wanted = { true })

        engine.prompts shouldBe listOf(TranslationPrompt.TRANSLATE_TEXT)
    }
}
