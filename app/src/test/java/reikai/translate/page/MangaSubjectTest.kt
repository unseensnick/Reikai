package reikai.translate.page

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.entry.EntryId
import reikai.domain.translate.TranslationPrompt
import reikai.translate.Answered
import reikai.translate.ChapterJobSpec
import reikai.translate.ChapterTranslationResult.Reason
import reikai.translate.KeptPage
import reikai.translate.PageWrite
import reikai.translate.PartResult
import reikai.translate.SpendGate
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationFiles
import reikai.translate.TranslationStorage
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationResult
import reikai.util.mockIoDispatcher

/** A manga page as a part of a run: what it sends the text engine, and which pages are kept. */
class MangaSubjectTest {

    // Drawing runs on IO, which the test's own dispatcher takes
    @BeforeEach
    fun setUp() = mockIoDispatcher(UnconfinedTestDispatcher())

    @AfterEach
    fun tearDown() = unmockkStatic(Dispatchers::class)

    private val chapter = TranslatedChapter(EntryId.Manga(1), 7, "2", "T", "C", "/c")
    private val engine = mockk<TranslationEngine>(relaxed = true)
    private val written = mutableListOf<Int>()
    private var writes = PageWrite.KEPT
    private var kept: KeptPage = KeptPage.None
    private val files = object : TranslationFiles {
        override suspend fun readPage(chapter: TranslatedChapter, to: String, index: Int, key: String) = kept
        override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = Unit
        override suspend fun writePage(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            bytes: ByteArray,
            isCurrent: () -> Boolean,
        ) = (if (isCurrent()) writes else PageWrite.SUPERSEDED).also { if (it == PageWrite.KEPT) written += index }
    }

    private fun run(reader: String) = MangaPageTranslator.Plan.Run(
        chapter,
        "ja",
        "en",
        "Engine",
        "",
        "decision",
        ChapterJobSpec(chapter, emptyList(), engine, "engine", "ja", "en", "1"),
        reader = engine.takeIf { reader != "phone" },
        rewrite = TranslationPrompt(TranslationPrompt.FIX, "Fix", "fix", rewrite = true).takeIf { reader == "rewrite" },
    )

    private fun subject(reader: String) = MangaSubject(
        run(reader),
        emptyFlow(),
        1,
        MangaPageTranslator(mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk()),
        TranslationStorage(mockk(), files).session(),
        shown = { _, _ -> },
        failed = {},
    )

    private fun region(original: String, lettering: String) =
        PageRegion(PageBox(0f, 0f, 1f, 1f), original, lettering, letterBox = null)

    // A line said twice is sent once; a reader that translated as it read sends only a cleaned page's rewrite, and
    // only of a page it answered whole
    @ParameterizedTest(name = "{0}, a region missed {1}: {2}")
    @CsvSource(
        "phone, false, ダメ|おはよう",
        "vision, false, ''",
        "rewrite, false, No|Morning",
        "rewrite, true, ''",
    )
    fun `a page sends the text engine its lines once each, or nothing a reader already translated`(
        reader: String,
        missed: Boolean,
        sent: String,
    ) {
        val regions = listOf(region("ダメ", "No"), region("おはよう", "Morning"), region("ダメ", "No")) +
            region(" ", "") + listOfNotNull(region("はい", "").takeIf { missed })

        val units = subject(reader).units(PageRead(regions, BooleanArray(0)))

        units shouldBe sent.split('|').filter { it.isNotEmpty() }
    }

    @ParameterizedTest(name = "{0}: kept {1}")
    @CsvSource(
        "nothing to letter, true",
        "not asked, false",
        "a rewrite that did not land, false",
        "a region left unanswered, false",
    )
    fun `only a page answered whole is kept, so any other is asked again`(case: String, kept: Boolean) = runTest {
        val (reader, regions, result) = when (case) {
            "nothing to letter" -> Triple("phone", emptyList(), PartResult.Whole(emptyMap(), "Engine"))
            "not asked" ->
                Triple("phone", listOf(region("ダメ", "")), PartResult.Partial(emptyMap(), Reason.NOT_ASKED))
            "a rewrite that did not land" ->
                Triple("rewrite", listOf(region("", "No")), PartResult.Partial(emptyMap(), Reason.INCOMPLETE))
            else -> Triple("vision", listOf(region("はい", "")), PartResult.Whole(emptyMap(), "Engine"))
        }
        val page = Answered(MangaPart(0, "k", 1000, 1400) { ByteArray(0) }, PageRead(regions, BooleanArray(0)), result)

        val applied = subject(reader).apply(listOf(page), SpendGate { true }).single()

        (written.isNotEmpty() to (applied is PartResult.Whole)) shouldBe (kept to kept)
    }

    // A page the folder cannot say it keeps is not read again, since reading it would pay for it again
    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource("kept, whole", "none, to make", "unknown, failed")
    fun `a page counts as kept only when the folder says so, and fails while it cannot say`(
        case: String,
        settled: String,
    ) = runTest {
        kept = when (case) {
            "kept" -> KeptPage.Bytes(byteArrayOf(1))
            "none" -> KeptPage.None
            else -> KeptPage.Unknown
        }

        val result = subject("phone").kept(MangaPart(0, "k", 1000, 1400) { ByteArray(0) })

        result shouldBe when (settled) {
            "whole" -> PartResult.Whole(emptyMap(), "Engine")
            "to make" -> null
            else -> PartResult.Failed(TranslationResult.ErrorCode.STORAGE_FAILED)
        }
    }

    // A page the text engine translated names the engines its text job reports, a backup's included; one a reader
    // translated as it read names the reader
    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource("phone, Text + Backup", "vision, Engine")
    fun `a kept page names the engines that answered its text`(reader: String, named: String) = runTest {
        val page = Answered(
            MangaPart(0, "k", 1000, 1400) { ByteArray(0) },
            PageRead(emptyList(), BooleanArray(0)),
            PartResult.Whole(emptyMap(), "Text + Backup"),
        )

        val applied = subject(reader).apply(listOf(page), SpendGate { true }).single()

        (applied as PartResult.Whole).engine shouldBe named
    }

    // A page not kept is not done, or its chapter would be finished with the page missing
    @ParameterizedTest(name = "{0}")
    @EnumSource(PageWrite::class)
    fun `a page counts done only once the folder kept it`(write: PageWrite) = runTest {
        writes = write
        val page = Answered(
            MangaPart(0, "k", 1000, 1400) { ByteArray(0) },
            PageRead(emptyList(), BooleanArray(0)),
            PartResult.Whole(emptyMap(), "Engine"),
        )

        val applied = subject("phone").apply(listOf(page), SpendGate { true }).single()

        applied shouldBe when (write) {
            PageWrite.KEPT -> PartResult.Whole(emptyMap(), "Engine")
            PageWrite.SUPERSEDED -> PartResult.Partial(emptyMap(), Reason.SETTINGS_CHANGED)
            PageWrite.NOT_STORED -> PartResult.Failed(TranslationResult.ErrorCode.STORAGE_FAILED)
        }
    }
}
