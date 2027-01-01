package reikai.domain.track

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.network.HttpException
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.chapter.ChapterNumberOverrideRepositoryImpl
import reikai.data.merge.MergeGroupRepositoryImpl
import reikai.data.merge.MergedChapterUnitRepositoryImpl
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelRepositoryImpl
import reikai.domain.chapter.ChapterCopyMark
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.library.ContentType
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.library.StoredType
import reikai.domain.manga.DropUnreadProgress
import reikai.domain.manga.MangaGroupStitcher
import reikai.domain.manga.MangaMergeManager
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.novel.NovelGroupStitcher
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.model.NovelTrack
import reikai.domain.novel.track.NovelDelayedTrackingStore
import reikai.domain.novel.track.PushNovelUnread
import reikai.domain.novel.track.TrackNovelChapter
import reikai.novel.source.NovelSourceManager
import reikai.util.mockIoDispatcher
import reikai.util.resetIoDispatcher
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.model.Track
import tachiyomi.domain.track.model.TrackDate

/**
 * The number a push sends for a chapter of a merged series is the trunk's copy's, for both content
 * types, over real SQL and the real stitchers. Novels are the reason: two sources number one chapter
 * apart, so a sibling's copy, read under its source chip or resumed from History, pushed a number from
 * the wrong list. Manga pairs by number narrowed to Float, so its trunk copy differs only in that
 * narrowing, which the cases use to make the manga half able to fail too.
 */
class TrackedChapterNumberConformanceTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database
    private lateinit var groups: MergeGroupRepositoryImpl
    private val marks = InMemoryChapterCopyMarks()

    @BeforeEach
    fun setUp() {
        runTest {
            driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            Database.Schema.create(driver).await()
            driver.execute(null, "PRAGMA foreign_keys=ON", 0).await()
            database = DatabaseBindings.providesDatabase(driver)
            groups = MergeGroupRepositoryImpl(database)
        }
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    @ParameterizedTest
    @EnumSource(Side::class)
    fun `a sibling's copy of a chapter the trunk has pushes the trunk's number`(side: Side) = runTest {
        pairedGroup(side)

        side.tracked(this@TrackedChapterNumberConformanceTest, SIBLING_COPY) shouldBe side.trunkNumber(3)
    }

    /** A preferred source takes the trunk though it has fewer chapters, so its numbers are the ones pushed. */
    @ParameterizedTest
    @EnumSource(Side::class)
    fun `a preferred source's copy gives the number a merged chapter pushes`(side: Side) = runTest {
        pairedGroup(side)
        preferences = ReikaiLibraryPreferences(
            InMemoryPreferenceStore(
                sequenceOf(InMemoryPreference(side.preferredKey, listOf(side.sourceOf(SIBLING)), emptyList<Any>())),
            ),
        )

        side.tracked(this@TrackedChapterNumberConformanceTest, TRUNK_COPY) shouldBe side.siblingNumber(3)
    }

    @ParameterizedTest
    @EnumSource(Side::class)
    fun `a trunk chapter pushes its own number`(side: Side) = runTest {
        pairedGroup(side)

        side.tracked(this@TrackedChapterNumberConformanceTest, TRUNK_COPY) shouldBe side.trunkNumber(3)
    }

    @ParameterizedTest
    @CsvSource("MANGA,true,3", "NOVELS,true,3", "MANGA,false,3", "NOVELS,false,3")
    fun `matching numbers on both sides support a missing chapter with or without titles`(
        side: Side,
        titled: Boolean,
        expected: Double,
    ) = runTest {
        val titles = mapOf(2 to "The crossing", 4 to "Snow in June").filterValues { titled }
        fun list(entry: Long, numbers: List<Int>) = plainRows(entry, numbers, 0).map { row ->
            Row(row.id, row.name + titles[row.number.toInt()]?.let { ": $it" }.orEmpty(), row.number)
        }
        side.entry(this@TrackedChapterNumberConformanceTest, TRUNK, list(TRUNK, listOf(1, 2, 4, 5)))
        side.entry(this@TrackedChapterNumberConformanceTest, SIBLING, list(SIBLING, listOf(2, 3, 4)))
        val _ = groups.createGroup(side.type, listOf(TRUNK, SIBLING))

        side.tracked(this@TrackedChapterNumberConformanceTest, SIBLING_COPY) shouldBe expected
    }

    @ParameterizedTest
    @EnumSource(Side::class)
    fun `a second upload of a shared chapter does not hold back the others`(side: Side) = runTest {
        val upload = Row(999L, "Chapter 6", 6.0)
        val list = plainRows(TRUNK, 1..10, 0)
        side.entry(this@TrackedChapterNumberConformanceTest, TRUNK, list.take(6) + upload + list.drop(6))
        side.entry(this@TrackedChapterNumberConformanceTest, SIBLING, plainRows(SIBLING, 5..12, 0))
        val _ = groups.createGroup(side.type, listOf(TRUNK, SIBLING))

        side.tracked(this@TrackedChapterNumberConformanceTest, plainRows(SIBLING, 5..12, 0).last().id) shouldBe 12.0
    }

    @ParameterizedTest
    @EnumSource(Side::class)
    fun `matching by hand supplements aligned bare numbers`(side: Side) = runTest {
        side.entry(this@TrackedChapterNumberConformanceTest, TRUNK, plainRows(TRUNK, listOf(1, 2, 4, 5), 0))
        side.entry(this@TrackedChapterNumberConformanceTest, SIBLING, plainRows(SIBLING, 2..4, 0))
        val _ = groups.createGroup(side.type, listOf(TRUNK, SIBLING))
        suspend fun join(n: Int) {
            val copies = listOf(TRUNK, SIBLING).map { owner ->
                ChapterCopyMark(owner, "/${chapterId(owner, n)}", CopyMark.Group(n.toLong()))
            }
            marks.set(StoredType.valueOf(side.name), copies)
        }

        join(2)
        side.tracked(this@TrackedChapterNumberConformanceTest, SIBLING_COPY) shouldBe 3.0
        join(4)
        side.tracked(this@TrackedChapterNumberConformanceTest, SIBLING_COPY) shouldBe 3.0
    }

    @ParameterizedTest
    @CsvSource("MANGA,true", "NOVELS,true", "MANGA,false", "NOVELS,false")
    fun `new releases continue the shared numbering in either order`(side: Side, newestFirst: Boolean) = runTest {
        fun ordered(rows: List<Row>) = if (newestFirst) rows.reversed() else rows
        side.entry(this@TrackedChapterNumberConformanceTest, TRUNK, ordered(plainRows(TRUNK, 1..5, 0)))
        side.entry(this@TrackedChapterNumberConformanceTest, SIBLING, ordered(plainRows(SIBLING, 4..7, 0)))
        val _ = groups.createGroup(side.type, listOf(TRUNK, SIBLING))

        for (number in 6..7) {
            val id = chapterId(SIBLING, number)
            side.tracked(this@TrackedChapterNumberConformanceTest, id) shouldBe number.toDouble()
        }
    }

    @ParameterizedTest
    @EnumSource(Side::class)
    fun `a lone part subtitle continues the shared numbering on the second source`(side: Side) = runTest {
        side.entry(this@TrackedChapterNumberConformanceTest, TRUNK, plainRows(TRUNK, 1..5, 0))
        val sibling = plainRows(SIBLING, 4..7, 0).map {
            if (it.number == 6.0) Row(it.id, "Chapter 6: War Part 2", 6.2) else it
        }
        side.entry(this@TrackedChapterNumberConformanceTest, SIBLING, sibling)
        val _ = groups.createGroup(side.type, listOf(TRUNK, SIBLING))
        for (n in 6..7) {
            side.tracked(this@TrackedChapterNumberConformanceTest, chapterId(SIBLING, n)) shouldBe n.toDouble()
        }
    }

    @ParameterizedTest
    @EnumSource(Side::class)
    fun `a changed volume stops extrapolating even after two shared numbers`(side: Side) = runTest {
        side.entry(this@TrackedChapterNumberConformanceTest, TRUNK, plainRows(TRUNK, 1..5, 0))
        val sibling = plainRows(SIBLING, 4..5, 0) + Row(chapterId(SIBLING, 6), "Volume 2 Chapter 6", 6.0)
        side.entry(this@TrackedChapterNumberConformanceTest, SIBLING, sibling)
        val _ = groups.createGroup(side.type, listOf(TRUNK, SIBLING))

        side.tracked(this@TrackedChapterNumberConformanceTest, chapterId(SIBLING, 6)) shouldBe -1.0
    }

    @ParameterizedTest
    @EnumSource(Side::class)
    fun `one shared chapter cannot establish the numbering for a newer one`(side: Side) = runTest {
        side.entry(this@TrackedChapterNumberConformanceTest, TRUNK, plainRows(TRUNK, 1..5, 0))
        side.entry(this@TrackedChapterNumberConformanceTest, SIBLING, plainRows(SIBLING, 5..7, 0))
        val _ = groups.createGroup(side.type, listOf(TRUNK, SIBLING))

        side.tracked(this@TrackedChapterNumberConformanceTest, chapterId(SIBLING, 6)) shouldBe -1.0
    }

    @ParameterizedTest
    @CsvSource(
        "Chapter 3,8,The crossing,Snow in June",
        "Chapter 7,3,The crossing,Snow in June",
        "Volume 2 Chapter 3,3,The crossing,Snow in June",
        "Chapter 3,3,Title 2,Title 4",
        "Without a number,3,The crossing,Snow in June",
    )
    fun `a discontinuity or repeated label prevents borrowing a missing number`(
        title: String,
        number: Double,
        before: String,
        after: String,
    ) = runTest {
        fun rows(owner: Long) = listOf(
            Row(chapterId(owner, 2), "Chapter 2: $before", 2.0),
            Row(chapterId(owner, 4), "Chapter 4: $after", 4.0),
        )
        val lead = plainRows(TRUNK, listOf(1), 0) + rows(TRUNK) + plainRows(TRUNK, listOf(5), 0)
        val sibling = rows(SIBLING).toMutableList().apply { add(1, Row(SIBLING_COPY, title, number)) }
        Side.MANGA.entry(this@TrackedChapterNumberConformanceTest, TRUNK, lead)
        Side.MANGA.entry(this@TrackedChapterNumberConformanceTest, SIBLING, sibling)
        val _ = groups.createGroup(ContentType.MANGA, listOf(TRUNK, SIBLING))

        Side.MANGA.tracked(this@TrackedChapterNumberConformanceTest, SIBLING_COPY) shouldBe -1.0
    }

    /** Two sibling editions do not by themselves establish the tracked edition's numbering. */
    @ParameterizedTest
    @EnumSource(Side::class)
    fun `a sibling-only release has no confirmed tracker position`(side: Side) = runTest {
        side.entry(this@TrackedChapterNumberConformanceTest, TRUNK, (1..5).map { side.trunkChapter(TRUNK, it) })
        side.entry(
            this@TrackedChapterNumberConformanceTest,
            FIRST_SIBLING,
            (1..3).map { side.siblingChapter(FIRST_SIBLING, it) } + side.gapChapter(FIRST_SIBLING, first = true),
        )
        side.entry(
            this@TrackedChapterNumberConformanceTest,
            SECOND_SIBLING,
            (1..2).map { side.siblingChapter(SECOND_SIBLING, it) } + side.gapChapter(SECOND_SIBLING, first = false),
        )
        val _ = groups.createGroup(side.type, listOf(TRUNK, FIRST_SIBLING, SECOND_SIBLING))

        side.tracked(this@TrackedChapterNumberConformanceTest, chapterId(SECOND_SIBLING, GAP)) shouldBe
            -1.0
    }

    // The tracker is that source's alone, so what the trunk lists or how it counts says nothing about it
    @ParameterizedTest
    @EnumSource(Side::class)
    fun `with sharing off a source's own tracker takes its own numbers`(side: Side) = runTest {
        siblingAhead(side)

        preferences.syncTrackerLinksGrouped.set(false)

        side.tracked(this@TrackedChapterNumberConformanceTest, chapterId(SIBLING, 9)) shouldBe 9.0
    }

    // It keeps its group row and the trackers it was handed, and is still read from History
    @ParameterizedTest
    @EnumSource(Side::class)
    fun `a merged source that left the library pushes its own number`(side: Side) = runTest {
        siblingAhead(side)
        val leave = if (side == Side.MANGA) {
            "UPDATE manga SET user_favorite_at = NULL WHERE id"
        } else {
            "UPDATE novels SET favorite_at = NULL WHERE _id"
        }
        exec("$leave = $SIBLING")

        side.tracked(this@TrackedChapterNumberConformanceTest, chapterId(SIBLING, 9)) shouldBe 9.0
    }

    /** The sibling's chapter 9 is far past the trunk's last, so nothing proves how the trunk would number it. */
    private suspend fun siblingAhead(side: Side) {
        side.entry(this, TRUNK, plainRows(TRUNK, 1..4, 0))
        side.entry(this, SIBLING, plainRows(SIBLING, listOf(3, 9), 0))
        val _ = groups.createGroup(side.type, listOf(TRUNK, SIBLING))
        side.tracked(this, chapterId(SIBLING, 9)) shouldBe -1.0
    }

    @ParameterizedTest
    @EnumSource(Side::class)
    fun `a chapter of an unmerged series pushes its own number`(side: Side) = runTest {
        side.entry(this@TrackedChapterNumberConformanceTest, SIBLING, (1..3).map { side.siblingChapter(SIBLING, it) })

        side.tracked(this@TrackedChapterNumberConformanceTest, SIBLING_COPY) shouldBe side.siblingNumber(3)
    }

    /** Novels only: manga pairs on the stored number a correction writes, a novel on its name, which keeps the old. */
    @Test
    fun `a novel chapter the user corrected pushes the number of the chapter it then pairs with`() = runTest {
        Side.NOVELS.entry(this@TrackedChapterNumberConformanceTest, TRUNK, plainRows(TRUNK, 1..5, 10))
        Side.NOVELS.entry(this@TrackedChapterNumberConformanceTest, SIBLING, plainRows(SIBLING, listOf(1, 2, 7), 0))
        val _ = groups.createGroup(ContentType.NOVELS, listOf(TRUNK, SIBLING))
        val overrides = ChapterNumberOverrideRepositoryImpl(database)
        val copy = NovelChapterRepositoryImpl(database).getById(chapterId(SIBLING, 7))!!

        overrides.set(StoredType.NOVELS, SIBLING, copy.url, 3.0)

        Side.NOVELS.tracked(this@TrackedChapterNumberConformanceTest, copy.id) shouldBe 13.0
    }

    /** The chapters after a corrected one pair on what it carries on to, so a push has to send that too. */
    @Test
    fun `a trunk chapter after a corrected one pushes the number carried on to it`() = runTest {
        Side.NOVELS.entry(this@TrackedChapterNumberConformanceTest, TRUNK, plainRows(TRUNK, 1..5, 0))
        Side.NOVELS.entry(this@TrackedChapterNumberConformanceTest, SIBLING, plainRows(SIBLING, 1..2, 0))
        val _ = groups.createGroup(ContentType.NOVELS, listOf(TRUNK, SIBLING))
        val chapters = NovelChapterRepositoryImpl(database)

        ChapterNumberOverrideRepositoryImpl(database)
            .set(StoredType.NOVELS, TRUNK, chapters.getById(chapterId(TRUNK, 2))!!.url, 1.0)

        Side.NOVELS.tracked(this@TrackedChapterNumberConformanceTest, TRUNK_COPY) shouldBe 2.0
        Side.NOVELS.tracked(this@TrackedChapterNumberConformanceTest, chapterId(TRUNK, 1)) shouldBe -1.0
    }

    /** The trunk ends at 5, and correcting the sibling's 3 to 8 makes its 4 a 9 its name does not show. */
    @Test
    fun `correcting a sibling number cannot create an absent tracker counterpart`() = runTest {
        Side.NOVELS.entry(this@TrackedChapterNumberConformanceTest, TRUNK, plainRows(TRUNK, 1..5, 0))
        Side.NOVELS.entry(this@TrackedChapterNumberConformanceTest, SIBLING, plainRows(SIBLING, 1..4, 0))
        val _ = groups.createGroup(ContentType.NOVELS, listOf(TRUNK, SIBLING))
        val chapters = NovelChapterRepositoryImpl(database)

        ChapterNumberOverrideRepositoryImpl(database)
            .set(StoredType.NOVELS, SIBLING, chapters.getById(SIBLING_COPY)!!.url, 8.0)

        Side.NOVELS.tracked(this@TrackedChapterNumberConformanceTest, chapterId(SIBLING, 4)) shouldBe -1.0
    }

    private fun plainRows(entry: Long, numbers: Iterable<Int>, storedAhead: Int) =
        numbers.map { Row(chapterId(entry, it), "Chapter $it", (it + storedAhead).toDouble()) }

    /** The delayed queue keeps only a row and a number, so the number has to be converted before it. */
    @ParameterizedTest
    @EnumSource(Side::class)
    fun `a refused push of a sibling's copy queues the trunk's number`(side: Side) = runTest {
        pairedGroup(side)

        val store = side.newStore()

        side.pushRefused(this@TrackedChapterNumberConformanceTest, SIBLING_COPY, store)

        store.waiting(TRACK_ID)?.chapter shouldBe side.trunkNumber(3)
    }

    @ParameterizedTest
    @EnumSource(Side::class)
    fun `a retry checks the edition selected now rather than a stale chapter number`(side: Side) = runTest {
        pairedGroup(side)
        when (side) {
            Side.MANGA -> exec("UPDATE chapter SET user_read = 1 WHERE id = $SIBLING_COPY")
            Side.NOVELS -> exec("UPDATE novel_chapters SET read = 1 WHERE _id = $SIBLING_COPY")
        }
        val entries = listOf(TRUNK, SIBLING)
        suspend fun stale() = when (side) {
            Side.MANGA -> subject().staleManga(entries, side.trunkNumber(3), server = false)
            Side.NOVELS -> subject().staleNovel(entries, side.trunkNumber(3))
        }

        stale() shouldBe false
        preferences = ReikaiLibraryPreferences(
            InMemoryPreferenceStore(
                sequenceOf(InMemoryPreference(side.preferredKey, listOf(side.sourceOf(SIBLING)), emptyList<Any>())),
            ),
        )
        stale() shouldBe true
    }

    /** Manga only, as no server tracker serves a novel. */
    @Test
    fun `a number queued for a server is checked against its own source's chapters`() = runTest {
        pairedGroup(Side.MANGA)
        exec("UPDATE chapter SET user_read = 1 WHERE id = $SIBLING_COPY")
        suspend fun stale(queued: Double) = subject().staleManga(listOf(SIBLING), queued, server = true)

        stale(Side.MANGA.siblingNumber(3)) shouldBe false
        stale(Side.MANGA.trunkNumber(3)) shouldBe true
    }

    @Test
    fun `a server counts only the picked chapters that are read, or were before an unread`() {
        val chapters = listOf(1L to true, 2L to false, 3L to true).map { (n, read) ->
            Chapter.create().copy(id = n, name = "Chapter $n", chapterNumber = n.toDouble(), read = read)
        }
        val picked = setOf(2L, 3L)

        chapters.serverNumbers(picked) shouldBe listOf(3.0)
        chapters.serverNumbers(picked, beforeUnread = true) shouldBe listOf(2.0, 3.0)
    }

    /**
     * The sibling's 8 and 9 have no number the series would push, so only the server's own count of its source
     * can tell which of them it still has to be sent.
     */
    @ParameterizedTest
    @CsvSource("9, 8", "8, 9")
    fun `an unread lowers what waits for a server to its source's highest read`(unread: Int, left: Double) = runTest {
        Side.MANGA.entry(this@TrackedChapterNumberConformanceTest, TRUNK, plainRows(TRUNK, 1..4, 0))
        Side.MANGA.entry(this@TrackedChapterNumberConformanceTest, SIBLING, plainRows(SIBLING, listOf(3, 8, 9), 0))
        val _ = groups.createGroup(ContentType.MANGA, listOf(TRUNK, SIBLING))
        val id = chapterId(SIBLING, unread)
        exec("UPDATE chapter SET user_read = 1 WHERE manga_id = $SIBLING AND id != $id")
        val queue = mangaTrackingQueue()
        queue.add(TRACK_ID, 9.0, titleKey(TRACKER_ID, 9L))
        val repository = ChapterRepositoryImpl(database)
        val server = mockk<BaseTracker>(moreInterfaces = arrayOf(EnhancedTracker::class))

        mangaUndo(repository, queue, SIBLING, mockk { every { get(TRACKER_ID) } returns server })
            .recheck(listOf(repository.getChapterById(id)!!.copy(read = true)))

        queue.waiting(TRACK_ID)?.chapter shouldBe left
    }

    @ParameterizedTest
    @EnumSource(Side::class)
    fun `a fresh read of all parts is required even if only one was selected`(side: Side) = runTest {
        side.entry(this@TrackedChapterNumberConformanceTest, TRUNK, (1..3).map { side.trunkChapter(TRUNK, it) })
        val table = if (side == Side.MANGA) "manga_release_decision" else "novel_release_decision"
        for (part in 1..3) {
            exec(
                "INSERT INTO $table(chapter_id, field, cleared, value, origin, revision) " +
                    "VALUES (${chapterId(TRUNK, part)}, 'coverage', 0, '45:45:$part:3', 'local', 1)",
            )
        }
        side.tracked(this@TrackedChapterNumberConformanceTest, TRUNK_COPY) shouldBe -1.0

        when (side) {
            Side.MANGA -> exec("UPDATE chapter SET user_read = 1")
            Side.NOVELS -> exec("UPDATE novel_chapters SET read = 1")
        }
        side.tracked(this@TrackedChapterNumberConformanceTest, TRUNK_COPY) shouldBe 45.0
    }

    @ParameterizedTest
    @EnumSource(Side::class)
    fun `a confirmed combined chapter reports its last chapter only after completion`(side: Side) = runTest {
        side.entry(this@TrackedChapterNumberConformanceTest, TRUNK, listOf(side.trunkChapter(TRUNK, 3)))
        val table = if (side == Side.MANGA) "manga_release_decision" else "novel_release_decision"
        exec(
            "INSERT INTO $table(chapter_id, field, cleared, value, origin, revision) " +
                "VALUES ($TRUNK_COPY, 'coverage', 0, '45:46:1:1', 'local', 1)",
        )
        side.tracked(this@TrackedChapterNumberConformanceTest, TRUNK_COPY) shouldBe -1.0

        when (side) {
            Side.MANGA -> exec("UPDATE chapter SET user_read = 1")
            Side.NOVELS -> exec("UPDATE novel_chapters SET read = 1")
        }
        side.tracked(this@TrackedChapterNumberConformanceTest, TRUNK_COPY) shouldBe 46.0
    }

    @ParameterizedTest
    @EnumSource(Side::class)
    fun `undoing a combined release restores the lower pending read`(side: Side) = runTest {
        side.entry(this@TrackedChapterNumberConformanceTest, TRUNK, plainRows(TRUNK, listOf(44, 45), 0))
        val range = chapterId(TRUNK, 45)
        val decisions = if (side == Side.MANGA) "manga_release_decision" else "novel_release_decision"
        exec("INSERT INTO $decisions VALUES ($range, 'coverage', 0, '45:46:1:1', 'local', 1)")
        val queue = side.newStore()
        queue.add(TRACK_ID, 44.0, titleKey(TRACKER_ID, 9L))
        queue.add(TRACK_ID, 46.0, titleKey(TRACKER_ID, 9L))

        when (side) {
            Side.MANGA -> {
                exec("UPDATE chapter SET user_read = 1 WHERE id != $range")
                val repository = ChapterRepositoryImpl(database)
                val drop = mangaUndo(repository, queue)
                drop.recheck(listOf(repository.getChapterById(range)!!.copy(read = true)))
            }
            Side.NOVELS -> {
                exec("UPDATE novel_chapters SET read = 1 WHERE _id != $range")
                val repository = NovelChapterRepositoryImpl(database)
                val drop = novelUndo(repository, queue)
                drop.recheck(listOf(repository.getById(range)!!.copy(read = true)))
            }
        }

        queue.waiting(TRACK_ID)?.chapter shouldBe 44.0
    }

    @ParameterizedTest
    @CsvSource("MANGA, false, 44", "NOVELS, false, 44", "MANGA, true, 45", "NOVELS, true, 45")
    fun `separate part unreads waiting on the queue preserve the highest completed read`(
        side: Side,
        otherCopy: Boolean,
        expected: Double,
    ) = runTest {
        val ids = listOf(chapterId(TRUNK, 45), chapterId(TRUNK, 46))
        val rows = buildList {
            add(Row(chapterId(TRUNK, 44), "Chapter 44", 44.0))
            ids.forEachIndexed { index, id -> add(Row(id, "Chapter 45 part ${index + 1}", 45.0)) }
            if (otherCopy) add(Row(chapterId(TRUNK, 47), "Chapter 45", 45.0))
        }
        side.entry(this@TrackedChapterNumberConformanceTest, TRUNK, rows)
        val decisions = if (side == Side.MANGA) "manga_release_decision" else "novel_release_decision"
        val update = if (side == Side.MANGA) "UPDATE chapter SET user_read" else "UPDATE novel_chapters SET read"
        for ((index, id) in ids.withIndex()) {
            exec("INSERT INTO $decisions VALUES ($id, 'coverage', 0, '45:45:${index + 1}:2', 'local', 1)")
        }
        exec("$update = 1")
        val queue = side.newStore()
        queue.add(TRACK_ID, 44.0, titleKey(TRACKER_ID, 9L))
        queue.add(TRACK_ID, 45.0, titleKey(TRACKER_ID, 9L))

        mockIoDispatcher(StandardTestDispatcher(testScheduler))
        try {
            queue.settled {
                when (side) {
                    Side.MANGA -> {
                        val repository = ChapterRepositoryImpl(database)
                        val drop = mangaUndo(repository, queue)
                        for (id in ids) {
                            val chapter = repository.getChapterById(id)!!
                            exec("$update = 0 WHERE rowid = $id")
                            drop.launch(listOf(chapter))
                        }
                    }
                    Side.NOVELS -> {
                        val repository = NovelChapterRepositoryImpl(database)
                        val drop = novelUndo(repository, queue)
                        for (id in ids) {
                            val chapter = repository.getById(id)!!
                            exec("$update = 0 WHERE rowid = $id")
                            drop.launch(listOf(chapter))
                        }
                    }
                }
            }
            testScheduler.advanceUntilIdle()
            queue.waiting(TRACK_ID)?.chapter shouldBe expected
        } finally {
            resetIoDispatcher()
        }
    }

    private fun TestScope.mangaUndo(
        repository: ChapterRepositoryImpl,
        queue: DelayedTrackingStore,
        owner: Long = TRUNK,
        trackers: TrackerManager = refusingTracker(),
    ) = DropUnreadProgress(
        this,
        mockk {
            coEvery { await(owner) } returns listOf(mangaTrack(owner))
            coEvery { groupIds(owner) } returns listOf(owner)
            coEvery { awaitOne(TRACK_ID) } returns null
        },
        mockk(),
        repository,
        subject(),
        trackers,
        queue,
    )

    private fun TestScope.novelUndo(repository: NovelChapterRepositoryImpl, queue: DelayedTrackingStore) =
        PushNovelUnread(
            this,
            mockk {
                coEvery { awaitGroup(TRUNK) } returns listOf(novelTrack(TRUNK))
                coEvery { groupIds(TRUNK) } returns listOf(TRUNK)
                coEvery { awaitOne(TRACK_ID) } returns null
            },
            repository,
            mockk(),
            subject(),
            refusingTracker(),
            mockk(),
            queue as NovelDelayedTrackingStore,
        )

    @ParameterizedTest
    @EnumSource(Side::class)
    fun `one part on each source completes a shared release without marking its copies`(side: Side) = runTest {
        val decisions = if (side == Side.MANGA) "manga_release_decision" else "novel_release_decision"
        for (owner in listOf(TRUNK, SIBLING)) {
            side.entry(
                this@TrackedChapterNumberConformanceTest,
                owner,
                (1..3).map {
                    Row(chapterId(owner, it), "Chapter 45 part $it", 45.0)
                },
            )
            for (part in 1..2) {
                exec(
                    "INSERT INTO $decisions VALUES " +
                        "(${chapterId(owner, part)}, 'coverage', 0, '45:45:$part:2', 'local', 1)",
                )
            }
        }
        val _ = groups.createGroup(side.type, listOf(TRUNK, SIBLING))
        // One source recovered the release language from backup. The other gets it from its source.
        val facts = if (side == Side.MANGA) "manga_release_facts" else "novel_release_facts"
        exec("INSERT INTO $facts (chapter_id, language) VALUES (202, 'en')")
        val update = if (side == Side.MANGA) "UPDATE chapter SET user_read" else "UPDATE novel_chapters SET read"
        exec("$update = 1 WHERE rowid = 101")
        side.tracked(this@TrackedChapterNumberConformanceTest, 101L) shouldBe -1.0
        exec("$update = 1 WHERE rowid = 202")
        side.tracked(this@TrackedChapterNumberConformanceTest, 202L) shouldBe 45.0
        side.tracked(this@TrackedChapterNumberConformanceTest, 101L) shouldBe 45.0
        // A new third part on the contributing source contradicts its earlier two-part label.
        exec("INSERT INTO $decisions VALUES (203, 'coverage', 0, '45:45:3:3', 'local', 1)")
        side.tracked(this@TrackedChapterNumberConformanceTest, 202L) shouldBe -1.0
        exec("DELETE FROM $decisions WHERE chapter_id = 203")
        side.tracked(this@TrackedChapterNumberConformanceTest, 202L) shouldBe 45.0
        exec("$update = 0 WHERE rowid = 101")
        side.tracked(this@TrackedChapterNumberConformanceTest, 202L) shouldBe -1.0
    }

    private suspend fun pairedGroup(side: Side) {
        side.entry(this, TRUNK, (1..5).map { side.trunkChapter(TRUNK, it) })
        side.entry(this, SIBLING, (1..3).map { side.siblingChapter(SIBLING, it) })
        val _ = groups.createGroup(side.type, listOf(TRUNK, SIBLING))
    }

    /** One chapter row: its id, name and number. */
    class Row(val id: Long, val name: String, val number: Double)

    enum class Side(val type: ContentType) {
        MANGA(ContentType.MANGA) {
            override val preferredKey = "preferred_manga_sources"

            override fun sourceOf(entry: Long): Any = 100 + entry

            // A parsed number is a double and a source-reported one a float, which the stitch pairs.
            override fun trunkNumber(n: Int) = n + 0.1

            override fun siblingNumber(n: Int) = (n + 0.1).toFloat().toDouble()

            override fun gapNumber(first: Boolean) = if (first) 9.1 else 9.1f.toDouble()

            override suspend fun entry(t: TrackedChapterNumberConformanceTest, id: Long, rows: List<Row>) {
                t.exec(
                    "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, " +
                        "state_initialized, user_reader_flags, user_chapter_flags, " +
                        "state_cover_last_modified, user_favorite_at, remote_update_strategy, " +
                        "state_chapter_fetch_interval, user_notes, remote_memo) VALUES ($id, ${100 + id}, " +
                        "'m$id', 'title', 0, 0, 0, 0, 0, 0, 0, 0, '', '{}')",
                )
                rows.forEachIndexed { order, row ->
                    t.exec(
                        "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_scanlator, " +
                            "user_read, user_bookmark, user_last_page_read, remote_chapter_number, " +
                            "remote_order, state_date_fetch, remote_date_upload, remote_memo) VALUES (${row.id}, " +
                            "$id, '/${row.id}', '${row.name}', NULL, 0, 0, 0, ${row.number}, $order, 0, 0, '{}')",
                    )
                }
            }

            override suspend fun tracked(t: TrackedChapterNumberConformanceTest, chapterId: Long): Double =
                t.subject().ofManga(listOf(ChapterRepositoryImpl(t.database).getChapterById(chapterId)!!)).single()

            override suspend fun pushRefused(
                t: TrackedChapterNumberConformanceTest,
                chapterId: Long,
                store: DelayedTrackingStore,
            ) {
                val chapter = ChapterRepositoryImpl(t.database).getChapterById(chapterId)!!
                val _ = TrackChapter(
                    getTracks = mockk {
                        coEvery { awaitOne(any()) } returns mangaTrack(chapter.mangaId)
                        coEvery { await(chapter.mangaId) } returns listOf(mangaTrack(chapter.mangaId))
                    },
                    trackerManager = refusingTracker(),
                    upsertTrack = mockk(relaxed = true),
                    delayedTrackingStore = store,
                    dropUnreadProgress = mockk(relaxed = true),
                ).await(
                    mockk(),
                    chapter.mangaId,
                    t.subject().ofManga(listOf(chapter)).single(),
                    listOf(chapter),
                    setupJobOnFailure = false,
                )
            }

            override fun newStore(): DelayedTrackingStore = mangaTrackingQueue()
        },
        NOVELS(ContentType.NOVELS) {
            override val preferredKey = "preferred_novel_sources"

            override fun sourceOf(entry: Long): Any = "${100 + entry}"

            // Each source numbers its own list, here a hundred apart.
            override fun trunkNumber(n: Int) = n.toDouble()

            override fun siblingNumber(n: Int) = n + 100.0

            override fun gapNumber(first: Boolean) = if (first) 109.0 else 209.0

            override suspend fun entry(t: TrackedChapterNumberConformanceTest, id: Long, rows: List<Row>) {
                t.exec(
                    "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, " +
                        "favorite_at) VALUES ($id, '${100 + id}', 'n$id', 'title', 0, 0, 0, 0)",
                )
                rows.forEachIndexed { order, row ->
                    t.exec(
                        "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, chapter_number, " +
                            "source_order, date_fetch, date_upload) " +
                            "VALUES (${row.id}, $id, '/${row.id}', '${row.name}', 0, 0, ${row.number}, $order, 0, 0)",
                    )
                }
            }

            override suspend fun tracked(t: TrackedChapterNumberConformanceTest, chapterId: Long): Double =
                t.subject().ofNovels(listOf(NovelChapterRepositoryImpl(t.database).getById(chapterId)!!)).single()

            override suspend fun pushRefused(
                t: TrackedChapterNumberConformanceTest,
                chapterId: Long,
                store: DelayedTrackingStore,
            ) {
                val chapter = NovelChapterRepositoryImpl(t.database).getById(chapterId)!!
                val _ = TrackNovelChapter(
                    getNovelTracks = mockk {
                        coEvery { awaitOne(any()) } returns novelTrack(chapter.novelId)
                        coEvery { awaitGroup(chapter.novelId) } returns listOf(novelTrack(chapter.novelId))
                    },
                    trackerManager = refusingTracker(),
                    upsertNovelTrack = mockk(relaxed = true),
                    delayedTrackingStore = store as NovelDelayedTrackingStore,
                    pushNovelUnread = mockk(relaxed = true),
                ).await(
                    mockk(),
                    chapter.novelId,
                    t.subject().ofNovels(listOf(chapter)).single(),
                    listOf(chapter),
                    setupJobOnFailure = false,
                )
            }

            override fun newStore(): DelayedTrackingStore = novelTrackingQueue()
        },
        ;

        /** The preference holding this type's source ranking. */
        abstract val preferredKey: String

        abstract fun sourceOf(entry: Long): Any

        abstract fun trunkNumber(n: Int): Double

        abstract fun siblingNumber(n: Int): Double

        /** The number of the chapter only the siblings have, on the first sibling or the second. */
        abstract fun gapNumber(first: Boolean): Double

        abstract suspend fun entry(t: TrackedChapterNumberConformanceTest, id: Long, rows: List<Row>)

        abstract suspend fun tracked(t: TrackedChapterNumberConformanceTest, chapterId: Long): Double

        /** Pushes [chapterId] as read, the way every push site converts it, to a tracker that refuses. */
        abstract suspend fun pushRefused(
            t: TrackedChapterNumberConformanceTest,
            chapterId: Long,
            store: DelayedTrackingStore,
        )

        abstract fun newStore(): DelayedTrackingStore

        fun trunkChapter(entry: Long, n: Int) = Row(chapterId(entry, n), "Chapter $n: Title $n", trunkNumber(n))

        fun siblingChapter(entry: Long, n: Int) = Row(chapterId(entry, n), "Chapter $n: Title $n", siblingNumber(n))

        fun gapChapter(entry: Long, first: Boolean) = Row(chapterId(entry, GAP), "Chapter 9: Title 9", gapNumber(first))
    }

    private var preferences = ReikaiLibraryPreferences(InMemoryPreferenceStore())

    private fun subject(): TrackedChapterNumber {
        val mangaMerge = MangaMergeManager(groups, preferences, onMerged = {}) {}
        val novelMerge = NovelMergeManager(groups, preferences, onMerged = {}) {}
        val mangaChapters = ChapterRepositoryImpl(database)
        val stitchers = setOf(
            MangaGroupStitcher(
                groups,
                GetMangaWithChapters(MangaRepositoryImpl(database), mangaChapters),
                mangaMerge,
                mockk<SourceManager> { coEvery { getOrStub(any()) } returns mockk { every { lang } returns "en" } },
                preferences,
                marks,
            ),
            NovelGroupStitcher(
                groups,
                NovelRepositoryImpl(database),
                NovelChapterRepositoryImpl(database),
                novelMerge,
                preferences,
                ChapterNumberOverrideRepositoryImpl(database),
                marks,
                mockk<NovelSourceManager> { coEvery { langOf(any()) } returns "en" },
            ),
        )
        return TrackedChapterNumber(
            ReconcileMergedChapters(MergedChapterUnitRepositoryImpl(database), stitchers),
            stitchers,
            mangaMerge,
            novelMerge,
            mangaChapters,
            NovelChapterRepositoryImpl(database),
            preferences,
        )
    }

    private suspend fun exec(sql: String) {
        driver.execute(null, sql, 0).await()
    }

    private companion object {
        // The trunk lists the most chapters, so it leads with no ranking set.
        const val TRUNK = 1L
        const val SIBLING = 2L
        const val FIRST_SIBLING = 2L
        const val SECOND_SIBLING = 3L
        const val GAP = 9
        const val TRACK_ID = 1L
        const val TRACKER_ID = 3L

        fun chapterId(entry: Long, n: Int) = entry * 100 + n

        val TRUNK_COPY = chapterId(TRUNK, 3)
        val SIBLING_COPY = chapterId(SIBLING, 3)

        fun refusingTracker(): TrackerManager {
            val tracker = mockk<BaseTracker>(moreInterfaces = arrayOf(ChapterReporting::class)) {
                every { (this@mockk as ChapterReporting).chapterFormat(any()) } returns ChapterFormat.DECIMAL
                every { id } returns TRACKER_ID
                every { isLoggedIn } returns true
                every { supportsReadingDates } returns false
                every { toTrackDate(any()) } answers { TrackDate.Moment(firstArg()) }
                coEvery { refresh(any()) } answers { firstArg() }
                coEvery { update(any(), any()) } throws HttpException(429)
            }
            return mockk { every { get(TRACKER_ID) } returns tracker }
        }

        fun mangaTrack(mangaId: Long) = Track(
            id = TRACK_ID,
            mangaId = mangaId,
            trackerId = TRACKER_ID,
            remoteId = 9L,
            libraryId = null,
            title = "title",
            lastChapterRead = 0.0,
            totalChapters = 0L,
            status = 0L,
            score = 0.0,
            remoteUrl = "",
            startDate = null,
            finishDate = null,
            private = false,
        )

        fun novelTrack(novelId: Long) = NovelTrack(
            id = TRACK_ID,
            novelId = novelId,
            trackerId = TRACKER_ID,
            remoteId = 9L,
            libraryId = null,
            title = "title",
            lastChapterRead = 0.0,
            totalChapters = 0L,
            status = 0L,
            score = 0.0,
            remoteUrl = "",
            startDate = null,
            finishDate = null,
            private = false,
        )
    }
}
