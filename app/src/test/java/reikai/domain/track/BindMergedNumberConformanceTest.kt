package reikai.domain.track

import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.Tracker
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.library.StoredType
import reikai.domain.novel.interactor.AddNovelTrack
import reikai.domain.novel.model.NovelChapter
import tachiyomi.domain.chapter.model.Chapter
import kotlin.time.Instant

/**
 * Binding a tracker from a merged series' source that numbers its own way sends the number every later push sends,
 * the leading source's. Here the source's chapter 1 is the series' chapter 101.
 */
class BindMergedNumberConformanceTest {

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a bind sends the series' number for the chapters read`(type: StoredType) = runTest {
        val sent = mutableListOf<Int>()
        val tracker = mockk<Tracker>(relaxed = true) {
            coEvery { setRemoteLastChapterRead(any(), any()) } answers {
                sent += secondArg<Int>()
                Unit
            }
        }
        val item = Track.create(1L).apply {
            title = "Series"
            manga_id = ENTRY
        }

        when (type) {
            StoredType.MANGA -> AddTracks(
                upsertTrack = mockk(relaxed = true),
                syncChapterProgressWithTrack = mockk(relaxed = true),
                getChaptersByMangaId = mockk {
                    coEvery { await(ENTRY) } returns
                        listOf(Chapter.create().copy(id = 1L, mangaId = ENTRY, chapterNumber = 1.0, read = true))
                },
                getHistory = mockk { coEvery { await(ENTRY) } returns emptyList() },
                autoBindTrackers = mockk(),
                getTracks = mockk { coEvery { await(ENTRY) } returns emptyList() },
                trackedNumber = mockk { coEvery { ofManga(any()) } returns listOf(101.0) },
            ).bind(tracker, item, ENTRY)
            StoredType.NOVELS -> {
                val _ = AddNovelTrack(
                    upsertNovelTrack = mockk(relaxed = true),
                    getNovelTracks = mockk { coEvery { await(ENTRY) } returns emptyList() },
                    novelTrackUpdater = mockk(relaxed = true) {
                        coEvery { backfillLastChapterRead(any(), any(), any()) } answers {
                            sent += thirdArg<Int>()
                            Unit
                        }
                    },
                    novelChapterRepository = mockk {
                        coEvery { getByNovelId(ENTRY) } returns listOf(readNovelChapter())
                    },
                    novelHistoryRepository = mockk { coEvery { getHistoryByNovelId(ENTRY) } returns emptyList() },
                    trackedNumber = mockk { coEvery { ofNovels(any()) } returns listOf(101.0) },
                ).bind(tracker, item, ENTRY)
            }
        }

        sent shouldBe listOf(101)
    }

    private fun readNovelChapter() = NovelChapter(
        id = 1L, novelId = ENTRY, url = "c1", name = "Chapter 1", read = true, bookmark = false, lastTextProgress = 0,
        chapterNumber = 1.0, sourceOrder = 0,
        dateFetch = Instant.fromEpochMilliseconds(
            0,
        ),
        dateUpload = null, page = "",
    )

    private companion object {
        const val ENTRY = 7L
    }
}
