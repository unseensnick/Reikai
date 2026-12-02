package reikai.data.merge

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.library.ContentType
import reikai.domain.manga.ChapterAggregation
import reikai.domain.merge.GroupMarks
import reikai.domain.merge.MergedChapterUnitRepository.GroupStitch
import reikai.domain.merge.MergedGroupCounts
import reikai.domain.merge.storedUnitsOf
import reikai.domain.novel.NovelChapterAggregation
import reikai.domain.novel.model.NovelChapter
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.domain.chapter.model.Chapter
import kotlin.time.Instant

/**
 * The library badge and the merged chapter list must report the same chapters. Each case stitches one
 * fixture twice, once rendered as a list and once stored and counted the way the library reads it,
 * and asserts the two agree. The fixture is built once and used by both halves, so they cannot drift
 * apart in the test either. This is what stops a second definition of cross-source chapter identity
 * being written again; the rules are in docs/dev/subsystems/merged-series.md.
 */
class MergedCountConformanceTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database
    private lateinit var groups: MergeGroupRepositoryImpl
    private lateinit var units: MergedChapterUnitRepositoryImpl

    /** One chapter, as both halves see it. [owner] is the member entry it belongs to. */
    private data class Row(
        val id: Long,
        val owner: Long,
        val name: String,
        val number: Double,
        val read: Boolean = false,
        val bookmark: Boolean = false,
    )

    @BeforeEach
    fun setUp() {
        runTest {
            driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            Database.Schema.create(driver).await()
            driver.execute(null, "PRAGMA foreign_keys=ON", 0).await()
            database = DatabaseBindings.providesDatabase(driver)
            groups = MergeGroupRepositoryImpl(database)
            units = MergedChapterUnitRepositoryImpl(database)
        }
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    @ParameterizedTest
    @EnumSource(value = ContentType::class, names = ["MANGA", "NOVELS"])
    @DisplayName("a chapter both sources carry is one chapter to the badge and to the list")
    fun sharedChapterAgrees(type: ContentType) = runTest {
        val rows = sharedChapter(type)

        badgeCount(type, rows) shouldBe listCount(type, rows)
    }

    @Test
    @DisplayName("novels: chapters titled only with numbers count once, not once per source")
    fun novelWordlessTitleAgrees() = runTest {
        // The shape a two-source group takes when one site titles chapters plainly and the other
        // prefixes its own index: between two shared titles both carry the same two chapters, and
        // neither copy's name holds a word to match on.
        val rows = listOf(
            Row(id = 10, owner = 1, name = "Chapter 100: Anchor One", number = 100.0),
            Row(id = 11, owner = 1, name = "Chapter 101", number = 101.0),
            Row(id = 12, owner = 1, name = "Chapter 102", number = 102.0),
            Row(id = 13, owner = 1, name = "Chapter 103: Anchor Two", number = 103.0),
            Row(id = 20, owner = 2, name = "Chapter 200: Anchor One", number = 200.0),
            Row(id = 21, owner = 2, name = "Chapter 201 - 101", number = 201.0),
            Row(id = 22, owner = 2, name = "Chapter 202 - 102", number = 202.0),
            Row(id = 23, owner = 2, name = "Chapter 203: Anchor Two", number = 203.0),
        )

        novelBadgeCount(rows) shouldBe novelListCount(rows)
    }

    @ParameterizedTest
    @EnumSource(value = ContentType::class, names = ["MANGA", "NOVELS"])
    @DisplayName("a chapter read on one source is not unread on the group")
    fun readOnOneSourceAgrees(type: ContentType) = runTest {
        val rows = sharedChapter(type, siblingRead = true)

        badgeCount(type, rows) shouldBe listCount(type, rows)
    }

    @ParameterizedTest
    @EnumSource(value = ContentType::class, names = ["MANGA", "NOVELS"])
    @DisplayName("a stitched group that is fully read reports zero, not nothing")
    fun fullyReadGroupReportsZero(type: ContentType) = runTest {
        // The distinction the library depends on: absent means NOT STITCHED YET, so the row falls back
        // to its leading source's own count. Reading absent as zero badged a freshly stitched library
        // as finished until something else made the list rebuild.
        val rows = listOf(
            Row(id = 10, owner = 1, name = "Chapter 1: Anchor", number = 1.0, read = true),
            Row(id = 20, owner = 2, name = "Chapter 8: Anchor", number = 8.0, read = true),
        )

        groupCounts(type, rows)?.unread shouldBe 0L
    }

    @ParameterizedTest
    @EnumSource(value = ContentType::class, names = ["MANGA", "NOVELS"])
    @DisplayName("a group nothing has stitched is absent, so a caller can tell it apart")
    fun unstitchedGroupIsAbsent(type: ContentType) = runTest {
        insertEntry(type, 1)
        insertEntry(type, 2)
        val _ = groups.createGroup(type, listOf(1, 2))!!
        insertEntryChapter(type, Row(id = 10, owner = 1, name = "Chapter 1: Anchor", number = 1.0))

        units.getGroupCounts(type).isEmpty() shouldBe true
    }

    @Test
    @DisplayName("manga: a sibling's unnumbered chapter is counted the way the list treats it")
    fun mangaUnrecognizedSiblingAgrees() = runTest {
        // Only the leading source's unnumbered chapters reach the list, since nothing can place a
        // sibling's. The badge has to agree about that rather than counting it on its own.
        val rows = listOf(
            Row(id = 10, owner = 1, name = "Chapter 1", number = 1.0),
            Row(id = 11, owner = 1, name = "Chapter 2", number = 2.0),
            Row(id = 20, owner = 2, name = "Chapter 1", number = 1.0),
            Row(id = 21, owner = 2, name = "Extras", number = -1.0),
        )

        mangaBadgeCount(rows) shouldBe mangaListCount(rows)
    }

    @Test
    @DisplayName("manga: one source's scanlator variants are one chapter to both")
    fun mangaScanlatorVariantsAgree() = runTest {
        val rows = listOf(
            Row(id = 10, owner = 1, name = "Chapter 1", number = 1.0),
            Row(id = 11, owner = 1, name = "Chapter 1", number = 1.0),
            Row(id = 20, owner = 2, name = "Chapter 1", number = 1.0),
        )

        mangaBadgeCount(rows) shouldBe mangaListCount(rows)
    }

    @ParameterizedTest
    @EnumSource(value = ContentType::class, names = ["MANGA", "NOVELS"])
    @DisplayName("a chapter read and bookmarked only on a sibling counts as read and bookmarked")
    fun groupCountsReadAnyCopy(type: ContentType) = runTest {
        val rows = sharedChapter(type, siblingRead = true, siblingBookmarked = true, ownSecond = true)

        groupCounts(type, rows) shouldBe MergedGroupCounts(total = 2, read = 1, bookmarked = 1)
    }

    /**
     * One chapter both sources carry, as each type pairs copies: a manga copy by its number, a novel copy
     * by its title under another number. [ownSecond] adds a second chapter only the first source has.
     */
    private fun sharedChapter(
        type: ContentType,
        siblingRead: Boolean = false,
        siblingBookmarked: Boolean = false,
        ownSecond: Boolean = false,
    ): List<Row> {
        val novel = type == ContentType.NOVELS
        return listOfNotNull(
            Row(
                id = 10,
                owner = 1,
                name = if (novel) "Chapter 1: Ever His Humble Servant" else "Chapter 1",
                number = 1.0,
            ),
            Row(id = 11, owner = 1, name = if (novel) "Chapter 2: Second" else "Chapter 2", number = 2.0)
                .takeIf { ownSecond },
            Row(
                id = 20,
                owner = 2,
                name = if (novel) "Chapter 8: Ever His Humble Servant" else "Chapter 1",
                number = if (novel) 8.0 else 1.0,
                read = siblingRead,
                bookmark = siblingBookmarked,
            ),
        )
    }

    private suspend fun badgeCount(type: ContentType, rows: List<Row>): Int = when (type) {
        ContentType.NOVELS -> novelBadgeCount(rows)
        else -> mangaBadgeCount(rows)
    }

    private fun listCount(type: ContentType, rows: List<Row>): Int = when (type) {
        ContentType.NOVELS -> novelListCount(rows)
        else -> mangaListCount(rows)
    }

    // The list's answer: one row per chapter the merged list shows, dropping those a member source
    // has already read, which is what the badge claims to count.

    private fun novelListCount(rows: List<Row>): Int {
        val byNovel = rows.groupBy({ it.owner }, { it.toNovelChapter() })
        val merged = NovelChapterAggregation.merge(byNovel)
        val pooled = byNovel.values.flatten()
        val marks = GroupMarks.of(pooled, merged.chapters, merged.units, { it.id }, { it.read }, { it.bookmark })
        return merged.chapters.count { !marks.isRead(it.id, it.read) }
    }

    private fun mangaListCount(rows: List<Row>): Int {
        val bySource = rows.groupBy({ it.owner }, { it.toChapter() })
        val merged = ChapterAggregation.merge(bySource)
        val pooled = bySource.values.flatten()
        val marks = GroupMarks.of(pooled, merged.chapters, merged.units, { it.id }, { it.read }, { it.bookmark })
        return merged.chapters.count { !marks.isRead(it.id, it.read) }
    }

    // The badge's answer: the same stitch, stored the way reconciliation stores it, then counted.

    private suspend fun novelBadgeCount(rows: List<Row>): Int = novelGroupCounts(rows)?.unread?.toInt() ?: 0

    private suspend fun mangaBadgeCount(rows: List<Row>): Int = mangaGroupCounts(rows)?.unread?.toInt() ?: 0

    private suspend fun groupCounts(type: ContentType, rows: List<Row>): MergedGroupCounts? = when (type) {
        ContentType.NOVELS -> novelGroupCounts(rows)
        else -> mangaGroupCounts(rows)
    }

    private suspend fun novelGroupCounts(rows: List<Row>): MergedGroupCounts? {
        val owners = rows.map { it.owner }.distinct()
        owners.forEach { insertNovel(it) }
        val group = groups.createGroup(ContentType.NOVELS, owners)!!
        rows.forEach { insertNovelChapter(it) }
        val chapters = rows.map { it.toNovelChapter() }
        val merged = NovelChapterAggregation.merge(chapters.groupBy { it.novelId })
        units.replaceGroup(
            ContentType.NOVELS,
            group,
            GroupStitch(
                storedUnitsOf(chapters, merged, { it.id }, { it.name }, { it.chapterNumber }, { it.sourceOrder }),
                recognizedCounts = emptyMap(),
            ),
            ranking = null,
        )
        return units.getGroupCounts(ContentType.NOVELS)[group]
    }

    private suspend fun mangaGroupCounts(rows: List<Row>): MergedGroupCounts? {
        val owners = rows.map { it.owner }.distinct()
        owners.forEach { insertManga(it) }
        val group = groups.createGroup(ContentType.MANGA, owners)!!
        rows.forEach { insertChapter(it) }
        val chapters = rows.map { it.toChapter() }
        val merged = ChapterAggregation.merge(chapters.groupBy { it.mangaId })
        units.replaceGroup(
            ContentType.MANGA,
            group,
            GroupStitch(
                storedUnitsOf(chapters, merged, { it.id }, { it.name }, { it.chapterNumber }, { it.sourceOrder }),
                recognizedCounts = emptyMap(),
            ),
            ranking = null,
        )
        return units.getGroupCounts(ContentType.MANGA)[group]
    }

    private fun Row.toNovelChapter() = NovelChapter(
        id = id,
        novelId = owner,
        url = "/$owner/$id",
        name = name,
        read = read,
        bookmark = false,
        lastTextProgress = 0,
        chapterNumber = number,
        sourceOrder = id,
        dateFetch = Instant.fromEpochMilliseconds(0L),
        dateUpload = null,
        page = "",
    )

    private fun Row.toChapter() = Chapter.create().copy(
        id = id,
        mangaId = owner,
        url = "/$owner/$id",
        name = name,
        read = read,
        chapterNumber = number,
        sourceOrder = id,
    )

    private suspend fun insertEntry(type: ContentType, id: Long) = when (type) {
        ContentType.NOVELS -> insertNovel(id)
        else -> insertManga(id)
    }

    private suspend fun insertEntryChapter(type: ContentType, row: Row) = when (type) {
        ContentType.NOVELS -> insertNovelChapter(row)
        else -> insertChapter(row)
    }

    private suspend fun insertManga(id: Long) {
        driver.execute(
            null,
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, " +
                "state_initialized, user_reader_flags, user_chapter_flags, " +
                "state_cover_last_modified, user_favorite_at, remote_update_strategy, " +
                "state_chapter_fetch_interval, user_notes, remote_memo) VALUES ($id, 1, " +
                "'m-url-$id', 'title', 0, 0, 0, 0, 0, 0, 0, 0, '', '{}')",
            0,
        ).await()
    }

    private suspend fun insertNovel(id: Long) {
        driver.execute(
            null,
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, " +
                "favorite_at) VALUES ($id, 'src', 'n-url-$id', 'title', 0, 0, 0, 0)",
            0,
        ).await()
    }

    private suspend fun insertChapter(row: Row) {
        driver.execute(
            null,
            "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_scanlator, " +
                "user_read, user_bookmark, user_last_page_read, remote_chapter_number, " +
                "remote_order, state_date_fetch, remote_date_upload, remote_memo) VALUES " +
                "(${row.id}, ${row.owner}, '/${row.owner}/${row.id}', '${row.name}', NULL, " +
                "${if (row.read) 1 else 0}, ${if (row.bookmark) 1 else 0}, 0, ${row.number}, " +
                "${row.id}, 0, 0, '{}')",
            0,
        ).await()
    }

    private suspend fun insertNovelChapter(row: Row) {
        driver.execute(
            null,
            "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, chapter_number, " +
                "source_order, date_fetch, date_upload) " +
                "VALUES (${row.id}, ${row.owner}, '/${row.owner}/${row.id}', '${row.name}', " +
                "${if (row.read) 1 else 0}, ${if (row.bookmark) 1 else 0}, ${row.number}, ${row.id}, 0, 0)",
            0,
        ).await()
    }
}
