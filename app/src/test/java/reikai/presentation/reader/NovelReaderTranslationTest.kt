@file:OptIn(EngineTransport::class)

package reikai.presentation.reader

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelTranslation
import reikai.domain.novel.model.NovelChapter
import reikai.domain.reader.ChapterProgress
import reikai.novel.content.NovelChapterContent
import reikai.translate.ChapterKey
import reikai.translate.Consent
import reikai.translate.NovelChapterTranslation
import reikai.translate.Payees
import reikai.translate.Replan
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationProgress
import reikai.translate.TranslationStatus
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/** How the reader keeps, warms and retries a chapter by what its translation answered, over the real model. */
class NovelReaderTranslationTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    /** Answers each chapter as [answer] says, recording which chapter was asked and whether it may pay. */
    private class Scripted(
        override val readAheadIsFree: Boolean = false,
        override val bilingual: Boolean = false,
        override var payees: Payees? = null,
        val answer: suspend (chapterId: Long, mayTranslate: Boolean, asked: Int) -> TranslationStatus,
    ) : NovelChapterTranslation {
        override fun translates(viewerFlags: Long) = true

        override fun progress(chapterId: Long): Flow<TranslationProgress?> = emptyFlow()

        val calls = mutableListOf<Pair<Long, Boolean>>()
        override val replans = MutableSharedFlow<Replan>()

        override suspend fun translate(
            chapter: NovelChapter,
            prepared: NovelChapterContent,
            consent: Consent,
            wanted: () -> Boolean,
        ): NovelChapterTranslation.Translation {
            val mayTranslate = consent != Consent.KeptOnly
            calls += chapter.id to mayTranslate
            val status = answer(chapter.id, mayTranslate, calls.count { it.first == chapter.id })
            if (status !is TranslationStatus.Translated) {
                return NovelChapterTranslation.Translation(prepared, status)
            }
            val text = """<p><span data-rk-src="0">EN</span></p>"""
            return NovelChapterTranslation.Translation(
                NovelChapterContent(text, isPlainText = false),
                status,
                listOf("KO"),
            )
        }

        fun asked(chapterId: Long) = calls.filter { it.first == chapterId }.map { it.second }
    }

    private val translated = TranslationStatus.Translated("Engine", "ko", "en")
    private val failed = TranslationStatus.Original(TranslationStatus.Reason.ENGINE_FAILED)
    private val notAsked = TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED)

    private fun readerTest(block: suspend TestScope.(NovelReaderViewModelHarness) -> Unit) = runTest {
        NovelReaderViewModelHarness.create(testScheduler).use { block(it) }
    }

    @Test
    fun `a chapter whose translation failed is asked again on Retry`() = readerTest { harness ->
        val translation = Scripted { _, _, asked -> if (asked == 1) failed else translated }
        harness.translation = translation
        val source = harness.source("src")
        val novel = harness.novel(source)
        val chapter = harness.chapter(novel, 1.0)
        val model = harness.open(novel, chapter.id)
        advanceUntilIdle()

        model.retryTranslation()
        advanceUntilIdle()

        (translation.asked(chapter.id).size to model.chapter.value?.html?.contains("EN")) shouldBe (2 to true)
    }

    @Test
    fun `an engine that charges translates only the chapter Translate is tapped on, never on open or ahead`() =
        readerTest { harness ->
            val translation = Scripted(payees = Payees("Claude")) { _, mayTranslate, _ ->
                if (mayTranslate) translated else notAsked
            }
            harness.translation = translation
            val source = harness.source("src")
            val novel = harness.novel(source)
            val chapter = harness.chapter(novel, 1.0)
            val next = harness.chapter(novel, 2.0)
            val model = harness.open(novel, chapter.id)
            advanceUntilIdle()
            val opened = model.chapter.value?.translation

            model.retryTranslation()
            advanceUntilIdle()

            opened shouldBe notAsked
            translation.asked(chapter.id).last() shouldBe true
            translation.asked(next.id).none { it } shouldBe true
        }

    // Three requests a chapter: the one tapped, then each counted, the next one ahead of the reader
    @Test
    fun `a tap for one more chapter translates the next one ahead, and none after it`() = runTest {
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            val translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
            harness.translation = translation
            val novel = harness.novel(harness.source("src"))
            translation.series = harness.novelRepo.getById(novel)!!.let {
                TranslatedSeries.novel(it.id, it.source, it.url)
            }
            val chapters = (1..4).map { harness.chapter(novel, it.toDouble()) }
            val model = harness.open(novel, chapters[0].id)
            advanceUntilIdle()

            model.translate(checkNotNull(model.translateAsk(false)), more = 1) {}
            advanceUntilIdle()
            val ahead = translation.engine.requests to model.chaptersLeft.first()
            val _ = model.nextChapter()
            advanceUntilIdle()
            val _ = model.nextChapter()
            advanceUntilIdle()

            (ahead to translation.engine.requests) shouldBe ((6 to 0) to 6)
        }
    }

    @Test
    fun `Translate for more chapters counts for the novel until it is stopped or another engine picked`() = runTest {
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            val translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
            harness.translation = translation
            val novel = harness.novel(harness.source("src"))
            val model = harness.open(novel, harness.chapter(novel, 1.0).id)
            advanceUntilIdle()
            suspend fun left(more: Int): Int {
                model.translate(checkNotNull(model.translateAsk(false)), more = more) {}
                advanceUntilIdle()
                return model.chaptersLeft.first()
            }

            val agreed = left(5)
            model.stopChaptersLeft()
            advanceUntilIdle()
            val stopped = model.chaptersLeft.first()
            val again = left(10)
            // One that costs nothing, so the chapter read asks for no tap
            translation.picked = StoredNovelTranslation.Engine(false, "Other", "other")
            translation.replans.emit(Replan.All)
            advanceUntilIdle()

            listOf(agreed, stopped, again, model.chaptersLeft.first()) shouldBe listOf(5, 0, 10, 0)
        }
    }

    // The manga reader's is in MangaReaderTranslationSwitchTest
    @Test
    fun `Translate says where its number could not be saved`() = runTest {
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            harness.translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
            val novel = harness.novel(harness.source("src"))
            val model = harness.open(novel, harness.chapter(novel, 1.0).id)
            advanceUntilIdle()
            mockkObject(harness.translationTaps)
            every { harness.translationTaps.askAhead(any(), any(), any(), any()) } returns false
            var lost = 0

            model.translate(checkNotNull(model.translateAsk(false)), more = 5) { lost++ }
            advanceUntilIdle()

            lost shouldBe 1
        }
    }

    // The manga reader's is in MangaReaderTranslationSwitchTest
    @Test
    fun `Stop leaves the chapter on screen to its end`() = runTest {
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            val translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
            harness.translation = translation
            val id = harness.novel(harness.source("src"))
            val series = harness.novelRepo.getById(id)!!.let { TranslatedSeries.novel(it.id, it.source, it.url) }
            val chapters = (1..2).map { harness.chapter(id, it.toDouble()).id }
            val payees = checkNotNull(translation.payees)
            val taps = harness.translationTaps
            val model = harness.open(id, chapters[0])
            advanceUntilIdle()
            taps.askAhead(series.chapter(99L, "Before", "/99"), setOf(series.address), payees, more = 5)
            chapters.forEach { taps.count(series.chapter(it, "Chapter", "/$it"), payees) shouldBe true }

            model.stopChaptersLeft()
            advanceUntilIdle()

            chapters.filter { taps.standing(ChapterKey(StoredType.NOVELS, it)) != null } shouldBe listOf(chapters[0])
        }
    }

    // Three requests a chapter, the one before being warmed as its original until the reader is in it
    @Test
    fun `a tap for more chapters counts for the chapter scrolled up into`() = runTest {
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            harness.novelPreferences.readerSeamlessChapters().set(true)
            val translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
            harness.translation = translation
            val novel = harness.novel(harness.source("src"))
            translation.series = harness.novelRepo.getById(novel)!!.let {
                TranslatedSeries.novel(it.id, it.source, it.url)
            }
            val previous = harness.chapter(novel, 1.0)
            val opened = harness.chapter(novel, 2.0)
            val model = harness.open(novel, opened.id)
            advanceUntilIdle()
            model.translate(checkNotNull(model.translateAsk(false)), more = 5) {}
            advanceUntilIdle()
            val before = translation.engine.requests to model.chaptersLeft.first()

            model.rendererLanded(model.window.value.generation)
            model.reportProgress(opened.id, ChapterProgress.Percent.ofWhole(0))
            model.readerMoved()
            model.reportProgress(previous.id, ChapterProgress.Percent.ofWhole(90))
            model.reportVisibleChapter(previous.id)
            advanceUntilIdle()

            (before to (translation.engine.requests to model.chaptersLeft.first())) shouldBe ((3 to 5) to (6 to 4))
        }
    }

    // Three requests a chapter, the next one ready ahead being the other source's
    @Test
    fun `a tap for more chapters counts for those of every source of a merged novel`() = runTest {
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            val translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
            harness.translation = translation
            val novel = harness.novel(harness.source("src"))
            val sibling = harness.novel(harness.source("other"))
            harness.merge(novel, sibling)
            translation.series = harness.novelRepo.getById(sibling)!!.let {
                TranslatedSeries.novel(it.id, it.source, it.url)
            }
            val opened = harness.chapter(novel, 1.0)
            val _ = harness.chapter(sibling, 2.0)
            val model = harness.open(novel, opened.id)
            advanceUntilIdle()

            model.translate(checkNotNull(model.translateAsk(false)), more = 5) {}
            advanceUntilIdle()

            (translation.engine.requests to model.chaptersLeft.first()) shouldBe (6 to 4)
        }
    }

    // Read again as the switch comes on: nothing is paid by the switch alone, one yes pays, a chapter kept asks nothing
    @ParameterizedTest(name = "translated before {0}, asked first {1}: asks {2}, requests {3}")
    @CsvSource("false, true, true, 3", "false, false, true, 0", "true, true, false, 0")
    fun `Translate on a novel showing its original pays only with a yes, and asks nothing for one kept whole`(
        kept: Boolean,
        agreed: Boolean,
        asks: Boolean,
        requests: Int,
    ) = runTest {
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            val translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
            harness.translation = translation
            val novel = harness.novel(harness.source("src"))
            val chapter = harness.chapter(novel, 1.0)
            val model = harness.open(novel, chapter.id)
            advanceUntilIdle()
            if (kept) model.retryTranslation()
            advanceUntilIdle()
            harness.settleAppWrites { model.setTranslation(false) }
            advanceUntilIdle()
            val before = translation.engine.requests

            val ask = model.translateAsk(switchedOn = true)
            harness.settleAppWrites {
                if (agreed && ask != null) model.translate(ask, more = 0) {} else model.setTranslation(true)
                advanceUntilIdle()
            }
            advanceUntilIdle()

            (ask != null) shouldBe asks
            translation.engine.requests - before shouldBe requests
            NovelTranslation.ofFlags(harness.viewerFlagsOf(novel)) shouldBe true
        }
    }

    // Turned while the ask was open
    @Test
    fun `a yes pays for the chapter the ask was opened on, not the one on screen by then`() = runTest {
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            val translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
            harness.translation = translation
            val novel = harness.novel(harness.source("src"))
            val opened = harness.chapter(novel, 1.0)
            val next = harness.chapter(novel, 2.0)
            val model = harness.open(novel, opened.id)
            advanceUntilIdle()
            val ask = checkNotNull(model.translateAsk(switchedOn = false))
            val _ = model.nextChapter()
            advanceUntilIdle()

            model.translate(ask, more = 0) {}
            advanceUntilIdle()
            val onNext = translation.engine.requests
            val _ = model.previousChapter()
            advanceUntilIdle()

            (onNext to translation.engine.requests) shouldBe (0 to 3)
            translation.shown[next.id] shouldBe TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED)
        }
    }

    /** A folder that could not be read may hold the whole chapter, so Retry on it reads again and agrees to pay nothing. */
    @ParameterizedTest(name = "{0}, mostly shown in {1}: Retry may pay {2}")
    @CsvSource(
        nullValues = ["null"],
        value = [
            "STORAGE_FAILED, null, false",
            "STORAGE_FAILED, en, false",
            "NETWORK_ERROR, null, true",
            "NETWORK_ERROR, en, true",
        ],
    )
    fun `Retry on a folder that could not be read is no tap to pay`(
        error: ErrorCode,
        mostlyIn: String?,
        mayPay: Boolean,
    ) =
        readerTest { harness ->
            val translation = Scripted(payees = Payees("Claude")) { _, _, _ ->
                TranslationStatus.Original(TranslationStatus.Reason.ENGINE_FAILED, error, mostlyIn, partly = true)
            }
            harness.translation = translation
            val novel = harness.novel(harness.source("src"))
            val chapter = harness.chapter(novel, 1.0)
            val model = harness.open(novel, chapter.id)
            advanceUntilIdle()

            model.retryTranslation()
            advanceUntilIdle()

            translation.asked(chapter.id) shouldBe listOf(false, mayPay)
        }

    /**
     * The chapter is kept once answered until it is deleted, as the storage would, so each request counted is paid.
     * Translate again deletes nothing, and the chapter's tap answers for it.
     */
    @ParameterizedTest(name = "{0}, tapped {1}, then {2}")
    @MethodSource("deletedThen")
    fun `a paid chapter is paid for again after its translation is deleted only by a tap made since`(
        ended: String,
        tapped: String,
        then: String,
        sent: Int,
    ) = readerTest { harness ->
        var requests = 0
        var kept = false
        var answered: CompletableDeferred<Unit>? = null
        val novel = harness.novel(harness.source("src"))
        val chapter = harness.chapter(novel, 1.0)
        harness.chapter(novel, 2.0)
        val key = ChapterKey(StoredType.NOVELS, chapter.id)
        val translation = Scripted(payees = Payees("Claude")) { id, mayTranslate, _ ->
            when {
                id != chapter.id -> notAsked
                kept -> translated
                !mayTranslate -> notAsked
                else -> {
                    requests++
                    answered?.await()
                    kept = answered == null
                    translated
                }
            }
        }
        harness.translation = translation
        val model = harness.open(novel, chapter.id)
        advanceUntilIdle()
        if (tapped == "during") answered = CompletableDeferred()
        model.retryTranslation()
        advanceUntilIdle()

        when (ended) {
            "Clear" -> harness.translationTaps.allOver()
            "Delete" -> harness.translationTaps.over(listOf(key))
        }
        kept = false
        if (ended != "Clear") translation.replans.emit(Replan.Ended(setOf(key)))
        advanceUntilIdle()
        answered?.complete(Unit)
        advanceUntilIdle()
        answered = null
        if (tapped == "after") model.retryTranslation()
        advanceUntilIdle()
        when (then) {
            "a setting changes" -> translation.replans.emit(Replan.All)
            "a reader setting changes" -> model.reloadChapter(fromSource = false)
            "the reader leaves it and returns" -> {
                val _ = model.nextChapter()
                advanceUntilIdle()
                val _ = model.previousChapter()
            }
            else -> {
                model.setTranslation(false)
                advanceUntilIdle()
                model.setTranslation(null)
            }
        }
        advanceUntilIdle()

        requests shouldBe sent
        model.chapter.value?.chapterId shouldBe chapter.id
    }

    // The first request is kept, the second out as the translation is deleted, whose answer alone may be lost
    @ParameterizedTest(name = "{0}, charges {1}, out {2}, tapped again {3}: sent {4}, dropped {5}, {6}")
    @CsvSource(
        "Clear, true, 2, false, 2, 1, NOT_ASKED",
        "Clear, true, 2, true, 5, 1, translated",
        "Clear, true, 3, false, 3, 1, NOT_ASKED",
        "Delete, true, 2, false, 2, 1, NOT_ASKED",
        "Delete, true, 2, true, 5, 1, translated",
        "Clear, false, 2, false, 3, 1, NOT_ASKED",
        "Clear, false, 2, true, 5, 1, translated",
    )
    fun `a run whose translation is deleted sends nothing more, and a tap made since pays for its own run alone`(
        ended: String,
        charges: Boolean,
        out: Int,
        again: Boolean,
        sent: Int,
        dropped: Int,
        line: String,
    ) = readerTest { harness ->
        val translation = StoredNovelTranslation(this, harness.translationStorage, charges)
        harness.translation = translation
        val novel = harness.novel(harness.source("src"))
        val chapter = harness.chapter(novel, 1.0)
        translation.engine.holds = out
        val model = harness.open(novel, chapter.id)
        advanceUntilIdle()
        // A free engine is out already
        if (charges) model.retryTranslation()
        advanceUntilIdle()

        translation.delete(ended, chapter.id)
        if (again) model.retryTranslation()
        advanceUntilIdle()
        translation.engine.gate.complete(Unit)
        advanceUntilIdle()

        val shown = when (val status = model.chapter.value?.translation) {
            is TranslationStatus.Original -> status.reason.name
            else -> "translated".takeIf { status is TranslationStatus.Translated }
        }
        Triple(translation.engine.requests, translation.dropped, shown) shouldBe Triple(sent, dropped, line)
    }

    // As the manga reader does: every reader runs a queued chapter under the queue's one tap
    @Test
    fun `a queued chapter with nowhere to keep it is paid for once, however often a reader opens it`() =
        readerTest { harness ->
            val translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
            harness.translation = translation
            harness.translationStorage.full = true
            val novel = harness.novel(harness.source("src"))
            val chapter = harness.chapter(novel, 1.0)
            suspend fun tapped() {
                val series = EntryId.Novel(novel)
                harness.translationQueue.enqueue(series, listOf(chapter.id to 1L), tap = true, translation.payees)
            }
            fun opened(): Int {
                harness.open(novel, chapter.id)
                advanceUntilIdle()
                return translation.engine.requests
            }
            tapped()

            val paid = List(3) { opened() }
            tapped()
            advanceUntilIdle()

            (paid to opened()) shouldBe (listOf(1, 1, 1) to 2)
        }

    @Test
    fun `a chapter planned before Translate again sends nothing until it is planned anew`() = readerTest { harness ->
        val translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
        harness.translation = translation
        val novel = harness.novel(harness.source("src"))
        val chapter = harness.chapter(novel, 1.0)
        val model = harness.open(novel, chapter.id)
        advanceUntilIdle()
        val planning = CompletableDeferred<Unit>().also { translation.planning = it }
        model.retryTranslation()
        advanceUntilIdle()

        translation.renew(chapter.id)
        planning.complete(Unit)
        advanceUntilIdle()
        val late = translation.engine.requests
        translation.announce(chapter.id)
        advanceUntilIdle()

        Triple(late, translation.engine.requests, translation.dropped) shouldBe Triple(0, 3, 0)
    }

    /** A key typed mid-read stops the paid run; the reader plans again only for a change that reaches its novel. */
    @ParameterizedTest(name = "the change reaches the novel {0}")
    @ValueSource(booleans = [true, false])
    fun `a chapter stopped by its engine starting to charge offers Translate once the change reaches the novel`(
        reaches: Boolean,
    ) = readerTest { harness ->
        val stopped = TranslationStatus.Original(TranslationStatus.Reason.STOPPED)
        val translation = Scripted { _, mayTranslate, _ -> if (mayTranslate) stopped else notAsked }
        harness.translation = translation
        val novel = harness.novel(harness.source("src"))
        val chapter = harness.chapter(novel, 1.0)
        val model = harness.open(novel, chapter.id)
        advanceUntilIdle()

        translation.payees = Payees("Claude")
        translation.replans.emit(Replan.Series(EntryId.Novel(if (reaches) novel else novel + 1)))
        advanceUntilIdle()

        model.chapter.value?.translation shouldBe if (reaches) notAsked else stopped
    }

    /** A change reloads the open chapter only where it could change what it shows, as the manga reader compares plans. */
    @ParameterizedTest(name = "{0}: loaded again {1}")
    @CsvSource(
        "Translate again of the chapter on screen, true",
        "Translate again of another chapter, false",
        "a model landing over a translated chapter, false",
        "a model landing over a chapter shown short, true",
    )
    fun `a change reloads the open chapter only where it could change what it shows`(change: String, again: Boolean) =
        readerTest { harness ->
            var loads = 0
            val short = change.endsWith("shown short")
            val translation = Scripted { _, _, _ ->
                loads++
                if (short) notAsked else translated
            }
            harness.translation = translation
            val novel = harness.novel(harness.source("src"))
            val chapter = harness.chapter(novel, 1.0)
            val model = harness.open(novel, chapter.id)
            advanceUntilIdle()
            val before = loads

            translation.replans.emit(
                when (change) {
                    "Translate again of the chapter on screen" ->
                        Replan.Ended(setOf(ChapterKey(StoredType.NOVELS, chapter.id)))
                    "Translate again of another chapter" ->
                        Replan.Ended(setOf(ChapterKey(StoredType.NOVELS, chapter.id + 1)))
                    else -> Replan.Readiness
                },
            )
            advanceUntilIdle()

            (loads > before) shouldBe again
            model.chapter.value shouldNotBe null
        }

    /** A chapter prepared ahead is dropped and prepared again by a change that reaches it, the one on screen left alone. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["a model landing", "Translate again of it"])
    fun `a change that reaches the chapter prepared ahead prepares it again, leaving the open one`(change: String) =
        readerTest { harness ->
            val downloading = TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING)
            val novel = harness.novel(harness.source("src"))
            val first = harness.chapter(novel, 1.0)
            val second = harness.chapter(novel, 2.0)
            // A model lands for a chapter warmed while it downloaded; Translate again reaches one warmed translated
            val warmed = if (change == "a model landing") downloading else translated
            val translation = Scripted { id, _, _ -> if (id == second.id) warmed else translated }
            harness.translation = translation
            harness.open(novel, first.id)
            advanceUntilIdle()
            val before = translation.asked(first.id).size to translation.asked(second.id).size

            translation.replans.emit(
                if (change == "a model landing") {
                    Replan.Readiness
                } else {
                    Replan.Ended(setOf(ChapterKey(StoredType.NOVELS, second.id)))
                },
            )
            advanceUntilIdle()

            (translation.asked(first.id).size to translation.asked(second.id).size) shouldBe
                (before.first to before.second + 1)
            // Translate again asks anew only once the chapter is opened: prepared from what is kept until then
            translation.asked(second.id).last() shouldBe (change == "a model landing")
        }

    /** A chapter Translate again reached while prepared ahead pays when opened, not before. */
    @Test
    fun `a prepared chapter given Translate again is asked anew when opened`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val first = harness.chapter(novel, 1.0)
        val second = harness.chapter(novel, 2.0)
        val translation = Scripted { _, mayTranslate, _ -> if (mayTranslate) translated else notAsked }
        harness.translation = translation
        val model = harness.open(novel, first.id)
        advanceUntilIdle()
        translation.replans.emit(Replan.Ended(setOf(ChapterKey(StoredType.NOVELS, second.id))))
        advanceUntilIdle()

        val _ = model.nextChapter()
        advanceUntilIdle()

        (translation.asked(second.id) to model.chapter.value?.translation) shouldBe
            (listOf(true, false, true) to translated)
    }

    /** A model landing leaves a chapter that failed, shown or prepared, for Retry: asked again it could charge anew. */
    @Test
    fun `a model landing leaves chapters that failed for Retry`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val first = harness.chapter(novel, 1.0)
        val second = harness.chapter(novel, 2.0)
        val translation = Scripted { _, _, _ -> failed }
        harness.translation = translation
        harness.open(novel, first.id)
        advanceUntilIdle()
        val before = translation.calls.toList()

        translation.replans.emit(Replan.Readiness)
        advanceUntilIdle()

        translation.calls shouldBe before
    }

    /** Crossing into a chapter still waiting on its model reloads nothing: a landing model re-prepares it. */
    @Test
    fun `a chapter crossed into while its model cannot arrive is not opened again`() = readerTest { harness ->
        harness.novelPreferences.readerSeamlessChapters().set(true)
        val downloading = TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING)
        val novel = harness.novel(harness.source("src"))
        val previous = harness.chapter(novel, 1.0)
        val opened = harness.chapter(novel, 2.0)
        val translation = Scripted { id, _, _ -> if (id == previous.id) downloading else translated }
        harness.translation = translation
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)
        val warmed = translation.asked(previous.id).size
        model.reportProgress(opened.id, ChapterProgress.Percent.ofWhole(0))
        model.readerMoved()
        model.reportProgress(previous.id, ChapterProgress.Percent.ofWhole(90))
        model.reportVisibleChapter(previous.id)
        advanceUntilIdle()

        (model.chapter.value?.chapterId to translation.asked(previous.id).size) shouldBe (previous.id to warmed)
    }

    /** A chapter warmed while its language model failed to download is asked again when opened, as a Retry would. */
    @Test
    fun `a chapter warmed while its language model failed is asked again when opened`() = readerTest { harness ->
        val modelFailed = TranslationStatus.Original(TranslationStatus.Reason.LANGUAGE_MODEL_FAILED)
        val novel = harness.novel(harness.source("src"))
        val first = harness.chapter(novel, 1.0)
        val second = harness.chapter(novel, 2.0)
        val translation = Scripted { id, _, asked -> if (id == second.id && asked == 1) modelFailed else translated }
        harness.translation = translation
        val model = harness.open(novel, first.id)
        advanceUntilIdle()

        val _ = model.nextChapter()
        advanceUntilIdle()

        model.chapter.value?.translation shouldBe translated
    }

    /** A change reaching the chapter still being opened opens it again, rather than being lost until it shows. */
    @Test
    fun `Translate again of the chapter being opened opens it again`() = readerTest { harness ->
        val held = CompletableDeferred<Unit>()
        val translation = Scripted { _, _, asked -> if (asked == 1) held.await().let { translated } else translated }
        harness.translation = translation
        val novel = harness.novel(harness.source("src"))
        val chapter = harness.chapter(novel, 1.0)
        harness.open(novel, chapter.id)
        advanceUntilIdle()

        translation.replans.emit(Replan.Ended(setOf(ChapterKey(StoredType.NOVELS, chapter.id))))
        held.complete(Unit)
        advanceUntilIdle()

        translation.asked(chapter.id).size shouldBe 2
    }

    enum class QueueEvent { FINISHED_IT, QUEUED_IT_ON_A_TAP, FINISHED_ANOTHER }

    /** The queue's answers are kept where a reader that may not pay can serve them, as the cache keeps them. */
    @ParameterizedTest(name = "the queue {0}")
    @EnumSource(QueueEvent::class)
    fun `a chapter shown not asked for is shown translated once the queue finishes it or a tap queues it`(
        event: QueueEvent,
    ) = readerTest { harness ->
        var kept = false
        val translation = Scripted(payees = Payees("Claude")) { _, mayTranslate, _ ->
            if (mayTranslate ||
                kept
            ) {
                translated
            } else {
                notAsked
            }
        }
        harness.translation = translation
        val novel = harness.novel(harness.source("src"))
        val chapter = harness.chapter(novel, 1.0)
        val model = harness.open(novel, chapter.id)
        advanceUntilIdle()

        when (event) {
            QueueEvent.FINISHED_IT -> {
                kept = true
                translation.replans.emit(Replan.Finished(ChapterKey(StoredType.NOVELS, chapter.id)))
            }
            QueueEvent.QUEUED_IT_ON_A_TAP ->
                harness.translationQueue.enqueue(
                    EntryId.Novel(novel),
                    listOf(chapter.id to 0L),
                    tap = true,
                    agreed = Payees("Claude"),
                )
            QueueEvent.FINISHED_ANOTHER -> {
                kept = true
                translation.replans.emit(Replan.Finished(ChapterKey(StoredType.NOVELS, chapter.id + 1)))
            }
        }
        advanceUntilIdle()

        model.chapter.value?.translation shouldBe if (event == QueueEvent.FINISHED_ANOTHER) notAsked else translated
    }

    /** A seamless crossing moves the reader into a chapter without opening it, so Retry must not reopen the first. */
    @Test
    fun `Retry after a seamless crossing translates the chapter crossed into`() = readerTest { harness ->
        harness.novelPreferences.readerSeamlessChapters().set(true)
        // The chapter after joins the window at once, so there is one to cross into.
        harness.novelPreferences.readerAutoLoadNextAt().set(0)
        val source = harness.source("src")
        val novel = harness.novel(source)
        val first = harness.chapter(novel, 1.0)
        val second = harness.chapter(novel, 2.0)
        val translation = Scripted { id, _, asked -> if (id == second.id && asked == 1) failed else translated }
        harness.translation = translation
        val model = harness.open(novel, first.id)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)
        model.reportVisibleChapter(second.id)
        advanceUntilIdle()

        model.retryTranslation()
        advanceUntilIdle()

        (model.chapter.value?.chapterId to translation.asked(second.id).size) shouldBe (second.id to 2)
    }

    /** The chapter before is warmed without paying, so scrolling up into it reaches its original. */
    @ParameterizedTest(name = "paid {0}")
    @ValueSource(booleans = [false, true])
    fun `a chapter crossed into as its original is translated where it is, unless an engine charges`(paid: Boolean) =
        readerTest { harness ->
            harness.novelPreferences.readerSeamlessChapters().set(true)
            val translation = Scripted(payees = Payees("Claude").takeIf { paid }) { _, mayTranslate, _ ->
                if (mayTranslate) translated else notAsked
            }
            harness.translation = translation
            val source = harness.source("src")
            val novel = harness.novel(source)
            val previous = harness.chapter(novel, 1.0)
            val opened = harness.chapter(novel, 2.0)
            val model = harness.open(novel, opened.id)
            advanceUntilIdle()
            model.rendererLanded(model.window.value.generation)
            // Scrolled up out of the opened chapter, which settles where it opened
            model.reportProgress(opened.id, ChapterProgress.Percent.ofWhole(0))
            model.readerMoved()
            model.reportProgress(previous.id, ChapterProgress.Percent.ofWhole(90))
            model.reportVisibleChapter(previous.id)
            advanceUntilIdle()

            model.chapter.value?.chapterId shouldBe previous.id
            model.chapter.value?.translation shouldBe if (paid) notAsked else translated
        }

    @Test
    fun `scrolling on before a chapter's translation lands keeps the reader where they scrolled to`() =
        readerTest { harness ->
            harness.novelPreferences.readerSeamlessChapters().set(true)
            val source = harness.source("src")
            val novel = harness.novel(source)
            val previous = harness.chapter(novel, 1.0)
            val opened = harness.chapter(novel, 2.0)
            // The chapter before is warmed without paying, and its translation holds until the test lets it land
            val reopening = CompletableDeferred<Unit>()
            harness.translation = Scripted { id, mayTranslate, _ ->
                when {
                    !mayTranslate -> notAsked
                    id == previous.id -> translated.also { reopening.await() }
                    else -> translated
                }
            }
            val model = harness.open(novel, opened.id)
            advanceUntilIdle()
            model.rendererLanded(model.window.value.generation)
            model.reportProgress(opened.id, ChapterProgress.Percent.ofWhole(0))
            model.readerMoved()
            model.reportProgress(previous.id, ChapterProgress.Percent.ofWhole(90))
            model.reportVisibleChapter(previous.id)
            advanceUntilIdle()

            model.reportVisibleChapter(opened.id)
            advanceUntilIdle()
            reopening.complete(Unit)
            advanceUntilIdle()

            model.chapter.value?.chapterId shouldBe opened.id
        }

    @Test
    fun `a neighbour shown as its original is warmed once, not again and again`() = readerTest { harness ->
        val translation = Scripted { _, _, _ -> failed }
        harness.translation = translation
        val source = harness.source("src")
        val novel = harness.novel(source)
        val opened = harness.chapter(novel, 1.0)
        val next = harness.chapter(novel, 2.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()

        model.chapterNeighbours.first { it.next == next.id }
        advanceUntilIdle()

        translation.asked(next.id) shouldBe listOf(true)
    }

    @Test
    fun `the previous chapter is warmed without paying, and its button translates it`() = readerTest { harness ->
        harness.novelPreferences.readerSeamlessChapters().set(true)
        val translation = Scripted { _, mayTranslate, _ -> if (mayTranslate) translated else notAsked }
        harness.translation = translation
        val source = harness.source("src")
        val novel = harness.novel(source)
        val previous = harness.chapter(novel, 1.0)
        val opened = harness.chapter(novel, 2.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()
        val warmed = translation.asked(previous.id)

        val _ = model.previousChapter()
        advanceUntilIdle()

        (warmed to translation.asked(previous.id)) shouldBe (listOf(false) to listOf(false, true))
    }

    @Test
    fun `the next chapter is warmed paying, so the next button costs no second call`() = readerTest { harness ->
        val translation = Scripted { _, mayTranslate, _ -> if (mayTranslate) translated else notAsked }
        harness.translation = translation
        val source = harness.source("src")
        val novel = harness.novel(source)
        val opened = harness.chapter(novel, 1.0)
        val next = harness.chapter(novel, 2.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()

        val _ = model.nextChapter()
        advanceUntilIdle()

        translation.asked(next.id) shouldBe listOf(true)
    }

    @Test
    fun `a chapter warmed without paying is paid for once it becomes the next one`() = readerTest { harness ->
        harness.novelPreferences.readerSeamlessChapters().set(true)
        val translation = Scripted { _, mayTranslate, _ -> if (mayTranslate) translated else notAsked }
        harness.translation = translation
        val source = harness.source("src")
        val novel = harness.novel(source)
        val first = harness.chapter(novel, 1.0)
        val second = harness.chapter(novel, 2.0)
        val third = harness.chapter(novel, 3.0)
        val model = harness.open(novel, third.id)
        advanceUntilIdle()

        model.open(first.id)
        advanceUntilIdle()

        translation.asked(second.id) shouldBe listOf(false, true)
    }

    @ParameterizedTest(name = "bilingual {0}")
    @ValueSource(booleans = [true, false])
    fun `the bilingual view shows each original above its translation, and only then`(bilingual: Boolean) =
        readerTest { harness ->
            harness.translation = Scripted(bilingual = bilingual) { _, _, _ -> translated }
            val novel = harness.novel(harness.source("src"))
            val chapter = harness.chapter(novel, 1.0)
            val model = harness.open(novel, chapter.id)
            advanceUntilIdle()

            model.chapter.value?.html?.contains("""<span class="rk-original">KO</span>""") shouldBe bilingual
        }

    @Test
    fun `a chapter shown as raw HTML is never translated`() = readerTest { harness ->
        harness.novelPreferences.readerShowRawHtml().set(true)
        val translation = Scripted { _, _, _ -> translated }
        harness.translation = translation
        val source = harness.source("src")
        val novel = harness.novel(source)
        val chapter = harness.chapter(novel, 1.0)
        harness.open(novel, chapter.id)
        advanceUntilIdle()

        translation.asked(chapter.id) shouldBe emptyList()
    }

    @Test
    fun `an engine on the device warms the previous chapter paying too`() = readerTest { harness ->
        harness.novelPreferences.readerSeamlessChapters().set(true)
        val translation = Scripted(readAheadIsFree = true) { _, _, _ -> translated }
        harness.translation = translation
        val source = harness.source("src")
        val novel = harness.novel(source)
        val previous = harness.chapter(novel, 1.0)
        val opened = harness.chapter(novel, 2.0)
        harness.open(novel, opened.id)
        advanceUntilIdle()

        translation.asked(previous.id) shouldBe listOf(true)
    }

    @Test
    fun `Show original redraws the chapter untranslated and keeps the choice on every source of a merged novel`() =
        readerTest { harness ->
            val owner = harness.novel(harness.source("alpha"))
            // Answers from the stored choice, so a redraw before the write lands draws the translation again
            harness.translation = Scripted { _, _, _ ->
                val shown = NovelTranslation.ofFlags(harness.viewerFlagsOf(owner)) != false
                if (shown) translated else TranslationStatus.Off
            }
            val sibling = harness.novel(harness.source("beta"))
            harness.merge(owner, sibling)
            val chapter = harness.chapter(owner, 1.0)
            val model = harness.open(owner, chapter.id)
            advanceUntilIdle()

            harness.settleAppWrites { model.setTranslation(false) }
            advanceUntilIdle()

            model.chapter.value?.html?.contains("EN") shouldBe false
            listOf(owner, sibling).map { NovelTranslation.ofFlags(harness.viewerFlagsOf(it)) } shouldBe
                listOf(false, false)
        }

    @Test
    fun `a redraw asked while another open loads runs once that open is withdrawn`() = readerTest { harness ->
        val source = harness.source("src")
        val novel = harness.novel(source)
        val first = harness.chapter(novel, 1.0)
        val second = harness.chapter(novel, 2.0)
        source.holding[second.url] = CompletableDeferred()
        val model = harness.open(novel, first.id)
        advanceUntilIdle()
        val drawn = model.window.value.generation
        val _ = model.nextChapter()
        advanceUntilIdle()

        model.reloadChapter(fromSource = false, keepCached = true)
        advanceUntilIdle()
        model.withdrawLoad(second.id)
        advanceUntilIdle()

        ((model.window.value.generation != drawn) to model.chapter.value?.chapterId) shouldBe (true to first.id)
    }

    @ParameterizedTest(name = "a redraw asked after it: {0}")
    @ValueSource(booleans = [false, true])
    fun `Retry tapped while another open loads lands once that open is withdrawn`(redrawAfter: Boolean) =
        readerTest { harness ->
            val translation = Scripted { _, _, asked -> if (asked == 1) failed else translated }
            harness.translation = translation
            val source = harness.source("src")
            val novel = harness.novel(source)
            val first = harness.chapter(novel, 1.0)
            val second = harness.chapter(novel, 2.0)
            source.holding[second.url] = CompletableDeferred()
            val model = harness.open(novel, first.id)
            advanceUntilIdle()
            val _ = model.nextChapter()
            advanceUntilIdle()

            model.retryTranslation()
            advanceUntilIdle()
            if (redrawAfter) model.reloadChapter(fromSource = false, keepCached = true)
            advanceUntilIdle()
            model.withdrawLoad(second.id)
            advanceUntilIdle()

            (translation.asked(first.id).size to model.chapter.value?.html?.contains("EN")) shouldBe (2 to true)
        }

    private companion object {
        @JvmStatic
        fun deletedThen(): List<Arguments> {
            val changes = listOf(
                "a setting changes",
                "a reader setting changes",
                "the reader leaves it and returns",
                "its series is switched off and on",
            )
            val deletes = listOf("Clear", "Delete").flatMap { ended ->
                changes.flatMap { then ->
                    listOf("before" to 1, "during" to 1, "after" to 2).map { (tapped, sent) ->
                        Arguments.of(ended, tapped, then, sent)
                    }
                }
            }
            return deletes + changes.map { Arguments.of("Translate again", "before", it, 2) }
        }
    }
}
