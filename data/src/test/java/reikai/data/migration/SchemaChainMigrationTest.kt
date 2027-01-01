package reikai.data.migration

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.data.dedupe.MergedDuplicateRepositoryImpl
import reikai.domain.dedupe.MergedDuplicate
import reikai.domain.dedupe.MergedDuplicateChapter
import reikai.domain.library.ContentType
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.io.File
import java.sql.DriverManager

/**
 * The real migrations run over rows written into the committed 43.db snapshot, the schema before
 * 43.sqm. The snapshot never changes, so these rows stay valid however many migrations follow, which a
 * hand-built older schema would not (database.md). Manga duplicates merge in 50.sqm and novel ones in
 * 51.sqm by one rule, so each case runs over both.
 */
class SchemaChainMigrationTest {

    @Test
    fun `missing chapter groups share an exclusion key after upgrade`() = runTest {
        exec(Type.MANGA.entry(1, "/m", true))
        for (id in 1L..4L) exec(Type.MANGA.chapter(id, 1, "/c/$id", false))
        exec("UPDATE chapters SET scanlator = '  ' WHERE _id = 2")
        exec("UPDATE chapters SET scanlator = 'Group' WHERE _id = 3")
        exec("UPDATE chapters SET scanlator = char(9) WHERE _id = 4")

        migrate().shouldBeEmpty()

        exec("INSERT INTO excluded_scanlator(manga_id, scanlator) VALUES (1, '')")
        val chapters = tachiyomi.data.chapter.ChapterRepositoryImpl(DatabaseBindings.providesDatabase(driver))
        chapters.getChapterByMangaId(1, applyScanlatorFilter = true).map { it.id } shouldBe listOf(3L)
        longs("SELECT id FROM chapter WHERE remote_scanlator = '' ORDER BY id") shouldBe listOf(1L, 2L, 4L)
    }

    @Test
    fun `pre-filter credits stay whole even when the name contains a comma`() = runTest {
        for (type in Type.entries) {
            exec(type.entry(1, "/book", true))
            for (id in 1L..2L) exec(type.chapter(id, 1, "/$id", false))
        }
        migrate(to = 90).shouldBeEmpty()
        exec("UPDATE chapter SET remote_scanlator = char(9) || 'A, Inc.' WHERE id = 1")
        exec("INSERT INTO excluded_scanlator VALUES (1, char(9) || 'A, Inc.'), (1, 'A, Inc.')")
        exec("UPDATE novel_chapters SET scanlator = 'A, Inc.' || char(160) WHERE _id = 1")
        exec("UPDATE novel_chapters SET scanlator = char(9, 160) WHERE _id = 2")

        migrate(from = 90).shouldBeEmpty()

        strings("SELECT scanlator FROM availableScanlatorView ORDER BY scanlator") shouldBe listOf("", "A, Inc.")
        strings("SELECT scanlator FROM novelAvailableScanlatorView ORDER BY scanlator") shouldBe listOf("", "A, Inc.")
        strings("SELECT scanlator FROM excluded_scanlator") shouldBe listOf("A, Inc.")
        longs("SELECT id FROM excludedChapterView") shouldBe listOf(1L)
        exec("INSERT INTO novel_excluded_scanlator VALUES (1, '')")
        longs("SELECT id FROM novelExcludedChapterView") shouldBe listOf(2L)
        // Foreign key enforcement belongs to the connection that performs the delete.
        rewriteSchema("PRAGMA foreign_keys = ON", "DELETE FROM novels WHERE _id = 1")
        longs("SELECT _id FROM novels WHERE _id = 1").shouldBeEmpty()
        longs("SELECT novel_id FROM novel_excluded_scanlator").shouldBeEmpty()
    }

    private lateinit var file: File
    private lateinit var driver: JdbcSqliteDriver

    @BeforeEach
    fun setUp() {
        file = File.createTempFile("schema-chain", ".db")
        File("src/main/sqldelight/43.db").copyTo(file, overwrite = true)
        driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
    }

    @AfterEach
    fun tearDown() {
        driver.close()
        file.delete()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `copies of an entry merge into the one in the library`(type: Type) = runTest {
        exec(type.entry(id = 1, url = "/g/1", favorite = false))
        exec(type.entry(id = 2, url = "/g/1", favorite = true))
        exec(type.entry(id = 3, url = "/g/1", favorite = false))

        migrate()

        longs(type.entryIds) shouldBe listOf(2L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `each merged-away copy is recorded against the entry it merged into`(type: Type) = runTest {
        exec(type.entry(id = 1, url = "/g/1", favorite = false))
        exec(type.entry(id = 2, url = "/g/1", favorite = true))
        exec(type.entry(id = 3, url = "/g/1", favorite = false))
        exec(type.entry(id = 4, url = "/g/4", favorite = true))

        migrate()

        MergedDuplicateRepositoryImpl(DatabaseBindings.providesDatabase(driver)).getAll() shouldContainExactlyInAnyOrder
            listOf(
                MergedDuplicate(type.domainType, 1, 2, type.title(1)),
                MergedDuplicate(type.domainType, 3, 2, type.title(3)),
            )
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `each merged-away chapter is recorded against the kept one with the same url`(type: Type) = runTest {
        exec(type.entry(id = 1, url = "/g/1", favorite = false))
        exec(type.entry(id = 2, url = "/g/1", favorite = true))
        exec(type.chapter(id = 10, entryId = 1, url = "/c/1", read = true))
        exec(type.chapter(id = 20, entryId = 2, url = "/c/1", read = false))
        exec(type.chapter(id = 30, entryId = 1, url = "/c/3", read = false))

        migrate()

        MergedDuplicateRepositoryImpl(DatabaseBindings.providesDatabase(driver)).getChapters() shouldBe
            listOf(MergedDuplicateChapter(type.domainType, 20, 10))
    }

    @Test
    fun `emptying the record empties its chapters too`() = runTest {
        exec(Type.NOVEL.entry(id = 1, url = "/g/1", favorite = false))
        exec(Type.NOVEL.entry(id = 2, url = "/g/1", favorite = true))
        exec(Type.NOVEL.chapter(id = 10, entryId = 1, url = "/c/1", read = true))
        exec(Type.NOVEL.chapter(id = 20, entryId = 2, url = "/c/1", read = false))
        migrate()
        val record = MergedDuplicateRepositoryImpl(DatabaseBindings.providesDatabase(driver))

        record.clear()

        record.getChapters().shouldBeEmpty()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter read on a merged copy stays read`(type: Type) = runTest {
        exec(type.entry(id = 1, url = "/g/1", favorite = false))
        exec(type.entry(id = 2, url = "/g/1", favorite = true))
        exec(type.chapter(id = 10, entryId = 1, url = "/c/1", read = true))
        exec(type.chapter(id = 20, entryId = 2, url = "/c/1", read = false))

        migrate()

        longs(type.readOfEntry2) shouldBe listOf(1L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `history on a merged copy follows its chapter to the kept entry`(type: Type) = runTest {
        exec(type.entry(id = 1, url = "/g/1", favorite = false))
        exec(type.entry(id = 2, url = "/g/1", favorite = true))
        exec(type.chapter(id = 10, entryId = 1, url = "/c/1", read = true))
        exec("INSERT INTO ${type.historyTable}(chapter_id, last_read, time_read) VALUES (10, 500, 60)")

        migrate()

        longs(type.historyOwners) shouldBe listOf(2L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `merging leaves no row pointing at a removed entry`(type: Type) = runTest {
        exec(type.entry(id = 1, url = "/g/1", favorite = false))
        exec(type.entry(id = 2, url = "/g/1", favorite = true))
        exec(type.chapter(id = 10, entryId = 1, url = "/c/1", read = true))
        exec("INSERT INTO categories(_id, name, sort, flags, content_type) VALUES (5, 'A', 1, 0, 0)")
        exec("INSERT INTO ${type.categoryTable}(${type.ownerColumn}, category_id) VALUES (1, 5)")
        exec(
            "INSERT INTO ${type.trackTable}(${type.ownerColumn}, sync_id, remote_id, title, last_chapter_read, " +
                "total_chapters, status, score, remote_url, start_date, finish_date) " +
                "VALUES (1, 1, 7, 't', 1, 0, 0, 0, 'u', 0, 0)",
        )

        migrate().shouldBeEmpty()
    }

    // Rows written while foreign keys went unenforced, the history row hanging off the orphaned chapter.
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `rows left pointing at a missing entry do not fail the upgrade`(type: Type) = runTest {
        exec("INSERT INTO categories(_id, name, sort, flags, content_type) VALUES (5, 'A', 1, 0, 0)")
        exec(type.chapter(id = 10, entryId = 9, url = "/c/1", read = true))
        exec("INSERT INTO ${type.historyTable}(chapter_id, last_read, time_read) VALUES (10, 500, 60)")
        exec("INSERT INTO ${type.categoryTable}(${type.ownerColumn}, category_id) VALUES (9, 5)")
        exec(
            "INSERT INTO ${type.trackTable}(${type.ownerColumn}, sync_id, remote_id, title, last_chapter_read, " +
                "total_chapters, status, score, remote_url, start_date, finish_date) " +
                "VALUES (9, 1, 7, 't', 1, 0, 0, 0, 'u', 0, 0)",
        )

        migrate().shouldBeEmpty()
    }

    // Novel only: migration 65 clears every manga stitch, so the chain end cannot show a manga one kept.
    @Test
    fun `a novel merge group the dedupe did not touch keeps its stitch`() = runTest {
        stitchedGroup(Type.NOVEL)

        migrate(to = 90)
        longs("SELECT chapter_id FROM ${Type.NOVEL.unitTable}") shouldBe listOf(10L)

        // The identity rule invalidates every cached mapping, including this unaffected group.
        migrate(from = 90)
        longs("SELECT chapter_id FROM ${Type.NOVEL.unitTable}").shouldBeEmpty()
        longs("SELECT group_id FROM merged_group_pending WHERE claimed = 0") shouldBe listOf(1L)
    }

    @Test
    fun `every manga stitch is cleared so its group restitches and saves its member counts`() = runTest {
        stitchedGroup(Type.MANGA)

        migrate()

        longs("SELECT chapter_id FROM ${Type.MANGA.unitTable}").shouldBeEmpty()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a stitch stored before the walk order was recorded reads as stale`(type: Type) = runTest {
        stitchedGroup(type)

        migrate()

        longs("SELECT DISTINCT groupId FROM ${type.staleView}") shouldBe listOf(1L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an entry filed twice under one category is filed once`(type: Type) = runTest {
        exec(type.entry(id = 1, url = "/g/1", favorite = true))
        exec("INSERT INTO categories(_id, name, sort, flags, content_type) VALUES (5, 'A', 1, 0, 0)")
        exec("INSERT INTO ${type.categoryTable}(${type.ownerColumn}, category_id) VALUES (1, 5), (1, 5)")

        migrate()

        longs("SELECT count(*) FROM ${type.categoryTableNow}") shouldBe listOf(1L)
    }

    /** Novel 5, manga 6, and places and volume picks for both, beside some left by series no longer there. */
    private suspend fun placedBeforeTheSweep() {
        migrate(to = 97)
        exec(
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags) " +
                "VALUES (5, 's', 'u', 't', 0, 0, 0)",
        )
        exec(
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                "user_reader_flags, user_chapter_flags, state_cover_last_modified, remote_update_strategy, " +
                "state_chapter_fetch_interval, user_notes, remote_memo) " +
                "VALUES (6, 1, 'u', 't', 0, 0, 0, 0, 0, 0, 0, '', '{}')",
        )
        // Each id is a series of one type alone, so a sweep asking the other type's table would take it
        listOf(0 to 6, 1 to 5, 0 to 5, 1 to 6).forEach { (type, id) ->
            exec(
                "INSERT INTO library_manual_order(content_type, entry_id, category_id, position) " +
                    "VALUES ($type, $id, 0, 0)",
            )
            exec("INSERT INTO local_volume_pick(content_type, entry_id, volume_key) VALUES ($type, $id, 'Vol 1')")
        }
        migrate(from = 97).shouldBeEmpty()
    }

    private suspend fun placesAndPicks() = listOf("library_manual_order", "local_volume_pick").map { table ->
        strings("SELECT content_type || ':' || entry_id FROM $table ORDER BY content_type")
    }

    /** Places left by deleted series would go to the next ones given their ids. */
    @Test
    fun `the upgrade drops what deleted series left and keeps what the others have`() = runTest {
        placedBeforeTheSweep()

        placesAndPicks() shouldBe listOf(listOf("0:6", "1:5"), listOf("0:6", "1:5"))
    }

    @Test
    fun `a series deleted after the upgrade takes its places and its volume pick with it`() = runTest {
        placedBeforeTheSweep()

        exec("DELETE FROM novels WHERE _id = 5")
        placesAndPicks() shouldBe listOf(listOf("0:6"), listOf("0:6"))

        exec("DELETE FROM manga WHERE id = 6")
        placesAndPicks() shouldBe listOf(emptyList(), emptyList())
    }

    @Test
    fun `a novel's Last read stamp becomes one history row on its latest-read chapter`() = runTest {
        // Novel 1: progress decides. 3: read beats number. 4: number decides. 2: cleared history, kept
        // cleared. 5: no chapters, nothing to carry. 6: no stamp.
        (1L..6L).forEach { exec(Type.NOVEL.entry(id = it, url = "/n/$it", favorite = true)) }
        listOf(1L to 1001, 2L to 1002, 3L to 1003, 4L to 1004, 5L to 1005).forEach { (id, stamp) ->
            exec("UPDATE novels SET last_read_at = $stamp WHERE _id = $id")
        }
        listOf(
            novelChapter(id = 10, novelId = 1, read = true, progress = 0, number = 9),
            novelChapter(id = 11, novelId = 1, read = false, progress = 40, number = 2),
            novelChapter(id = 20, novelId = 2, read = true, progress = 0, number = 1),
            novelChapter(id = 30, novelId = 3, read = false, progress = 0, number = 9),
            novelChapter(id = 31, novelId = 3, read = true, progress = 0, number = 2),
            novelChapter(id = 40, novelId = 4, read = true, progress = 0, number = 2),
            novelChapter(id = 41, novelId = 4, read = true, progress = 0, number = 7),
            novelChapter(id = 60, novelId = 6, read = true, progress = 0, number = 1),
        ).forEach { exec(it) }
        exec("INSERT INTO novel_history(chapter_id, last_read, time_read) VALUES (20, 0, 50)")

        migrate()

        pairs("SELECT chapter_id, last_read FROM novel_history ORDER BY chapter_id") shouldBe listOf(
            11L to 1001L,
            20L to null,
            31L to 1003L,
            41L to 1004L,
        )
    }

    // The literals NovelDisplayBitRestoreTest pins the restore's copy of this remap with.
    @Test
    fun `a novel's local sort also becomes its local display`() = runTest {
        exec(Type.NOVEL.entry(id = 1, url = "/n/1", favorite = true))
        exec(Type.NOVEL.entry(id = 2, url = "/n/2", favorite = true))
        exec("UPDATE novels SET chapter_flags = 16777216 WHERE _id = 1")
        exec("UPDATE novels SET chapter_flags = 256 WHERE _id = 2")

        migrate()

        longs("SELECT chapter_flags FROM novels ORDER BY _id") shouldBe listOf(16777216L or 67108864L, 256L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a rolled back rebuild keeps the original chapter and can run again without a dispute`(
        type: Type,
    ) = runTest {
        stitchedGroup(type)
        migrate(to = 90).shouldBeEmpty()
        val table = if (type == Type.MANGA) "chapter" else "novel_chapters"
        val database = DatabaseBindings.providesDatabase(driver)
        shouldThrowAny {
            database.transaction {
                Database.Schema.migrate(driver, 90, Database.Schema.version).await()
                longs("SELECT rowid FROM $table WHERE unavailable_at IS NULL") shouldBe listOf(10L)
                error("Interrupted upgrade")
            }
        }.message shouldBe "Interrupted upgrade"
        longs("SELECT count(*) FROM sqlite_master WHERE name = 'chapter_dispute'") shouldBe listOf(0L)
        longs("SELECT rowid FROM $table") shouldBe listOf(10L)

        migrate(from = 90).shouldBeEmpty()
        longs("SELECT rowid FROM $table WHERE unavailable_at IS NULL") shouldBe listOf(10L)
        longs("SELECT count(*) FROM chapter_dispute") shouldBe listOf(0L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `the availability upgrade keeps chapter identity activity and cascades`(type: Type) = runTest {
        stitchedGroup(type)
        migrate(to = 90).shouldBeEmpty()
        val manga = type == Type.MANGA
        val chapters = if (manga) "chapter" else "novel_chapters"
        val sessions = if (manga) "reading_session" else "novel_reading_session"
        if (manga) {
            exec("UPDATE chapter SET user_last_page_read = 7, page_count = 31, user_bookmark = 1 WHERE id = 10")
            exec("INSERT INTO history(id, manga_id, chapter_id, read_at, read_duration) VALUES (21, 1, 10, 900, 60)")
        } else {
            exec("UPDATE novel_chapters SET last_text_progress = 700, bookmark = 1 WHERE _id = 10")
            exec("INSERT INTO novel_history(_id, chapter_id, last_read, time_read) VALUES (21, 10, 900, 60)")
        }
        exec("INSERT INTO $sessions(_id, chapter_id, ended_at, duration) VALUES (32, 10, 800, 20), (33, 10, 900, 40)")

        migrate(from = 90).shouldBeEmpty()

        longs("SELECT rowid FROM $chapters WHERE unavailable_at IS NULL") shouldBe listOf(10L)
        if (manga) {
            pairs("SELECT user_last_page_read, page_count FROM chapter WHERE user_bookmark") shouldBe listOf(7L to 31L)
        } else {
            longs("SELECT last_text_progress FROM novel_chapters WHERE bookmark") shouldBe listOf(700L)
        }
        exec("DELETE FROM merged_group_pending")
        exec("UPDATE $chapters SET unavailable_at = 1000 WHERE rowid = 10")
        longs("SELECT group_id FROM merged_group_pending WHERE claimed = 0") shouldBe listOf(1L)
        longs("SELECT chapter_id FROM ${type.historyTable} WHERE rowid = 21") shouldBe listOf(10L)
        pairs(type.historyNow) shouldBe listOf(900L to 60L)
        pairs("SELECT ended_at, duration FROM $sessions WHERE chapter_id = 10 ORDER BY _id") shouldBe
            listOf(800L to 20L, 900L to 40L)

        // A clean foreign_key_check alone cannot catch a dropped constraint or a misdirected cascade.
        rewriteSchema("PRAGMA foreign_keys = ON", "DELETE FROM $chapters WHERE rowid = 10")
        longs("SELECT chapter_id FROM ${type.historyTable}").shouldBeEmpty()
        longs("SELECT chapter_id FROM $sessions").shouldBeEmpty()
    }

    // A later migration that rebuilds chapter, manga or novels drops their triggers with the table.
    @Test
    fun `every trigger that lists a group for the reconcile survives the chain`() = runTest {
        migrate()

        longs("SELECT count(*) FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'merged_pending_%'") shouldBe
            listOf(14L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `every group is listed for the reconcile after the upgrade`(type: Type) = runTest {
        stitchedGroup(type)

        migrate()

        longs("SELECT group_id FROM merged_group_pending WHERE claimed = 0") shouldBe listOf(1L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a stitch recorded under the older rules is dropped and listed to be made again`(type: Type) = runTest {
        stitchedGroup(type)
        migrate(to = 90)
        exec("INSERT INTO merged_group_ranking(group_id, ranking) VALUES (1, '1,2')")
        exec("DELETE FROM merged_group_pending WHERE group_id = 1")

        migrate(from = 90)

        longs("SELECT group_id FROM merged_group_ranking").shouldBeEmpty()
        longs("SELECT group_id FROM merged_group_pending WHERE claimed = 0") shouldBe listOf(1L)
    }

    @Test
    fun `the system category still refuses deletion`() = runTest {
        migrate()

        shouldThrowAny { exec("DELETE FROM category WHERE id = 0") }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter with two history rows upgrades to one holding the latest read and the summed duration`(
        type: Type,
    ) = runTest {
        exec(type.entry(id = 1, url = "/g/1", favorite = true))
        exec(type.chapter(id = 10, entryId = 1, url = "/c/1", read = true))
        exec("INSERT INTO ${type.historyTable}(_id, chapter_id, last_read, time_read) VALUES (1, 10, 500, 60)")
        damageUniqueIndex(type.historyTable, "chapter_id")
        exec("INSERT INTO ${type.historyTable}(_id, chapter_id, last_read, time_read) VALUES (2, 10, 700, 40)")

        (migrate() to pairs(type.historyNow)) shouldBe (emptyList<Long>() to listOf(700L to 100L))
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `two tracks on one tracker of an entry that did not merge keep the one furthest read`(type: Type) = runTest {
        exec(type.entry(id = 1, url = "/g/1", favorite = true))
        exec(track(type, id = 1, read = 5))
        damageUniqueIndex(type.trackTable, "${type.ownerColumn}, sync_id")
        exec(track(type, id = 2, read = 3))

        migrate()

        longs(type.trackIdsNow) shouldBe listOf(1L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `tracks of two entries on the same tracker both survive`(type: Type) = runTest {
        exec(type.entry(id = 1, url = "/g/1", favorite = true))
        exec(type.entry(id = 2, url = "/g/2", favorite = true))
        exec(track(type, id = 1, read = 5))
        exec(track(type, id = 2, read = 3, entryId = 2))

        migrate()

        longs(type.trackIdsNow) shouldBe listOf(1L, 2L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `two update errors on one entry upgrade to the latest`(type: Type) = runTest {
        exec(type.entry(id = 1, url = "/g/1", favorite = true))
        exec("INSERT INTO ${type.errorTable}(_id, ${type.ownerColumn}, message, last_update) VALUES (1, 1, 'a', 2)")
        damageUniqueIndex(type.errorTable, type.ownerColumn)
        exec("INSERT INTO ${type.errorTable}(_id, ${type.ownerColumn}, message, last_update) VALUES (2, 1, 'b', 1)")

        migrate()

        longs("SELECT _id FROM ${type.errorTable}") shouldBe listOf(1L)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an entry in two merge groups upgrades to the membership it had first`(type: Type) = runTest {
        exec(type.entry(id = 1, url = "/a", favorite = true))
        exec(type.entry(id = 2, url = "/b", favorite = true))
        exec("INSERT INTO merge_group(_id, content_type) VALUES (1, ${type.contentType}), (2, ${type.contentType})")
        exec("INSERT INTO ${type.memberTable}(group_id, ${type.ownerColumn}) VALUES (1, 1), (1, 2)")
        damageUniqueIndex(type.memberTable, type.ownerColumn)
        exec("INSERT INTO ${type.memberTable}(group_id, ${type.ownerColumn}) VALUES (2, 1)")

        migrate()

        longs("SELECT group_id FROM ${type.memberTable} WHERE ${type.ownerColumn} = 1") shouldBe listOf(1L)
    }

    // Each case writes a row the upgrade deletes or merges, then empties an index on its table.
    @ParameterizedTest
    @MethodSource("damagedIndexes")
    fun `an index missing rows does not fail the upgrade`(case: DamagedIndex) = runTest {
        case.rows.forEach { exec(it) }
        damageIndex(case.index)

        migrate().shouldBeEmpty()
    }

    class DamagedIndex(val index: String, val rows: List<String>) {
        override fun toString() = index
    }

    /** Each type's tables in the 43.db shape, and the reads that answer each case once migrated. */
    enum class Type(
        val domainType: ContentType,
        val contentType: Int,
        val ownerColumn: String,
        val historyTable: String,
        val categoryTable: String,
        val categoryTableNow: String,
        val trackTable: String,
        val memberTable: String,
        val unitTable: String,
        val unitColumns: String,
        val unitValues: String,
        val staleView: String,
        val entryIds: String,
        val readOfEntry2: String,
        val historyOwners: String,
        val historyNow: String,
        val trackIdsNow: String,
        val errorTable: String,
    ) {
        MANGA(
            domainType = ContentType.MANGA,
            contentType = 0,
            ownerColumn = "manga_id",
            historyTable = "history",
            categoryTable = "mangas_categories",
            categoryTableNow = "manga_category",
            trackTable = "manga_sync",
            memberTable = "merge_group_manga",
            unitTable = "merged_chapter_unit",
            unitColumns = "derived_number",
            unitValues = "1",
            staleView = "mergedChapterStaleView",
            entryIds = "SELECT id FROM manga ORDER BY id",
            readOfEntry2 = "SELECT user_read FROM chapter WHERE manga_id = 2",
            historyOwners = "SELECT manga_id FROM history",
            historyNow = "SELECT read_at, read_duration FROM history",
            trackIdsNow = "SELECT id FROM manga_track",
            errorTable = "library_update_errors",
        ) {
            override fun entry(id: Long, url: String, favorite: Boolean) =
                "INSERT INTO mangas(_id, source, url, title, status, favorite, initialized, viewer, chapter_flags, " +
                    "cover_last_modified, date_added) VALUES ($id, 1, '$url', '${title(
                        id,
                    )}', 0, ${favorite.sql}, 0, 0, 0, " +
                    "0, ${if (favorite) 1000 else 0})"

            override fun title(id: Long) = "m$id"

            override fun chapter(id: Long, entryId: Long, url: String, read: Boolean) =
                "INSERT INTO chapters(_id, manga_id, url, name, read, bookmark, last_page_read, chapter_number, " +
                    "source_order, date_fetch, date_upload) VALUES ($id, $entryId, '$url', 'c', ${read.sql}, 0, 0, " +
                    "1, 0, 0, 0)"
        },
        NOVEL(
            domainType = ContentType.NOVELS,
            contentType = 1,
            ownerColumn = "novel_id",
            historyTable = "novel_history",
            categoryTable = "novels_categories",
            categoryTableNow = "novels_categories",
            trackTable = "novel_tracks",
            memberTable = "merge_group_novel",
            unitTable = "merged_novel_chapter_unit",
            unitColumns = "derived_name, derived_number",
            unitValues = "'c', 1",
            staleView = "mergedNovelChapterStaleView",
            entryIds = "SELECT _id FROM novels ORDER BY _id",
            readOfEntry2 = "SELECT read FROM novel_chapters WHERE novel_id = 2",
            historyOwners = "SELECT C.novel_id FROM novel_history H JOIN novel_chapters C ON C._id = H.chapter_id",
            historyNow = "SELECT last_read, time_read FROM novel_history",
            trackIdsNow = "SELECT _id FROM novel_tracks",
            errorTable = "novel_update_errors",
        ) {
            override fun entry(id: Long, url: String, favorite: Boolean) =
                "INSERT INTO novels(_id, source, url, title, status, favorite, initialized, chapter_flags, " +
                    "date_added) VALUES ($id, 's', '$url', '${title(id)}', 0, ${favorite.sql}, 0, 0, " +
                    "${if (favorite) 1000 else 0})"

            override fun title(id: Long) = "n$id"

            override fun chapter(id: Long, entryId: Long, url: String, read: Boolean) =
                "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, chapter_number, " +
                    "source_order, date_fetch, date_upload) VALUES ($id, $entryId, '$url', 'c', ${read.sql}, 0, " +
                    "1, 0, 0, 0)"
        },
        ;

        abstract fun entry(id: Long, url: String, favorite: Boolean): String

        /** The title [entry] writes. */
        abstract fun title(id: Long): String

        abstract fun chapter(id: Long, entryId: Long, url: String, read: Boolean): String

        protected val Boolean.sql get() = if (this) 1 else 0
    }

    /** Group 1 of two library entries, stitched over the first one's only chapter, 10. */
    private suspend fun stitchedGroup(type: Type) {
        exec(type.entry(id = 1, url = "/a", favorite = true))
        exec(type.entry(id = 2, url = "/b", favorite = true))
        exec(type.chapter(id = 10, entryId = 1, url = "/c/1", read = false))
        exec("INSERT INTO merge_group(_id, content_type) VALUES (1, ${type.contentType})")
        exec("INSERT INTO ${type.memberTable}(group_id, ${type.ownerColumn}) VALUES (1, 1), (1, 2)")
        exec(
            "INSERT INTO ${type.unitTable}(chapter_id, group_id, unit, copy_order, ${type.unitColumns}) " +
                "VALUES (10, 1, 0, 0, ${type.unitValues})",
        )
    }

    /**
     * One transaction, as the production driver migrates, since a migration's temp tables live only as
     * long as its connection. Foreign keys are off, sqlite-jdbc's default. Returns the rows the
     * foreign-key check reports, which the production driver throws on.
     */
    private suspend fun migrate(from: Long = 43, to: Long = Database.Schema.version): List<Long> =
        DatabaseBindings.providesDatabase(driver).transactionWithResult {
            Database.Schema.migrate(driver, from, to).await()
            longs("SELECT rowid FROM pragma_foreign_key_check")
        }

    private fun track(type: Type, id: Long, read: Int, entryId: Long = 1) =
        "INSERT INTO ${type.trackTable}(_id, ${type.ownerColumn}, sync_id, remote_id, title, last_chapter_read, " +
            "total_chapters, status, score, remote_url, start_date, finish_date) " +
            "VALUES ($id, $entryId, 1, 7, 't', $read, 0, 0, 0, 'u', 0, 0)"

    /**
     * Swaps the index behind [table]'s unique constraint on [columns] for one holding no rows, the damage
     * that lets in a row the constraint should have refused.
     */
    private fun damageUniqueIndex(table: String, columns: String) = rewriteSchema(
        "CREATE UNIQUE INDEX damaged ON $table($columns) WHERE 0",
        "PRAGMA writable_schema = ON",
        "DELETE FROM sqlite_master WHERE name = 'sqlite_autoindex_${table}_1'",
        "UPDATE sqlite_master SET name = 'sqlite_autoindex_${table}_1', sql = NULL WHERE name = 'damaged'",
    )

    /** Empties [index] while its definition still claims every row of its table. */
    private suspend fun damageIndex(index: String) {
        val sql = strings("SELECT sql FROM sqlite_master WHERE name = '$index'").single()
        rewriteSchema(
            "DROP INDEX $index",
            "$sql WHERE 0",
            "PRAGMA writable_schema = ON",
            "UPDATE sqlite_master SET sql = '$sql' WHERE name = '$index'",
        )
    }

    /**
     * On one connection of its own, since writable_schema holds only for the connection that set it and
     * the driver does not keep one between statements outside a transaction.
     */
    private fun rewriteSchema(vararg sql: String) {
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { connection ->
            connection.createStatement().use { statement -> sql.forEach(statement::execute) }
        }
    }

    private fun novelChapter(id: Long, novelId: Long, read: Boolean, progress: Long, number: Int) =
        "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, last_text_progress, " +
            "chapter_number, source_order, date_fetch, date_upload) VALUES ($id, $novelId, '/c/$id', 'c', " +
            "${if (read) 1 else 0}, 0, $progress, $number, 0, 0, 0)"

    private suspend fun pairs(sql: String): List<Pair<Long, Long?>> = driver.executeQuery(
        null,
        sql,
        { cursor ->
            QueryResult.Value(
                buildList {
                    while (cursor.next().value) add(cursor.getLong(0)!! to cursor.getLong(1))
                },
            )
        },
        0,
    ).await()

    private suspend fun exec(sql: String) {
        driver.execute(null, sql, 0).await()
    }

    private suspend fun longs(sql: String): List<Long> = driver.executeQuery(
        null,
        sql,
        { cursor ->
            QueryResult.Value(
                buildList {
                    while (cursor.next().value) add(cursor.getLong(0)!!)
                },
            )
        },
        0,
    ).await()

    private suspend fun strings(sql: String): List<String> = driver.executeQuery(
        null,
        sql,
        { cursor ->
            QueryResult.Value(
                buildList {
                    while (cursor.next().value) add(cursor.getString(0)!!)
                },
            )
        },
        0,
    ).await()

    companion object {
        private fun orphanTrack(table: String, owner: String) =
            "INSERT INTO $table($owner, sync_id, remote_id, title, last_chapter_read, total_chapters, status, " +
                "score, remote_url, start_date, finish_date) VALUES (9, 1, 7, 't', 1, 0, 0, 0, 'u', 0, 0)"

        /** Every index on a table the upgrade writes in place, with rows that make it write there. */
        @JvmStatic
        fun damagedIndexes() = listOf(
            DamagedIndex("mangas_url_index", listOf(Type.MANGA.entry(1, "/a", true), Type.MANGA.entry(2, "/a", false))),
            DamagedIndex("novels_url_index", listOf(Type.NOVEL.entry(1, "/a", true), Type.NOVEL.entry(2, "/a", false))),
            DamagedIndex("chapters_manga_id_index", listOf(Type.MANGA.chapter(10, 9, "/c", false))),
            DamagedIndex("novel_chapters_novel_id_index", listOf(Type.NOVEL.chapter(10, 9, "/c", false))),
            DamagedIndex(
                "history_history_chapter_id_index",
                listOf("INSERT INTO history(chapter_id, last_read, time_read) VALUES (99, 1, 1)"),
            ),
            DamagedIndex(
                "novel_history_chapter_id_index",
                listOf("INSERT INTO novel_history(chapter_id, last_read, time_read) VALUES (99, 1, 1)"),
            ),
            DamagedIndex(
                "idx_mangas_categories_manga_id",
                listOf("INSERT INTO mangas_categories(manga_id, category_id) VALUES (9, 0)"),
            ),
            DamagedIndex(
                "idx_novels_categories_novel_id",
                listOf("INSERT INTO novels_categories(novel_id, category_id) VALUES (9, 0)"),
            ),
            DamagedIndex("idx_manga_sync_manga_id", listOf(orphanTrack("manga_sync", "manga_id"))),
            DamagedIndex("novel_tracks_novel_id_index", listOf(orphanTrack("novel_tracks", "novel_id"))),
            DamagedIndex(
                "excluded_scanlators_manga_id_index",
                listOf("INSERT INTO excluded_scanlators(manga_id, scanlator) VALUES (9, 's')"),
            ),
            DamagedIndex(
                "search_metadata_uploader_index",
                listOf("INSERT INTO search_metadata(manga_id, uploader, extra, extra_version) VALUES (9, 'u', '', 0)"),
            ),
            DamagedIndex(
                "search_tags_manga_id_index",
                listOf("INSERT INTO search_tags(manga_id, name, type) VALUES (9, 't', 0)"),
            ),
            DamagedIndex(
                "search_titles_manga_id_index",
                listOf("INSERT INTO search_titles(manga_id, title, type) VALUES (9, 't', 0)"),
            ),
            DamagedIndex(
                "merged_chapter_unit_group_index",
                listOf(
                    "INSERT INTO merged_chapter_unit(chapter_id, group_id, unit, copy_order, derived_number) " +
                        "VALUES (10, 9, 0, 0, 1)",
                ),
            ),
            DamagedIndex(
                "merged_novel_chapter_unit_group_index",
                listOf(
                    "INSERT INTO merged_novel_chapter_unit(chapter_id, group_id, unit, copy_order, derived_name, " +
                        "derived_number) VALUES (10, 9, 0, 0, 'c', 1)",
                ),
            ),
            DamagedIndex(
                "idx_feed_saved_search_saved_search",
                listOf("INSERT INTO feed_saved_search(source_key, saved_search, global) VALUES ('s', 9, 0)"),
            ),
            DamagedIndex(
                "idx_merge_group_manga_group_id",
                listOf("INSERT INTO merge_group_manga(group_id, manga_id) VALUES (9, 9)"),
            ),
            DamagedIndex(
                "idx_merge_group_novel_group_id",
                listOf("INSERT INTO merge_group_novel(group_id, novel_id) VALUES (9, 9)"),
            ),
        )
    }
}
