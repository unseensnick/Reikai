@file:OptIn(EngineTransport::class)

package reikai.presentation.reader

import androidx.lifecycle.SavedStateHandle
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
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
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.tts.TtsPauseReason
import reikai.domain.novel.tts.TtsPlayback
import reikai.domain.reader.ChapterProgress
import reikai.domain.reader.PROGRESS_SAVE_DELAY
import reikai.novel.content.NovelChapterContent
import reikai.translate.Billing
import reikai.translate.Consent
import reikai.translate.NovelChapterTranslation
import reikai.translate.Payees
import reikai.translate.Replan
import reikai.translate.TranslationProgress
import reikai.translate.TranslationStatus
import reikai.translate.engine.EngineTransport
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Read aloud going on with no reader open, over a real reader model and the app's one session. */
class ReadAloudSessionTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    private var now = Instant.fromEpochMilliseconds(1_000_000_000_000L)

    private fun letPass(harness: NovelReaderViewModelHarness, time: Duration) {
        now += time
        harness.readingTime += time
    }

    private fun sessionTest(block: suspend TestScope.(NovelReaderViewModelHarness) -> Unit) = runTest {
        mockkObject(Clock.System)
        try {
            every { Clock.System.now() } answers { now }
            NovelReaderViewModelHarness.create(testScheduler).use {
                it.novelPreferences.readerTtsAutoPageAdvance().set(true)
                block(it)
            }
        } finally {
            unmockkObject(Clock.System)
        }
    }

    /** The second novel of the last merged series [reading] built, and its copy of chapter 1. */
    private var member: Long = -1L
    private var partnerCopy: Long = -1L

    private class Reading(
        val model: NovelReaderViewModel,
        val surface: HarnessSurface,
        val chapters: List<SeededChapter>,
        val source: FakeNovelSource,
        val novel: Long,
    )

    /** A reader of a three-chapter novel, reading chapter 1's two paragraphs aloud from the first. */
    private suspend fun TestScope.reading(
        harness: NovelReaderViewModelHarness,
        privateSource: Boolean = false,
        /** Chapter 2's text as the source answers it, set before the reader warms it. */
        secondChapter: String? = null,
        /** Chapter 2's source never answers, the reader's own warm of it included. */
        secondHangs: Boolean = false,
        savedState: SavedStateHandle = SavedStateHandle(),
        /** Chapter 1 as the page shows it, and the paragraph read aloud starts on. */
        paragraphs: List<String> = listOf("One", "Two"),
        startAt: Int = 0,
        /** Read as one series with a second novel of its own source. */
        merged: Boolean = false,
        /** The scope the reader that starts read aloud was opened in. */
        sourceScoped: Boolean = false,
    ): Reading {
        val source = harness.source("src")
        if (privateSource) harness.incognito(source)
        val novel = harness.novel(source)
        // Titled when merged, which is what the stitch pairs two sources' copies of a chapter on.
        val chapters = (1..3).map {
            harness.chapter(novel, it.toDouble(), name = if (merged) "Chapter $it - Part $it" else "Chapter $it.0")
        }
        secondChapter?.let { source.texts[chapters[1].url] = it }
        if (secondHangs) source.holding[chapters[1].url] = CompletableDeferred()
        if (merged) {
            val other = harness.novel(harness.source("other"), title = "Other")
            partnerCopy = harness.chapter(other, 1.0, name = "Chapter 1 - Part 1").id
            harness.merge(novel, other)
            member = other
        }
        val model = harness.open(novel, chapters[0].id, sourceScoped = sourceScoped, savedState = savedState)
        advanceUntilIdle()
        val surface = HarnessSurface(
            chapters = mutableMapOf(chapters[0].id to paragraphs),
            firstVisible = ReadAloudPosition(chapters[0].id, startAt),
        )
        model.readAloud.attach(surface)
        model.readAloud.play()
        advanceUntilIdle()
        harness.engines.last().init()
        advanceUntilIdle()
        return Reading(model, surface, chapters, source, novel)
    }

    /** The reader closed: its page let go of first, as the Activity stopping does, then its model. */
    private fun TestScope.closeReader(harness: NovelReaderViewModelHarness, reading: Reading) {
        reading.model.readAloud.detach(reading.surface)
        harness.leave()
        runCurrent()
    }

    private fun TestScope.finishParagraph(harness: NovelReaderViewModelHarness, said: Boolean = true) {
        harness.engines.last().finishLast(said)
        advanceUntilIdle()
    }

    private val NovelReaderViewModelHarness.spoken get() = engines.last().spoken

    @Test
    fun `read aloud goes on into the next chapter with no reader open`() = sessionTest { harness ->
        val reading = reading(harness)
        closeReader(harness, reading)

        repeat(2) { finishParagraph(harness) }

        harness.spoken.last() shouldBe "From the source: ${reading.chapters[1].url}"
    }

    @Test
    fun `a chapter spoken to its end with no reader open is marked read`() = sessionTest { harness ->
        val reading = reading(harness)
        closeReader(harness, reading)

        repeat(2) { finishParagraph(harness) }

        harness.isRead(reading.chapters[0]) shouldBe true
    }

    /**
     * History is what a process kill reopens on, so the chapter speech reached is stamped as it arrives, after
     * the chapter left, which is written with its time heard as it ends, on the same clock reading here.
     */
    @Test
    fun `History shows the chapter reached with no reader open`() = sessionTest { harness ->
        val reading = reading(harness)
        closeReader(harness, reading)
        letPass(harness, 30.seconds)

        repeat(2) { finishParagraph(harness) }

        harness.lastInHistory() shouldBe reading.chapters[1].id
    }

    @Test
    fun `a chapter read aloud in incognito is not stamped in History`() = sessionTest { harness ->
        val reading = reading(harness, privateSource = true)
        closeReader(harness, reading)

        repeat(2) { finishParagraph(harness) }

        harness.historyOf(reading.novel) shouldBe emptyList()
    }

    @Test
    fun `closing the reader while the next chapter loads keeps read aloud going`() = sessionTest { harness ->
        val reading = reading(harness)
        val gate = CompletableDeferred<Unit>()
        reading.source.holding[reading.chapters[1].url] = gate
        reading.model.readAloud.detach(reading.surface)
        finishParagraph(harness)
        harness.engines.last().finishLast()
        runCurrent()

        harness.leave()
        gate.complete(Unit)
        runCurrent()
        advanceTimeBy(1.seconds)
        runCurrent()

        harness.spoken.last() shouldBe "From the source: ${reading.chapters[1].url}"
    }

    @Test
    fun `the open reader follows read aloud into the chapter it reaches`() = sessionTest { harness ->
        val reading = reading(harness)
        reading.model.readAloud.detach(reading.surface)

        repeat(2) { finishParagraph(harness) }

        reading.model.chapter.value?.chapterId shouldBe reading.chapters[1].id
    }

    @Test
    fun `a reader reopened to follow read aloud opens on the chapter it is speaking`() = sessionTest { harness ->
        val reading = reading(harness)
        closeReader(harness, reading)
        repeat(2) { finishParagraph(harness) }

        val rejoined = harness.open(reading.novel, reading.chapters[0].id, followSession = true)
        advanceUntilIdle()

        rejoined.chapter.value?.chapterId shouldBe reading.chapters[1].id
    }

    /** Read aloud is ahead of every write, and the spoken place is where the reader lands. */
    @Test
    fun `a reader reopened to follow read aloud lands on the spoken place`() = sessionTest { harness ->
        val reading = reading(harness, secondChapter = "<p>Alpha beta</p><p>Gamma delta</p>")
        closeReader(harness, reading)
        repeat(2) { finishParagraph(harness) }
        finishParagraph(harness)

        val rejoined = harness.open(reading.novel, reading.chapters[0].id, followSession = true)
        advanceUntilIdle()

        rejoined.chapter.value?.progress shouldBe ChapterProgress.Percent.ofWhole(50)
    }

    /** One series, one place: the reader asked for another chapter of the series being read aloud. */
    @Test
    fun `opening another chapter of the series read aloud is reading stops it`() = sessionTest { harness ->
        val reading = reading(harness)
        closeReader(harness, reading)

        harness.open(reading.novel, reading.chapters[2].id)
        advanceUntilIdle()

        harness.readAloudSession.state.value.speech.playback shouldBe TtsPlayback.Stopped
    }

    @Test
    fun `opening the chapter read aloud is reading leaves it playing`() = sessionTest { harness ->
        val reading = reading(harness)
        closeReader(harness, reading)

        harness.open(reading.novel, reading.chapters[0].id)
        advanceUntilIdle()

        harness.readAloudSession.state.value.speech.playback shouldBe TtsPlayback.Playing
    }

    @Test
    fun `a reader of another novel sees nothing read aloud`() = sessionTest { harness ->
        val _ = reading(harness)
        val other = harness.novel(harness.source("other"), title = "Other")
        val otherModel = harness.open(other, harness.chapter(other, 1.0).id)
        advanceUntilIdle()

        otherModel.readAloud.owns() shouldBe false
    }

    /** Each reader holds the link, so a verb from one that does not own the session must leave it alone. */
    enum class OwnerVerb(val run: (ReadAloudLink) -> Unit) {
        PAUSE({ it.pause() }),
        STOP({ it.stop() }),
        OPEN_CHAPTER({ it.onUserNavigated() }),
    }

    @ParameterizedTest
    @EnumSource(OwnerVerb::class)
    fun `a reader of another novel cannot pause or stop read aloud`(verb: OwnerVerb) = sessionTest { harness ->
        val _ = reading(harness)
        val other = harness.novel(harness.source("other"), title = "Other")
        val otherModel = harness.open(other, harness.chapter(other, 1.0).id)
        advanceUntilIdle()

        verb.run(otherModel.readAloud)
        advanceUntilIdle()

        harness.readAloudSession.state.value.speech.playback shouldBe TtsPlayback.Playing
    }

    @Test
    fun `the reader opening a chapter itself stops read aloud`() = sessionTest { harness ->
        val reading = reading(harness)

        reading.model.open(reading.chapters[2].id)
        advanceUntilIdle()

        harness.readAloudSession.state.value.speech.playback shouldBe TtsPlayback.Stopped
    }

    @Test
    fun `starting read aloud on another novel replaces the one being read`() = sessionTest { harness ->
        val first = reading(harness)
        val other = harness.novel(harness.source("other"), title = "Other")
        val otherChapter = harness.chapter(other, 1.0)
        val otherModel = harness.open(other, otherChapter.id)
        advanceUntilIdle()
        otherModel.readAloud.attach(
            HarnessSurface(mutableMapOf(otherChapter.id to listOf("Elsewhere")), ReadAloudPosition(otherChapter.id, 0)),
        )

        otherModel.readAloud.play()
        advanceUntilIdle()

        (harness.readAloudSession.state.value.series?.novelId to harness.engines.first().shutDown) shouldBe
            (other to true)
    }

    /** Speech is reading too, but its time is counted once, by read aloud, and never again by the reader. */
    @Test
    fun `time listened with the reader open is counted once`() = sessionTest { harness ->
        val reading = reading(harness)
        letPass(harness, 10.minutes)

        reading.model.readAloud.pause()
        advanceUntilIdle()
        reading.model.saveHistory()
        advanceUntilIdle()

        harness.readTimeOf(reading.novel, reading.chapters[0]) shouldBe 10.minutes.inWholeMilliseconds
    }

    @Test
    fun `time listened with no reader open is written when read aloud pauses`() = sessionTest { harness ->
        val reading = reading(harness)
        closeReader(harness, reading)
        letPass(harness, 5.minutes)

        harness.notification.onPause(TtsPauseReason.User)
        advanceUntilIdle()

        harness.readTimeOf(reading.novel, reading.chapters[0]) shouldBe 5.minutes.inWholeMilliseconds
    }

    @Test
    fun `the stamp of a chapter reached before a clear cannot put it back into History`() = sessionTest { harness ->
        val reading = reading(harness)
        closeReader(harness, reading)
        val lookup = CompletableDeferred<Unit>()
        val next = reading.chapters[1].id
        harness.beforeSpeechLookup = {
            lookup.takeIf { harness.readAloudSession.moves.value?.chapterId == next }?.await()
        }

        repeat(2) { finishParagraph(harness) }
        harness.readAloudSession.moves.value?.chapterId shouldBe next
        harness.clearHistory() shouldBe true
        val _ = lookup.complete(Unit)
        runCurrent()

        harness.historyOf(reading.novel) shouldBe emptyList()
    }

    @Test
    fun `a delayed pause cannot restore history or listening after a clear`() = sessionTest { harness ->
        val reading = reading(harness)
        closeReader(harness, reading)
        val lookup = CompletableDeferred<Unit>()
        harness.beforeSpeechLookup = { lookup.await() }
        letPass(harness, 5.seconds)
        advanceTimeBy(5.seconds)

        harness.notification.onPause(TtsPauseReason.User)
        runCurrent()
        harness.clearHistory() shouldBe true
        val _ = lookup.complete(Unit)
        runCurrent()

        harness.historyOf(reading.novel) shouldBe emptyList()
        harness.listened[reading.chapters[0].id] shouldBe null
    }

    @Test
    fun `speech continuing through a clear credits only the new part of the paragraph`() = sessionTest { harness ->
        val reading = reading(harness)
        closeReader(harness, reading)
        letPass(harness, 5.seconds)
        advanceTimeBy(5.seconds)

        harness.clearHistory() shouldBe true
        letPass(harness, 2.seconds)
        advanceTimeBy(2.seconds)
        harness.notification.onPause(TtsPauseReason.User)
        runCurrent()

        harness.readTimeOf(reading.novel, reading.chapters[0]) shouldBe 2_000L
        harness.listened[reading.chapters[0].id] shouldBe 2_000L
    }

    @Test
    fun `read aloud credits the chapter the time between two paragraphs`() = sessionTest { harness ->
        val reading = reading(harness)
        advanceTimeBy(5.seconds)

        finishParagraph(harness)

        // From the paragraph's start, which the setup's wait for the place speech saved is part of.
        harness.listened[reading.chapters[0].id] shouldBe (5.seconds + PROGRESS_SAVE_DELAY).inWholeMilliseconds
    }

    @Test
    fun `stopping read aloud credits the paragraph being spoken`() = sessionTest { harness ->
        val reading = reading(harness)
        advanceTimeBy(5.seconds)

        reading.model.readAloud.stop()
        advanceUntilIdle()

        // From the paragraph's start, which the setup's wait for the place speech saved is part of.
        harness.listened[reading.chapters[0].id] shouldBe (5.seconds + PROGRESS_SAVE_DELAY).inWholeMilliseconds
    }

    @Test
    fun `a chapter read aloud in incognito is credited no listening`() = sessionTest { harness ->
        harness.incognito.set(true)
        val reading = reading(harness)
        advanceTimeBy(5.seconds)

        finishParagraph(harness)

        harness.listened[reading.chapters[0].id] shouldBe null
    }

    @Test
    fun `a chapter read aloud with no reader open has its length kept`() = sessionTest { harness ->
        val reading = reading(harness)
        closeReader(harness, reading)

        repeat(2) { finishParagraph(harness) }

        harness.lengths.containsKey(reading.chapters[1].id) shouldBe true
    }

    @Test
    fun `the notification names the novel and the chapter being read`() = sessionTest { harness ->
        val reading = reading(harness)

        harness.notification.last?.let { it.novelId to it.chapterId } shouldBe (reading.novel to reading.chapters[0].id)
    }

    /** Read aloud moves on behind the host's snapshot, and History is what holds where it got to. */
    @Test
    fun `a novel reopens after a process kill on the chapter read aloud reached`() = sessionTest { harness ->
        val savedState = SavedStateHandle()
        val reading = reading(harness, savedState = savedState)
        val snapshot = SavedStateHandle(savedState.keys().associateWith { savedState.get<Any>(it) })
        reading.model.saveHistory()
        closeReader(harness, reading)
        letPass(harness, 1.minutes)
        repeat(2) { finishParagraph(harness) }

        val restored = harness.open(reading.novel, reading.chapters[0].id, savedState = snapshot)
        advanceUntilIdle()

        restored.chapter.value?.chapterId shouldBe reading.chapters[1].id
    }

    /** The Activity rebuilt while the process lived: read aloud is still on, past the snapshot's chapter. */
    @Test
    fun `a reader rebuilt behind read aloud leaves it playing`() = sessionTest { harness ->
        val savedState = SavedStateHandle()
        val reading = reading(harness, savedState = savedState)
        val snapshot = SavedStateHandle(savedState.keys().associateWith { savedState.get<Any>(it) })
        closeReader(harness, reading)
        repeat(2) { finishParagraph(harness) }

        harness.open(reading.novel, reading.chapters[0].id, savedState = snapshot)
        advanceUntilIdle()

        harness.readAloudSession.state.value.speech.playback shouldBe TtsPlayback.Playing
    }

    /** In incognito nothing is written, so the place speech holds is the only one there is. */
    @Test
    fun `a reader reopened in incognito to follow read aloud lands on the spoken place`() = sessionTest { harness ->
        val reading = reading(harness, privateSource = true, secondChapter = "<p>Alpha beta</p><p>Gamma delta</p>")
        closeReader(harness, reading)
        repeat(3) { finishParagraph(harness) }

        val rejoined = harness.open(reading.novel, reading.chapters[0].id, followSession = true)
        advanceUntilIdle()

        rejoined.chapter.value?.progress shouldBe ChapterProgress.Percent.ofWhole(50)
    }

    /** Half an hour paused with nobody back on it, except a pause a call made, which resumes by itself. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("pausesLeftAlone")
    fun `a session left paused with no reader on screen stops after half an hour`(
        reason: TtsPauseReason,
        after: TtsPlayback,
    ) = sessionTest { harness ->
        val reading = reading(harness)
        closeReader(harness, reading)
        harness.notification.onPause(reason)
        runCurrent()

        advanceTimeBy(31.minutes)
        runCurrent()

        harness.readAloudSession.state.value.speech.playback shouldBe after
    }

    @Test
    fun `a paused session with its reader on screen does not stop`() = sessionTest { harness ->
        val reading = reading(harness)
        reading.model.readAloud.pause()
        runCurrent()

        advanceTimeBy(31.minutes)
        runCurrent()

        harness.readAloudSession.state.value.speech.playback shouldBe TtsPlayback.Paused
    }

    @Test
    fun `the next chapter's text is fetched while the last paragraphs of this one are spoken`() =
        sessionTest { harness ->
            val reading = reading(harness)
            closeReader(harness, reading)

            repeat(2) { finishParagraph(harness) }

            reading.source.chaptersAsked.contains(reading.chapters[2].url) shouldBe true
        }

    @Test
    fun `a paused session stops half an hour after its reader leaves the screen`() = sessionTest { harness ->
        val reading = reading(harness)
        reading.model.readAloud.pause()
        runCurrent()
        advanceTimeBy(20.minutes)

        reading.model.saveHistory()
        advanceTimeBy(31.minutes)
        runCurrent()

        harness.readAloudSession.state.value.speech.playback shouldBe TtsPlayback.Stopped
    }

    /** Speech can finish a chapter on its first paragraph, before it has stepped anywhere. */
    @Test
    fun `a merged chapter finished on the first paragraph read aloud trims the downloads behind it`() =
        sessionTest { harness ->
            harness.novelPreferences.removeAfterReadSlots().set(0)
            val reading = reading(harness, paragraphs = List(100) { "Paragraph $it" }, startAt = 99, merged = true)
            harness.download(reading.chapters[0], "<p>Kept</p>")
            closeReader(harness, reading)

            harness.readAloudSession.stop()
            advanceUntilIdle()

            harness.deletedAfterRead.contains(reading.chapters[0].id) shouldBe true
        }

    @Test
    fun `stopping read aloud with no reader open deletes what its finishes queued`() = sessionTest { harness ->
        harness.novelPreferences.removeAfterReadSlots().set(0)
        val reading = reading(harness)
        harness.download(reading.chapters[0], "<p>Kept</p>")
        closeReader(harness, reading)
        repeat(2) { finishParagraph(harness) }

        harness.readAloudSession.stop()
        advanceUntilIdle()

        harness.deletedAfterRead.contains(reading.chapters[0].id) shouldBe true
    }

    /** The reader still open drains them itself when it closes, as it always has. */
    @Test
    fun `stopping read aloud with its reader open leaves the queued deletes to the reader`() =
        sessionTest { harness ->
            harness.novelPreferences.removeAfterReadSlots().set(0)
            val reading = reading(harness)
            harness.download(reading.chapters[0], "<p>Kept</p>")
            reading.model.readAloud.detach(reading.surface)
            repeat(2) { finishParagraph(harness) }

            harness.readAloudSession.stop()
            advanceUntilIdle()

            harness.deletedAfterRead.contains(reading.chapters[0].id) shouldBe false
        }

    @Test
    fun `a pause a call made, then lost for good, stops after half an hour`() = sessionTest { harness ->
        val reading = reading(harness)
        closeReader(harness, reading)
        harness.notification.onPause(TtsPauseReason.TransientFocusLoss)
        runCurrent()

        harness.notification.onPause(TtsPauseReason.FocusLoss)
        advanceTimeBy(31.minutes)
        runCurrent()

        harness.readAloudSession.state.value.speech.playback shouldBe TtsPlayback.Stopped
    }

    @Test
    fun `the notification names the chapter read aloud starts in`() = sessionTest { harness ->
        val reading = reading(harness)

        harness.notification.last?.title shouldBe "Chapter 1.0"
    }

    /** As Mihon's reader finishes on incognito off, which a relaunch turns off behind the user. */
    @Test
    fun `incognito turned off ends a session begun in it with nothing written`() = sessionTest { harness ->
        harness.incognito.set(true)
        val reading = reading(harness)
        closeReader(harness, reading)
        advanceTimeBy(1.seconds)

        harness.incognito.set(false)
        advanceUntilIdle()

        harness.readAloudSession.state.value.speech.playback shouldBe TtsPlayback.Stopped
        harness.historyOf(reading.novel) shouldBe emptyList()
        harness.progressOf(reading.chapters[0]) shouldBe 0L
    }

    /** Decided as the session starts, as Mihon's reader decides as it opens. */
    @Test
    fun `incognito turned on mid-session leaves a session begun outside it recording`() =
        sessionTest { harness ->
            val reading = reading(harness)
            closeReader(harness, reading)
            advanceTimeBy(1.seconds)
            finishParagraph(harness)

            harness.incognito.set(true)
            finishParagraph(harness)

            harness.historyOf(reading.novel).contains(reading.chapters[1].id) shouldBe true
        }

    /** An Updates row or a new-chapter notification opens the novel's own source, which is no follow. */
    @Test
    fun `opening another chapter of the novel read aloud is reading from its source stops it`() =
        sessionTest { harness ->
            val reading = reading(harness)
            closeReader(harness, reading)

            harness.open(reading.novel, reading.chapters[2].id, sourceScoped = true)
            advanceUntilIdle()

            harness.readAloudSession.state.value.speech.playback shouldBe TtsPlayback.Stopped
        }

    @Test
    fun `opening another chapter of a merged series from one source stops it`() = sessionTest { harness ->
        val reading = reading(harness, merged = true)
        closeReader(harness, reading)

        harness.open(reading.novel, reading.chapters[2].id, sourceScoped = true)
        advanceUntilIdle()

        harness.readAloudSession.state.value.speech.playback shouldBe TtsPlayback.Stopped
    }

    /** A novel in no merge group reads the same chapters in either scope, so it is the same series. */
    @Test
    fun `a novel in no group opened from its source on the spoken chapter is read aloud's reader`() =
        sessionTest { harness ->
            val reading = reading(harness)
            closeReader(harness, reading)

            val joined = harness.open(reading.novel, reading.chapters[0].id, sourceScoped = true)
            advanceUntilIdle()

            joined.readAloud.owns() shouldBe true
        }

    /** Read aloud started with no order to hand, on chapter 1 of a three-chapter novel, by two paragraphs. */
    private suspend fun TestScope.startedWithoutOrder(harness: NovelReaderViewModelHarness): List<SeededChapter> {
        val source = harness.source("src")
        val novel = harness.novel(source)
        val chapters = (1..3).map { harness.chapter(novel, it.toDouble()) }
        val surface = HarnessSurface(
            chapters = mutableMapOf(chapters[0].id to listOf("One", "Two")),
            firstVisible = ReadAloudPosition(chapters[0].id, 0),
        )
        harness.readAloudSession.start(ReadAloudSeries(novel, listOf(novel), false), null, emptyMap(), surface, null)
        val _ = harness.readAloudSession.play()
        advanceUntilIdle()
        harness.engines.last().init()
        advanceUntilIdle()
        return chapters
    }

    @Test
    fun `a write that could not read the order reads it again for the next one`() = sessionTest { harness ->
        harness.failOrderReads = true
        val chapters = startedWithoutOrder(harness)
        harness.failOrderReads = false

        finishParagraph(harness)

        harness.progressOf(chapters[0]) shouldBe 5_000L
    }

    /** The sleep timer set for the chapter's end stops speech in the same step that finishes the chapter. */
    @Test
    fun `a finish waiting on the order is written though read aloud stops meanwhile`() = sessionTest { harness ->
        harness.failOrderReads = true
        val chapters = startedWithoutOrder(harness)
        finishParagraph(harness)
        harness.failOrderReads = false
        harness.notification.stopAtChapterEnd = true

        finishParagraph(harness)

        harness.isRead(chapters[0]) shouldBe true
    }

    /** One source of a merged series is a different view of it, so even the spoken chapter stops speech. */
    @Test
    fun `opening the spoken chapter of a merged series from one source stops read aloud`() =
        sessionTest { harness ->
            val reading = reading(harness, merged = true)
            closeReader(harness, reading)

            harness.open(reading.novel, reading.chapters[0].id, sourceScoped = true)
            advanceUntilIdle()

            harness.readAloudSession.state.value.speech.playback shouldBe TtsPlayback.Stopped
        }

    /** What a reader opened while read aloud plays ends up doing. */
    enum class Outcome { Joins, Stops, Untouched }

    /** Which novel and chapter a launch names: the one read aloud speaks, another of it, its merge partner's, another novel. */
    enum class Target { Spoken, OtherChapter, Member, PartnerCopy, OtherNovel }

    /**
     * Every way a reader can open while read aloud plays, each reachable: a follow is the notification (the
     * session's own view), Continue, History or Stats (group) and the details Resume on a source chip
     * (source); an explicit open is a chapter tap on the All chip (group) or a source chip, an Updates row,
     * a new-chapter notification (source). Member rows need a merged series; the rest are run both ways.
     */
    @ParameterizedTest(name = "{0} {1}: session source {2}, opened source {3}, merged {4}")
    @MethodSource("openings")
    fun `a reader opened while read aloud plays joins it, stops it or leaves it`(
        follow: Boolean,
        target: Target,
        sessionSourceScoped: Boolean,
        openedSourceScoped: Boolean,
        merged: Boolean,
        expected: Outcome,
    ) = sessionTest { harness ->
        val reading = reading(harness, merged = merged, sourceScoped = sessionSourceScoped)
        closeReader(harness, reading)
        val (novel, chapter) = when (target) {
            Target.Spoken -> reading.novel to reading.chapters[0].id
            Target.OtherChapter -> reading.novel to reading.chapters[2].id
            Target.Member -> member to harness.chapter(member, 2.0).id
            Target.PartnerCopy -> member to partnerCopy
            Target.OtherNovel -> harness.novel(harness.source("elsewhere"), title = "Elsewhere").let { other ->
                other to harness.chapter(other, 1.0).id
            }
        }

        val opened = harness.open(novel, chapter, sourceScoped = openedSourceScoped, followSession = follow)
        advanceUntilIdle()

        val session = harness.readAloudSession.state.value
        val outcome = when {
            session.speech.playback == TtsPlayback.Stopped -> Outcome.Stops
            opened.readAloud.owns() && opened.chapter.value?.chapterId == reading.chapters[0].id -> Outcome.Joins
            else -> Outcome.Untouched
        }
        outcome shouldBe expected
    }

    /** A place that waited for the order lands after read aloud stopped, when it is no longer speech's to hold. */
    @Test
    fun `a place written after read aloud stopped does not hold the reader's landing back`() = sessionTest { harness ->
        val gate = CompletableDeferred<Unit>()
        harness.orderGate = gate
        val chapters = startedWithoutOrder(harness)

        harness.readAloudSession.stop()
        gate.complete(Unit)
        advanceUntilIdle()

        harness.progressSlot.isSpokenHeld(chapters[0].id) shouldBe false
    }

    /** The order arrives for one write while an older one still waits on it, which must land first. */
    @Test
    fun `a newer place is not overwritten by an older one that waited for the order`() = sessionTest { harness ->
        val gate = CompletableDeferred<Unit>()
        harness.orderGate = gate
        val chapters = startedWithoutOrder(harness)

        finishParagraph(harness)
        gate.complete(Unit)
        advanceUntilIdle()

        harness.progressOf(chapters[0]) shouldBe 5_000L
    }

    /** Read from here on another chapter moves speech there, which is where its notification reopens. */
    @Test
    fun `a reader reopened from the notification stays on the chapter read aloud was started from`() =
        sessionTest { harness ->
            val reading = reading(harness)
            reading.model.readAloud.detach(reading.surface)
            repeat(2) { finishParagraph(harness) }
            val there = HarnessSurface(
                mutableMapOf(reading.chapters[2].id to listOf("Elsewhere")),
                ReadAloudPosition(reading.chapters[2].id, 0),
            )
            reading.model.readAloud.attach(there)
            reading.model.readAloud.readFromHere()
            advanceUntilIdle()
            reading.model.readAloud.detach(there)
            harness.leave()
            runCurrent()

            val rejoined = harness.open(reading.novel, reading.chapters[2].id, followSession = true)
            advanceUntilIdle()

            rejoined.chapter.value?.chapterId shouldBe reading.chapters[2].id
        }

    /** After a kill there is no read aloud to ask, and the chapter saved belongs to the view it was read in. */
    @Test
    fun `a reader that took read aloud's view reopens in it after a process kill`() = sessionTest { harness ->
        val reading = reading(harness, merged = true, sourceScoped = true)
        closeReader(harness, reading)
        val chapter = harness.chapter(member, 2.0).id
        val savedState = SavedStateHandle()
        harness.open(member, chapter, followSession = true, savedState = savedState)
        advanceUntilIdle()
        harness.readAloudSession.stop()
        harness.leave()
        advanceUntilIdle()

        val restored = harness.open(member, chapter, followSession = true, savedState = savedState)

        (restored.novelId to restored.sourceScoped) shouldBe (reading.novel to true)
    }

    /** Before speech has published a paragraph, the chapter it started on is still where it is. */
    @Test
    fun `a follow before speech has spoken opens on the chapter read aloud started on`() = sessionTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val chapters = (1..3).map { harness.chapter(novel, it.toDouble()) }
        harness.readAloudSession.start(
            ReadAloudSeries(novel, listOf(novel), false),
            null,
            emptyMap(),
            null,
            startChapter = chapters[0].id,
        )

        val opened = harness.open(novel, chapters[2].id, followSession = true)
        advanceUntilIdle()

        opened.chapter.value?.chapterId shouldBe chapters[0].id
    }

    companion object {
        /** A follow takes the session's view; an explicit open joins only in that view on the spoken chapter. */
        @JvmStatic
        fun openings(): List<Arguments> {
            val rows = mutableListOf<Arguments>()
            for (follow in listOf(true, false)) {
                for (session in listOf(false, true)) {
                    for (opened in listOf(false, true)) {
                        for (merged in listOf(false, true)) {
                            val sameView = !merged || session == opened
                            for (target in listOf(Target.Spoken, Target.OtherChapter)) {
                                val joins = follow || (sameView && target == Target.Spoken)
                                rows +=
                                    Arguments.of(
                                        follow,
                                        target,
                                        session,
                                        opened,
                                        merged,
                                        if (joins) Outcome.Joins else Outcome.Stops,
                                    )
                            }
                            if (merged) {
                                rows +=
                                    Arguments.of(
                                        follow,
                                        Target.Member,
                                        session,
                                        opened,
                                        true,
                                        if (follow) Outcome.Joins else Outcome.Stops,
                                    )
                            }
                            // The partner's copy of the spoken chapter is that chapter, so opened in the group
                            // it joins; from its own source it is another novel's view.
                            if (merged) {
                                rows +=
                                    Arguments.of(
                                        follow,
                                        Target.PartnerCopy,
                                        session,
                                        opened,
                                        true,
                                        if (follow || (!session && !opened)) Outcome.Joins else Outcome.Stops,
                                    )
                            }
                        }
                        rows += Arguments.of(follow, Target.OtherNovel, session, opened, false, Outcome.Untouched)
                    }
                }
            }
            return rows
        }

        @JvmStatic
        fun pausesLeftAlone() = listOf(
            Arguments.of(TtsPauseReason.User, TtsPlayback.Stopped),
            Arguments.of(TtsPauseReason.SleepTimer, TtsPlayback.Stopped),
            Arguments.of(TtsPauseReason.FocusLoss, TtsPlayback.Stopped),
            Arguments.of(TtsPauseReason.Refused, TtsPlayback.Stopped),
            Arguments.of(TtsPauseReason.TransientFocusLoss, TtsPlayback.Paused),
        )
    }

    /** A translation that charges, recording what each chapter it is asked for may spend. */
    private class Charging(names: String? = "Paid") : NovelChapterTranslation {
        override val readAheadIsFree = false
        override val payees = Payees(if (names == null) "" else "9:8591d82c8e685abe")
        override val billing = names?.let { Billing(it, payees) }
        override val replans = MutableSharedFlow<Replan>()
        val consents = mutableListOf<Pair<Long, Consent>>()

        override fun translates(viewerFlags: Long) = true

        override fun progress(chapterId: Long): Flow<TranslationProgress?> = emptyFlow()

        override suspend fun translate(
            chapter: NovelChapter,
            prepared: NovelChapterContent,
            consent: Consent,
            wanted: () -> Boolean,
        ): NovelChapterTranslation.Translation {
            consents += chapter.id to consent
            return NovelChapterTranslation.Translation(
                prepared,
                if (consent == Consent.KeptOnly) {
                    TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED)
                } else {
                    TranslationStatus.Translated("Paid", "ko", "en")
                },
            )
        }
    }

    @ParameterizedTest(name = "queued with a tap: {0}")
    @ValueSource(booleans = [true, false])
    fun `on an engine that charges, read aloud translates the chapter it moves on to only where a tap queued it`(
        queued: Boolean,
    ) = sessionTest { harness ->
        val translation = Charging()
        harness.translation = translation
        // Long enough that the next chapter is fetched only after the tap, near the end
        val paragraphs = (1..6).map { "Line $it" }
        val reading = reading(harness, paragraphs = paragraphs)
        closeReader(harness, reading)
        val next = reading.chapters[1].id
        if (queued) {
            harness.translationQueue.enqueue(
                EntryId.Novel(reading.novel),
                listOf(next to 2L),
                tap = true,
                agreed = translation.payees,
            )
        }
        translation.consents.clear()

        repeat(paragraphs.size) { finishParagraph(harness) }

        translation.consents.filter { it.first == next }.map { it.second != Consent.KeptOnly } shouldBe listOf(queued)
    }

    @Test
    fun `read aloud translates the chapters a tap on their series counts for as it comes to them`() =
        sessionTest { harness ->
            val translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
            harness.translation = translation
            val paragraphs = (1..6).map { "Line $it" }
            val reading = reading(harness, paragraphs = paragraphs)
            closeReader(harness, reading)
            val first = translation.series.chapter(reading.chapters[0].id, "Chapter", "/c")
            harness.translationTaps.askAhead(first, setOf(translation.series.address), translation.payees!!, more = 1)

            repeat(paragraphs.size - 1) { finishParagraph(harness) }
            harness.engines.last().finishLast(true)
            advanceTimeBy(1.minutes)

            val left = harness.translationTaps.left(StoredType.NOVELS, translation.series.address).first()
            Triple(harness.notification.last?.asking, translation.engine.requests, left) shouldBe Triple(null, 3, 0)
        }

    // Fetched as its original while the chapter before was spoken, then the tap: its text is read again, not asked about
    @Test
    fun `a chapter read ahead before a tap queued it is translated when read aloud comes to it`() =
        sessionTest { harness ->
            val translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
            harness.translation = translation
            val paragraphs = (1..6).map { "Line $it" }
            val reading = reading(harness, paragraphs = paragraphs)
            closeReader(harness, reading)
            val next = reading.chapters[1].id
            repeat(paragraphs.size - 1) { finishParagraph(harness) }

            harness.translationQueue.enqueue(
                EntryId.Novel(reading.novel),
                listOf(next to 2L),
                tap = true,
                agreed = translation.payees,
            )
            harness.engines.last().finishLast(true)
            advanceTimeBy(1.minutes)

            Triple(harness.notification.last?.asking, translation.engine.requests, translation.dropped) shouldBe
                Triple(null, 3, 0)
        }

    // Nothing is charged, so there is nothing to ask before translating it again
    @ParameterizedTest(name = "cleared as it is {0}")
    @ValueSource(strings = ["read ahead", "read at Translate"])
    fun `a chapter whose free translation is cleared part way is translated again, not spoken as its original`(
        during: String,
    ) = sessionTest { harness ->
        val ahead = during == "read ahead"
        val translation = StoredNovelTranslation(this, harness.translationStorage, charges = !ahead)
        harness.translation = translation
        val paragraphs = (1..6).map { "Line $it" }
        // Long enough that the chapter after it is not read ahead beside it, whose requests would be held instead
        val second = (1..6).joinToString("") { "<p>Part $it</p>" }
        val reading = reading(harness, paragraphs = paragraphs, secondChapter = second)
        val next = reading.chapters[1].id
        closeReader(harness, reading)
        if (ahead) {
            // What the reader warmed of it is cleared, so read aloud asks for it itself
            val _ = harness.translationStorage.storage.clear()
            translation.engine.holds = translation.engine.requests + 2
            repeat(paragraphs.size - 1) { finishParagraph(harness) }
        } else {
            repeat(paragraphs.size - 1) { finishParagraph(harness) }
            harness.engines.last().finishLast(true)
            advanceTimeBy(1.minutes)
            translation.picked = StoredNovelTranslation.Engine(false, "Free", "free").apply { holds = 2 }
            harness.notification.onTranslate()
            runCurrent()
        }

        translation.delete("Clear", next)
        translation.picked.gate.complete(Unit)
        advanceTimeBy(1.minutes)
        if (ahead) harness.engines.last().finishLast(true)
        advanceTimeBy(1.minutes)

        translation.shown[next].shouldBeInstanceOf<TranslationStatus.Translated>()
        harness.notification.last?.asking shouldBe null
    }

    // A free engine slower than a fetch is given, or a queued paid chapter, would else be cut off part way
    @ParameterizedTest(name = "waiting on its {0}: {1}")
    @CsvSource("translation, Playing", "source, Stopped")
    fun `the chapter speech moves on to is given up on for a slow source, never for a slow translation`(
        slow: String,
        after: TtsPlayback,
    ) = sessionTest { harness ->
        val answered = CompletableDeferred<Unit>()
        harness.translation = object : NovelChapterTranslation by Charging() {
            override suspend fun translate(
                chapter: NovelChapter,
                prepared: NovelChapterContent,
                consent: Consent,
                wanted: () -> Boolean,
            ): NovelChapterTranslation.Translation {
                if (slow == "translation" && chapter.chapterNumber == 2.0) answered.await()
                return NovelChapterTranslation.Translation(prepared, TranslationStatus.Off)
            }
        }
        val paragraphs = (1..6).map { "Line $it" }
        val reading = reading(harness, paragraphs = paragraphs, secondHangs = slow == "source")
        closeReader(harness, reading)
        repeat(paragraphs.size) { harness.engines.last().finishLast(true).also { runCurrent() } }

        advanceTimeBy(5.minutes)
        runCurrent()

        harness.readAloudSession.state.value.speech.playback shouldBe after
    }

    // The prefetch started while the last paragraphs were spoken, so its limit runs out soon after speech gets there
    @Test
    fun `speech reaching a chapter late in a stuck prefetch waits for it as long as for any fetch`() =
        sessionTest { harness ->
            val paragraphs = (1..6).map { "Line $it" }
            val reading = reading(harness, paragraphs = paragraphs, secondHangs = true)
            closeReader(harness, reading)
            repeat(paragraphs.size - 1) { harness.engines.last().finishLast(true).also { runCurrent() } }
            advanceTimeBy(80.seconds)

            harness.engines.last().finishLast(true)
            advanceTimeBy(80.seconds)
            val waiting = harness.readAloudSession.state.value.speech.playback
            advanceTimeBy(5.minutes)

            waiting shouldNotBe TtsPlayback.Stopped
            harness.readAloudSession.state.value.speech.playback shouldBe TtsPlayback.Stopped
        }

    /** Near the end the next chapter is prefetched as its original, which the load after Translate must not take. */
    @Test
    fun `at a chapter an engine charges for, read aloud asks and pays only once Translate is pressed`() =
        sessionTest { harness ->
            val translation = Charging()
            harness.translation = translation
            val paragraphs = (1..6).map { "Line $it" }
            // Long enough that landing on it starts no prefetch of its own, which would replace the one holding it
            val second = (1..6).joinToString("") { "<p>Part $it</p>" }
            val reading = reading(harness, paragraphs = paragraphs, secondChapter = second)
            closeReader(harness, reading)
            val next = reading.chapters[1].id
            repeat(paragraphs.size - 1) { finishParagraph(harness) }
            // Short of the paused stop, which ends a session left waiting on the ask
            harness.engines.last().finishLast(true)
            advanceTimeBy(1.minutes)
            harness.notification.last?.asking shouldBe "Paid"
            translation.consents.clear()

            harness.notification.onTranslate()
            advanceTimeBy(1.minutes)

            translation.consents.filter { it.first == next }.map { it.second != Consent.KeptOnly } shouldBe listOf(true)
        }

    // No engine is named once translation is switched off as the chapter loads, so nothing is left to agree to
    @ParameterizedTest(name = "charging: {0}, asks as {1}, then {2}")
    @CsvSource(
        nullValues = ["null"],
        value = ["Claude, Claude, Paused", "Claude + DeepL, Claude + DeepL, Paused", "null, null, Playing"],
    )
    fun `read aloud's ask names the engines as the other asks do, and is not made where none is named`(
        billing: String?,
        asking: String?,
        playback: TtsPlayback,
    ) = sessionTest { harness ->
        harness.translation = Charging(billing)
        val paragraphs = (1..6).map { "Line $it" }
        closeReader(harness, reading(harness, paragraphs = paragraphs))
        repeat(paragraphs.size - 1) { finishParagraph(harness) }
        harness.engines.last().finishLast(true)
        advanceTimeBy(1.minutes)

        val shown = harness.notification.last

        (shown?.asking to shown?.playback) shouldBe (asking to playback)
    }

    @Test
    fun `a chapter translated once agreed to is read on, with no second ask`() = sessionTest { harness ->
        harness.translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
        val paragraphs = (1..6).map { "Line $it" }
        closeReader(harness, reading(harness, paragraphs = paragraphs))
        repeat(paragraphs.size - 1) { finishParagraph(harness) }
        harness.engines.last().finishLast(true)
        advanceTimeBy(1.minutes)

        harness.notification.onTranslate()
        advanceTimeBy(1.minutes)

        val shown = harness.notification.last
        (shown?.asking to shown?.playback) shouldBe (null to TtsPlayback.Playing)
    }

    /** Its taps outlive a session, so one read aloud earlier would pay again for a chapter deleted since. */
    @ParameterizedTest(name = "deleted meanwhile: {0}")
    @ValueSource(booleans = [true, false])
    fun `a chapter agreed to in read aloud is paid for as it comes round again unless deleted since`(
        deleted: Boolean,
    ) = sessionTest { harness ->
        val translation = Charging()
        harness.translation = translation
        val paragraphs = (1..6).map { "Line $it" }
        val reading = reading(harness, paragraphs = paragraphs)
        closeReader(harness, reading)
        val next = reading.chapters[1].id
        repeat(paragraphs.size - 1) { finishParagraph(harness) }
        harness.engines.last().finishLast(true)
        advanceTimeBy(1.minutes)
        harness.notification.onTranslate()
        advanceTimeBy(1.minutes)
        harness.notification.onStop()
        runCurrent()
        if (deleted) harness.translationTaps.allOver()
        translation.consents.clear()

        val again = harness.open(reading.novel, reading.chapters[0].id)
        advanceUntilIdle()
        val surface = HarnessSurface(
            chapters = mutableMapOf(reading.chapters[0].id to paragraphs),
            firstVisible = ReadAloudPosition(reading.chapters[0].id, 0),
        )
        again.readAloud.attach(surface)
        again.readAloud.play()
        advanceUntilIdle()
        harness.engines.last().init()
        advanceUntilIdle()
        again.readAloud.detach(surface)
        harness.leave()
        runCurrent()
        translation.consents.clear()
        repeat(paragraphs.size - 1) { finishParagraph(harness) }

        translation.consents.filter { it.first == next }.map { it.second != Consent.KeptOnly } shouldBe listOf(!deleted)
    }

    // Translate pressed at the chapter read aloud came to, its second request out as the translation is deleted
    @ParameterizedTest(name = "{0}: sent {1}, dropped {2}")
    @CsvSource("Clear, 2, 1", "Delete, 2, 1")
    fun `a chapter read aloud pays for nothing more once its translation is deleted`(
        ended: String,
        sent: Int,
        dropped: Int,
    ) = sessionTest { harness ->
        val translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
        harness.translation = translation
        val paragraphs = (1..6).map { "Line $it" }
        val reading = reading(harness, paragraphs = paragraphs)
        closeReader(harness, reading)
        repeat(paragraphs.size - 1) { finishParagraph(harness) }
        harness.engines.last().finishLast(true)
        advanceTimeBy(1.minutes)
        translation.engine.holds = 2
        harness.notification.onTranslate()
        runCurrent()

        translation.delete(ended, reading.chapters[1].id)
        translation.engine.gate.complete(Unit)
        advanceTimeBy(1.minutes)

        (translation.engine.requests to translation.dropped) shouldBe (sent to dropped)
        harness.notification.last?.asking shouldBe "Engine"
    }

    /** What is set up while the ask named "Engine", and what the tap on it then sends and asks. */
    enum class SetupChange(val change: StoredNovelTranslation.() -> Unit, val sent: Int, val asks: String?) {
        NOTHING({}, 3, null),
        ANOTHER_ENGINE({ picked = StoredNovelTranslation.Engine(true, "Other", "other") }, 0, "Other"),

        // A model or an account changes who is paid under the same name
        ANOTHER_MODEL({ picked = StoredNovelTranslation.Engine(true, cacheKey = "engine:large") }, 0, "Engine"),
        A_BACKUP_THAT_CHARGES(
            { backup = StoredNovelTranslation.Engine(true, "Backup", "backup") },
            0,
            "Engine + Backup",
        ),

        // The chapter after it too, which a free engine may translate ahead
        A_FREE_ENGINE({ picked = StoredNovelTranslation.Engine(false, "Free", "free") }, 6, null),
    }

    // Changed from another screen or by a restored backup, with the ask up in the notification
    @ParameterizedTest(name = "{0}")
    @EnumSource(SetupChange::class)
    fun `Translate at read aloud's ask pays only what the ask named, and asks again for anything else`(
        setup: SetupChange,
    ) = sessionTest { harness ->
        val translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
        harness.translation = translation
        val paragraphs = (1..6).map { "Line $it" }
        closeReader(harness, reading(harness, paragraphs = paragraphs))
        repeat(paragraphs.size - 1) { finishParagraph(harness) }
        harness.engines.last().finishLast(true)
        advanceTimeBy(1.minutes)
        val named = harness.notification.last?.asking

        setup.change(translation)
        harness.notification.onTranslate()
        advanceTimeBy(1.minutes)

        val sent = setOf(translation.engine, translation.picked).sumOf { it.requests }
        Triple(named, sent, harness.notification.last?.asking) shouldBe Triple("Engine", setup.sent, setup.asks)
    }

    @Test
    fun `Translate at the ask made again for a changed engine pays that engine`() = sessionTest { harness ->
        val translation = StoredNovelTranslation(this, harness.translationStorage, charges = true)
        harness.translation = translation
        val paragraphs = (1..6).map { "Line $it" }
        closeReader(harness, reading(harness, paragraphs = paragraphs))
        repeat(paragraphs.size - 1) { finishParagraph(harness) }
        harness.engines.last().finishLast(true)
        advanceTimeBy(1.minutes)
        SetupChange.ANOTHER_ENGINE.change(translation)
        harness.notification.onTranslate()
        advanceTimeBy(1.minutes)

        harness.notification.onTranslate()
        advanceTimeBy(1.minutes)

        val shown = harness.notification.last
        Triple(translation.picked.requests, shown?.asking, shown?.playback) shouldBe
            Triple(3, null, TtsPlayback.Playing)
    }

    /** A call's pause does not count towards the paused stop, and the ask's pause must not inherit that. */
    @Test
    fun `an ask nobody answers stops read aloud in time, even after a call paused it`() = sessionTest { harness ->
        harness.translation = Charging()
        val paragraphs = (1..6).map { "Line $it" }
        val reading = reading(harness, paragraphs = paragraphs)
        closeReader(harness, reading)
        harness.notification.onPause(TtsPauseReason.TransientFocusLoss)
        runCurrent()
        harness.notification.onPlay()
        runCurrent()
        repeat(paragraphs.size - 1) { finishParagraph(harness) }
        harness.engines.last().finishLast(true)

        advanceTimeBy(31.minutes)

        harness.notification.last?.playback shouldBe TtsPlayback.Stopped
    }
}
