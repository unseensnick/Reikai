package reikai.presentation.reader

import androidx.lifecycle.SavedStateHandle
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel.SetAsCoverResult
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.chapter.hiddenChapterKey
import reikai.domain.novel.NovelPageLayout
import reikai.domain.novel.NovelRenderingMode
import reikai.domain.reader.ChapterProgress
import reikai.novel.content.NovelCodeSnippet
import reikai.novel.content.NovelSnippets
import reikai.presentation.reader.text.NovelSeam
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.time.TestTimeSource

/** The novel reader's session rules that only show once a real model is driven, over [NovelReaderViewModelHarness]. */
class NovelReaderViewModelTest {

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    private fun readerTest(block: suspend TestScope.(NovelReaderViewModelHarness) -> Unit) = runTest {
        NovelReaderViewModelHarness.create(testScheduler).use { block(it) }
    }

    /** Reports reach the next chapter by crossing the threshold, which a threshold lowered below the
     *  reader's place never does, so only the setting changing can bring it in. */
    @Test
    fun `lowering Add the next chapter at below the reader's place adds the next chapter`() = readerTest { harness ->
        val source = harness.source("src")
        val novel = harness.novel(source)
        val opened = harness.chapter(novel, 1.0, progressPercent = 50)
        val next = harness.chapter(novel, 2.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()

        harness.novelPreferences.readerAutoLoadNextAt().set(30)
        advanceUntilIdle()

        model.window.value.chapters.map { it.chapterId } shouldBe listOf(opened.id, next.id)
    }

    /** A novel with no reading mode of its own reads in whatever the setting is now, not what it was at open. */
    @Test
    fun `a novel on Default follows the reading-mode setting as it changes`() = readerTest { harness ->
        harness.novelPreferences.readerPageLayout().set(NovelPageLayout.SCROLL)
        val novel = harness.novel(harness.source("src"))
        val model = harness.open(novel, harness.chapter(novel, 1.0).id)
        advanceUntilIdle()

        harness.novelPreferences.readerPageLayout().set(NovelPageLayout.PAGED_RTL)
        advanceUntilIdle()

        model.effectivePageLayout.value shouldBe NovelPageLayout.PAGED_RTL
    }

    @Test
    fun `a novel's own reading mode wins over a changing setting`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val model = harness.open(novel, harness.chapter(novel, 1.0).id)
        advanceUntilIdle()
        model.setPageLayout(NovelPageLayout.PAGED_LTR)

        harness.novelPreferences.readerPageLayout().set(NovelPageLayout.PAGED_RTL)
        advanceUntilIdle()

        model.effectivePageLayout.value shouldBe NovelPageLayout.PAGED_LTR
    }

    /** A source-scoped session lists one member's chapters only, and the group is still a merged one. */
    @Test
    fun `a merged novel opened from one source names that source on every chapter`() = readerTest { harness ->
        val first = harness.novel(harness.source("alpha", "Alpha Source"))
        val second = harness.novel(harness.source("beta", "Beta Source"))
        harness.chapter(first, 1.0)
        val opened = harness.chapter(second, 1.0)
        harness.chapter(second, 2.0)
        harness.merge(first, second)
        val model = harness.open(second, opened.id, sourceScoped = true)
        advanceUntilIdle()

        model.chapterRows(EnglishChapterTitleWords).first().map { it.subtitle }.distinct() shouldBe
            listOf("Beta Source")
    }

    /** The opened chapter is on disk, the next is not, the one after is. */
    @Test
    fun `with Downloaded only on the reader steps over a chapter not on disk`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        harness.chapter(novel, 2.0)
        val third = harness.chapter(novel, 3.0)
        harness.download(opened, "one")
        harness.download(third, "three")
        harness.downloadedOnly.set(true)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()

        model.chapterRows(EnglishChapterTitleWords).first().map { it.id } shouldBe listOf(opened.id, third.id)
    }

    /** Hidden on the details list, so the reader pages past it as the resume does. */
    @Test
    fun `the reader steps over a chapter the user hid`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val hidden = harness.chapter(novel, 2.0)
        val third = harness.chapter(novel, 3.0)
        harness.novelPreferences.hiddenChapters().set(setOf(hiddenChapterKey("src", hidden.url)))
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()

        model.chapterRows(EnglishChapterTitleWords).first().map { it.id } shouldBe listOf(opened.id, third.id)
    }

    /** The browser may already be closed when the save lands, so the reader hears of it from the fetcher. */
    @Test
    fun `a page saved as the open chapter in the browser is shown`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()
        harness.download(opened, "<p>From the page</p>")

        harness.pageSaves.emit(opened.id)
        advanceUntilIdle()

        model.chapter.value?.html.orEmpty() shouldContain "From the page"
    }

    /** The fetch stuck on a site check may finish later, and must not land over the page saved past it. */
    @Test
    fun `a page saved for a step stuck loading opens from the save and the stuck fetch never lands`() =
        readerTest { harness ->
            val source = harness.source("src")
            val novel = harness.novel(source)
            val opened = harness.chapter(novel, 1.0)
            val stuck = harness.chapter(novel, 2.0)
            val gate = CompletableDeferred<Unit>()
            source.holding[stuck.url] = gate
            val model = harness.open(novel, opened.id)
            advanceUntilIdle()
            val _ = model.nextChapter()
            advanceUntilIdle()
            harness.download(stuck, "<p>Saved from the page</p>")

            harness.pageSaves.emit(stuck.id)
            advanceUntilIdle()
            gate.complete(Unit)
            advanceUntilIdle()

            model.chapter.value?.html.orEmpty() shouldContain "Saved from the page"
        }

    /** A paged WebView holds its opening veil on this, since the chapter's arrival above moves the page. */
    @Test
    fun `the window says the chapter before is joining while it loads`() = readerTest { harness ->
        val source = harness.source("src")
        val novel = harness.novel(source)
        val previous = harness.chapter(novel, 1.0)
        val opened = harness.chapter(novel, 2.0)
        source.holding[previous.url] = CompletableDeferred()
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()

        model.window.first { it.chapters.any { chapter -> chapter.chapterId == opened.id } }.previousJoining shouldBe
            true
    }

    @Test
    fun `the window says the chapter before has stopped joining once it is in`() = readerTest { harness ->
        val source = harness.source("src")
        val novel = harness.novel(source)
        val previous = harness.chapter(novel, 1.0)
        val opened = harness.chapter(novel, 2.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()

        model.window.first { it.chapters.any { chapter -> chapter.chapterId == previous.id } }.previousJoining shouldBe
            false
    }

    /** A chapter that will not load never joins, so a renderer waiting on it would wait for nothing. */
    @Test
    fun `the window says the chapter before is not joining once it failed`() = readerTest { harness ->
        val source = harness.source("src")
        val novel = harness.novel(source)
        val previous = harness.chapter(novel, 1.0)
        val opened = harness.chapter(novel, 2.0)
        source.failing += previous.url
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()

        model.window.first { it.failedPrevious != null }.previousJoining shouldBe false
    }

    /** The browser's page is how a chapter the source cannot serve gets read, so its save opens it. */
    @Test
    fun `a page saved for a chapter that failed to open opens it`() = readerTest { harness ->
        val source = harness.source("src")
        val novel = harness.novel(source)
        val opened = harness.chapter(novel, 1.0)
        val failed = harness.chapter(novel, 2.0)
        source.failing += failed.url
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()
        model.open(failed.id)
        advanceUntilIdle()
        harness.download(failed, "<p>Saved from the page</p>")

        harness.pageSaves.emit(failed.id)
        advanceUntilIdle()

        model.chapter.value?.html.orEmpty() shouldContain "Saved from the page"
    }

    @ParameterizedTest
    @CsvSource("false, 3, 0", "true, 3, 0", "false, 4, 1")
    fun `an excluded translation still fills its chapter number at the reader seam`(
        sourceScoped: Boolean,
        nextNumber: Int,
        missing: Int,
    ) = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0, progressPercent = 50)
        harness.chapter(novel, 2.0, scanlator = "Team")
        val kept = harness.chapter(novel, nextNumber.toDouble())
        val details = harness.openDetails(novel)
        advanceUntilIdle()
        details.setExcludedScanlators(setOf("Team"))
        advanceUntilIdle()

        val model = harness.open(novel, opened.id, sourceScoped = sourceScoped)
        advanceUntilIdle()
        harness.novelPreferences.readerAutoLoadNextAt().set(30)
        advanceUntilIdle()

        val (finished, next) = model.window.value.chapters
        next.chapterId shouldBe kept.id
        NovelSeam.between(finished, next).missingChapters shouldBe missing
    }

    @Test
    fun `download ahead skips a group excluded on the details screen`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        harness.chapter(novel, 2.0, scanlator = "Team")
        val kept = harness.chapter(novel, 3.0)
        val details = harness.openDetails(novel)
        advanceUntilIdle()
        details.setExcludedScanlators(setOf("Team"))
        advanceUntilIdle()
        harness.novelPreferences.autoDownloadWhileReading().set(1)

        harness.open(novel, opened.id)
        advanceUntilIdle()

        harness.queued shouldBe listOf(kept.id)
    }

    /** Under the switch the reader's own list holds nothing left to fetch, so download-ahead walks past it. */
    @Test
    fun `with Downloaded only on download-ahead still queues the next chapter not on disk`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val second = harness.chapter(novel, 2.0)
        harness.download(opened, "one")
        harness.downloadedOnly.set(true)
        harness.novelPreferences.autoDownloadWhileReading().set(1)
        harness.open(novel, opened.id)
        advanceUntilIdle()

        harness.queued shouldBe listOf(second.id)
    }

    /** Incognito keeps history out, not downloads, as Mihon's reader downloads ahead in it too. */
    @Test
    fun `in incognito download-ahead still queues the next chapter`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val second = harness.chapter(novel, 2.0)
        harness.incognito.set(true)
        harness.novelPreferences.autoDownloadWhileReading().set(1)
        harness.open(novel, opened.id)
        advanceUntilIdle()

        harness.queued shouldBe listOf(second.id)
    }

    /** A relaunch turns incognito off behind the user, so a reader opened in it keeps its answer. */
    @Test
    fun `a reader opened in incognito saves no position after incognito turns off`() = readerTest { harness ->
        val novel = harness.novel(harness.source("alpha"))
        val opened = harness.chapter(novel, 1.0)
        harness.incognito.set(true)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)

        harness.incognito.set(false)
        // The first report is where the landing put the reader; a second that moved is theirs.
        model.saveProgress(opened.id, ChapterProgress.Percent.ofWhole(40))
        model.saveProgress(opened.id, ChapterProgress.Percent.ofWhole(45))
        advanceUntilIdle()

        harness.progressOf(opened) shouldBe 0L
    }

    /** The window holds the chapter above the open one, so its position arrives while the open
     *  chapter, from the public member, is still the current one. */
    @Test
    fun `a seamless window saves no position for a neighbour from an incognito source`() = readerTest { harness ->
        val public = harness.source("alpha")
        val private = harness.source("beta")
        val host = harness.novel(public)
        val member = harness.novel(private)
        val previous = harness.chapter(member, 1.0)
        val opened = harness.chapter(host, 2.0)
        harness.merge(host, member)
        harness.incognito(private)
        val model = harness.open(host, opened.id)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)

        // An earlier chapter's first report is where the landing put the reader; a second that moved is theirs.
        model.saveProgress(previous.id, ChapterProgress.Percent.ofWhole(40))
        model.saveProgress(previous.id, ChapterProgress.Percent.ofWhole(45))
        advanceUntilIdle()

        harness.progressOf(previous) shouldBe 0L
    }

    /** Past the mark-read threshold every scroll frame reports a new place, and each written at once
     *  would wake every screen watching the chapter list. */
    @Test
    fun `scrolling on past a chapter's finish writes the finish at once and holds the rest`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)
        model.reportProgress(opened.id, ChapterProgress.Percent.ofWhole(50))
        model.reportProgress(opened.id, ChapterProgress.Percent.ofWhole(98))
        runCurrent()

        model.reportProgress(opened.id, ChapterProgress.Percent.ofWhole(99))
        runCurrent()

        harness.progressOf(opened) shouldBe 9_800L
    }

    @Test
    fun `a crossing queued before a clear still lands without restoring history`() = readerTest { harness ->
        harness.novelPreferences.readerAutoLoadNextAt().set(0)
        val novel = harness.novel(harness.source("src"))
        val first = harness.chapter(novel, 1.0)
        val next = harness.chapter(novel, 2.0)
        val model = harness.open(novel, first.id)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)

        val gate = CompletableDeferred<Unit>()
        val _ = harness.progressSlot.launch { gate.await() }
        model.reportVisibleChapter(next.id)
        model.saveHistory()
        advanceUntilIdle()
        model.chapter.value?.chapterId shouldBe first.id
        harness.historyOf(novel) shouldBe listOf(first.id)
        harness.clearHistory() shouldBe true

        gate.complete(Unit)
        advanceUntilIdle()
        model.chapter.value?.chapterId shouldBe next.id
        harness.historyOf(novel) shouldBe emptyList()
    }

    /** Manga holds the same rule in ChapterSwitches, pinned by its own test; the novel reader reads the latest report. */
    @Test
    fun `a fling into the next chapter and straight back finishes nothing`() = readerTest { harness ->
        // The chapter after joins the window at once, so there is one to fling into.
        harness.novelPreferences.readerAutoLoadNextAt().set(0)
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val next = harness.chapter(novel, 2.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)

        model.reportVisibleChapter(next.id)
        model.reportVisibleChapter(opened.id)
        advanceUntilIdle()

        harness.isRead(opened) shouldBe false
    }

    /** Reading the novel's own renderer is no change to it, so the opening chapter is not rendered twice. */
    @Test
    fun `a novel kept on its own renderer opens its first chapter once`() = readerTest { harness ->
        // Immediate, as the device's main thread is, so the model's collectors start before its first read.
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val novel = harness.novel(harness.source("src"))
        harness.updateNovel(novel) { viewerFlags = NovelRenderingMode.flagOf(NovelRenderingMode.WEBVIEW) }
        val model = harness.open(novel, harness.chapter(novel, 1.0).id)

        advanceUntilIdle()

        model.window.value.generation shouldBe 1
    }

    /** A chapter is finished once a session, and finishing is what reaches the trackers, so unmarking frees it. */
    @Test
    fun `a chapter unmarked from the sheet is finished again when read to its end`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        harness.chapter(novel, 2.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)
        model.saveProgress(opened.id, ChapterProgress.Percent.ofWhole(40))
        model.saveProgress(opened.id, ChapterProgress.Percent.END)
        advanceUntilIdle()
        model.setChapterRead(listOf(opened.id), read = false)
        advanceUntilIdle()

        model.saveProgress(opened.id, ChapterProgress.Percent.ofWhole(50))
        model.saveProgress(opened.id, ChapterProgress.Percent.END)
        advanceUntilIdle()

        harness.isRead(opened) shouldBe true
    }

    /** A rotation draws the chapter again and its end is on screen again, which is not the reader reaching it. */
    @Test
    fun `the last chapter unmarked at its end stays unread when it is drawn again`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)
        model.saveProgress(opened.id, ChapterProgress.Percent.ofWhole(40))
        model.saveProgress(opened.id, ChapterProgress.Percent.END)
        advanceUntilIdle()
        model.setChapterRead(listOf(opened.id), read = false)
        advanceUntilIdle()

        model.rendererLanded(model.window.value.generation)
        model.saveProgress(opened.id, ChapterProgress.Percent.END)
        model.reportChapterEndSeen(opened.id)
        advanceUntilIdle()

        harness.isRead(opened) shouldBe false
    }

    /** Its end is on screen as soon as it opens, so a restored reader reports it with nobody having scrolled. */
    @Test
    fun `the last chapter unmarked at its end stays unread after a process kill`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val earlier = harness.chapter(novel, 1.0)
        val opened = harness.chapter(novel, 2.0)
        val savedState = SavedStateHandle()
        val model = harness.open(novel, opened.id, savedState = savedState)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)
        model.setChapterRead(listOf(opened.id), read = false)
        model.setChapterRead(listOf(earlier.id), read = true)
        advanceUntilIdle()

        val restored = harness.open(novel, opened.id, savedState = savedState)
        advanceUntilIdle()
        restored.rendererLanded(restored.window.value.generation)
        restored.reportChapterEndSeen(opened.id)
        advanceUntilIdle()

        harness.isRead(opened) shouldBe false
    }

    /** A finish still landing as the reader closes must not stay claimed into the next session. */
    @Test
    fun `a chapter finished as the reader closes is finished again in the next session`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        harness.chapter(novel, 2.0)
        val first = harness.open(novel, opened.id)
        advanceUntilIdle()
        first.rendererLanded(first.window.value.generation)
        first.saveProgress(opened.id, ChapterProgress.Percent.END)
        harness.leave()
        advanceUntilIdle()
        harness.markRead(opened, read = false)

        val second = harness.open(novel, opened.id)
        advanceUntilIdle()
        second.rendererLanded(second.window.value.generation)
        second.saveProgress(opened.id, ChapterProgress.Percent.END)
        advanceUntilIdle()

        harness.isRead(opened) shouldBe true
    }

    /** Incognito keeps the position out of the database, so it reopens from the host's state, as manga's page does. */
    @Test
    fun `an incognito chapter reopens after a process kill where it was`() = readerTest { harness ->
        harness.incognito.set(true)
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val savedState = SavedStateHandle()
        val model = harness.open(novel, opened.id, savedState = savedState)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)
        model.saveProgress(opened.id, ChapterProgress.Percent.ofWhole(40))
        model.saveProgress(opened.id, ChapterProgress.Percent.ofWhole(60))
        advanceUntilIdle()

        val restored = harness.open(novel, opened.id, savedState = savedState)
        advanceUntilIdle()

        restored.chapter.value?.progress shouldBe ChapterProgress.Percent.ofWhole(60)
    }

    /** The host's state is a snapshot taken when the reader stopped, so speech playing on behind it moves only the database. */
    @Test
    fun `a recorded chapter reopens after a process kill where the database has it`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val savedState = SavedStateHandle()
        val model = harness.open(novel, opened.id, savedState = savedState)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)
        model.saveProgress(opened.id, ChapterProgress.Percent.ofWhole(40))
        advanceUntilIdle()
        val snapshot = SavedStateHandle(savedState.keys().associateWith { savedState.get<Any>(it) })
        harness.saveSpoken(model, opened.id, 0.7)
        advanceUntilIdle()

        val restored = harness.open(novel, opened.id, savedState = snapshot)
        advanceUntilIdle()

        restored.chapter.value?.progress shouldBe ChapterProgress.Percent.ofWhole(70)
    }

    @Test
    fun `a novel opened on a chapter opens on it whatever History read last`() = readTimeTest { harness, clock ->
        val novel = harness.novel(harness.source("src"))
        val first = harness.chapter(novel, 1.0)
        val later = harness.chapter(novel, 2.0)
        val model = harness.open(novel, later.id)
        model.awaitIdleOn(later)
        clock.advance(10.minutes)
        model.saveHistory()
        advanceUntilIdle()
        harness.leave()

        val reopened = harness.open(novel, first.id)
        reopened.loadState.first { it == ReaderLoadState.Idle }

        reopened.chapter.value?.chapterId shouldBe first.id
    }

    /**
     * Leaving a series a chapter link opened comes back with the position only where nothing else keeps it: a
     * recorded chapter reopens at its saved place, which reading on since the tap may have moved past.
     */
    @ParameterizedTest(name = "incognito={0}, preview={1}")
    @CsvSource("false, false, false", "true, false, true", "false, true, true")
    fun `a chapter link's return carries the position only where nothing saves it`(
        incognito: Boolean,
        preview: Boolean,
        carriesPosition: Boolean,
    ) = readerTest { harness ->
        harness.incognito.set(incognito)
        val novel = harness.novel(harness.source("src"))
        val chapter = harness.chapter(novel, 1.0)
        val model = harness.open(
            novel,
            chapter.id,
            startPosition = ChapterProgress.Percent.ofWhole(40).takeIf { preview },
            searchPreview = preview,
        )
        model.awaitIdleOn(chapter)

        (model.readerReturn(chapter.id).position != null) shouldBe carriesPosition
    }

    @ParameterizedTest
    @CsvSource("true,60", "false,40")
    fun `a saved or searched position belongs to the named release even with another copy on disk`(
        restoring: Boolean,
        expected: Int,
    ) = readerTest { harness ->
        val leading = harness.novel(harness.source("alpha"))
        val other = harness.novel(harness.source("beta"))
        val named = harness.chapter(leading, 6.0, progressPercent = 60)
        val next = harness.chapter(leading, 7.0)
        harness.download(harness.chapter(other, 6.0), "<p>Another translation</p>")
        harness.merge(leading, other)
        val state = SavedStateHandle()
        if (restoring) state["novel_chapter_position"] = longArrayOf(named.id, 6000)
        val model = harness.open(
            leading,
            named.id,
            savedState = state,
            startPosition = ChapterProgress.Percent.ofWhole(40).takeUnless { restoring },
            searchPreview = !restoring,
        )
        advanceUntilIdle()

        model.chapter.value?.let { it.chapterId to it.progress } shouldBe
            (named.id to ChapterProgress.Percent.ofWhole(expected))
        model.chapterNeighbours.value.next shouldBe next.id
    }

    @Test
    fun `reading another source's copy saves that copy on pause`() = readTimeTest { harness, clock ->
        val leading = harness.novel(harness.source("alpha"))
        val other = harness.novel(harness.source("beta"))
        val named = harness.chapter(leading, 6.0, progressPercent = 30)
        val copy = harness.chapter(other, 6.0, progressPercent = 70)
        harness.download(copy, "<p>Another translation</p>")
        harness.merge(leading, other)
        val model = harness.open(leading, named.id)
        model.awaitIdleOn(copy)
        model.rendererLanded(model.window.value.generation)
        model.reportProgress(copy.id, ChapterProgress.Percent(7000))
        model.reportProgress(copy.id, ChapterProgress.Percent(7125))
        clock.advance(1.minutes)

        model.flushProgress()
        model.saveHistory()
        advanceUntilIdle()

        harness.progressOf(named) shouldBe 3000L
        harness.progressOf(copy) shouldBe 7125L
        harness.historyOf(other) shouldBe listOf(copy.id)
    }

    /** A search preview is a peek at a match, so leaving it without moving reads nothing into History. */
    @Test
    fun `a search preview left without moving puts nothing in History`() = readTimeTest { harness, clock ->
        val novel = harness.novel(harness.source("src"))
        val previewed = harness.chapter(novel, 1.0)
        val model = harness.open(
            novel,
            previewed.id,
            startPosition = ChapterProgress.Percent.ofWhole(40),
            searchPreview = true,
        )
        model.awaitIdleOn(previewed)
        model.rendererLanded(model.window.value.generation)
        model.reportProgress(previewed.id, ChapterProgress.Percent.ofWhole(40))
        model.reportProgress(previewed.id, ChapterProgress.Percent.ofWhole(42))
        clock.advance(10.minutes)

        model.saveHistory()
        advanceUntilIdle()

        harness.historyOf(novel) shouldBe emptyList()
    }

    /** The kept state holds a place for a preview too, and read as reading it put the match in History. */
    @Test
    fun `a search preview the process was killed on is still a preview`() = readTimeTest { harness, clock ->
        val novel = harness.novel(harness.source("src"))
        val previewed = harness.chapter(novel, 1.0)
        val savedState = SavedStateHandle()
        val match = ChapterProgress.Percent.ofWhole(40)
        harness.open(novel, previewed.id, savedState = savedState, startPosition = match, searchPreview = true)
            .awaitIdleOn(previewed)
        advanceUntilIdle()

        val restored =
            harness.open(novel, previewed.id, savedState = savedState, startPosition = match, searchPreview = true)
        restored.awaitIdleOn(previewed)
        clock.advance(10.minutes)
        restored.saveHistory()
        advanceUntilIdle()

        restored.chapter.value?.progress shouldBe match
        harness.historyOf(novel) shouldBe emptyList()
    }

    @Test
    fun `a search preview the reader moves in is put in History`() = readTimeTest { harness, clock ->
        val novel = harness.novel(harness.source("src"))
        val previewed = harness.chapter(novel, 1.0)
        val model = harness.open(
            novel,
            previewed.id,
            startPosition = ChapterProgress.Percent.ofWhole(40),
            searchPreview = true,
        )
        model.awaitIdleOn(previewed)
        model.rendererLanded(model.window.value.generation)
        model.reportProgress(previewed.id, ChapterProgress.Percent.ofWhole(40))
        model.readerMoved()
        model.reportProgress(previewed.id, ChapterProgress.Percent.ofWhole(45))
        clock.advance(10.minutes)

        model.saveHistory()
        advanceUntilIdle()

        harness.historyOf(novel) shouldBe listOf(previewed.id)
    }

    /** Leaving a preview stops its clock, or the time away ran on and the first save after a move counted it. */
    @Test
    fun `a search preview moved in after time away counts only the time since the move`() =
        readTimeTest { harness, clock ->
            val novel = harness.novel(harness.source("src"))
            val previewed = harness.chapter(novel, 1.0)
            val model = harness.open(
                novel,
                previewed.id,
                startPosition = ChapterProgress.Percent.ofWhole(40),
                searchPreview = true,
            )
            model.awaitIdleOn(previewed)
            clock.advance(10.minutes)
            model.saveHistory()
            advanceUntilIdle()
            clock.advance(1.hours)
            model.restartReadTimer()
            model.rendererLanded(model.window.value.generation)
            model.reportProgress(previewed.id, ChapterProgress.Percent.ofWhole(40))
            model.readerMoved()
            model.reportProgress(previewed.id, ChapterProgress.Percent.ofWhole(45))

            clock.advance(5.minutes)
            model.saveHistory()
            advanceUntilIdle()

            harness.readTimeOf(novel, previewed) shouldBe 5.minutes.inWholeMilliseconds
        }

    /** A return from a linked series lands where the reader was, and reading it there without moving is reading. */
    @Test
    fun `an open at a position that is not a preview counts the time read`() = readTimeTest { harness, clock ->
        val novel = harness.novel(harness.source("src"))
        val returned = harness.chapter(novel, 1.0)
        val model = harness.open(novel, returned.id, startPosition = ChapterProgress.Percent.ofWhole(40))
        model.awaitIdleOn(returned)
        clock.advance(10.minutes)

        model.saveHistory()
        advanceUntilIdle()

        harness.readTimeOf(novel, returned) shouldBe 10.minutes.inWholeMilliseconds
    }

    /** The chapter and its position are one saved value, so neither can come from another moment than the other. */
    @Test
    fun `an incognito place saved as one value reopens on its chapter at its position`() = readerTest { harness ->
        harness.incognito.set(true)
        val novel = harness.novel(harness.source("src"))
        val launched = harness.chapter(novel, 1.0)
        val reached = harness.chapter(novel, 2.0)
        val savedState = SavedStateHandle(mapOf("novel_chapter_position" to longArrayOf(reached.id, 4000)))

        val restored = harness.open(novel, launched.id, savedState = savedState)
        advanceUntilIdle()

        restored.chapter.value?.let { it.chapterId to it.progress } shouldBe
            (reached.id to ChapterProgress.Percent.ofWhole(40))
    }

    /** A chapter that never rendered was not being read, so History's newest must not replace it on a restore. */
    @Test
    fun `a kill before the first chapter renders reopens on the chapter the launch named`() =
        readTimeTest { harness, clock ->
            val source = harness.source("src")
            val novel = harness.novel(source)
            val first = harness.chapter(novel, 1.0)
            val named = harness.chapter(novel, 2.0)
            // Failing from the start, or the first reader's warm would have it ready.
            source.failing += named.url
            val model = harness.open(novel, first.id)
            model.awaitIdleOn(first)
            clock.advance(10.minutes)
            model.saveHistory()
            advanceUntilIdle()
            harness.leave()
            val savedState = SavedStateHandle()
            harness.open(novel, named.id, savedState = savedState)
            advanceUntilIdle()
            source.failing -= named.url

            val restored = harness.open(novel, named.id, savedState = savedState)
            restored.loadState.first { it == ReaderLoadState.Idle }

            restored.chapter.value?.chapterId shouldBe named.id
        }

    /** Incognito stamps no History, so the snapshot is the only record of the chapter being read. */
    @Test
    fun `an incognito novel reopens after a process kill on the snapshot's chapter`() =
        readTimeTest { harness, clock ->
            val novel = harness.novel(harness.source("src"))
            val first = harness.chapter(novel, 1.0)
            val opened = harness.chapter(novel, 2.0)
            val model = harness.open(novel, first.id)
            model.awaitIdleOn(first)
            model.saveHistory()
            advanceUntilIdle()
            harness.leave()
            harness.incognito.set(true)
            clock.advance(10.minutes)
            val savedState = SavedStateHandle()
            val private = harness.open(novel, opened.id, savedState = savedState)
            private.awaitIdleOn(opened)
            // The place is kept on Main, which Android saves on after any write already queued there.
            advanceUntilIdle()

            val restored = harness.open(novel, first.id, savedState = savedState)
            restored.loadState.first { it == ReaderLoadState.Idle }

            restored.chapter.value?.chapterId shouldBe opened.id
        }

    @Test
    fun `an incognito chapter reopens after a process kill at the spoken paragraph`() = readerTest { harness ->
        harness.incognito.set(true)
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val savedState = SavedStateHandle()
        val model = harness.open(novel, opened.id, savedState = savedState)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)
        model.saveProgress(opened.id, ChapterProgress.Percent.ofWhole(40))
        harness.saveSpoken(model, opened.id, 0.7)
        advanceUntilIdle()

        val restored = harness.open(novel, opened.id, savedState = savedState)
        advanceUntilIdle()

        restored.chapter.value?.progress shouldBe ChapterProgress.Percent.ofWhole(70)
    }

    @Test
    fun `an incognito chapter spoken to its end reopens after a process kill at the end`() = readerTest { harness ->
        harness.incognito.set(true)
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        harness.chapter(novel, 2.0)
        val savedState = SavedStateHandle()
        val model = harness.open(novel, opened.id, savedState = savedState)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)
        model.saveProgress(opened.id, ChapterProgress.Percent.ofWhole(40))
        harness.finishSpoken(model, opened.id)
        advanceUntilIdle()

        val restored = harness.open(novel, opened.id, savedState = savedState)
        advanceUntilIdle()

        restored.chapter.value?.progress shouldBe ChapterProgress.Percent.END
    }

    @Test
    fun `an incognito renderer rebuilt on the screen's place reopens at the spoken paragraph`() =
        readerTest { harness ->
            harness.incognito.set(true)
            harness.novelPreferences.readerTtsKeepInView().set(false)
            val novel = harness.novel(harness.source("src"))
            val chapter = harness.chapter(novel, 1.0)
            val savedState = SavedStateHandle()
            val model = harness.open(novel, chapter.id, savedState = savedState)
            advanceUntilIdle()
            model.rendererLanded(model.window.value.generation)
            model.saveProgress(chapter.id, ChapterProgress.Percent.ofWhole(20))
            harness.saveSpoken(model, chapter.id, 0.4)
            advanceUntilIdle()
            model.rendererLanded(model.window.value.generation)
            model.saveProgress(chapter.id, ChapterProgress.Percent.ofWhole(20))
            advanceUntilIdle()

            val restored = harness.open(novel, chapter.id, savedState = savedState)
            advanceUntilIdle()

            restored.chapter.value?.progress shouldBe ChapterProgress.Percent.ofWhole(40)
        }

    /** Mark read on skip is off by default, so the step on to the next chapter marks nothing. */
    @Test
    fun `a chapter spoken to its end is finished`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        harness.chapter(novel, 2.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()

        harness.finishSpoken(model, opened.id)
        advanceUntilIdle()

        harness.isRead(opened) shouldBe true
    }

    @Test
    fun `a paragraph saved just before the end does not take the chapter back from it`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()

        harness.saveSpoken(model, opened.id, 0.4)
        harness.finishSpoken(model, opened.id)
        advanceUntilIdle()

        harness.progressOf(opened) shouldBe ChapterProgress.Percent.FULL
    }

    @Test
    fun `the spoken paragraph is saved with keep in view off`() = readerTest { harness ->
        harness.novelPreferences.readerTtsKeepInView().set(false)
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()

        harness.saveSpoken(model, opened.id, 0.4)
        advanceUntilIdle()

        harness.progressOf(opened) shouldBe 4_000L
    }

    /** The screen sits at 20% while speech, with Keep in view off, has saved 40%. */
    private suspend fun TestScope.spokenAwayFromScreen(
        harness: NovelReaderViewModelHarness,
    ): Pair<NovelReaderViewModel, SeededChapter> {
        harness.novelPreferences.readerTtsKeepInView().set(false)
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()
        model.rendererLanded(model.window.value.generation)
        model.saveProgress(opened.id, ChapterProgress.Percent.ofWhole(10))
        model.saveProgress(opened.id, ChapterProgress.Percent.ofWhole(20))
        harness.saveSpoken(model, opened.id, 0.4)
        advanceUntilIdle()
        return model to opened
    }

    @Test
    fun `a renderer rebuilt on the screen's place keeps the spoken paragraph saved`() = readerTest { harness ->
        val (model, chapter) = spokenAwayFromScreen(harness)

        model.rendererLanded(model.window.value.generation)
        model.saveProgress(chapter.id, ChapterProgress.Percent.ofWhole(20))
        advanceUntilIdle()

        harness.progressOf(chapter) shouldBe 4_000L
    }

    @Test
    fun `the reader moving after a rebuild saves their place over the spoken paragraph`() = readerTest { harness ->
        val (model, chapter) = spokenAwayFromScreen(harness)
        model.rendererLanded(model.window.value.generation)
        model.saveProgress(chapter.id, ChapterProgress.Percent.ofWhole(20))

        model.saveProgress(chapter.id, ChapterProgress.Percent.ofWhole(30))
        advanceUntilIdle()

        harness.progressOf(chapter) shouldBe 3_000L
    }

    @Test
    fun `reopening lands on the spoken paragraph`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()
        harness.saveSpoken(model, opened.id, 0.4)
        advanceUntilIdle()

        val reopened = harness.open(novel, opened.id)
        advanceUntilIdle()

        reopened.window.value.chapters.first().progress shouldBe ChapterProgress.Percent(4_000L)
    }

    /** Both members carry the same chapters, so the stitch draws every one from the member that leads. */
    @Test
    fun `a merged novel whose chapters all come from one source still names it`() = readerTest { harness ->
        val first = harness.novel(harness.source("alpha", "Alpha Source"))
        val second = harness.novel(harness.source("beta", "Beta Source"))
        val opened = harness.chapter(first, 1.0)
        harness.chapter(first, 2.0)
        harness.chapter(second, 1.0)
        harness.chapter(second, 2.0)
        harness.merge(first, second)
        val model = harness.open(first, opened.id)
        advanceUntilIdle()

        model.chapterRows(EnglishChapterTitleWords).first().map { it.subtitle }.distinct() shouldBe
            listOf("Alpha Source")
    }

    /** The source reload failed; the setting change is a different open and reads the download. */
    @Test
    fun `a failed reload from the source does not stop a settings change reading the download`() =
        readerTest { harness ->
            val source = harness.source("src")
            val novel = harness.novel(source)
            val first = harness.chapter(novel, 1.0)
            harness.download(first, "<p>From the download</p>")
            val model = harness.open(novel, first.id)
            advanceUntilIdle()
            source.failing += first.url
            model.reloadChapter(fromSource = true)
            advanceUntilIdle()

            harness.novelPreferences.readerForceLowercase().set(true)
            advanceUntilIdle()

            model.loadState.value shouldBe ReaderLoadState.Idle
        }

    /** Seamless off, so no warm refills the dropped cache and only the open reads the chapter. */
    @Test
    fun `a failed reload from the source does not follow the reader back to that chapter`() = readerTest { harness ->
        harness.novelPreferences.readerSeamlessChapters().set(false)
        val source = harness.source("src")
        val novel = harness.novel(source)
        val first = harness.chapter(novel, 1.0)
        val second = harness.chapter(novel, 2.0)
        harness.download(first, "<p>Chapter one on disk</p>")
        harness.download(second, "<p>Chapter two on disk</p>")
        val model = harness.open(novel, first.id)
        advanceUntilIdle()
        source.failing += first.url
        model.reloadChapter(fromSource = true)
        advanceUntilIdle()

        val _ = model.nextChapter()
        advanceUntilIdle()
        val _ = model.previousChapter()
        advanceUntilIdle()

        model.chapter.value?.html.orEmpty() shouldContain "Chapter one on disk"
    }

    /** The page is saved past the site check the reload is stuck on, so the reopen reads it, not the source. */
    @Test
    fun `a page saved while a reload from the source is stuck opens from the save`() = readerTest { harness ->
        val source = harness.source("src")
        val novel = harness.novel(source)
        val opened = harness.chapter(novel, 1.0)
        val model = harness.open(novel, opened.id)
        advanceUntilIdle()
        source.holding[opened.url] = CompletableDeferred()
        model.reloadChapter(fromSource = true)
        advanceUntilIdle()
        harness.download(opened, "<p>Saved from the page</p>")

        harness.pageSaves.emit(opened.id)
        advanceUntilIdle()

        model.chapter.value?.html.orEmpty() shouldContain "Saved from the page"
    }

    /** The provider maps an emission that can arrive after the session moved to another source's chapter. */
    @Test
    fun `a chapter of another source of a merged novel gets that source's web address`() = readerTest { harness ->
        val first = harness.novel(harness.source("alpha"))
        val second = harness.novel(harness.source("beta"))
        val opened = harness.chapter(first, 1.0)
        val other = harness.chapter(second, 2.0)
        harness.merge(first, second)
        val model = harness.open(first, opened.id)
        advanceUntilIdle()
        val earlier = model.chapter.value!!

        model.open(other.id)
        advanceUntilIdle()

        model.webUrlFor(earlier) shouldBe "https://alpha.example" + opened.url
    }

    /** A chapter read from disk never resolves its source to open, so the web actions resolve it. */
    @Test
    fun `a downloaded chapter gets its source's web address`() = readerTest { harness ->
        val novel = harness.novel(harness.source("alpha"))
        val chapter = harness.chapter(novel, 1.0)
        harness.download(chapter, "<p>Chapter one on disk</p>")
        val model = harness.open(novel, chapter.id)
        advanceUntilIdle()

        model.webUrlFor(model.chapter.value!!) shouldBe "https://alpha.example" + chapter.url
    }

    /** Asked by id, as the failed-chapter actions do, while the session reads the other source's chapter. */
    @Test
    fun `a chapter asked for by id gets its own source's web address`() = readerTest { harness ->
        val first = harness.novel(harness.source("alpha"))
        val second = harness.novel(harness.source("beta"))
        val opened = harness.chapter(first, 1.0)
        val other = harness.chapter(second, 2.0)
        harness.merge(first, second)
        val model = harness.open(first, opened.id)
        advanceUntilIdle()

        model.webUrlOf(other.id) shouldBe "https://beta.example" + other.url
    }

    /** Read before anything is advanced, so it is the seed value a first render would be built with. */
    @Test
    fun `a snippet saved before the reader opens is in its first settings`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val chapter = harness.chapter(novel, 1.0)
        harness.novelPreferences.readerCssSnippets()
            .set(NovelSnippets.encode(listOf(NovelCodeSnippet(title = "t", code = "p { color: red; }"))))

        val model = harness.open(novel, chapter.id)

        model.settings.value.webSnippets.css shouldBe "p { color: red; }"
    }

    @Test
    fun `a setting changed while reading reaches the live settings`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val chapter = harness.chapter(novel, 1.0)
        val model = harness.open(novel, chapter.id)
        advanceUntilIdle()

        harness.novelPreferences.readerTtsKeepInView().set(false)
        advanceUntilIdle()

        model.settings.value.ttsKeepInView shouldBe false
    }

    /** The novel's own orientation is not a preference, so the key comparison cannot see it go unwatched. */
    @Test
    fun `an orientation picked in the reader reaches the live settings`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val chapter = harness.chapter(novel, 1.0)
        val model = harness.open(novel, chapter.id)
        advanceUntilIdle()

        model.setOrientation(ReaderOrientation.LOCKED_LANDSCAPE.flagValue)
        advanceUntilIdle()

        model.settings.value.orientation shouldBe ReaderOrientation.LOCKED_LANDSCAPE.flagValue
    }

    /** The reader sits paused under the in-app browser when its save reloads the chapter. */
    @Test
    fun `a chapter reloaded while the reader is away does not count the time away as read`() =
        readTimeTest { harness, clock ->
            val novel = harness.novel(harness.source("src"))
            val opened = harness.chapter(novel, 1.0)
            val model = harness.open(novel, opened.id)
            model.awaitIdleOn(opened)
            model.saveHistory()
            advanceUntilIdle()
            harness.download(opened, "<p>From the page</p>")
            harness.pageSaves.emit(opened.id)
            model.chapter.first { it?.html.orEmpty().contains("From the page") }
            model.loadState.first { it == ReaderLoadState.Idle }

            clock.advance(1.hours)
            model.restartReadTimer()
            clock.advance(10.minutes)
            model.saveHistory()
            advanceUntilIdle()

            harness.readTimeOf(novel, opened) shouldBe 10.minutes.inWholeMilliseconds
        }

    /** A chapter-text setting reloads the chapter on screen, which is still the same read. */
    @Test
    fun `a chapter reloaded on screen keeps the time read before the reload`() = readTimeTest { harness, clock ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val model = harness.open(novel, opened.id)
        model.awaitIdleOn(opened)
        clock.advance(10.minutes)

        harness.download(opened, "<p>Reloaded</p>")
        model.reloadChapter(fromSource = false)
        model.chapter.first { it?.html.orEmpty().contains("Reloaded") }
        model.loadState.first { it == ReaderLoadState.Idle }
        clock.advance(5.minutes)
        model.saveHistory()
        advanceUntilIdle()

        harness.readTimeOf(novel, opened) shouldBe 15.minutes.inWholeMilliseconds
    }

    @Test
    fun `a chapter opened on screen counts the time it is read`() = readTimeTest { harness, clock ->
        val novel = harness.novel(harness.source("src"))
        val opened = harness.chapter(novel, 1.0)
        val model = harness.open(novel, opened.id)
        model.awaitIdleOn(opened)

        clock.advance(10.minutes)
        model.saveHistory()
        advanceUntilIdle()

        harness.readTimeOf(novel, opened) shouldBe 10.minutes.inWholeMilliseconds
    }

    /** Waits for [chapter] to be the one loaded and its load to have committed. */
    private suspend fun NovelReaderViewModel.awaitIdleOn(chapter: SeededChapter) {
        this.chapter.first { it?.chapterId == chapter.id }
        loadState.first { it == ReaderLoadState.Idle }
    }

    /** [readerTest] with the wall clock the read time is taken from under the test's hand. */
    private fun readTimeTest(block: suspend TestScope.(NovelReaderViewModelHarness, TestClock) -> Unit) =
        readerTest { harness ->
            val clock = TestClock(harness.readingTime)
            mockkObject(Clock.System)
            try {
                every { Clock.System.now() } answers { clock.now }
                block(harness, clock)
            } finally {
                unmockkObject(Clock.System)
            }
        }

    /**
     * As manga's drops its page images: otherwise the chapter's pictures come straight back from the cache.
     * The download holds its pictures inlined, as a real one does, so only the source's text names them.
     */
    @Test
    fun `a reload from the source drops the chapter's cached pictures`() = readerTest { harness ->
        val source = harness.source("src")
        val novel = harness.novel(source)
        val first = harness.chapter(novel, 1.0)
        harness.download(first, """<p><img src="data:image/png;base64,AAAA"></p>""")
        source.texts[first.url] = """<p><img src="https://a.test/plate.png"></p>"""
        val model = harness.open(novel, first.id)
        advanceUntilIdle()

        model.reloadChapter(fromSource = true)
        advanceUntilIdle()

        verify { harness.pictureCache.evict(match { "https://a.test/plate.png" in it }, any(), source.id) }
    }

    /** A text change while a step loads starts that load over, and the step still marks the chapter it left. */
    @Test
    fun `a step overtaken by a text change still marks the chapter it left read`() = readerTest { harness ->
        harness.novelPreferences.readerMarkReadOnSkip().set(true)
        val source = harness.source("src")
        val novel = harness.novel(source)
        val first = harness.chapter(novel, 1.0)
        val second = harness.chapter(novel, 2.0)
        // The neighbour's warm fails, so the step's own load is the next to ask for it.
        source.failing += second.url
        val model = harness.open(novel, first.id)
        advanceUntilIdle()
        model.awaitIdleOn(first)
        model.chapterNeighbours.first { it.next == second.id }
        source.failing -= second.url
        val gate = CompletableDeferred<Unit>()
        source.holding[second.url] = gate
        source.chaptersAsked.clear()

        val _ = model.nextChapter()
        advanceUntilIdle()
        check(second.url in source.chaptersAsked) { "The step never asked for the next chapter" }
        model.setRenderingMode(NovelRenderingMode.WEBVIEW)
        advanceUntilIdle()
        gate.complete(Unit)
        model.awaitIdleOn(second)
        advanceUntilIdle()

        harness.isRead(first) shouldBe true
    }

    @Test
    fun `with Show raw HTML on the chapter reaches the reader as its markup`() = readerTest { harness ->
        harness.novelPreferences.readerShowRawHtml().set(true)
        val source = harness.source("src")
        val novel = harness.novel(source)
        val chapter = harness.chapter(novel, 1.0)
        source.texts[chapter.url] = "<p>Text</p>"
        val model = harness.open(novel, chapter.id)
        advanceUntilIdle()
        model.awaitIdleOn(chapter)

        model.window.value.chapters.single().html shouldContain "&lt;p&gt;Text"
    }

    /** The viewport draws only chapters stamped with its own renderer, so the stamp must name what processed them. */
    @Test
    fun `a renderer switch republishes the chapter processed for the new renderer`() = readerTest { harness ->
        val source = harness.source("src")
        val novel = harness.novel(source)
        val chapter = harness.chapter(novel, 1.0)
        source.texts[chapter.url] = """<p>Text</p><img src="a.png" onerror="run()">"""
        val model = harness.open(novel, chapter.id)
        advanceUntilIdle()
        model.awaitIdleOn(chapter)

        model.setRenderingMode(NovelRenderingMode.WEBVIEW)
        advanceUntilIdle()
        model.awaitIdleOn(chapter)

        val shown = model.window.value.chapters.single()
        shown.renderingMode shouldBe NovelRenderingMode.WEBVIEW
        shown.html shouldNotContain "onerror"
    }

    /** Only the latest pick matters, as in manga: the older write landing last would restore its choice. */
    @Test
    fun `the later of two quick rotation picks is stored on every source of a merged novel`() =
        readerTest { harness ->
            val first = ReaderOrientation.LOCKED_PORTRAIT.flagValue.toLong()
            val later = ReaderOrientation.REVERSE_PORTRAIT.flagValue.toLong()
            val owner = harness.novel(harness.source("alpha"))
            val sibling = harness.novel(harness.source("beta"))
            harness.merge(owner, sibling)
            harness.slowFlagWrite = { id, flag -> id == sibling && flag == first }
            val model = harness.open(owner, harness.chapter(owner, 1.0).id)
            advanceUntilIdle()

            harness.settleAppWrites {
                model.setOrientation(first.toInt())
                model.setOrientation(later.toInt())
            }

            listOf(owner, sibling).map { harness.viewerFlagsOf(it) and ReaderOrientation.MASK.toLong() } shouldBe
                listOf(later, later)
        }

    @Test
    fun `a chapter's picture set as cover becomes the novel's own cover`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"))
        val model = harness.open(novel, harness.chapter(novel, 1.0).id)
        advanceUntilIdle()

        val result = model.setPictureAsCover { byteArrayOf(1, 2, 3) }

        (result to harness.customCovers[novel]?.toList()) shouldBe (SetAsCoverResult.Success to listOf<Byte>(1, 2, 3))
    }

    /** Save pages into separate folders is the manga reader's setting, read by both readers. */
    @Test
    fun `a chapter's picture saves into the novel's own folder when pages save into separate folders`() =
        readerTest { harness ->
            harness.readerPreferences.folderPerManga.set(true)
            val novel = harness.novel(harness.source("src"), title = "A Novel: Part 1")
            val model = harness.open(novel, harness.chapter(novel, 1.0).id)
            advanceUntilIdle()

            model.pictureFolder() shouldBe DiskUtil.buildValidFilename("A Novel: Part 1")
        }

    /** As a manga page's: the cover would go with the entry, so the reader is asked to add it first. */
    @Test
    fun `a picture of a novel outside the library is not made its cover`() = readerTest { harness ->
        val novel = harness.novel(harness.source("src"), inLibrary = false)
        val model = harness.open(novel, harness.chapter(novel, 1.0).id)
        advanceUntilIdle()

        val result = model.setPictureAsCover { byteArrayOf(1) }

        (result to harness.customCovers[novel]) shouldBe (SetAsCoverResult.AddToLibraryFirst to null)
    }

    private class TestClock(private val readingTime: TestTimeSource) {
        @Volatile
        var now: Instant = Instant.fromEpochMilliseconds(1_000_000_000_000L)
            private set

        fun advance(by: Duration) {
            now += by
            readingTime += by
        }
    }
}
