package reikai.data.notification

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import reikai.data.recovery.pendingLaunch
import reikai.domain.entry.EntryId
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.presentation.reader.EXTRA_SOURCE_SCOPED
import reikai.presentation.reader.readEntryId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import kotlin.time.Instant

@RunWith(ParameterizedRobolectricTestRunner::class)
class ChapterNoticeTest(private val scenario: String) {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val manga = Manga.create().copy(id = 1L, source = 11L, url = "series")
    private val novel = Novel.create().copy(id = 1L, source = "11", url = "series")
    private val chapter = Chapter.create().copy(id = 4L, mangaId = manga.id, url = "old")
    private val text = NovelChapter(
        id = 4L, novelId = novel.id, url = "old", name = "Chapter", read = false, bookmark = false,
        lastTextProgress = 0L, chapterNumber = 1.0, sourceOrder = 0L,
        dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null, page = "",
    )
    private val mangas = mockk<MangaRepository>()
    private val chapters = mockk<ChapterRepository>()
    private val novels = mockk<NovelRepository>()
    private val texts = mockk<NovelChapterRepository>()
    private val resolver = ChapterNotice(GetManga(mangas), chapters, novels, texts)

    private fun notice(series: String = "series", url: String = "old"): Intent {
        val comic = manga.copy(url = series)
        val book = novel.copy(url = series)
        val pages = chapter.copy(url = url)
        val prose = text.copy(url = url)
        val pending = with(NotificationReceiver.Companion) {
            when (scenario) {
                "manga read" -> markAsReadPendingBroadcast(app, comic, arrayOf(pages), 10)
                "manga download" -> downloadChaptersPendingBroadcast(app, comic, arrayOf(pages), 10)
                "manga open" -> openChapterPendingActivity(app, comic, pages)
                "novel read" -> markNovelAsReadPendingBroadcast(app, book, listOf(prose), 10)
                "novel download" -> downloadNovelChaptersPendingBroadcast(app, book, listOf(prose), 10)
                "novel open" -> openNovelChapterPendingActivity(app, book, prose)
                else -> error(scenario)
            }
        }
        val posted = shadowOf(pending).savedIntent
        if (!scenario.endsWith("open")) return posted
        posted.component?.className shouldBe OpenChapterNoticeActivity::class.java.name
        return requireNotNull(pendingLaunch(app, OpenChapterNoticeActivity::class.java, posted))
    }

    private suspend fun Intent.resolved(
        owner: Long = 1L,
        source: Long = 11L,
        series: String = "series",
        url: String = "old",
        replaced: Boolean = false,
    ): Long? {
        coEvery { mangas.getMangaById(1L) } returns manga.copy(source = source, url = series)
        coEvery { novels.getById(1L) } returns novel.copy(source = source.toString(), url = series)
        val later = Instant.fromEpochMilliseconds(123_456L)
        val pages = chapter.copy(mangaId = owner, url = url, dateFetch = if (replaced) later else chapter.dateFetch)
        val prose = text.copy(novelId = owner, url = url, dateFetch = if (replaced) later else text.dateFetch)
        coEvery { chapters.getChapterByMangaId(1L) } returns listOf(pages)
        coEvery { texts.getByNovelId(1L) } returns listOf(prose)
        return when (scenario) {
            "manga open", "novel open" -> resolver.reader(app, this)?.let {
                it.readEntryId() shouldBe if (scenario == "manga open") EntryId.Manga(1L) else EntryId.Novel(1L)
                it.getBooleanExtra(EXTRA_SOURCE_SCOPED, false) shouldBe true
                it.getLongExtra("chapter", -1L)
            }
            "manga read", "manga download" -> resolver.manga(this)?.second?.single()?.id
            else -> resolver.novel(this)?.single()?.id
        }
    }

    @Test
    fun `a posted notice survives only while both addresses still match`() = runTest {
        val posted = notice()
        posted.filterEquals(notice(series = "replacement")) shouldBe false
        posted.filterEquals(notice(url = "new")) shouldBe false

        posted.resolved() shouldBe 4L
        posted.resolved(replaced = true) shouldBe null
        posted.resolved(owner = 2L) shouldBe null
        posted.resolved(url = "new") shouldBe null
        posted.resolved(series = "replacement") shouldBe null
        posted.resolved(source = 12L) shouldBe null
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun actions() = listOf(
            "manga read",
            "manga download",
            "manga open",
            "novel read",
            "novel download",
            "novel open",
        )
            .map { arrayOf<Any>(it) }
    }
}
