package reikai.presentation.reader

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.model.NovelChapter
import reikai.domain.reader.ChapterIncognito
import reikai.domain.reader.ChapterProgress
import reikai.presentation.reader.text.NovelChapterFinish
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import kotlin.time.Instant

/** The one place a novel chapter's position is saved from, by the reader and by read aloud alike. */
class NovelProgressSlotTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    private val stored = mutableMapOf<Long, Long>()
    private val read = mutableSetOf<Long>()

    private val repo = mockk<NovelChapterRepository>(relaxed = true) {
        coEvery { getById(any()) } answers { chapter(firstArg()) }
        coEvery { setLastTextProgress(any(), any()) } answers {
            stored[firstArg()] = secondArg()
            true
        }
    }

    private fun chapter(id: Long) = NovelChapter(
        id = id, novelId = 1L, url = "/$id", name = "Chapter $id", read = id in read, bookmark = false,
        lastTextProgress = stored[id] ?: 0L, chapterNumber = id.toDouble(), sourceOrder = id,
        dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null, page = "",
    )

    private fun context(incognito: Boolean = false) = NovelWriteContext(
        memberIds = listOf(1L),
        stitch = emptyList(),
        orderedIds = listOf(1L, 2L),
        incognito = ChapterIncognito(privateAtStart = false, sourceOf = { null }, isIncognito = { incognito }),
    )

    private val finish = mockk<NovelChapterFinish>(relaxed = true)

    private fun TestScope.slot() = NovelProgressSlot(
        // Not backgroundScope, whose work advanceUntilIdle leaves waiting.
        scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
        chapterRepo = repo,
        novelPreferences = NovelPreferences(InMemoryPreferenceStore()),
        chapterFinish = finish,
        deleteChaptersBehindReader = mockk(relaxed = true),
        io = StandardTestDispatcher(testScheduler),
    )

    private fun finishedFromStart(expected: Boolean) =
        coVerify(exactly = 1) { finish.finish(any(), any(), any(), any(), expected, any()) }

    /** Scrolling up shows the chapter before at its end, and a tracker following rereads would move back to it. */
    @Test
    fun `a look back at how a chapter ended does not count as reading it again`() = runTest {
        val slot = slot()

        slot.report(1L, percent(99), settled = true, landingSettled = true, context())
        slot.report(1L, percent(80), settled = true, landingSettled = true, context())
        slot.report(1L, percent(100), settled = true, landingSettled = true, context())
        advanceUntilIdle()

        coVerify(exactly = 0) { finish.finish(any(), any(), any(), any(), true, any()) }
    }

    @Test
    fun `a chapter read through to its end counts as read from its start`() = runTest {
        val slot = slot()

        slot.report(1L, percent(0), settled = true, landingSettled = true, context())
        slot.report(1L, percent(100), settled = true, landingSettled = true, context())
        advanceUntilIdle()

        finishedFromStart(true)
    }

    /** A full phone refused the finish. The chapter then stayed unread until a restart, however often it was finished. */
    @Test
    fun `a finish the phone refused is written by the next report of the end`() = runTest {
        var isFull = true
        coEvery { repo.setLastTextProgress(any(), any()) } answers { !isFull }
        coEvery { finish.finish(any(), any(), any(), any(), any(), any()) } answers {
            if (!isFull) read += firstArg<NovelChapter>().id
        }
        val slot = slot()
        slot.report(1L, percent(0), settled = true, landingSettled = true, context())
        slot.report(1L, percent(100), settled = false, landingSettled = true, context())
        advanceUntilIdle()
        val whileFull = 1L in read

        isFull = false
        slot.report(1L, percent(100), settled = false, landingSettled = true, context())
        advanceUntilIdle()

        listOf(whileFull, 1L in read) shouldBe listOf(false, true)
        // Still a read from its start, which is what a tracker following rereads goes by
        coVerify(exactly = 2) { finish.finish(any(), any(), any(), any(), true, any()) }
    }

    private fun percent(whole: Int) = ChapterProgress.Percent.ofWhole(whole)

    /** With Keep in view off a rotation lands on the screen, not on the paragraph speech had saved. */
    @Test
    fun `while speech holds the place a landing report is dropped`() = runTest {
        val slot = slot()
        slot.reportSpoken(1L, 0.4, context())
        advanceUntilIdle()

        slot.report(1L, percent(10), settled = true, landingSettled = false, context())
        advanceUntilIdle()

        stored[1L] shouldBe 4_000L
    }

    @Test
    fun `the reader moving overwrites the place speech held`() = runTest {
        val slot = slot()
        slot.reportSpoken(1L, 0.4, context())
        advanceUntilIdle()

        slot.report(1L, percent(10), settled = true, landingSettled = true, context())
        advanceUntilIdle()

        stored[1L] shouldBe 1_000L
    }

    @Test
    fun `the latest report of a chapter is the one written`() = runTest {
        val slot = slot()
        slot.reportSpoken(1L, 0.2, context())
        slot.report(1L, percent(30), settled = false, landingSettled = true, context())
        advanceUntilIdle()

        stored[1L] shouldBe 3_000L
    }

    /** Read aloud speaks on in its chapter while the reader moves on, or the reverse. */
    @Test
    fun `a report for another chapter leaves the first one held`() = runTest {
        val slot = slot()
        slot.reportSpoken(1L, 0.2, context())
        slot.report(2L, percent(30), settled = false, landingSettled = true, context())
        runCurrent()

        stored[1L] shouldBe null
    }

    @Test
    fun `each chapter's held write lands`() = runTest {
        val slot = slot()
        slot.reportSpoken(1L, 0.2, context())
        slot.report(2L, percent(30), settled = false, landingSettled = true, context())
        advanceUntilIdle()

        stored shouldBe mapOf(1L to 2_000L, 2L to 3_000L)
    }

    @Test
    fun `finishing by speech drops the held paragraph before the end is written`() = runTest {
        val slot = slot()
        slot.reportSpoken(1L, 0.5, context())

        slot.finishSpoken(1L, context())
        advanceUntilIdle()

        stored[1L] shouldBe ChapterProgress.Percent.END.hundredths
    }

    /** The context travels with the write, so one reported before the reader closed lands by its rules. */
    @Test
    fun `a held write in incognito writes nothing`() = runTest {
        val slot = slot()

        slot.reportSpoken(1L, 0.4, context(incognito = true))
        advanceUntilIdle()

        stored[1L] shouldBe null
    }

    /** The reader reopened in incognito before the ordinary write got its turn, which must not store the private place. */
    @Test
    fun `an ordinary write still queued stores its own place, not a later private one`() = runTest {
        val slot = slot()
        slot.persist(1L, percent(20), context())
        slot.persist(1L, percent(70), context(incognito = true))
        advanceUntilIdle()

        stored[1L] shouldBe 2_000L
    }

    @Test
    fun `a private write still queued does not drop a later ordinary one`() = runTest {
        val slot = slot()
        slot.persist(1L, percent(70), context(incognito = true))
        slot.persist(1L, percent(20), context())
        advanceUntilIdle()

        stored[1L] shouldBe 2_000L
    }

    @Test
    fun `the held position is what the slot names as unstored`() = runTest {
        val slot = slot()

        slot.reportSpoken(1L, 0.4, context())
        runCurrent()

        slot.unstored(1L, 1L, context().incognito) shouldBe percent(40)
    }

    /** Given to an ordinary reader it would be where the chapter opens, and so what that reader saves. */
    @Test
    fun `a place read in incognito is named only to a private reader`() = runTest {
        val slot = slot()

        slot.reportSpoken(1L, 0.4, context(incognito = true))
        runCurrent()

        slot.unstored(1L, 1L, context().incognito) shouldBe null
        slot.unstored(1L, 1L, context(incognito = true).incognito) shouldBe percent(40)
    }

    @Test
    fun `releasing the spoken holds lets a landing write`() = runTest {
        val slot = slot()
        slot.reportSpoken(1L, 0.4, context())
        advanceUntilIdle()

        slot.releaseSpokenHolds()
        slot.report(1L, percent(10), settled = true, landingSettled = false, context())
        advanceUntilIdle()

        stored[1L] shouldBe 1_000L
    }
}
