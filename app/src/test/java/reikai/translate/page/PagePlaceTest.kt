package reikai.translate.page

import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.entry.EntryId
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationFilesStub
import reikai.translate.Answered
import reikai.translate.ChapterJobSpec
import reikai.translate.ChapterTranslator
import reikai.translate.Consent
import reikai.translate.EchoedAnswers
import reikai.translate.PaidRequests
import reikai.translate.PartRead
import reikai.translate.PartResult
import reikai.translate.Payees
import reikai.translate.SourceHold
import reikai.translate.SpendGate
import reikai.translate.Tap
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationCaller
import reikai.translate.TranslationRun
import reikai.translate.TranslationStorage
import reikai.translate.TranslationSubject
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.Spending
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult

/**
 * A page's text asked again after a change that names its page anew without changing what is sent: the page's real
 * identity ([MangaPageTranslator.partOf], [MangaSubject]), run and jobs, its read and its draw left out.
 */
@OptIn(EngineTransport::class)
class PagePlaceTest {

    enum class Change { FONT, TERM_ON_NO_PAGE, NEIGHBOUR }

    enum class Unusable(val result: TranslationResult) {
        CUT_OFF(TranslationResult.Success(listOf(null), broken = TranslationResult.Broken.CUT_OFF)),
        BLANK(TranslationResult.Success(listOf(""))),
        DECLINED(TranslationResult.Error("declined", TranslationResult.ErrorCode.DECLINED)),
    }

    private class Engine : TranslationEngine {
        override val id = 9L
        override val name = "Engine"
        override val requiresApiKey = false
        override val isOffline = true
        override val chargesPerUse = true
        override val tags = TagHandling.AS_WRITTEN
        override val takesPrompt = true
        var answer = Unusable.CUT_OFF
        var gate: CompletableDeferred<Unit>? = null
        val requests = mutableListOf<List<String>>()

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            requests += request.texts
            gate?.await()
            return answer.result
        }
    }

    private val engine = Engine()
    private val chapter = TranslatedChapter(EntryId.Manga(1), 7, "2", "T", "C", "/c")
    private val files = object : TranslationFilesStub() {
        override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true
    }
    private val storage = TranslationStorage(MemoryTranslationCache(), files, NoPendingCarries)

    private fun TestScope.runs() = TranslationRun(
        this,
        ChapterTranslator(this, storage, FakeGlossaryRepository(), EchoedAnswers { null }, PaidRequests()),
        storage,
        mockk(),
    )

    private fun tapped(tap: Tap) =
        TranslationCaller(Consent.Agreed(tap) { Payees(Spending.payee(engine)) }) { true }

    private suspend fun subject(
        changed: Change?,
        index: Int = 3,
        pages: Int = 1,
    ): TranslationSubject<MangaPart, PageRead> {
        val terms = listOf(GlossaryTerm("相原", "Aihara")).filter { changed == Change.TERM_ON_NO_PAGE }
        val font = if (changed == Change.FONT) "Serif" else ""
        val (read, drawn) =
            MangaPageTranslator.decisions(10, 21, font, "", RegionKind.entries.toSet(), listOf("en", "$terms"))
        val below = Slice(if (changed == Change.NEIGHBOUR) "below, edited" else "below", SIZE) { ByteArray(0) }
        val part = MangaPageTranslator.partOf(drawn, read, index, Slice("page", SIZE) { ByteArray(0) }, null, below)
        val spec = ChapterJobSpec(chapter, emptyList(), engine, engine.cacheKey, "ja", "en", terms = terms)
        val run = MangaPageTranslator.Plan.Run(
            chapter,
            "ja",
            "en",
            "Engine",
            font,
            drawn,
            spec.stamped(storage.planStamp()),
        )
        val real =
            MangaSubject(run, flowOf(part), pages, mockk(), storage::session, SourceHold {}, { _, _ -> }, failed = {})
        return object : TranslationSubject<MangaPart, PageRead> by real {
            override suspend fun kept(part: MangaPart): PartResult? = null

            override suspend fun read(parts: List<MangaPart>, gate: SpendGate) = parts.map {
                val region = PageRegion(PageBox(0f, 0f, 1f, 1f), "え？", "", letterBox = null)
                PartRead.Ok(PageRead(listOf(region), BooleanArray(0)))
            }

            override suspend fun apply(parts: List<Answered<MangaPart, PageRead>>, gate: SpendGate) =
                parts.map { it.result }
        }
    }

    @ParameterizedTest
    @EnumSource(Change::class)
    fun `a line answered to no use is not paid for again as its page is only named anew`(changed: Change) = runTest {
        Unusable.entries.associateWith { answer ->
            engine.answer = answer
            engine.requests.clear()
            val tap = Tap()
            val runs = runs()
            val first = runs.run(subject(null), tapped(tap)).parts
            val again = runs.run(subject(changed), tapped(tap)).parts
            // Named anew, or the second run would have tested nothing
            Triple(engine.requests.size, again.values.single() == first.values.single(), again.keys == first.keys)
        } shouldBe Unusable.entries.associateWith { Triple(1, true, false) }
    }

    // Of a chapter whose other pages are still to load, as one seen whole and answered to no use waits for a new tap
    @Test
    fun `the same line on another page is asked there under the same tap`() = runTest {
        val tap = Tap()
        val runs = runs()

        repeat(2) { page -> repeat(2) { val _ = runs.run(subject(null, page, pages = 3), tapped(tap)) } }

        engine.requests.size shouldBe 2
    }

    // Joined, the line's answer to no use would be remembered for one of the two pages alone
    @Test
    fun `the same line on another page joins no text job out for the first`() = runTest {
        engine.gate = CompletableDeferred()
        val runs = runs()
        val both = List(2) { page -> async { runs.run(subject(null, page), tapped(Tap())) } }
        runCurrent()
        engine.gate!!.complete(Unit)
        both.forEach { val _ = it.await() }

        engine.requests.size shouldBe 2
    }

    @Test
    fun `a page run again in another font joins the text job already out`() = runTest {
        engine.gate = CompletableDeferred()
        val runs = runs()
        val first = async { runs.run(subject(null), tapped(Tap())) }
        runCurrent()
        val second = async { runs.run(subject(Change.FONT), tapped(Tap())) }
        runCurrent()
        engine.gate!!.complete(Unit)

        second.await().parts.values.single() shouldBe first.await().parts.values.single()
        engine.requests.size shouldBe 1
    }

    private companion object {
        val SIZE = 690 to 1600
    }
}
