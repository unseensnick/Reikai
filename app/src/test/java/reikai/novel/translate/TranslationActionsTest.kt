package reikai.novel.translate

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelTranslation
import reikai.domain.novel.interactor.GetNextNovelChapter
import reikai.domain.novel.interactor.NovelGroupChapters
import reikai.domain.novel.interactor.SetNovelViewerFlags
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.novel.translate.engine.EngineSelection
import reikai.novel.translate.engine.TranslationEngine
import kotlin.time.Instant

/** What the details page's and the library's translation actions do with the chapters a user picked. */
class TranslationActionsTest {

    private val off = Novel.create().copy(id = 1, viewerFlags = NovelTranslation.flagOf(false))
    private val on = Novel.create().copy(id = 2, viewerFlags = NovelTranslation.flagOf(true))
    private val queue = mockk<TranslationQueue>(relaxed = true)
    private val service = mockk<ChapterTranslationService>(relaxed = true) {
        every { translates(any()) } answers { NovelTranslation.ofFlags(firstArg()) == true }
    }
    private val setFlags = mockk<SetNovelViewerFlags>(relaxed = true)
    private var engine: TranslationEngine? = null
    private val groupChapters = mockk<GetNextNovelChapter>()

    private fun actions() = TranslationActions(
        queue = queue,
        service = service,
        novels = mockk {
            coEvery { getByIds(any()) } answers
                { listOf(off, on).filter { it.id in firstArg<List<Long>>() } }
        },
        chapters = mockk(),
        setFlags = setFlags,
        downloads = mockk {
            // Only chapter 10 is on the device
            every { downloadedChapterIds(any<Novel>(), any()) } answers
                { secondArg<List<NovelChapter>>().map { it.id }.filter { it == 10L }.toSet() }
        },
        engines = object : EngineSelection {
            override fun selected() = engine
        },
        groupChapters = groupChapters,
    )

    private fun chapter(id: Long, novelId: Long) = NovelChapter(
        id = id, novelId = novelId, url = "/c$id", name = "Chapter $id", read = false, bookmark = false,
        lastTextProgress = 0L, chapterNumber = id.toDouble(), sourceOrder = id,
        dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null, page = "", scanlator = null,
    )

    @ParameterizedTest(name = "bills {0}, {1} chapters: asks {2}")
    @CsvSource("true, 51, true", "true, 50, false", "false, 500, false")
    fun `only an engine that bills asks first, and only past the limit`(bills: Boolean, count: Int, asks: Boolean) {
        engine = mockk {
            every { chargesPerUse } returns bills
            every { name } returns "Engine"
        }

        actions().asksFirst(count) shouldBe asks
    }

    @Test
    fun `translating a novel shown as its original turns its own switch on, leaving one that translates`() = runTest {
        val _ = actions().translate(listOf(chapter(10, 1), chapter(20, 2)))

        coVerify(exactly = 1) { setFlags.awaitSetTranslation(any(), true) }
        coVerify { setFlags.awaitSetTranslation(1, true) }
    }

    @Test
    fun `translating again deletes the old translation before the chapter is queued`() = runTest {
        val picked = listOf(chapter(10, 2))

        val _ = actions().retranslate(picked)

        coVerifyOrder {
            service.forget(picked)
            queue.enqueue(EntryId.Novel(2), listOf(10L to 10L))
        }
    }

    @Test
    fun `a merged series counts its one unified list, not every source's copy`() = runTest {
        val shown = listOf(chapter(10, 1), chapter(11, 1))
        coEvery { groupChapters.groupChapters(1) } returns
            NovelGroupChapters(chapters = shown, pooledChapters = shown + listOf(chapter(20, 2), chapter(21, 2)))

        val split = actions().chaptersOf(listOf(1L))

        (split.downloaded.map { it.id } to split.notDownloaded.map { it.id }) shouldBe (listOf(10L) to listOf(11L))
    }

    @Test
    fun `deleting a translation takes the chapter off the queue too`() = runTest {
        val picked = listOf(chapter(10, 2))

        val _ = actions().delete(picked)

        coVerify { queue.dequeue(listOf(ChapterKey(StoredType.NOVELS, 10L))) }
    }
}
