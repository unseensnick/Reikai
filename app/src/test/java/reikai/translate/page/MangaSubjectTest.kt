package reikai.translate.page

import android.content.Context
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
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
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationFilesStub
import reikai.domain.translate.TranslationPrompt
import reikai.translate.Answered
import reikai.translate.ChapterJobSpec
import reikai.translate.ChapterTranslationResult.Reason
import reikai.translate.KeptPage
import reikai.translate.PageWrite
import reikai.translate.PaidRequests
import reikai.translate.PartRead
import reikai.translate.PartResult
import reikai.translate.SourceHold
import reikai.translate.SpendGate
import reikai.translate.Stopped
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationFiles
import reikai.translate.TranslationStorage
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationResult
import reikai.util.mockIoDispatcher
import reikai.util.resetIoDispatcher

/** A manga page as a part of a run: what it sends the text engine, and which pages are kept. */
class MangaSubjectTest {

    // Drawing runs on IO, which the test's own dispatcher takes
    @BeforeEach
    fun setUp() = mockIoDispatcher(UnconfinedTestDispatcher())

    @AfterEach
    fun tearDown() = resetIoDispatcher()

    private val chapter = TranslatedChapter(EntryId.Manga(1), 7, "2", "T", "C", "/c")
    private val engine = mockk<TranslationEngine>(relaxed = true)
    private val written = mutableListOf<Int>()
    private var writes = PageWrite.KEPT
    private var record = PageWrite.KEPT
    private var kept: KeptPage = KeptPage.None
    private val files = object : TranslationFilesStub() {
        override suspend fun readPage(chapter: TranslatedChapter, to: String, index: Int, key: String) = kept
        override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true
        override suspend fun writePage(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            bytes: ByteArray,
            isCurrent: () -> Boolean,
        ) = (if (isCurrent()) writes else PageWrite.SUPERSEDED).also { if (it == PageWrite.KEPT) written += index }

        override suspend fun readRecord(chapter: TranslatedChapter, to: String, index: Int, key: String) =
            when (key) {
                in unreadable -> KeptPage.Unknown
                else -> records[key]?.let { KeptPage.of(it) } ?: KeptPage.None
            }.also { recordReads++ }

        override suspend fun writeRecord(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            bytes: ByteArray,
            isCurrent: () -> Boolean,
        ) = (if (isCurrent()) record else PageWrite.SUPERSEDED).also { if (it == PageWrite.KEPT) records[key] = bytes }
    }
    private val records = mutableMapOf<String, ByteArray>()
    private val unreadable = mutableSetOf<String>()
    private var recordReads = 0
    private val storage = TranslationStorage(MemoryTranslationCache(), files, NoPendingCarries)

    private fun run(reader: String, shownFrom: String = "ja") = MangaPageTranslator.Plan.Run(
        chapter,
        "ja",
        "en",
        "Engine",
        "",
        "decision",
        ChapterJobSpec(chapter, emptyList(), engine, "engine", "ja", "en"),
        reader = engine.takeIf { reader != "phone" },
        led = reader == "local",
        rewrite = TranslationPrompt(TranslationPrompt.FIX, "Fix", "fix", rewrite = true).takeIf { reader == "rewrite" },
        shownFrom = shownFrom,
    )

    private fun subject(
        reader: String,
        shownFrom: String = "ja",
        source: SourceHold = SourceHold {},
        run: MangaPageTranslator.Plan.Run = run(reader, shownFrom),
        shown: (Int, ByteArray) -> Unit = { _, _ -> },
        shownBefore: (Int, ByteArray) -> Unit = { _, _ -> },
    ) = MangaSubject(
        run,
        emptyFlow(),
        1,
        MangaPageTranslator(
            noReaders,
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            PaidRequests(),
        ),
        storage::session,
        source,
        shown = shown,
        failed = {},
        shownBefore = shownBefore,
    )

    /** A page goes to the readers, whose first step takes the bundled font from the app's assets. */
    private class ReadAnew : Exception()

    private val noReaders = mockk<Context> { every { assets } throws ReadAnew() }

    /** What [part] is read as, null where it goes to the readers. */
    private suspend fun MangaSubject.readKept(part: MangaPart): PartRead<PageRead>? = try {
        read(listOf(part), SpendGate({ true }) { true }).single()
    } catch (e: ReadAnew) {
        null
    }

    private fun region(original: String, lettering: String) =
        PageRegion(PageBox(0f, 0f, 1f, 1f), original, lettering, letterBox = null)

    // Only the page right before goes as a page's context, one between them unread leaving it none, and only for a
    // reader whose lines the text engine translates
    @ParameterizedTest(name = "{0}: page {1} after page {2}: {3}")
    @CsvSource(
        "phone, 0, 1, false",
        "phone, 1, 0, true",
        "phone, 1, 1, false",
        "phone, 3, 1, false",
        "engine, 1, 0, false",
        "rewrite, 1, 0, false",
    )
    fun `a page follows only the page right before it, on the text engine's path`(
        reader: String,
        index: Int,
        before: Int,
        follows: Boolean,
    ) {
        fun page(at: Int) = MangaPart(at, "page", "k$at", "r$at", 1000, 1400) { ByteArray(0) }

        subject(reader).follows(page(before), page(index)) shouldBe follows
    }

    // A led page on no one language is told the text engine as Korean where it holds Hangul, else as planned:
    // ideographs alone can be a Japanese page's (a title, a 轟)
    @ParameterizedTest(name = "{0}, series {1}, originals {2}: {3}")
    @CsvSource(
        "local, auto, 안녕|하세요, ko",
        "local, auto, 大家|안녕, ko",
        "local, auto, ダメ, ja",
        "local, auto, 大家, ja",
        "local, ja, 안녕, ja",
        "vision, auto, 안녕, ja",
    )
    fun `a led page on no one language is told as Korean only where it holds Hangul`(
        reader: String,
        shownFrom: String,
        originals: String,
        told: String,
    ) {
        val read = PageRead(originals.split('|').map { region(it, "") }, BooleanArray(0))

        subject(reader, shownFrom).from(read) shouldBe told
    }

    // A line said twice is sent once; a reader that translated as it read sends only a cleaned page's rewrite, and
    // only of a page it answered whole; a page drawn from its read record has its answers already
    @ParameterizedTest(name = "{0}, a region missed {1}, from its record {2}: {3}")
    @CsvSource(
        "phone, false, false, ダメ|おはよう",
        "vision, false, false, ''",
        "rewrite, false, false, No|Morning",
        "rewrite, true, false, ''",
        "phone, false, true, ''",
        "rewrite, false, true, ''",
    )
    fun `a page sends the text engine its lines once each, or nothing a reader already translated`(
        reader: String,
        missed: Boolean,
        recorded: Boolean,
        sent: String,
    ) {
        val regions = listOf(region("ダメ", "No"), region("おはよう", "Morning"), region("ダメ", "No")) +
            region("っ！", "っ！").takeIf { reader != "phone" }.let(::listOfNotNull) + region(" ", "") +
            listOfNotNull(region("はい", "").takeIf { missed })

        val units = subject(reader).units(PageRead(regions, BooleanArray(0), recorded))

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
        val page =
            Answered(
                MangaPart(0, "page", "k", "r", 1000, 1400) {
                    ByteArray(0)
                },
                PageRead(regions, BooleanArray(0)),
                result,
            )

        val applied = subject(reader).apply(listOf(page), SpendGate({ true }) { true }).single()

        (written.isNotEmpty() to (applied is PartResult.Whole)) shouldBe (kept to kept)
    }

    // A kind left as drawn is never lettered, so its missing English leaves nothing short; a kindless region's kind is
    // known only to the draw's bubbles, so it still counts
    @ParameterizedTest(name = "unanswered {0}, {1} left out: kept {2}")
    @CsvSource(
        "SFX, SFX, true",
        "SFX, NONE, false",
        "SPEECH, SFX, false",
        "NONE, SFX, false",
    )
    fun `a region left unanswered keeps a page from being whole unless its kind is left as drawn`(
        kind: String,
        unticked: String,
        kept: Boolean,
    ) = runTest {
        val region = region("ドン", "").copy(kind = RegionKind.entries.firstOrNull { it.name == kind })
        val page = Answered(
            MangaPart(0, "page", "k", "r", 1000, 1400) { ByteArray(0) },
            PageRead(listOf(region), BooleanArray(0)),
            PartResult.Whole(emptyMap(), "Engine"),
        )
        val run = run("vision").copy(kinds = RegionKind.entries.filter { it.name != unticked }.toSet())

        val applied = subject("vision", run = run).apply(listOf(page), SpendGate({ true }) { true }).single()

        (written.isNotEmpty() to (applied is PartResult.Whole)) shouldBe (kept to kept)
    }

    // A record of the read would hold the sound effect's missing English, so ticking sound effects again would find
    // the page short for good rather than read it again
    @Test
    fun `a page whole by a kind left as drawn keeps its read, and reads again once that kind is ticked`() =
        runTest {
            val part = MangaPart(0, "page", "k", "r", 2, 3) { ByteArray(0) }
            val sfx = region("ドン", "").copy(kind = RegionKind.SFX)
            val page = Answered(part, PageRead(listOf(sfx), BooleanArray(6)), PartResult.Whole(emptyMap(), "Engine"))
            val unticked = run("vision").copy(kinds = RegionKind.entries.toSet() - RegionKind.SFX)

            val applied = subject("vision", run = unticked).apply(listOf(page), SpendGate({ true }) { true }).single()
            val redrawn = subject("vision", run = unticked).read(listOf(part), SpendGate({ true }) { true }).single()
            val ticked = subject("vision").readKept(part)

            (applied is PartResult.Whole) shouldBe true
            ((redrawn as? PartRead.Ok)?.read?.recorded == true) shouldBe true
            ticked shouldBe null
        }

    // A paid page is kept until its replacement exists: given Translate again, the page held before is shown, and the
    // page still counts as not kept, so it is drawn anew
    @Test
    fun `a page held before Translate again is shown until it is drawn anew`() = runTest {
        kept = KeptPage.of(byteArrayOf(1))
        val _ = storage.renew(listOf(chapter), "en") {}
        val shown = mutableListOf<List<Byte>>()
        val before = mutableListOf<List<Byte>>()

        val result = subject(
            "phone",
            shown = { _, bytes -> shown += bytes.toList() },
            shownBefore = { _, bytes -> before += bytes.toList() },
        ).kept(MangaPart(0, "page", "k", "r", 1000, 1400) { ByteArray(0) })

        listOf(result, shown, before) shouldBe listOf(null, emptyList<List<Byte>>(), listOf(listOf<Byte>(1)))
    }

    @Test
    fun `a page held as it was before Translate again has nothing to show until it is drawn anew`() = runTest {
        kept = KeptPage.of(PageMarks.spots(1))
        val _ = storage.renew(listOf(chapter), "en") {}
        var before = 0

        val _ = subject("phone", shownBefore = { _, _ -> before++ })
            .kept(MangaPart(0, "page", "k", "r", 1000, 1400) { ByteArray(0) })

        before shouldBe 0
    }

    // A page the folder cannot say it keeps is not read again, since reading it would pay for it again
    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource("kept, whole", "none, to make", "unknown, failed")
    fun `a page counts as kept only when the folder says so, and fails while it cannot say`(
        case: String,
        settled: String,
    ) = runTest {
        kept = when (case) {
            "kept" -> KeptPage.of(byteArrayOf(1))
            "none" -> KeptPage.None
            else -> KeptPage.Unknown
        }

        val result = subject("phone").kept(MangaPart(0, "page", "k", "r", 1000, 1400) { ByteArray(0) })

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
            MangaPart(0, "page", "k", "r", 1000, 1400) { ByteArray(0) },
            PageRead(emptyList(), BooleanArray(0)),
            PartResult.Whole(emptyMap(), "Text + Backup"),
        )

        val applied = subject(reader).apply(listOf(page), SpendGate({ true }) { true }).single()

        (applied as PartResult.Whole).engine shouldBe named
    }

    // A page not kept is not done, or its chapter would be finished with the page missing
    @ParameterizedTest(name = "{0}")
    @EnumSource(PageWrite::class)
    fun `a page counts done only once the folder kept it`(write: PageWrite) = runTest {
        writes = write
        val page = Answered(
            MangaPart(0, "page", "k", "r", 1000, 1400) { ByteArray(0) },
            PageRead(emptyList(), BooleanArray(0)),
            PartResult.Whole(emptyMap(), "Engine"),
        )

        val applied = subject("phone").apply(listOf(page), SpendGate({ true }) { true }).single()

        applied shouldBe when (write) {
            PageWrite.KEPT -> PartResult.Whole(emptyMap(), "Engine")
            PageWrite.SUPERSEDED -> PartResult.Partial(emptyMap(), Reason.SETTINGS_CHANGED)
            PageWrite.NOT_STORED -> PartResult.Failed(TranslationResult.ErrorCode.STORAGE_FAILED)
        }
    }

    // Handed over as nothing, a page with no lettering would take away what is shown; kept with no record, it would
    // never be read again
    @ParameterizedTest(name = "page {0}, record {1}")
    @CsvSource("NOT_STORED, KEPT", "KEPT, NOT_STORED")
    fun `a page with nothing to letter the folder cannot take is not done and changes nothing shown`(
        page: PageWrite,
        read: PageWrite,
    ) = runTest {
        writes = page
        record = read
        val given = mutableListOf<Int>()
        val blank = Answered(
            MangaPart(0, "page", "k", "r", 1000, 1400) { ByteArray(0) },
            PageRead(emptyList(), BooleanArray(0)),
            PartResult.Whole(emptyMap(), "Engine"),
        )

        val applied = subject("phone", shown = { i, _ -> given += i }, shownBefore = { i, _ -> given += i })
            .apply(listOf(blank), SpendGate({ true }) { true }).single()

        applied shouldBe PartResult.Failed(TranslationResult.ErrorCode.STORAGE_FAILED)
        given shouldBe emptyList()
    }

    @ParameterizedTest(name = "{0}: from its record {1}, null for read anew")
    @CsvSource(
        "kept at the size it is decoded at, true",
        "kept at another size, ",
        "kept for another read, ",
        "none kept, ",
        "kept with its strip seam's record, true",
        "kept with its strip seam's record lost, ",
    )
    fun `a page read before under what decides its read is drawn from its record, its image never read`(
        case: String,
        fromRecord: Boolean?,
    ) = runTest {
        records[if (case == "kept for another read") "other" else "r"] = PageRecord.encode(
            PageRead(listOf(region("ダメ", "No")), BooleanArray(if (case == "kept at another size") 4 else 6)),
            2,
            if (case == "kept at another size") 2 else 3,
        )
        if (case == "none kept") records.clear()
        if (case == "kept with its strip seam's record") records["seam"] = ByteArray(0)
        val seams = listOf(PageSeam(-1, "seamPatch", "seam", true, { ByteArray(0) }, 2 to 3)).filter { "seam" in case }
        val part = MangaPart(0, "page", "k", "r", 2, 3, seams) { error("The image was read") }

        val read = subject("phone").readKept(part)

        (read as PartRead.Ok?)?.read?.recorded shouldBe fromRecord
    }

    // A record the folder holds but cannot hand over was paid for once; read anew, the page would be paid for again
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "its own record, r, true",
        "its strip seam's record, seam, true",
        "its strip seam's record with none of its own, seam, false",
    )
    fun `a page whose read record the folder cannot read fails rather than being read again`(
        lost: String,
        record: String,
        ownKept: Boolean,
    ) = runTest {
        records["r"] = PageRecord.encode(PageRead(listOf(region("ダメ", "No")), BooleanArray(6)), 2, 3)
        records -= listOfNotNull("r".takeUnless { ownKept })
        records["seam"] = ByteArray(0)
        unreadable += record
        var imageRead = false
        val seam = PageSeam(-1, "seamPatch", "seam", true, { ByteArray(0) }, 2 to 3)
        val part = MangaPart(0, "page", "k", "r", 2, 3, listOf(seam)) {
            imageRead = true
            ByteArray(0)
        }

        // A page sent to the readers fails here, which have no models
        val read = runCatching { subject("phone").read(listOf(part), SpendGate({ true }) { true }) }

        read.getOrNull()?.single() shouldBe PartRead.Failed(TranslationResult.ErrorCode.STORAGE_FAILED)
        imageRead shouldBe false
    }

    @Test
    fun `a chapter nobody may pay for or wants any more stops before any page is read, its record and image too`() =
        runTest {
            var imageReads = 0
            val part = MangaPart(0, "page", "k", "r", 2, 3) {
                imageReads++
                ByteArray(0)
            }

            val stopped = shouldThrow<Stopped> { subject("engine").read(listOf(part), SpendGate({ false }) { true }) }

            stopped.notAgreed shouldBe false
            recordReads shouldBe 0
            imageReads shouldBe 0
        }

    /**
     * A draw change redraws a paid chapter nobody agreed to pay for, which costs nothing, but reads no page anew: a page
     * with nothing kept beside one with a record leaves the recorded one to be drawn.
     */
    @Test
    fun `a chapter nobody agreed to pay for is drawn from its records and never read anew`() = runTest {
        records["r"] = PageRecord.encode(PageRead(listOf(region("ダメ", "No")), BooleanArray(6)), 2, 3)
        var imageReads = 0
        val parts = listOf("r", "none").mapIndexed { i, record ->
            MangaPart(i, "page", "k$i", record, 2, 3) {
                imageReads++
                ByteArray(0)
            }
        }

        val reads = subject("engine").read(parts, SpendGate({ true }, keptOnly = true) { false })

        ((reads[0] as? PartRead.Ok)?.read?.recorded == true) shouldBe true
        reads[1] shouldBe PartRead.NotAsked
        imageReads shouldBe 0
    }

    // Kept before the draw, so a page whose draw fails is drawn again from its read rather than read again
    @ParameterizedTest(name = "{0}: kept {1}")
    @CsvSource(
        "answered whole, true",
        "planned again since, false",
        "renewed since, false",
        "drawn from its record, false",
        "not answered whole, false",
    )
    fun `a page answered whole keeps its read with its answers before it is drawn`(case: String, kept: Boolean) =
        runTest {
            val planned = run("phone").let { it.copy(text = it.text.stamped(storage.planStamp())) }
            if (case == "planned again since") storage.planPages(chapter, "en", "later", storage.planStamp())
            if (case == "renewed since") {
                val _ = storage.forget(listOf(chapter)) {}
            }
            val result = if (case == "not answered whole") {
                PartResult.Partial(emptyMap(), Reason.NOT_ASKED)
            } else {
                PartResult.Whole(mapOf("ダメ" to "No"), "Engine")
            }
            val read = PageRead(listOf(region("ダメ", "")), BooleanArray(6), recorded = case == "drawn from its record")
            val page = Answered(MangaPart(0, "page", "k", "r", 2, 3) { ByteArray(0) }, read, result)

            // The draw itself needs the models, which are not here
            val _ = runCatching { subject("phone", run = planned).apply(listOf(page), SpendGate({ true }) { true }) }

            records["r"]?.let { PageRecord.decode(it, 2, 3) }?.regions?.map { it.lettering } shouldBe
                listOf("No").takeIf { kept }
        }

    @Test
    fun `a page run planned with a backup engine shares its pages with one planned without`() {
        val text = run("phone").text
        val withBackup = run("phone").copy(text = text.copy(backup = text.copy(engineKey = "backup")))

        (subject("phone", run = withBackup).plan.key == subject("phone").plan.key) shouldBe true
    }

    @Test
    fun `a page job holds the pages it reads again, so they outlive the run that made them`() {
        var closed = false
        val source = SourceHold { closed = true }
        val owner = source.take()
        val job = subject("phone", source = source).hold()

        owner()
        val closedWhileHeld = closed
        job()

        closedWhileHeld shouldBe false
        closed shouldBe true
    }
}
