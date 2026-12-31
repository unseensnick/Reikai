package eu.kanade.tachiyomi.data.track.novelupdates

import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import mihon.app.di.AppBindings
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.data.track.trackerTestDependencies
import reikai.domain.chapter.ChapterMatch
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.interactor.GetNovelTracks
import reikai.domain.novel.model.NovelChapter
import reikai.domain.track.TrackedChapterNumber
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import java.io.IOException
import kotlin.time.Instant

/**
 * A NovelUpdates push against a fake site. Source A (chapters 1 to 4) and source B (1 to 10) are one
 * merge group with tracker sharing off, so A's track hears only A.
 */
class NovelUpdatesPushTest {

    private lateinit var tracker: NovelUpdates
    private var extraReads = emptyList<NovelChapter>()

    private val askedFor = mutableListOf<String>()
    private val bookmarked = mutableListOf<String?>()

    /** The note read answers 400, as the site did on device for a series being bound. */
    private var notesRefused = false

    /** The note read succeeds but answers something that is not a note. */
    private var notesUnreadable = false

    private fun chapter(novelId: Long, number: Int) = NovelChapter(
        id = novelId * 1000 + number, novelId = novelId, url = "", name = "", read = true, bookmark = false,
        lastTextProgress = 0L, chapterNumber = number.toDouble(), sourceOrder = number.toLong(),
        dateFetch = Instant.fromEpochMilliseconds(0L),
        dateUpload = null, page = "",
    )

    private fun releaseRow(number: Int) =
        """<li class="sp_li_chp"><a href="//www.novelupdates.com/group/g/"></a>""" +
            """<a href="//www.novelupdates.com/extnu/${10 + number}/">Chapter $number</a></li>"""

    // The note reads progress 5 (plus WordPress's trailing 0), chapters 4, 6 and 7 are posted, every write lands.
    private val site = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val form = request.body as? FormBody
        val action = form?.let { f -> (0 until f.size).firstOrNull { f.name(it) == "action" }?.let(f::value) }
        askedFor += action ?: request.url.encodedPath
        if (request.url.encodedPath == "/readinglist_update.php") bookmarked += request.url.queryParameter("rid")
        val refused = action == "wi_notestagsfic" && notesRefused
        val body = when (action) {
            "wi_notestagsfic" -> if (notesUnreadable) "<html>not a note</html>" else NOTE
            "nd_getchapters" -> "<ol>${releaseRow(4)}${releaseRow(6)}${releaseRow(7)}</ol>"
            else -> ""
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(if (refused) 400 else 200).message(if (refused) "Bad Request" else "OK")
            .body(body.toResponseBody("text/html".toMediaType())).build()
    }.build()

    private fun track(progress: Double) = Track.create(TrackerManager.NOVELUPDATES).apply {
        manga_id = SOURCE_A
        remote_id = 99L
        title = "Series"
        status = NovelUpdates.READING
        last_chapter_read = progress
    }

    @BeforeEach
    fun setUp() {
        val mergeManager = mockk<NovelMergeManager> {
            every { relatedIdsChanges() } returns emptyFlow()
            coEvery { computeRelatedIds(SOURCE_A) } returns longArrayOf(SOURCE_A, SOURCE_B)
            coEvery { relatedIdsList(SOURCE_A) } returns listOf(SOURCE_A, SOURCE_B)
        }
        val chapters = mockk<NovelChapterRepository> {
            coEvery { getByNovelIds(any()) } answers {
                val current =
                    (1..4).map { chapter(SOURCE_A, it) } + extraReads + chapter(SOURCE_A, 5).copy(read = false)
                mapOf(SOURCE_A to current, SOURCE_B to (1..10).map { chapter(SOURCE_B, it) })
                    .filterKeys { it in firstArg<List<Long>>() }
            }
        }
        val sharingOff = ReikaiLibraryPreferences(
            InMemoryPreferenceStore(sequenceOf(InMemoryPreference("sync_tracker_links_grouped", false, true))),
        )
        val numbers = TrackedChapterNumber(
            mockk(),
            emptySet(),
            mockk(),
            mockk { coEvery { groupIdOf(any()) } returns null },
            mockk(),
            chapters,
            sharingOff,
        )
        tracker = NovelUpdates(
            trackerTestDependencies(
                network = mockk<NetworkHelper>(relaxed = true) { every { client } returns site },
                preferences = InMemoryPreferenceStore(
                    sequenceOf(InMemoryPreference("novelupdates_unread_push", true, false)),
                ),
            ),
            AppBindings.providesJson(),
            getNovelTracks = lazyOf(GetNovelTracks(mockk(), mergeManager, sharingOff)),
            trackedNumbers = lazyOf(numbers),
        )
    }

    @Test
    fun `with sharing off an unread moves the site to the bound source's own progress`() = runTest {
        val pushed = tracker.pushUnread(track(5.0), listOf(chapter(SOURCE_A, 5)))

        pushed?.last_chapter_read shouldBe 4.0
    }

    @Test
    fun `an unread skips incomplete parts and fractions the site cannot store`() = runTest {
        extraReads = listOf(
            chapter(SOURCE_A, 6).copy(match = ChapterMatch(coverage = "6:6:1:2")),
            chapter(SOURCE_A, 7).copy(chapterNumber = 4.5),
        )

        val pushed = tracker.pushUnread(track(5.0), listOf(chapter(SOURCE_A, 5)))

        pushed?.last_chapter_read shouldBe 4.0
    }

    @Test
    fun `a reread is held back by default, as every tracker's is`() {
        tracker.followsRereads shouldBe false
    }

    @Test
    fun `a run of reads asks the site for the series' releases once`() = runTest {
        val _ = tracker.update(track(6.0), didReadChapter = true)
        val _ = tracker.update(track(7.0), didReadChapter = true)

        askedFor.count { it == "nd_getchapters" } shouldBe 1
    }

    // Every read part reports the chapter's number, and so does a first part of the next one
    @ParameterizedTest
    @CsvSource("8, 42", "8 and 9 part 1, 42", "8 twice over,")
    fun `a chapter released in parts moves the bookmark to its last part`(read: String, release: String?) = runTest {
        fun part(chapter: Int, part: Int, id: Int) = chapter(SOURCE_A, chapter * 10 + part).copy(
            id = id.toLong(),
            name = "Chapter $chapter Part $part",
            url = "extnu/$id/",
            chapterNumber = chapter + part / 10.0,
        )
        extraReads = listOf(part(8, 1, 41), part(8, 2, 42)) + when (read) {
            "8" -> emptyList()
            "8 twice over" -> listOf(part(8, 2, 52))
            else -> listOf(part(9, 1, 61), part(9, 2, 62).copy(read = false))
        }

        val _ = tracker.update(track(8.0), didReadChapter = true)

        bookmarked shouldBe listOfNotNull(release)
    }

    @Test
    fun `a note the site refuses to read leaves the series where it was`() = runTest {
        notesRefused = true

        val _ = runCatching { tracker.update(track(6.0), didReadChapter = false) }

        askedFor.none { it == "/updatelist.php" } shouldBe true
    }

    @Test
    fun `a note that does not parse leaves the series where it was`() = runTest {
        notesUnreadable = true

        val _ = runCatching { tracker.update(track(6.0), didReadChapter = false) }

        askedFor.none { it == "/updatelist.php" } shouldBe true
    }

    /** Counted as done, the update would never be retried, and the site would keep its old progress. */
    @Test
    fun `a note that does not parse fails the update`() = runTest {
        notesUnreadable = true

        shouldThrowExactly<IOException> {
            tracker.update(track(6.0), didReadChapter = false)
        }
    }

    @Test
    fun `an unread whose note does not parse leaves the site's bookmark where it was`() = runTest {
        notesUnreadable = true

        val _ = runCatching {
            tracker.pushUnread(track(5.0), listOf(chapter(SOURCE_A, 5)))
        }

        askedFor.none { it == "/readinglist_update.php" } shouldBe true
    }

    @Test
    fun `an unread moves the site's bookmark back to the highest chapter still read`() = runTest {
        val _ = tracker.pushUnread(track(5.0), listOf(chapter(SOURCE_A, 5)))

        askedFor.count { it == "/readinglist_update.php" } shouldBe 1
    }

    private companion object {
        const val SOURCE_A = 1L
        const val SOURCE_B = 2L
        const val NOTE = """{"notes":"total chapters read: 5","tags":""}0"""
    }
}
