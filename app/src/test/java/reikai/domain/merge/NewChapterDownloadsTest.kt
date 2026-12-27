package reikai.domain.merge

import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.model.Download
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.library.StoredType
import reikai.domain.library.contentType
import reikai.domain.novel.NovelPreferences
import reikai.novel.download.NovelDownload
import reikai.novel.download.NovelDownloadCache
import reikai.novel.download.NovelDownloadManager
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.domain.download.service.DownloadPreferences

/** What an automatic download fetches of a merge group's new chapters, for both content types. */
class NewChapterDownloadsTest {

    private data class Row(val entry: Long, val id: Long)

    /** Group 7 over entries 1 and 2: chapters 10 and 20 are one merged chapter, 11 is another. */
    private val stitch = listOf(
        ChapterUnit(chapterId = 10, unit = 0, copyOrder = 0),
        ChapterUnit(chapterId = 20, unit = 0, copyOrder = 1),
        ChapterUnit(chapterId = 11, unit = 1, copyOrder = 0),
    )
    private val onDisk = mutableSetOf<Long>()
    private val read = mutableSetOf<Long>()
    private var unreadOnly = false
    private val queued = mutableMapOf<Long, Download.State>()

    private fun copyRow(named: Long, unit: ChapterUnit) =
        ChapterCopyRow(named, unit, "Title", "1", "Chapter", null, unit.chapterId.toString())

    private suspend fun fetched(type: StoredType, vararg rows: Row, mergingOn: Boolean = true): List<Long> {
        val managers = TestMergeManagers(mapOf(type.contentType to mapOf(1L to 7L, 2L to 7L)), mergingOn)
        val units = mockk<MergedChapterUnitRepository> {
            // As stored: a new chapter is in no stitch, so read on no other source, until its group is rebuilt.
            var stitched = false
            coEvery { getStitch(type.contentType, 7L) } answers {
                stitched = true
                stitch
            }
            coEvery { getReadAsMerged(type.contentType, any()) } answers {
                secondArg<Collection<Long>>().filterTo(HashSet()) { stitched && it in read }
            }
            every { getCopiesAsFlow(type.contentType, any()) } answers {
                val named = secondArg<Collection<Long>>()
                flowOf(
                    named.mapNotNull { id -> stitch.find { it.chapterId == id } }.associate { own ->
                        own.chapterId to stitch.filter { it.unit == own.unit }.map { copyRow(own.chapterId, it) }
                    },
                )
            }
        }
        val mangaDownloads = mockk<DownloadManager> {
            every { isChapterDownloaded(any(), any(), any(), any(), any()) } answers {
                thirdArg<String>().toLong() in onDisk
            }
            every { getQueuedDownloadOrNull(any()) } answers {
                queued[firstArg()]?.let { state -> mockk { every { status } returns state } }
            }
        }
        val novelCache = mockk<NovelDownloadCache> {
            every { isChapterDownloaded(any(), any(), any(), any()) } answers { arg<String>(3).toLong() in onDisk }
        }
        val novelQueue = queued.map { (id, state) ->
            mockk<NovelDownload> {
                every { chapterId } returns id
                every { this@mockk.state } returns
                    if (state == Download.State.ERROR) NovelDownload.State.ERROR else NovelDownload.State.QUEUE
            }
        }
        val novelDownloads = mockk<NovelDownloadManager> { every { queueState } returns MutableStateFlow(novelQueue) }
        val store = InMemoryPreferenceStore(
            sequenceOf("download_new_unread_chapters_only", "novel_download_new_unread_chapters_only")
                .map { InMemoryPreference(it, unreadOnly, false) },
        )
        return NewChapterDownloads(
            ReconcileMergedChapters(units, stitchers = emptySet()),
            managers.manga,
            managers.novel,
            units,
            mangaDownloads,
            { novelCache },
            { novelDownloads },
            DownloadPreferences(store),
            NovelPreferences(store),
        ).among(type, rows.toList(), { it.entry }, { it.id }).map { it.id }
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a chapter another source has on the device is not fetched again`(type: StoredType) = runTest {
        onDisk += 10L

        fetched(type, Row(2, 20), Row(1, 11)) shouldBe listOf(11L)
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a chapter another source is already downloading is not fetched again`(type: StoredType) = runTest {
        queued[10L] = Download.State.QUEUE

        fetched(type, Row(2, 20)) shouldBe emptyList()
    }

    /** Nothing says the failed one will ever arrive, so the other source is what may still supply it. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a chapter whose other copy failed to download is fetched`(type: StoredType) = runTest {
        queued[10L] = Download.State.ERROR

        fetched(type, Row(2, 20)) shouldBe listOf(20L)
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a chapter two sources publish together is fetched once`(type: StoredType) = runTest {
        fetched(type, Row(1, 10), Row(2, 20)) shouldBe listOf(10L)
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a chapter read on another source is left out when read ones are skipped`(type: StoredType) = runTest {
        read += 20L
        unreadOnly = true

        fetched(type, Row(2, 20), Row(1, 11)) shouldBe listOf(11L)
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a chapter read on another source is fetched when read ones are not skipped`(type: StoredType) = runTest {
        read += 20L

        fetched(type, Row(2, 20)) shouldBe listOf(20L)
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `with merging off each entry fetches its own`(type: StoredType) = runTest {
        onDisk += 10L

        fetched(type, Row(2, 20), mergingOn = false) shouldBe listOf(20L)
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an entry in no group keeps every chapter`(type: StoredType) = runTest {
        fetched(type, Row(3, 30), Row(3, 31)) shouldBe listOf(30L, 31L)
    }
}
