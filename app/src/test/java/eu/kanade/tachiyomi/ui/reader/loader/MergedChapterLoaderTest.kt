package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.util.resetVirtualDispatchers
import reikai.util.restubDefaultDispatcher
import reikai.util.virtualDispatchers
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.util.concurrent.atomic.AtomicInteger

class MergedChapterLoaderTest {

    private val fetches = AtomicInteger()
    private val gate = CompletableDeferred<Unit>()
    private val orphaned = mutableListOf<Long>()
    private val chapter = ReaderChapter(Chapter.create().copy(id = 5L, mangaId = 1L))

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
        mockkConstructor(ChapterLoader::class)
        coEvery { anyConstructed<ChapterLoader>().loadChapter(any(), any()) } coAnswers {
            fetches.incrementAndGet()
            firstArg<ReaderChapter>().pageLoader = mockk(relaxed = true)
            gate.await()
            firstArg<ReaderChapter>().state = ReaderChapter.State.Loaded(emptyList())
        }
        restubDefaultDispatcher()
    }

    @AfterEach
    fun tearDown() {
        unmockkConstructor(ChapterLoader::class)
        resetVirtualDispatchers()
    }

    private fun loader(scope: CoroutineScope) = MergedChapterLoader(
        context = mockk(relaxed = true),
        downloadManager = mockk(relaxed = true),
        downloadProvider = mockk(relaxed = true),
        chapterCache = mockk(relaxed = true),
        appScope = scope,
        canLoadAhead = { true },
        readerPreferences = mockk(relaxed = true),
        isBeingRead = { false },
        mangaById = mapOf(1L to Manga.create().copy(id = 1L)),
        sourceManager = mockk { coEvery { getOrStub(any()) } returns mockk(relaxed = true) },
        scope = scope,
        onOrphaned = { orphaned += it.chapter.id },
    )

    @Test
    fun `a step and a preload of one chapter make one fetch`() = runTest {
        val loader = loader(this)
        launch { loader.loadChapter(chapter) }
        launch { loader.loadChapter(chapter) }
        advanceUntilIdle()

        gate.complete(Unit)
        advanceUntilIdle()

        fetches.get() shouldBe 1
    }

    @Test
    fun `a waiter cancelled leaves the fetch running for the other`() = runTest {
        val loader = loader(this)
        val preload = launch { loader.loadChapter(chapter) }
        var stepLanded = false
        launch {
            loader.loadChapter(chapter)
            stepLanded = true
        }
        advanceUntilIdle()

        preload.cancel()
        gate.complete(Unit)
        advanceUntilIdle()

        stepLanded shouldBe true
    }

    @Test
    fun `a fetch every caller stopped waiting on is handed on`() = runTest {
        val loader = loader(this)
        val preload = launch { loader.loadChapter(chapter) }
        advanceUntilIdle()

        preload.cancel()
        gate.complete(Unit)
        advanceUntilIdle()

        orphaned shouldBe listOf(5L)
    }

    @Test
    fun `a chapter let go of while its fetch ran is not left marked loaded`() = runTest {
        val loader = loader(this)
        chapter.ref()
        val preload = launch { loader.loadChapter(chapter) }
        advanceUntilIdle()

        preload.cancel()
        chapter.unref()
        gate.complete(Unit)
        advanceUntilIdle()

        chapter.state shouldBe ReaderChapter.State.Wait
    }

    @Test
    fun `a chapter let go of while its fetch ran is loaded again for whoever waits`() = runTest {
        val loader = loader(this)
        chapter.ref()
        launch { loader.loadChapter(chapter) }
        advanceUntilIdle()

        chapter.unref()
        gate.complete(Unit)
        advanceUntilIdle()

        (chapter.pageLoader != null && chapter.state is ReaderChapter.State.Loaded) shouldBe true
    }
}
