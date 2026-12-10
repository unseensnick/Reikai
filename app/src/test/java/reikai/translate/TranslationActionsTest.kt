package reikai.translate

import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelTranslation
import reikai.domain.novel.interactor.GetNextNovelChapter
import reikai.domain.novel.interactor.NovelGroupChapters
import reikai.domain.novel.interactor.SetNovelViewerFlags
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationSwitch
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationEngine
import reikai.translate.page.MangaQueueSubject
import tachiyomi.domain.manga.model.Manga
import kotlin.time.Instant

/** What the details page's and the library's translation actions do with the chapters a user picked, either type. */
class TranslationActionsTest {

    private val queue = mockk<TranslationQueue>(relaxed = true)
    private val service = mockk<ChapterTranslationService>(relaxed = true) {
        every { translates(any()) } answers { NovelTranslation.ofFlags(firstArg()) == true }
    }
    private val setFlags = mockk<SetNovelViewerFlags>(relaxed = true)
    private val setMangaFlags = mockk<SetMangaViewerFlags>(relaxed = true)
    private var engine: TranslationEngine? = null
    private var backup: TranslationEngine? = null
    private var pageReader: TranslationEngine? = null
    private val preferences = TranslationPreferences(EmittingPreferenceStore())
    private val groupChapters = mockk<GetNextNovelChapter>()

    // Series 1 shown as its original, series 2 translated, of both types
    private val novelOff = Novel.create().copy(id = 1, viewerFlags = NovelTranslation.flagOf(false), url = "/n1")
    private val novelOn = Novel.create().copy(id = 2, viewerFlags = NovelTranslation.flagOf(true), url = "/n2")
    private val mangaOff = Manga.create().copy(id = 1, viewerFlags = TranslationSwitch.flagOf(false), url = "/m1")
    private val mangaOn = Manga.create().copy(id = 2, viewerFlags = TranslationSwitch.flagOf(true), url = "/m2")

    private val novels = NovelQueueSubject(
        chapters = mockk(),
        prepared = mockk(),
        service = service,
        novels = mockk {
            coEvery { getByIds(any()) } answers { listOf(novelOff, novelOn).filter { it.id in firstArg<List<Long>>() } }
        },
        setFlags = setFlags,
        downloads = mockk {
            // Only chapter 10 is on the device
            every { downloadedChapterIds(any<Novel>(), any()) } answers
                { secondArg<List<NovelChapter>>().map { it.id }.filter { it == 10L }.toSet() }
        },
        groupChapters = groupChapters,
    )

    private val manga = MangaQueueSubject(
        context = mockk(),
        mangas = mockk {
            coEvery { getMangaByIds(any()) } answers
                { listOf(mangaOff, mangaOn).filter { it.id in firstArg<List<Long>>() } }
        },
        chapters = mockk(),
        sources = mockk(),
        downloadManager = mockk(),
        downloadProvider = mockk(),
        translator = mockk(),
        runs = mockk(),
        preferences = preferences,
        setFlags = setMangaFlags,
        mergedChapters = mockk(),
    )

    private fun actions(): TranslationActions {
        val engines = object : EngineSelection {
            override fun selected() = engine

            override fun backup() = backup

            override fun engine(role: EngineRole) =
                if (role == EngineRole.IMAGE_READER) pageReader else super.engine(role)
        }
        val planning = TranslationPlanning(preferences, engines, FakeGlossaryRepository(), mockk(relaxed = true))
        return TranslationActions(queue, service, engines, planning, listOf(novels, manga))
    }

    private fun picked(id: Long, seriesId: Long) = PickedChapter(id, seriesId, id, "Chapter $id", "/c$id")

    private fun engine(name: String, charges: Boolean) =
        mockk<TranslationEngine>(relaxed = true, moreInterfaces = arrayOf(ReadsImages::class)) {
            every { chargesPerUse } returns charges
            every { this@mockk.name } returns name
        }

    private suspend fun switchedOn(type: StoredType, id: Long) = when (type) {
        StoredType.NOVELS -> coVerify(exactly = 1) { setFlags.awaitSetTranslation(id, true) }
        else -> coVerify(exactly = 1) { setMangaFlags.awaitSetTranslation(id, true) }
    }

    // A failure falls through to the backup with no tap, so a backup that charges makes Translate ask too; a page
    // reader is asked about first, and only for manga
    @ParameterizedTest(name = "{0}: picked {1}, backup {2}, reader {3}, check readings {4}: {5}, rereads {6}")
    @CsvSource(
        nullValues = ["null"],
        value = [
            "NOVELS, false, false, true, true, null, false",
            "NOVELS, true, false, false, false, Picked, false",
            "NOVELS, false, true, false, false, Backup, false",
            "MANGA, true, false, true, false, Reader, false",
            "MANGA, true, false, true, true, Reader, true",
            "MANGA, true, false, false, true, Picked, false",
        ],
    )
    fun `Translate names the engine that would charge for the type's chapters`(
        type: StoredType,
        picked: Boolean,
        backedUp: Boolean,
        reads: Boolean,
        checks: Boolean,
        named: String?,
        rereads: Boolean,
    ) {
        preferences.enabled().set(true)
        preferences.pageReader().set(TranslationPreferences.PAGE_READER_AI)
        preferences.pageCheckReadings().set(checks)
        engine = engine("Picked", picked)
        backup = engine("Backup", backedUp)
        pageReader = engine("Reader", reads)

        actions().billing(type) shouldBe named?.let { Billing(it, rereads) }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `translating a series shown as its original turns its own switch on, and queues each series' chapters`(
        type: StoredType,
    ) = runTest {
        val _ = actions().translate(type, listOf(picked(10, 1), picked(20, 2)), members = listOf(1L, 2L))

        switchedOn(type, 1)
        coVerify { queue.enqueue(EntryId.of(type, 1), listOf(10L to 10L), asked = true) }
        coVerify { queue.enqueue(EntryId.of(type, 2), listOf(20L to 20L), asked = true) }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `translating again renews the chapter where it is kept, deleting nothing, and queues it`(type: StoredType) =
        runTest {
            val _ = actions().translateAgain(type, listOf(picked(10, 2)), members = listOf(2L))

            coVerify {
                service.renew(match { it.single().key == ChapterKey(type, 10) && it.single().chapterUrl == "/c10" })
            }
            coVerify(exactly = 0) { service.forgetTranslated(any()) }
            coVerify { queue.enqueue(EntryId.of(type, 2), listOf(10L to 10L), asked = true) }
        }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `deleting a translation takes the chapter off the queue too`(type: StoredType) = runTest {
        val _ = actions().delete(type, listOf(picked(10, 2)))

        coVerify { queue.dequeue(listOf(ChapterKey(type, 10L))) }
    }

    // Novels only: manga offers its chapters on the device alone, so has no online half to count
    @Test
    fun `a merged novel series counts its one unified list, not every source's copy`() = runTest {
        val shown = listOf(chapter(10, 1), chapter(11, 1))
        coEvery { groupChapters.groupChapters(1) } returns
            NovelGroupChapters(chapters = shown, pooledChapters = shown + listOf(chapter(20, 2), chapter(21, 2)))

        val split = actions().chapters(StoredType.NOVELS, listOf(1L))

        (split.downloaded.map { it.id } to split.notDownloaded.map { it.id }) shouldBe (listOf(10L) to listOf(11L))
    }

    private fun chapter(id: Long, novelId: Long) = NovelChapter(
        id = id, novelId = novelId, url = "/c$id", name = "Chapter $id", read = false, bookmark = false,
        lastTextProgress = 0L, chapterNumber = id.toDouble(), sourceOrder = id,
        dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null, page = "", scanlator = null,
    )
}
