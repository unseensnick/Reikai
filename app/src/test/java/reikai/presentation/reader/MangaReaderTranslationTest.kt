package reikai.presentation.reader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.novel.translate.TranslatedChapter
import reikai.novel.translate.TranslationCaller
import reikai.novel.translate.TranslationProgress
import reikai.novel.translate.TranslationStatus
import reikai.novel.translate.engine.TranslationFailure
import reikai.novel.translate.engine.TranslationResult
import reikai.translate.page.MangaPageTranslator
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

/** A manga chapter's pages drawn translated as their translations land, and as originals again after a reset. */
class MangaReaderTranslationTest {

    private val run = MangaPageTranslator.Plan.Run(
        TranslatedChapter(reikai.domain.entry.EntryId.Manga(1), 7, "2", "T", "C", "/c"),
        "ja",
        "en",
        "Engine",
        "",
        "decision",
    )

    private fun chapter(pages: Int): ReaderChapter = ReaderChapter(Chapter.create().copy(id = 7)).also { chapter ->
        val list = (0 until pages).map { index ->
            ReaderPage(index, stream = { byteArrayOf(index.toByte()).inputStream() }).apply {
                this.chapter = chapter
                status = Page.State.Ready
            }
        }
        chapter.state = ReaderChapter.State.Loaded(list)
    }

    private fun translator(kept: Map<Int, ByteArray>, modelsReady: Boolean = true) = mockk<MangaPageTranslator> {
        coEvery { plan(any(), any()) } returns run
        every { modelsReady() } returns modelsReady
        coEvery { finished(any(), any(), any(), any()) } returns Unit
        every { session() } returns mockk()
        coEvery { stored(run, any(), any()) } answers { kept[secondArg()] }
        coEvery { translate(run, any(), any(), any()) } coAnswers {
            val pages = secondArg<List<Pair<Int, suspend () -> ByteArray>>>()
            val done = arg<suspend (Int, ByteArray) -> Unit>(3)
            pages.forEach { (index, _) -> done(index, byteArrayOf(9, index.toByte())) }
            null
        }
    }

    @Test
    fun `a page already kept is drawn translated at once, and its original again after a reset`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translation =
            MangaReaderTranslation(scope, translator(mapOf(0 to byteArrayOf(5))), StandardTestDispatcher(testScheduler))
        val chapter = chapter(pages = 1)
        val arrived = mutableListOf<PageId>()
        scope.launch { translation.arrived.collect { arrived += it } }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        val shown = translation.image(chapter.pages!!.single())?.toList()
        translation.reset()
        advanceUntilIdle()

        (shown to translation.image(chapter.pages!!.single())) shouldBe (listOf<Byte>(5) to null)
        arrived shouldBe listOf(PageId(7, 0), PageId(7, 0))
        scope.cancel()
    }

    @Test
    fun `pages not kept yet are translated in the background and counted as they land`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translation = MangaReaderTranslation(scope, translator(emptyMap()), StandardTestDispatcher(testScheduler))
        val chapter = chapter(pages = 3)

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        val shown = chapter.pages!!.map { page -> translation.image(page)?.toList() }
        shown shouldBe (0 until 3).map { listOf<Byte>(9, it.toByte()) }
        translation.progress.value shouldBe mapOf(7L to TranslationProgress(3, 3))
        scope.cancel()
    }

    @ParameterizedTest(name = "engine charges {0}, {1} of 2 pages drawn: {2}")
    @CsvSource("false, 2, true", "false, 1, ''", "true, 2, false", "true, 1, ''")
    fun `a chapter drawn translated whole is recorded once, its name read only as far as it was asked`(
        paid: Boolean,
        drawn: Int,
        recordedAs: String,
    ) = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val planned = run.copy(paid = paid)
        val recorded = mutableListOf<Boolean>()
        // Unasked under a charging engine, so only the pages already kept are drawn; otherwise the engine draws them
        val translator = translator(emptyMap()).apply {
            coEvery { plan(any(), any()) } returns planned
            coEvery { stored(planned, any(), any()) } answers
                { byteArrayOf(5).takeIf { paid && secondArg<Int>() < drawn } }
            coEvery { translate(planned, any(), any(), any()) } coAnswers {
                val done = arg<suspend (Int, ByteArray) -> Unit>(3)
                secondArg<List<Pair<Int, suspend () -> ByteArray>>>().filter { it.first < drawn }
                    .forEach { (index, _) -> done(index, byteArrayOf(9)) }
                null
            }
            coEvery { finished(planned, any(), any(), any()) } answers
                { recorded += thirdArg<TranslationCaller>().canTranslate }
        }
        val translation = MangaReaderTranslation(scope, translator, StandardTestDispatcher(testScheduler))

        translation.follow(listOf(chapter(pages = 2))) { Manga.create() }
        advanceUntilIdle()

        recorded shouldBe listOfNotNull(recordedAs.toBooleanStrictOrNull())
        scope.cancel()
    }

    @Test
    fun `with the page models missing the chapter waits on their download and no page is read`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translator = translator(emptyMap(), modelsReady = false)
        val translation = MangaReaderTranslation(scope, translator, StandardTestDispatcher(testScheduler))

        translation.follow(listOf(chapter(pages = 1))) { Manga.create() }
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING)
        coVerify(exactly = 0) { translator.stored(any(), any(), any()) }
        scope.cancel()
    }

    @Test
    fun `an engine that charges draws only kept pages until Translate, then reads the rest`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val paid = run.copy(paid = true)
        val translator = translator(mapOf(0 to byteArrayOf(5))).apply {
            coEvery { plan(any(), any()) } returns paid
            coEvery { stored(paid, any(), any()) } answers { if (secondArg<Int>() == 0) byteArrayOf(5) else null }
            coEvery { translate(paid, any(), any(), any()) } coAnswers {
                secondArg<List<Pair<Int, suspend () -> ByteArray>>>().forEach { (index, _) ->
                    arg<suspend (Int, ByteArray) -> Unit>(3)(index, byteArrayOf(9))
                }
                null
            }
        }
        val translation = MangaReaderTranslation(scope, translator, StandardTestDispatcher(testScheduler))
        val chapter = chapter(pages = 2)

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        val before = translation.statusOf(7).first() to chapter.pages!!.map { translation.image(it) != null }
        translation.ask(7)
        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        before shouldBe (TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED) to listOf(true, false))
        chapter.pages!!.map { translation.image(it) != null } shouldBe listOf(true, true)
        scope.cancel()
    }

    @Test
    fun `an engine that charges offers Translate before an online chapter's pages have loaded`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val paid = run.copy(paid = true)
        val translator = translator(emptyMap()).apply { coEvery { plan(any(), any()) } returns paid }
        val translation = MangaReaderTranslation(scope, translator, StandardTestDispatcher(testScheduler))
        // Online pages load only as the reader nears them, so this one is still queued
        val chapter = chapter(pages = 1).apply { pages!!.single().status = Page.State.Queue }

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe TranslationStatus.Original(TranslationStatus.Reason.NOT_ASKED)
        scope.cancel()
    }

    @Test
    fun `each chapter of a merged series is planned under its own member, as the queue plans it`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val planned = mutableListOf<Long>()
        val translator = translator(emptyMap()).apply {
            coEvery { plan(any(), any()) } answers {
                planned += firstArg<Manga>().id
                MangaPageTranslator.Plan.Skip(TranslationStatus.Off)
            }
        }
        val translation = MangaReaderTranslation(scope, translator, StandardTestDispatcher(testScheduler))
        val chapters = listOf(memberChapter(id = 7, mangaId = 1), memberChapter(id = 8, mangaId = 2))

        translation.follow(chapters) { Manga.create().copy(id = it.chapter.mangaId) }
        advanceUntilIdle()

        planned.sorted() shouldBe listOf(1L, 2L)
        scope.cancel()
    }

    private fun memberChapter(id: Long, mangaId: Long) =
        ReaderChapter(Chapter.create().copy(id = id, mangaId = mangaId))

    @Test
    fun `a batch the engine fails shows the chapter failed, with its reason, and no longer counted`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val translator = translator(emptyMap()).apply {
            coEvery { translate(run, any(), any(), any()) } throws
                TranslationFailure("timeout", TranslationResult.ErrorCode.NETWORK_ERROR)
        }
        val translation = MangaReaderTranslation(scope, translator, StandardTestDispatcher(testScheduler))

        translation.follow(listOf(chapter(pages = 2))) { Manga.create() }
        advanceUntilIdle()

        translation.statusOf(7).first() shouldBe
            TranslationStatus.Original(
                TranslationStatus.Reason.ENGINE_FAILED,
                TranslationResult.ErrorCode.NETWORK_ERROR,
            )
        translation.progress.value shouldBe emptyMap()
        scope.cancel()
    }

    @Test
    fun `a batch still running when the original is asked for lands nothing after it`() = runTest {
        val scope = CoroutineScope(coroutineContext + Job())
        val gate = CompletableDeferred<Unit>()
        val translator = translator(emptyMap()).apply {
            coEvery { translate(run, any(), any(), any()) } coAnswers {
                gate.await()
                arg<suspend (Int, ByteArray) -> Unit>(3)(0, byteArrayOf(9))
                null
            }
        }
        val translation = MangaReaderTranslation(scope, translator, StandardTestDispatcher(testScheduler))
        val chapter = chapter(pages = 1)

        translation.follow(listOf(chapter)) { Manga.create() }
        advanceUntilIdle()
        translation.reset()
        gate.complete(Unit)
        advanceUntilIdle()

        translation.image(chapter.pages!!.single()) shouldBe null
        scope.cancel()
    }
}
