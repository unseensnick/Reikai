package reikai.translate.page

import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import nl.adaptivity.xmlutil.serialization.XML
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.entry.EntryId
import reikai.domain.translate.NoPendingCarries
import reikai.translate.ChapterJobSpec
import reikai.translate.Consent
import reikai.translate.ExportedAs
import reikai.translate.KeptNote
import reikai.translate.KeptPage
import reikai.translate.PartResult
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationCaller
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationStatus
import reikai.translate.TranslationStorage
import reikai.translate.UnreadableTranslation
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/** A chapter's translated pages written as a CBZ: which pages come out translated, and what the archive says of them. */
class TranslatedPagesCbzTest {

    private val manga = Manga.create().copy(id = 1L, title = "Manga")
    private val chapter = Chapter.create().copy(id = 7L, mangaId = 1L, name = "Ch 7", chapterNumber = 7.0)
    private val translated = TranslatedChapter(EntryId.Manga(1), 7, "2", "T", "C", "/c")
    private val run = MangaPageTranslator.Plan.Run(
        translated,
        "ja",
        "en",
        "Engine",
        "",
        "decision",
        ChapterJobSpec(translated, emptyList(), mockk(relaxed = true), "engine", "ja", "en"),
    )
    private var plan: MangaPageTranslator.Plan = run
    private var modelsReady = true

    // What each page's kept file holds under the key the run named it by, and what a run draws it as from its record
    private var kept: KeptPage = KeptPage.of(byteArrayOf(9))
    private var keptPages = 2

    // The page left as it was, by index, none by default
    private var asItWas: Int? = null

    // The page as it was before Translate again, none where the chapter is not marked
    private var before: KeptPage = KeptPage.None
    private var drawn: KeptPage? = null
    private var ranFor: Consent? = null
    private var onDevice = 2
    private var ranDrawing: Boolean? = null

    // Who the pages kept are noted to be from, and whether a run counted each whole
    private var noted: KeptNote? = null
    private var whole = true

    private val translator = mockk<MangaPageTranslator> {
        coEvery { plan(any(), any(), any()) } answers { plan }
        every { modelsReady() } answers { modelsReady }
        coEvery { kept(any(), any(), any()) } answers {
            val part = secondArg<MangaPart>()
            when {
                part.key != RUN_KEY || part.index >= keptPages -> KeptPage.None
                part.index == asItWas -> KeptPage.of(ByteArray(0))
                else -> kept
            }
        }
        coEvery { previous(any(), any(), any()) } answers { before }
    }

    private val runs = mockk<DeviceChapterRuns> {
        coEvery { run(any(), any(), any(), any(), any()) } answers {
            ranFor = arg<TranslationCaller>(3).consent
            ranDrawing = arg<Boolean>(4)
            if (ranDrawing == true) drawn?.let { kept = it }
            val parts = List(2) { MangaPart(it, "$it", RUN_KEY, "r", 10, 10, note = noted) { ByteArray(0) } }
            val results = List(if (whole) 2 else 0) { PartResult.Whole(emptyMap(), "Engine") }
            DeviceChapterRuns.Ran(results, 2, parts)
        }
    }

    private class Loader(count: Int) : PageLoader() {
        override var isLocal = true
        private val list = List(count) { ReaderPage(it, stream = { byteArrayOf(it.toByte()).inputStream() }) }
        override suspend fun getPages() = list
    }

    @BeforeEach
    fun setUp() {
        mockkObject(ImageUtil)
        every { ImageUtil.findImageType(any<() -> InputStream>()) } returns null
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private val export = TranslatedPagesExport(
        translator,
        mockk { coEvery { open(any(), any()) } answers { Loader(onDevice) } },
        TranslationStorage(mockk(), mockk(), NoPendingCarries),
        runs,
        mockk { coEvery { getOrStub(any()) } returns mockk { every { name } returns "Source" } },
        XML.v1 {},
    )

    private suspend fun written(): Pair<TranslatedPagesExport.Written, Map<String, String>> {
        val out = ByteArrayOutputStream()
        val done = export.write(manga, chapter, out) { true }!!
        return done to ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes().decodeToString() }
        }
    }

    // A paid chapter whose draw changed since (a font, an update moving DRAW_VERSION) has no kept page under the new
    // key, only its read records; the reader draws it again from them for nothing, and so must the export
    @Test
    fun `pages read before are drawn again for nothing before the export reads them`() = runTest {
        kept = KeptPage.None
        drawn = KeptPage.of(byteArrayOf(9))

        val (done, _) = written()

        (done.translated to ranFor) shouldBe (2 to Consent.KeptOnly)
    }

    @Test
    fun `a download emptied since is not exported as an empty book`() = runTest {
        onDevice = 0

        export.write(manga, chapter, ByteArrayOutputStream()) { true } shouldBe null
    }

    // The reader would not draw with its page models away, so nothing is drawn, but what was kept is still exported
    @Test
    fun `with the page models away the pages kept are exported and none drawn`() = runTest {
        modelsReady = false
        drawn = KeptPage.of(ByteArray(0))

        val (done, _) = written()

        (done.translated to ranDrawing) shouldBe (2 to false)
    }

    // Google Cloud Translation's terms and EU AI Act Art. 50(2), as the EPUB export meets them
    @Test
    fun `a CBZ of translated pages credits the engine and is marked machine-translated`() = runTest {
        val info = written().second["ComicInfo.xml"].orEmpty()

        info shouldContain "<Translator>Engine</Translator>"
        info shouldContain "reikai:machine-translated"
    }

    @Test
    fun `with the page models away a page an engine since changed drew is credited to that one`() = runTest {
        modelsReady = false
        whole = false
        noted = KeptNote("under", RUN_KEY, "Earlier")

        written().second["ComicInfo.xml"].orEmpty() shouldContain "<Translator>Earlier</Translator>"
    }

    // Off, switched off before the export ran, is a chapter left in its original as a novel's is; a scanlation in the
    // reading language was asked for as written
    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(
        "switched off, ORIGINAL",
        "in the reading language, AS_WRITTEN",
        "nothing kept, ORIGINAL",
        "nothing kept of one no reader here can clean, AS_WRITTEN",
        "left as they were, AS_WRITTEN",
        "kept, TRANSLATION",
        "kept in part, PARTLY",
        // A page with nothing to letter, beside one translated, leaves nothing untranslated
        "one left as it was, TRANSLATION",
    )
    fun `a chapter is taken as a novel's would be`(case: String, expected: ExportedAs) = runTest {
        when (case) {
            "switched off" -> plan = MangaPageTranslator.Plan.Skip(TranslationStatus.Off)
            "in the reading language" ->
                plan = MangaPageTranslator.Plan.Skip(TranslationStatus.Off, inReadingLanguage = true)
            "nothing kept" -> kept = KeptPage.None
            "nothing kept of one no reader here can clean" -> {
                plan = (plan as MangaPageTranslator.Plan.Run).copy(mode = PageMode.OVERLAID)
                kept = KeptPage.None
            }
            "left as they were" -> kept = KeptPage.of(ByteArray(0))
            "kept in part" -> keptPages = 1
            "one left as it was" -> asItWas = 1
        }

        written().first.exportedAs shouldBe expected
    }

    // A paid page is kept until its replacement exists: given Translate again, a page not drawn anew yet is exported as
    // its chapter held it before
    @Test
    fun `a page not drawn anew since Translate again is exported as it was before`() = runTest {
        kept = KeptPage.None
        before = KeptPage.of(byteArrayOf(7))

        written().first.exportedAs shouldBe ExportedAs.TRANSLATION
    }

    // A page held before Translate again that was left as it was goes as its original, never as an empty file
    @Test
    fun `a page held before Translate again and left as it was is exported as its original`() = runTest {
        kept = KeptPage.None
        before = KeptPage.of(ByteArray(0))

        written().second.values.all { it.isNotEmpty() } shouldBe true
    }

    // Written under a temporary name, so a throw keeps an earlier export of the chapter in place of one of originals
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["a kept page", "a page held before Translate again", "a series folder"])
    fun `a translation that cannot be read fails the chapter`(unreadable: String) = runTest {
        if (unreadable == "a kept page") {
            kept = KeptPage.Unknown
        } else if (unreadable == "a page held before Translate again") {
            kept = KeptPage.None
            before = KeptPage.Unknown
        } else {
            plan = MangaPageTranslator.Plan.Skip(TranslationPlanning.FOLDER_UNREADABLE)
        }

        shouldThrow<UnreadableTranslation> { written() }
    }

    private companion object {
        const val RUN_KEY = "run"
    }
}
