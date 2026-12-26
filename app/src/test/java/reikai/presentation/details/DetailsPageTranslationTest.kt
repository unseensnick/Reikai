package reikai.presentation.details

import android.media.MediaScannerConnection
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.presentation.details.DetailsTranslationLine.Failed
import reikai.presentation.details.DetailsTranslationLine.Original
import reikai.presentation.details.DetailsTranslationLine.Partly
import reikai.presentation.details.DetailsTranslationLine.Translated
import reikai.presentation.details.DetailsTranslationLine.Translating
import reikai.presentation.details.DetailsTranslationLine.Untranslated
import reikai.presentation.details.DetailsTranslationLine.Waiting
import reikai.translate.CountingEngine
import reikai.translate.DetailsTranslationApp
import reikai.translate.PageTexts
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationStatus
import reikai.translate.TranslationStatus.Reason
import reikai.translate.engine.Readiness
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.util.resetVirtualDispatchers
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import reikai.util.virtualDispatchers
import java.io.File

/** A details page's translation: what its line says, what each tap sends, and that nothing is sent or paid twice. */
class DetailsPageTranslationTest {

    @TempDir
    lateinit var root: File

    @BeforeEach
    fun stubStatics() {
        virtualDispatchers()
        stubUniFileStatics()
        mockkStatic(MediaScannerConnection::class)
        every { MediaScannerConnection.scanFile(any(), any(), any(), any()) } just Runs
    }

    @AfterEach
    fun restoreStatics() {
        unstubUniFileStatics()
        unmockkStatic(MediaScannerConnection::class)
        resetVirtualDispatchers()
    }

    /** One visit to a page of [type], as its adapter feeds it: [show] and [hide] are the screen coming and going. */
    private inner class Visit(
        private val test: TestScope,
        val app: DetailsTranslationApp,
        type: StoredType = StoredType.MANGA,
        chapters: Int = 2,
        isLoading: Boolean = false,
    ) {
        private var series = DetailsTranslationApp.seriesOf(type)
        private val model = CoroutineScope(Job() + Dispatchers.Default)
        private val rows = MutableStateFlow(rowsOf(chapters))
        private val translation = app.pages.of(model, rows)
        private var screen: Job? = null
        var shown = DetailsPageShown()
            private set
        val line get() = shown.line
        val sent get() = app.engine.requests

        init {
            page(chapters, isLoading)
            show()
        }

        private fun rowsOf(count: Int): List<Pair<Long, TranslatedChapter>> =
            (1L..count).map { it to series.chapter(it, "제${it}장 서윤", "/c/$it") }

        fun page(chapters: Int, isLoading: Boolean = false, isNewestFirst: Boolean = false) {
            rows.value = rowsOf(chapters)
            val shownRows = (1L..chapters).toList().let { if (isNewestFirst) it.reversed() else it }
            translation.show(
                DetailsPage(PageTexts(series, TITLE, null, emptyList()), shownRows, isLoading),
            )
            test.advanceUntilIdle()
        }

        /** A chapter whose name is only its number, beside the others. */
        fun numbered() {
            rows.value = rows.value + (9L to series.chapter(9, "9화", "/c/9"))
            translation.show(
                DetailsPage(
                    PageTexts(series, TITLE, null, emptyList()),
                    rows.value.map {
                        it.first
                    },
                    false,
                ),
            )
            test.advanceUntilIdle()
        }

        /** A source chip picked: another member's page, with its own chapters. */
        fun switchSource() {
            series = series.copy(series = EntryId.Manga(2), seriesUrl = "/other")
            page(chapters = 2)
        }

        fun show() {
            screen = model.launch { translation.state.collect { shown = it } }
            test.advanceUntilIdle()
        }

        fun hide() {
            screen?.cancel()
            test.advanceUntilIdle()
        }

        fun leave() {
            model.cancel()
            test.advanceUntilIdle()
        }

        fun tap(action: DetailsPageTranslation.() -> Unit) {
            translation.action()
            test.advanceUntilIdle()
        }

        /** Translate, and yes to all the ask offers. */
        fun translateAll() {
            tap { translate() }
            tap { agree(texts = true, names = true) }
        }
    }

    private fun TestScope.app(charges: Boolean = true) =
        DetailsTranslationApp(this, root, CountingEngine("Example AI", charges))

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("states")
    internal fun `the line says where the page's translation stands`(
        facts: DetailsLineFacts,
        line: DetailsTranslationLine?,
    ) {
        facts.line shouldBe line
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `opening a page on an engine that charges sends nothing, whatever the setting`(type: StoredType) = runTest {
        val app = app()
        app.preferences.translateDetailsPages().set(true)

        val visit = Visit(this, app, type)

        visit.line shouldBe Untranslated("ko")
        visit.sent shouldBe emptyList()
        visit.leave()
    }

    @Test
    fun `a tap on an engine that charges asks first, for the page's texts and its names apart`() = runTest {
        val visit = Visit(this, app())

        visit.tap { translate() }

        val ask = visit.shown.ask!!
        ask.billing.engine shouldBe "Example AI"
        (ask.texts to ask.names) shouldBe (listOf(TITLE) to 2)
        (ask.textRequests to ask.nameRequests) shouldBe (1 to 1)
        visit.sent shouldBe emptyList()
        visit.leave()
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a yes sends the page's texts, then the names in the list's order, and shows them all`(type: StoredType) =
        runTest {
            val visit = Visit(this, app(), type)

            visit.translateAll()

            visit.sent shouldBe listOf(listOf(TITLE), listOf("제1장 서윤", "제2장 서윤"))
            visit.shown.texts shouldBe mapOf(TITLE to "Example AI $TITLE")
            visit.shown.names shouldBe mapOf(1L to "Example AI 제1장 서윤", 2L to "Example AI 제2장 서윤")
            visit.line shouldBe Translated(setOf("Example AI"))
            visit.leave()
        }

    @ParameterizedTest(name = "texts {0}, names {1}: sent {2}")
    @MethodSource("ticks")
    fun `only what is ticked is sent`(texts: Boolean, names: Boolean, sent: List<List<String>>) = runTest {
        val visit = Visit(this, app())
        visit.tap { translate() }

        visit.tap { agree(texts, names) }

        visit.sent shouldBe sent
        visit.leave()
    }

    @Test
    fun `a no to the ask sends nothing and leaves Translate`() = runTest {
        val visit = Visit(this, app())
        visit.tap { translate() }

        visit.tap { cancelAsk() }

        visit.shown.ask shouldBe null
        visit.line shouldBe Untranslated("ko")
        visit.sent shouldBe emptyList()
        visit.leave()
    }

    @Test
    fun `a tap while the list loads waits for it, and then says how many names there are`() = runTest {
        val visit = Visit(this, app(), chapters = 0, isLoading = true)
        visit.tap { translate() }
        visit.page(chapters = 1, isLoading = true)
        val waiting = visit.line

        visit.page(chapters = 3)

        waiting shouldBe Waiting
        visit.shown.ask?.names shouldBe 3
        visit.leave()
    }

    @Test
    fun `names that are only a number left on an engine that charges are written at the tap, unasked`() = runTest {
        val visit = Visit(this, app())
        visit.translateAll()
        val sent = visit.sent.size
        visit.numbered()
        visit.shown.names[9L] shouldBe null

        visit.tap { translate() }

        visit.shown.ask shouldBe null
        visit.shown.names[9L] shouldBe "Episode 9"
        visit.sent.size shouldBe sent
        visit.line shouldBe Translated(setOf("Example AI"))
        visit.leave()
    }

    @Test
    fun `a list that fails to load leaves the page's own texts to ask for`() = runTest {
        val visit = Visit(this, app(), chapters = 0, isLoading = true)
        visit.tap { translate() }

        visit.page(chapters = 0)

        (visit.shown.ask?.texts to visit.shown.ask?.names) shouldBe (listOf(TITLE) to 0)
        visit.leave()
    }

    @Test
    fun `an engine that costs nothing is sent all at the tap, unasked`() = runTest {
        val visit = Visit(this, app(charges = false))
        val opened = visit.sent.size

        visit.tap { translate() }

        opened shouldBe 0
        visit.sent.flatten() shouldBe listOf(TITLE, "제1장 서윤", "제2장 서윤")
        visit.shown.ask shouldBe null
        visit.leave()
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `with the setting on, an engine that costs nothing is sent a page as it opens, and what appears later`(
        type: StoredType,
    ) = runTest {
        val app = app(charges = false)
        app.preferences.translateDetailsPages().set(true)
        val visit = Visit(this, app, type)
        val opened = visit.sent.flatten()

        visit.page(chapters = 3)

        opened shouldBe listOf(TITLE, "제1장 서윤", "제2장 서윤")
        visit.sent.last() shouldBe listOf("제3장 서윤")
        visit.leave()
    }

    @Test
    fun `after Stop nothing is sent by itself for the rest of the visit`() = runTest {
        val app = app(charges = false)
        app.preferences.translateDetailsPages().set(true)
        val gate = CompletableDeferred<Unit>().also { app.engine.gate = it }
        val visit = Visit(this, app)

        visit.tap { stop() }
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        visit.page(chapters = 3)

        visit.sent shouldBe listOf(listOf(TITLE))
        visit.leave()
    }

    @Test
    fun `a new chapter after a clear is sent alone`() = runTest {
        val app = app(charges = false)
        app.preferences.translateDetailsPages().set(true)
        val visit = Visit(this, app)
        val _ = app.storage.clear()
        testScheduler.advanceUntilIdle()
        val sent = visit.sent.size

        visit.page(chapters = 3)

        visit.sent.drop(sent) shouldBe listOf(listOf("제3장 서윤"))
        visit.leave()
    }

    @Test
    fun `a new chapter after a refusal does not send again what was refused`() = runTest {
        val app = app(charges = false)
        app.preferences.translateDetailsPages().set(true)
        app.engine.error = ErrorCode.QUOTA_EXCEEDED
        val visit = Visit(this, app)
        val refused = visit.sent.size
        app.engine.error = null

        visit.page(chapters = 3)

        visit.sent.drop(refused) shouldBe listOf(listOf("제3장 서윤"))
        visit.leave()
    }

    @Test
    fun `a yes buys only what its ask said, though more chapters came meanwhile`() = runTest {
        val visit = Visit(this, app())
        visit.tap { translate() }

        visit.page(chapters = 4, isNewestFirst = true)
        visit.tap { agree(texts = true, names = true) }

        visit.sent.flatten() shouldBe listOf(TITLE, "제1장 서윤", "제2장 서윤")
        visit.leave()
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Moved::class)
    fun `an ask goes once the page is about something else, so a yes to it buys nothing`(moved: Moved) = runTest {
        val app = app()
        val visit = Visit(this, app)
        visit.tap { translate() }

        visit.move(moved)
        val ask = visit.shown.ask
        visit.tap { agree(texts = true, names = true) }

        ask shouldBe null
        visit.sent shouldBe emptyList()
        visit.leave()
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Moved::class)
    fun `a failure goes once the page is about something else`(moved: Moved) = runTest {
        val app = app()
        app.engine.error = ErrorCode.QUOTA_EXCEEDED
        val visit = Visit(this, app)
        visit.translateAll()

        visit.move(moved)

        visit.line shouldBe Untranslated("ko")
        visit.leave()
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Moved::class)
    fun `a run that fails once the page is about something else says nothing there`(moved: Moved) = runTest {
        val app = app()
        app.engine.error = ErrorCode.QUOTA_EXCEEDED
        val gate = CompletableDeferred<Unit>().also { app.engine.gate = it }
        val visit = Visit(this, app)
        visit.translateAll()

        visit.move(moved)
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        visit.line shouldBe Untranslated("ko")
        visit.leave()
    }

    private fun Visit.move(moved: Moved) {
        when (moved) {
            Moved.SERIES -> switchSource()
            Moved.LANGUAGE -> app.preferences.targetLanguage().set("fr")
            Moved.ENGINE -> {
                app.picked = CountingEngine("Other AI")
                app.preferences.engineId().set(5L)
            }
        }
        tap { }
    }

    @Test
    fun `a translation deleted while its page is open is not made again unasked`() = runTest {
        val app = app(charges = false)
        app.preferences.translateDetailsPages().set(true)
        val visit = Visit(this, app)
        val sent = visit.sent.size

        val _ = app.storage.clear()
        testScheduler.advanceUntilIdle()

        visit.sent.size shouldBe sent
        visit.line shouldBe Untranslated("ko")
        visit.leave()
    }

    @Test
    fun `nothing is asked twice, by the page shown again, a second visit, or the chapter's own run`() = runTest {
        val app = app()
        val visit = Visit(this, app)
        visit.translateAll()

        visit.hide()
        visit.show()
        visit.leave()
        val second = Visit(this, app.restarted())

        second.line shouldBe Translated(setOf("Example AI"))
        app.engine.requests.flatten().size shouldBe 3
        second.leave()
    }

    @Test
    fun `new chapters beside kept names offer Translate for those alone, with Show original in the menu`() = runTest {
        val visit = Visit(this, app())
        visit.translateAll()

        visit.page(chapters = 3)
        val offered = visit.shown
        visit.tap { translate() }

        offered.line shouldBe Partly
        offered.offersOriginal shouldBe true
        (visit.shown.ask?.texts to visit.shown.ask?.names) shouldBe (emptyList<String>() to 1)
        visit.leave()
    }

    @Test
    fun `Show original puts every text and name back for this visit, and Show translation brings them again`() =
        runTest {
            val visit = Visit(this, app())
            visit.translateAll()

            visit.tap { showOriginal(true) }
            visit.hide()
            visit.show()
            val original = visit.shown
            visit.tap { showOriginal(false) }

            original.line shouldBe Original
            (original.texts to original.names) shouldBe (emptyMap<String, String>() to emptyMap())
            visit.line shouldBe Translated(setOf("Example AI"))
            visit.leave()
        }

    @Test
    fun `Stop sends no names, and keeps the texts on their way`() = runTest {
        val app = app()
        val gate = CompletableDeferred<Unit>().also { app.engine.gate = it }
        val visit = Visit(this, app)
        visit.translateAll()
        val running = visit.line

        visit.tap { stop() }
        val stopped = visit.line
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        running shouldBe Translating(0, 2)
        stopped shouldBe Untranslated("ko")
        visit.sent shouldBe listOf(listOf(TITLE))
        visit.shown.texts shouldBe mapOf(TITLE to "Example AI $TITLE")
        visit.leave()
    }

    @Test
    fun `a page left mid-run sends nothing more, and what was on its way is there at the next visit`() = runTest {
        val app = app()
        val gate = CompletableDeferred<Unit>().also { app.engine.gate = it }
        val visit = Visit(this, app)
        visit.translateAll()

        visit.leave()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        val second = Visit(this, app.restarted())

        app.engine.requests shouldBe listOf(listOf(TITLE))
        second.shown.texts shouldBe mapOf(TITLE to "Example AI $TITLE")
        second.leave()
    }

    @Test
    fun `a page left while its names are asked for asks for no more of them`() = runTest {
        val app = app()
        val visit = Visit(this, app, chapters = 500)
        visit.tap { translate() }
        val requests = visit.shown.ask!!.nameRequests
        val gate = CompletableDeferred<Unit>().also { app.engine.gate = it }
        visit.tap { agree(texts = false, names = true) }

        visit.leave()
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        (requests > 1) shouldBe true
        app.engine.requests.size shouldBe 1
    }

    @Test
    fun `an engine that starts to charge after the page opened is sent nothing unasked`() = runTest {
        val app = app(charges = false)
        val visit = Visit(this, app)
        app.engine.charges = true

        visit.tap { translate() }

        visit.sent shouldBe emptyList()
        visit.leave()
    }

    @Test
    fun `an engine that refuses the page's texts is not sent the names, and says why with Retry`() = runTest {
        val app = app()
        app.engine.error = ErrorCode.QUOTA_EXCEEDED
        val visit = Visit(this, app)

        visit.translateAll()

        visit.sent.size shouldBe 1
        visit.line shouldBe Failed(TranslationStatus.Original(Reason.ENGINE_FAILED, ErrorCode.QUOTA_EXCEEDED))
        visit.line?.tap shouldBe DetailsTranslationTap.RETRY
        visit.leave()
    }

    @Test
    fun `texts a model declines to answer do not cost the page its names`() = runTest {
        val app = app()
        app.engine.error = ErrorCode.DECLINED
        val visit = Visit(this, app)

        visit.translateAll()

        visit.sent.size shouldBe 2
        visit.leave()
    }

    @Test
    fun `a page waiting for its language model goes on by itself once it is here`() = runTest {
        val app = app(charges = false)
        app.engine.readiness = Readiness.DOWNLOADING
        val visit = Visit(this, app)
        visit.tap { translate() }
        val waiting = visit.line

        app.engine.readiness = Readiness.READY
        app.modelsChanged.emit(Unit)
        testScheduler.advanceUntilIdle()

        waiting shouldBe Failed(TranslationStatus.Original(Reason.DOWNLOADING))
        visit.line shouldBe Translated(setOf("Example AI"))
        visit.leave()
    }

    @Test
    fun `a language model that lands leaves a page put back in the original as it is`() = runTest {
        val app = app(charges = false)
        val visit = Visit(this, app)
        visit.tap { translate() }
        app.engine.readiness = Readiness.DOWNLOADING
        visit.page(chapters = 3)
        visit.tap { translate() }
        visit.tap { showOriginal(true) }
        val sent = visit.sent.size

        app.engine.readiness = Readiness.READY
        app.modelsChanged.emit(Unit)
        testScheduler.advanceUntilIdle()

        visit.line shouldBe Original
        visit.sent.size shouldBe sent
        visit.leave()
    }

    @Test
    fun `a language model that lands opens no ask on an engine that charges, and leaves Translate`() = runTest {
        val app = app()
        app.engine.readiness = Readiness.DOWNLOADING
        val visit = Visit(this, app)
        visit.translateAll()
        val waiting = visit.line

        app.engine.readiness = Readiness.READY
        app.modelsChanged.emit(Unit)
        testScheduler.advanceUntilIdle()

        waiting shouldBe Failed(TranslationStatus.Original(Reason.DOWNLOADING))
        (visit.line to visit.shown.ask) shouldBe (Untranslated("ko") to null)
        visit.leave()
    }

    @Test
    fun `with translation off a page has no line`() = runTest {
        val app = app()
        app.preferences.enabled().set(false)

        val visit = Visit(this, app)

        visit.line shouldBe null
        visit.leave()
    }

    @Test
    fun `with no engine what is kept still shows, and a page with nothing kept has no line`() = runTest {
        val app = app()
        app.picked = null
        val bare = Visit(this, app)
        val bareLine = bare.line
        bare.leave()
        app.picked = app.engine
        Visit(this, app).run {
            translateAll()
            leave()
        }
        app.picked = null

        val visit = Visit(this, app)

        bareLine shouldBe null
        visit.line shouldBe Translated(setOf("Example AI"))
        visit.leave()
    }

    /** What a page can come to be about in place of what its ask, failure or run was made for. */
    enum class Moved { SERIES, LANGUAGE, ENGINE }

    private companion object {
        const val TITLE = "서윤의 이야기"
        private val FAILURE = TranslationStatus.Original(Reason.ENGINE_FAILED, ErrorCode.NETWORK_ERROR)
        private val UNREAD = TranslationStatus.Original(Reason.ENGINE_FAILED, ErrorCode.STORAGE_FAILED)
        private val KEPT = DetailsLineFacts(hasKept = true, engines = setOf("A"))

        @JvmStatic
        fun ticks() = listOf(
            arrayOf<Any>(true, false, listOf(listOf(TITLE))),
            arrayOf<Any>(false, true, listOf(listOf("제1장 서윤", "제2장 서윤"))),
        )

        @JvmStatic
        fun states() = listOf(
            arrayOf(DetailsLineFacts(), null),
            arrayOf(DetailsLineFacts(hasMissing = true, from = "ja"), Untranslated("ja")),
            arrayOf(DetailsLineFacts(hasMissing = true, isWaiting = true), Waiting),
            arrayOf(KEPT.copy(running = Translating(40, 286), isWaiting = true), Translating(40, 286)),
            arrayOf(KEPT, Translated(setOf("A"))),
            arrayOf(KEPT.copy(hasMissing = true), Partly),
            arrayOf(KEPT.copy(isOriginal = true, hasMissing = true, failure = FAILURE), Original),
            arrayOf(DetailsLineFacts(isOriginal = true, hasMissing = true), Untranslated(null)),
            arrayOf(KEPT.copy(failure = FAILURE, hasMissing = true), Failed(FAILURE)),
            arrayOf(DetailsLineFacts(isUnread = true), Failed(UNREAD)),
            arrayOf(DetailsLineFacts(isUnread = true, hasMissing = true), Untranslated(null)),
        )
    }
}
