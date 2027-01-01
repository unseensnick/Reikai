package reikai.data.local

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.chapter.ChapterCopyMarkRepositoryImpl
import reikai.data.chapter.ChapterTombstoneRepositoryImpl
import reikai.domain.chapter.ChapterCoverage
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.local.MovedChapterFiles
import reikai.domain.local.SeriesRename
import reikai.domain.local.VolumeOwner
import reikai.domain.local.VolumeRowMove
import reikai.source.local.localChapterUnit
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings

/** A chapter moved to another local series keeps its read state and what is keyed by its address, both types. */
class LocalChapterMoveRepositoryTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database

    @BeforeEach
    fun setUp() = runTest {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        database = DatabaseBindings.providesDatabase(driver)
    }

    @AfterEach
    fun tearDown() = driver.close()

    private suspend fun exec(sql: String) = driver.execute(null, sql, 0).await()

    private suspend fun one(sql: String): String = driver.executeQuery(
        null,
        sql,
        { cursor -> QueryResult.Value(cursor.next().value.let { cursor.getString(0) }) },
        0,
    ).await().orEmpty()

    private suspend fun rows(sql: String): List<String> = driver.executeQuery(
        null,
        sql,
        { cursor ->
            QueryResult.Value(
                buildList { while (cursor.next().value) add(cursor.getString(0).orEmpty()) },
            )
        },
        0,
    ).await()

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `the chapter moves to the other series, still read, with its number correction`(type: Type) = runTest {
        type.seed.forEach { val _ = exec(it) }

        regroup(type.storedType)

        listOf(one(type.chapterQuery), one(type.overrideQuery)) shouldBe listOf("1|B/c1|1", "1|B/c1")
    }

    /** Told again with each replay, it would move the mark of whatever chapter has taken the old address since. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a move whose files wait to be carried is told as landed once`(type: Type) = runTest {
        type.seed.forEach { val _ = exec(it) }
        val landed = mutableListOf<String>()
        val files = object : MovedChapterFiles {
            override suspend fun carry(type: StoredType, moved: List<MovedChapter>) = false
            override suspend fun landed(type: StoredType, moved: List<MovedChapter>) {
                landed += moved.map { it.toUrl }
            }
        }
        val moves = LocalChapterMoveRepositoryImpl(database, ChapterTombstoneRepositoryImpl(database), files)

        moves.regroup(type.storedType, SERIES, emptyList(), listOf(B_IN_A), emptyList(), ::localChapterUnit)
        moves.replayCarries()

        landed shouldBe listOf("B/c1")
    }

    /** The rows are the only record of it, so a kill or a full disk between the two once left the chapter shown. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a move whose hidden marks could not follow is told again at the next start`(type: Type) = runTest {
        type.seed.forEach { val _ = exec(it) }
        var full = true
        val landed = mutableListOf<String>()
        val files = object : MovedChapterFiles {
            override suspend fun carry(type: StoredType, moved: List<MovedChapter>) = true
            override suspend fun landed(type: StoredType, moved: List<MovedChapter>) {
                check(!full) { "the disk is full" }
                landed += moved.map { it.toUrl }
            }
        }
        val moves = LocalChapterMoveRepositoryImpl(database, ChapterTombstoneRepositoryImpl(database), files)
        moves.regroup(type.storedType, SERIES, emptyList(), listOf(B_IN_A), emptyList(), ::localChapterUnit)
        // Delete translation, which takes back what has still to be carried, knows nothing of the mark
        PendingCarriesImpl(database).run { drop(all()) }
        full = false

        moves.replayCarries()
        moves.replayCarries()

        landed shouldBe listOf("B/c1")
    }

    /** The caller puts a failed move back, which for rows already moved would leave them naming files elsewhere. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a move whose rows landed does not fail for the files it carries after them`(type: Type) = runTest {
        type.seed.forEach { val _ = exec(it) }
        val files = object : MovedChapterFiles {
            override suspend fun carry(type: StoredType, moved: List<MovedChapter>) = true
            override suspend fun landed(type: StoredType, moved: List<MovedChapter>) = error("the disk is full")
        }
        val moves = LocalChapterMoveRepositoryImpl(database, ChapterTombstoneRepositoryImpl(database), files)

        moves.regroup(type.storedType, SERIES, emptyList(), listOf(B_IN_A), emptyList(), ::localChapterUnit)

        rows(type.ownerAndUrl) shouldBe listOf("1|B/c1")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a regroup moves every chapter of the volumes it names and none of another folder`(type: Type) = runTest {
        type.seed.forEach { val _ = exec(it) }
        val _ = exec(type.seed.first { "'B/c1', 'C'" in it }.replace("(10, 2, 'B/c1'", "(11, 2, 'C/c2'"))
        val _ = exec(type.tombstone(2, "B/c3"))

        regroup(type.storedType)

        rows(type.ownerAndUrl) shouldBe listOf("1|B/c1", "1|B/c3", "2|C/c2")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter goes to the series the table now names for its volume, and one held all along stays`(type: Type) =
        runTest {
            type.seed.forEach { val _ = exec(it) }
            // A holds B's volume v and a loose chapter of B; the table gives B's folder whole to C but v to A.
            val _ = exec(type.seed.first { "'B/c1', 'C'" in it }.replace("(10, 2, 'B/c1'", "(11, 1, 'B/v/c2'"))
            val _ = exec(type.seed.first { "'B/c1', 'C'" in it }.replace("(10, 2, 'B/c1'", "(12, 1, 'B/c3'"))

            repository().regroup(
                type.storedType,
                mapOf("A" to 1L, "B" to 2L, "C" to 3L),
                emptyList(),
                listOf(VolumeOwner("B", VolumeOwner.WHOLE, "C"), VolumeOwner("B", "v", "A")),
                emptyList(),
                ::localChapterUnit,
            )

            rows(type.ownerAndUrl) shouldBe listOf("1|B/v/c2", "3|B/c1", "3|B/c3")
        }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a regroup writes which series lists the volumes in its own transaction`(type: Type) = runTest {
        type.seed.forEach { val _ = exec(it) }
        val dbType = if (type.storedType == StoredType.NOVELS) 1 else 0
        val _ =
            exec(
                "INSERT INTO local_volume_owner(content_type, folder, volume_key, owner) VALUES ($dbType, 'X', '', 'B')",
            )

        repository().regroup(
            type.storedType,
            SERIES,
            remove = listOf(VolumeOwner("X", "", "B")),
            add = listOf(VolumeOwner("B", VolumeOwner.WHOLE, "A")),
            volumes = emptyList(),
            unitOf = ::localChapterUnit,
        )

        rows("SELECT folder || '|' || volume_key || '|' || owner FROM local_volume_owner") shouldBe listOf("B|/|A")
    }

    /** A restore made before a combine gives both series a row at one address; the move must not fail on it. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter moving onto a row already at its address folds its read state onto that row`(type: Type) =
        runTest {
            type.seed.forEach { val _ = exec(it) }
            val _ = exec(type.unreadChapter(id = 20, owner = 1, url = "B/c1"))
            val _ = exec(type.override(owner = 1, url = "B/c1", number = 7.0))

            regroup(type.storedType)

            listOf(rows(type.ownerAndUrl), one(type.readAt("B/c1")), rows(type.overrideOwners)) shouldBe
                listOf(listOf("1|B/c1"), "1", listOf("1|7.0"))
        }

    @ParameterizedTest
    @CsvSource(
        "MANGA,false,false,true",
        "MANGA,true,false,true",
        "MANGA,false,true,true",
        "MANGA,true,true,true",
        "NOVEL,false,false,true",
        "NOVEL,true,false,true",
        "NOVEL,false,true,true",
        "NOVEL,true,true,true",
        "MANGA,false,true,false",
        "MANGA,true,true,false",
        "NOVEL,false,true,false",
        "NOVEL,true,true,false",
    )
    fun `a move keeps the destination reset even when the arriving chapter has more edits`(
        type: Type,
        sourceMissing: Boolean,
        destinationMissing: Boolean,
        destinationKeyed: Boolean,
    ) = runTest {
        val _ = exec("PRAGMA foreign_keys = ON")
        type.seed.forEach { val _ = exec(it) }
        val url = "B/c1"
        val _ = exec(type.unreadChapter(20, 1, url))
        val stored = type.storedType
        val marks = ChapterCopyMarkRepositoryImpl(database, backgroundScope)
        val tombstones = ChapterTombstoneRepositoryImpl(database)
        suspend fun edit(owner: Long, id: Long, part: Int?) {
            val prior = checkNotNull(marks.coverage(stored, owner, id, url))
            checkNotNull(marks.setCoverage(prior, part?.let { ChapterCoverage(5, 5, it, 3) }))
        }
        suspend fun remove(owner: Long, id: Long) {
            val _ = tombstones.capturing(stored, owner, listOf(id), emptyList()) {
                when (type) {
                    Type.MANGA -> database.local_moveQueries.deleteMangaChapter(id)
                    Type.NOVEL -> database.local_moveQueries.deleteNovelChapter(id)
                }
            }
        }
        val prefix = if (type == Type.MANGA) "manga" else "novel"
        val _ = exec("INSERT INTO ${prefix}_release_reference VALUES (10, 'arriving')")
        if (destinationKeyed) {
            val _ = exec("INSERT INTO ${prefix}_release_reference VALUES (20, 'destination')")
        }
        suspend fun setFlags(id: Long, value: Int) {
            val _ = exec(
                when (type) {
                    Type.MANGA -> "UPDATE chapter SET user_read = $value, user_bookmark = $value WHERE id = $id"
                    Type.NOVEL -> "UPDATE novel_chapters SET read = $value, bookmark = $value WHERE _id = $id"
                },
            )
        }
        for (value in listOf(0, 1, 0, 1)) setFlags(10, value)
        for (value in listOf(1, 0)) setFlags(20, value)
        for (part in 1..3) edit(2, 10, part)
        edit(1, 20, 1)
        edit(1, 20, null)
        val reset = checkNotNull(marks.coverage(stored, 1, 20, url))
        reset.revision shouldBe 2L
        if (sourceMissing) remove(2, 10)
        if (!destinationKeyed) {
            // Opening the coverage editor assigns a key. Model the older record that predates key capture.
            val _ = exec("DELETE FROM ${prefix}_release_reference WHERE chapter_id = 20")
        }
        if (destinationMissing) {
            remove(1, 20)
            // Current capture assigns a key even before the first export. A legacy tombstone has none.
            if (!destinationKeyed) {
                val _ = exec("DELETE FROM ${prefix}_chapter_tombstone_key WHERE ${prefix}_id = 1 AND url = '$url'")
            }
        }

        regroup(stored)

        val landed = when {
            !destinationMissing -> 20L
            !sourceMissing -> 10L
            else -> {
                val _ = exec(type.unreadChapter(30, 1, url))
                tombstones.settle(stored, 1, listOf(url))
                30L
            }
        }
        // Opening the coverage editor assigns a fresh key to a legacy chapter.
        val keys = rows("SELECT release_key FROM ${prefix}_release_reference WHERE chapter_id = $landed")
        keys shouldBe if (destinationKeyed) listOf("destination") else emptyList()
        val kept = checkNotNull(marks.coverage(stored, 1, landed, url))
        kept.origin shouldBe reset.origin
        kept.revision shouldBe 2L
        kept.coverage shouldBe null
        val state = when (type) {
            Type.MANGA -> "SELECT user_read || user_bookmark FROM chapter WHERE id = $landed"
            Type.NOVEL -> "SELECT read || bookmark FROM novel_chapters WHERE _id = $landed"
        }
        one(state) shouldBe "00"
        rows(
            "SELECT field || ':' || value || ':' || revision FROM ${prefix}_release_decision " +
                "WHERE chapter_id = $landed AND field IN ('read', 'bookmark') ORDER BY field",
        ) shouldBe listOf("bookmark:0:2", "read:0:2")
        rows(type.tombstoneUrls) shouldBe emptyList()
    }

    /** Under its old key, an old backup of the arriving file could outrank the correction that stays. */
    @ParameterizedTest
    @CsvSource("MANGA,true", "NOVEL,true", "MANGA,false", "NOVEL,false")
    fun `a file landing on a removed one's corrected number takes its key and edit`(type: Type, edited: Boolean) =
        runTest {
            val _ = exec("PRAGMA foreign_keys = ON")
            type.seed.forEach { val _ = exec(it) }
            val url = "B/c1"
            val _ = exec(type.unreadChapter(20, 1, url))
            val prefix = if (type == Type.MANGA) "manga" else "novel"
            val table = "${prefix}_chapter_number_override"
            val _ = exec("INSERT INTO ${prefix}_release_reference VALUES (10, 'arriving'), (20, 'destination')")
            val _ = exec("DELETE FROM $table")
            val _ = exec("INSERT INTO $table VALUES (2, '$url', 5.0, 1.0), (1, '$url', 9.0, 1.0)")
            val _ = exec("INSERT INTO ${prefix}_release_decision VALUES (10, 'number', 0, '5.0', 'device', 5)")
            // One corrected before edits were kept has the number alone
            if (edited) {
                val _ = exec("INSERT INTO ${prefix}_release_decision VALUES (20, 'number', 0, '9.0', 'device', 1)")
            }
            val _ = ChapterTombstoneRepositoryImpl(database).capturing(type.storedType, 1, listOf(20L), emptyList()) {
                when (type) {
                    Type.MANGA -> database.local_moveQueries.deleteMangaChapter(20)
                    Type.NOVEL -> database.local_moveQueries.deleteNovelChapter(20)
                }
            }

            // Nor did such a file leave a key
            if (!edited) {
                val _ = exec("DELETE FROM ${prefix}_chapter_tombstone_key WHERE ${prefix}_id = 1 AND url = '$url'")
            }

            regroup(type.storedType)

            rows("SELECT release_key FROM ${prefix}_release_reference WHERE chapter_id = 10") shouldBe
                listOfNotNull("destination".takeIf { edited })
            one("SELECT number FROM $table WHERE ${prefix}_id = 1 AND url = '$url'") shouldBe "9.0"
            rows(
                "SELECT value || ':' || revision FROM ${prefix}_release_decision WHERE chapter_id = 10",
            ) shouldBe if (edited) listOf("9.0:1") else emptyList()
        }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an arriving bookmark does not prevent a missing destination from retaining its read identity`(type: Type) =
        runTest {
            val _ = exec("PRAGMA foreign_keys = ON")
            type.seed.forEach { val _ = exec(it) }
            val _ = exec(type.unreadChapter(20, 1, "B/c1"))
            val prefix = if (type == Type.MANGA) "manga" else "novel"
            val _ = exec("INSERT INTO ${prefix}_release_reference VALUES (10, 'arriving'), (20, 'destination')")
            val _ = exec(
                when (type) {
                    Type.MANGA -> "UPDATE chapter SET user_bookmark = 1 WHERE id = 10"
                    Type.NOVEL -> "UPDATE novel_chapters SET bookmark = 1 WHERE _id = 10"
                },
            )
            val _ = exec(
                "INSERT INTO ${prefix}_release_decision VALUES (20, 'read', 0, '0', 'device', 2)",
            )
            val _ = ChapterTombstoneRepositoryImpl(database).capturing(type.storedType, 1, listOf(20L), emptyList()) {
                when (type) {
                    Type.MANGA -> database.local_moveQueries.deleteMangaChapter(20)
                    Type.NOVEL -> database.local_moveQueries.deleteNovelChapter(20)
                }
            }

            regroup(type.storedType)

            one("SELECT release_key FROM ${prefix}_release_reference WHERE chapter_id = 10") shouldBe "destination"
            rows(
                "SELECT field || ':' || value FROM ${prefix}_release_decision WHERE chapter_id = 10 ORDER BY field",
            ) shouldBe listOf("bookmark:1", "read:0")
            val state = when (type) {
                Type.MANGA -> "SELECT user_read || user_bookmark FROM chapter WHERE id = 10"
                Type.NOVEL -> "SELECT read || bookmark FROM novel_chapters WHERE _id = 10"
            }
            one(state) shouldBe "01"
        }

    @Test
    fun `a moved manga chapter's history follows it`() = runTest {
        Type.MANGA.seed.forEach { val _ = exec(it) }
        val _ = exec("INSERT INTO history(manga_id, chapter_id, read_at, read_duration) VALUES (2, 10, 0, 0)")

        regroup(StoredType.MANGA)

        one("SELECT manga_id FROM history WHERE chapter_id = 10") shouldBe "1"
    }

    /** Such as a better copy of a volume whose old file is gone. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an organized file landing on a removed chapter's name takes its kept progress`(type: Type) = runTest {
        // Never read, rather than marked unread, which would win over the kept progress
        type.seed.forEach {
            val _ = exec(it.replace("'C', NULL, 1,", "'C', NULL, 0,").replace("'C', 1, 0,", "'C', 0, 0,"))
        }
        val _ = exec(type.tombstone(2, "Bee/c1", read = 1))
        var movedFiles = false

        repository().organize(type.storedType, RENAME, emptyList(), emptyList(), { movedFiles = true }, ::toBee)

        movedFiles shouldBe true
        one(type.chapterQuery) shouldBe "2|Bee/c1|1"
        rows(type.tombstoneUrls) shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an organized file cannot land on another chapter's name`(type: Type) = runTest {
        type.seed.forEach { val _ = exec(it) }
        val _ = exec(type.unreadChapter(20, 2, "Bee/c1"))
        var movedFiles = false
        shouldThrow<IllegalStateException> {
            repository().organize(type.storedType, RENAME, emptyList(), emptyList(), { movedFiles = true }, ::toBee)
        }
        movedFiles shouldBe false
        one(type.seriesQuery) shouldBe "B"
        rows(type.chapterUrls).sorted() shouldBe listOf("B/c1", "Bee/c1")
    }

    /** The default keeps no row, so the setting a gone series left at the new name must not pass to this one. */
    @Test
    fun `a manga series renamed with the default Loose files setting drops one left at the new name`() = runTest {
        Type.MANGA.seed.forEach { val _ = exec(it) }
        val _ = exec("INSERT INTO local_manga_loose(series, mode) VALUES ('Bee', 2)")

        repository().rename(StoredType.MANGA, SeriesRename(2, "B", "Bee", emptyMap()), ::toBee)

        one("SELECT count(*) FROM local_manga_loose") shouldBe "0"
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a renamed series takes its new address, its chapters', and its volumes' names and picked chip`(type: Type) =
        runTest {
            type.seed.forEach { val _ = exec(it) }
            val dbType = if (type.storedType == StoredType.NOVELS) 1 else 0
            val _ = exec(
                "INSERT INTO local_volume(content_type, series, volume_key, position, label) VALUES ($dbType, 'B', 'v1', 0, 'One')",
            )
            val _ = exec("INSERT INTO local_volume_pick(content_type, entry_id, volume_key) VALUES ($dbType, 2, 'v1')")

            repository().rename(type.storedType, SeriesRename(2, "B", "Bee", mapOf("v1" to "Vol. 1")), ::toBee)

            listOf(
                one(type.seriesQuery),
                one(type.chapterQuery),
                one("SELECT series || '|' || volume_key || '|' || label FROM local_volume"),
                one("SELECT volume_key FROM local_volume_pick"),
            ) shouldBe listOf("Bee", "2|Bee/c1|1", "Bee|Vol. 1|One", "Vol. 1")
        }

    @Test
    fun `a moved volume takes its saved order and name to its new series and key`() = runTest {
        val _ = exec(
            "INSERT INTO local_volume(content_type, series, volume_key, position, label) VALUES (0, 'B', 'v1', 0, 'One')",
        )

        moveVolumes(VolumeRowMove("B", "v1", "A", "B/v1", 3))

        one("SELECT series || '|' || volume_key || '|' || position || '|' || label FROM local_volume") shouldBe
            "A|B/v1|3|One"
    }

    @Test
    fun `a volume moving onto the saved row of a deleted one replaces it`() = runTest {
        val _ = exec(
            "INSERT INTO local_volume(content_type, series, volume_key, position, label) VALUES (0, 'A', 'v1', 9, 'Old')",
        )
        val _ = exec(
            "INSERT INTO local_volume(content_type, series, volume_key, position, label) VALUES (0, 'B', 'v1', 0, 'One')",
        )

        moveVolumes(VolumeRowMove("B", "v1", "A", "v1", 1))

        rows("SELECT series || '|' || volume_key || '|' || position || '|' || label FROM local_volume") shouldBe
            listOf("A|v1|1|One")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a regroup that fails part way writes nothing`(type: Type) = runTest {
        type.seed.forEach { val _ = exec(it) }

        // Placing the chapters fails after the owner rows are written.
        val _ = runCatching {
            repository().regroup(
                type.storedType,
                SERIES,
                remove = emptyList(),
                add = listOf(VolumeOwner("B", VolumeOwner.WHOLE, "A")),
                volumes = emptyList(),
                unitOf = { error("unreadable address $it") },
            )
        }

        listOf(one(type.chapterQuery), one("SELECT count(*) FROM local_volume_owner")) shouldBe listOf("2|B/c1|1", "0")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a rename onto the saved rows of deleted files replaces them`(type: Type) = runTest {
        type.seed.forEach { val _ = exec(it) }
        val dbType = if (type.storedType == StoredType.NOVELS) 1 else 0
        listOf("('B', 'v1', 0, 'One')", "('B', 'Vol. 1', 9, 'Old')", "('Bee', 'v9', 9, 'Old')").forEach {
            val _ = exec(
                "INSERT INTO local_volume(content_type, series, volume_key, position, label) VALUES ($dbType, ${it.drop(
                    1,
                )}",
            )
        }

        repository().rename(type.storedType, SeriesRename(2, "B", "Bee", mapOf("v1" to "Vol. 1")), ::toBee)

        rows("SELECT series || '|' || volume_key || '|' || label FROM local_volume") shouldBe listOf("Bee|Vol. 1|One")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `deleted volumes forget their saved order and the chip left on them`(type: Type) = runTest {
        val dbType = if (type.storedType == StoredType.NOVELS) 1 else 0
        val _ =
            exec("INSERT INTO local_volume(content_type, series, volume_key, position) VALUES ($dbType, 'B', 'v1', 0)")
        val _ =
            exec("INSERT INTO local_volume(content_type, series, volume_key, position) VALUES ($dbType, 'B', 'v2', 1)")
        val _ = exec("INSERT INTO local_volume_pick(content_type, entry_id, volume_key) VALUES ($dbType, 2, 'v1')")

        repository().forgetVolumes(type.storedType, 2, "B", mapOf("v1" to "B/v1/"))

        rows("SELECT volume_key FROM local_volume") + rows("SELECT volume_key FROM local_volume_pick") shouldBe
            listOf("v2")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `deleted volumes drop their kept reading state, other volumes' kept, and leave the rows to the listing`(
        type: Type,
    ) = runTest {
        type.seed.forEach { val _ = exec(it) }
        // The seeded chapter is B/c1; a chapter of volume v1 beside it, and tombstones of both volumes.
        val _ = exec(type.seed.first { "'B/c1', 'C'" in it }.replace("(10, 2, 'B/c1'", "(11, 2, 'B/v1/c2'"))
        val _ = exec(type.tombstone(2, "B/v1/c3"))
        val _ = exec(type.tombstone(2, "B/v10/c4"))

        repository().forgetVolumes(type.storedType, 2, "B", mapOf("v1" to "B/v1/"))

        rows(type.chapterUrls) + rows(type.tombstoneUrls) shouldBe listOf("B/c1", "B/v1/c2", "B/v10/c4")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a moved chapter's kept reading state moves with it`(type: Type) = runTest {
        // The chapter's file is gone, so it has no row, only its kept state at the old address.
        type.seed.filterNot { "'B/c1', 'C'" in it }.forEach { val _ = exec(it) }
        val _ = exec(type.tombstone(2, "B/c1", read = 1))

        regroup(type.storedType)

        rows(type.tombstoneState) shouldBe listOf("1|B/c1|1|0")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a kept state landing where a row already is folds onto the row and is spent`(type: Type) = runTest {
        // The row is at the destination already, unread, and the old address holds only the kept state, as a
        // refresh that slipped in between the files and the rows leaves them.
        type.seed.filterNot { "'B/c1', 'C'" in it }.forEach { val _ = exec(it) }
        val _ = exec(
            type.seed.first { "'B/c1', 'C'" in it }
                .replace("(10, 2, 'B/c1'", "(11, 1, 'B/c1'")
                .replace("'C', NULL, 1,", "'C', NULL, 0,")
                .replace("'C', 1, 0,", "'C', 0, 0,"),
        )
        val _ = exec(type.tombstone(2, "B/c1", read = 1))

        regroup(type.storedType)

        listOf(one(type.readAt("B/c1")), rows(type.tombstoneUrls).size.toString()) shouldBe listOf("1", "0")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a kept state landing on another folds onto it`(type: Type) = runTest {
        type.seed.filterNot { "'B/c1', 'C'" in it }.forEach { val _ = exec(it) }
        val _ = exec(type.tombstone(2, "B/c1", read = 1, progress = 3))
        val _ = exec(type.tombstone(1, "B/c1", read = 0, progress = 9))

        regroup(type.storedType)

        rows(type.tombstoneState) shouldBe listOf("1|B/c1|1|9")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a regroup settles only the keys it wrote`(type: Type) = runTest {
        type.seed.forEach { val _ = exec(it) }
        // A row and a kept state at one key elsewhere in the owner, as a restore in flight leaves them.
        val _ = exec(
            type.seed.first { "'B/c1', 'C'" in it }
                .replace("(10, 2, 'B/c1'", "(11, 1, 'A/X/c5'")
                .replace("'C', NULL, 1,", "'C', NULL, 0,")
                .replace("'C', 1, 0,", "'C', 0, 0,"),
        )
        val _ = exec(type.tombstone(1, "A/X/c5", read = 1))

        regroup(type.storedType)

        listOf(one(type.readAt("A/X/c5")), rows(type.tombstoneUrls).joinToString()) shouldBe listOf("0", "A/X/c5")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a renamed series takes its kept reading state along, found by the rename itself`(type: Type) = runTest {
        type.seed.forEach { val _ = exec(it) }
        // A chapter with no row, only its kept state, which no caller names: the row step must find it.
        val _ = exec(type.tombstone(2, "B/c9"))

        repository().rename(type.storedType, RENAME, ::toBee)

        rows(type.tombstoneUrls) shouldBe listOf("Bee/c9")
    }

    /**
     * A chapter's own translation epoch and its Fix broken English choice are keyed by owner and address as its
     * stored files are, so they go wherever a move takes the chapter.
     */
    @ParameterizedTest(name = "{0}, {1}")
    @CsvSource("MANGA, REGROUPED", "MANGA, RENAMED", "NOVEL, REGROUPED", "NOVEL, RENAMED")
    fun `a moved chapter's translation epoch and fix go with it`(type: Type, move: Move) = runTest {
        type.seed.forEach { val _ = exec(it) }
        val dbType = if (type.storedType == StoredType.NOVELS) 1 else 0
        val _ = exec(
            "INSERT INTO translation_chapter(content_type, entry_id, chapter_url, epoch) " +
                "VALUES ($dbType, 2, 'B/c1', 'e1')",
        )
        val _ = exec("INSERT INTO translation_fix VALUES ($dbType, 2, 1, 'B/c1', 1)")

        move.run(repository(), type.storedType)

        one("SELECT entry_id || '|' || chapter_url FROM translation_chapter") shouldBe move.landed
        one("SELECT entry_id || '|' || key FROM translation_fix") shouldBe move.landed
    }

    enum class Move(val run: suspend LocalChapterMoveRepositoryImpl.(StoredType) -> Unit, val landed: String) {
        REGROUPED({ regroup(it, SERIES, emptyList(), listOf(B_IN_A), emptyList(), ::localChapterUnit) }, "1|B/c1"),
        RENAMED({ rename(it, RENAME, ::toBee) }, "2|Bee/c1"),
    }

    private fun repository() = LocalChapterMoveRepositoryImpl(database, ChapterTombstoneRepositoryImpl(database)) {
            _,
            _,
        ->
        true
    }

    /** Series B's whole folder going to series A, as a combine writes it. */
    private suspend fun regroup(type: StoredType) =
        repository().regroup(type, SERIES, emptyList(), listOf(B_IN_A), emptyList(), ::localChapterUnit)

    private suspend fun moveVolumes(vararg moves: VolumeRowMove) =
        repository().regroup(
            StoredType.MANGA,
            emptyMap(),
            emptyList(),
            emptyList(),
            moves.toList(),
            ::localChapterUnit,
        )

    private companion object {
        /** The rename's address mapping, series B to Bee, as the callers' url kernel would give it. */
        fun toBee(url: String) = "Bee/" + url.substringAfter('/')

        val SERIES = mapOf("A" to 1L, "B" to 2L)
        val B_IN_A = VolumeOwner("B", VolumeOwner.WHOLE, "A")
        val RENAME = SeriesRename(2, "B", "Bee", emptyMap())
    }

    enum class Type(
        val storedType: StoredType,
        val seed: List<String>,
        val chapterQuery: String,
        val overrideQuery: String,
        val seriesQuery: String,
    ) {
        MANGA(
            StoredType.MANGA,
            listOf(1L to "A", 2L to "B").map { (id, url) ->
                "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                    "user_reader_flags, user_chapter_flags, state_cover_last_modified, user_favorite_at, " +
                    "remote_update_strategy, state_chapter_fetch_interval, user_notes, remote_memo) VALUES " +
                    "($id, 0, '$url', '$url', 0, 1, 0, 0, 0, 1, 0, 0, '', '{}')"
            } + listOf(
                "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_scanlator, user_read, " +
                    "user_bookmark, user_last_page_read, remote_chapter_number, remote_order, state_date_fetch, " +
                    "remote_date_upload, remote_memo) VALUES (10, 2, 'B/c1', 'C', NULL, 1, 0, 0, 1.0, 0, 0, 0, '{}')",
                "INSERT INTO manga_chapter_number_override(manga_id, url, number, source_number) VALUES (2, 'B/c1', 5.0, 1.0)",
            ),
            "SELECT manga_id || '|' || remote_url || '|' || user_read FROM chapter WHERE id = 10",
            "SELECT manga_id || '|' || url FROM manga_chapter_number_override",
            "SELECT remote_url FROM manga WHERE id = 2",
        ),
        NOVEL(
            StoredType.NOVELS,
            listOf(1L to "A", 2L to "B").map { (id, url) ->
                "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                    "VALUES ($id, 'local', '$url', '$url', 0, 0, 0, 0)"
            } + listOf(
                "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, last_text_progress, " +
                    "chapter_number, source_order, date_fetch, date_upload) VALUES (10, 2, 'B/c1', 'C', 1, 0, 0, 1.0, 0, 0, 0)",
                "INSERT INTO novel_chapter_number_override(novel_id, url, number, source_number) VALUES (2, 'B/c1', 5.0, 1.0)",
            ),
            "SELECT novel_id || '|' || url || '|' || read FROM novel_chapters WHERE _id = 10",
            "SELECT novel_id || '|' || url FROM novel_chapter_number_override",
            "SELECT url FROM novels WHERE _id = 2",
        ),
        ;

        /** A kept state at [url] of owner [owner], as a refresh leaves it. */
        fun tombstone(owner: Long, url: String, read: Int = 0, progress: Int = 0) = if (storedType ==
            StoredType.NOVELS
        ) {
            "INSERT INTO novel_chapter_tombstone(novel_id, url, read, bookmark, last_text_progress, " +
                "date_fetch, removed_at) VALUES ($owner, '$url', $read, 0, $progress, 0, 0)"
        } else {
            "INSERT INTO manga_chapter_tombstone(manga_id, url, read, bookmark, last_page_read, " +
                "page_count, date_fetch, removed_at) VALUES ($owner, '$url', $read, 0, $progress, 0, 0, 0)"
        }

        fun unreadChapter(id: Long, owner: Long, url: String) = if (storedType == StoredType.NOVELS) {
            "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, last_text_progress, " +
                "chapter_number, source_order, date_fetch, date_upload) VALUES ($id, $owner, '$url', 'C', 0, 0, 0, 1.0, 0, 0, 0)"
        } else {
            "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_scanlator, user_read, " +
                "user_bookmark, user_last_page_read, remote_chapter_number, remote_order, state_date_fetch, " +
                "remote_date_upload, remote_memo) VALUES ($id, $owner, '$url', 'C', NULL, 0, 0, 0, 1.0, 0, 0, 0, '{}')"
        }

        fun override(owner: Long, url: String, number: Double) = if (storedType == StoredType.NOVELS) {
            "INSERT INTO novel_chapter_number_override(novel_id, url, number, source_number) VALUES ($owner, '$url', $number, 1.0)"
        } else {
            "INSERT INTO manga_chapter_number_override(manga_id, url, number, source_number) VALUES ($owner, '$url', $number, 1.0)"
        }

        val overrideOwners get() = if (storedType == StoredType.NOVELS) {
            "SELECT novel_id || '|' || number FROM novel_chapter_number_override ORDER BY 1"
        } else {
            "SELECT manga_id || '|' || number FROM manga_chapter_number_override ORDER BY 1"
        }

        val chapterUrls get() = if (storedType == StoredType.NOVELS) {
            "SELECT url FROM novel_chapters ORDER BY url"
        } else {
            "SELECT remote_url FROM chapter ORDER BY remote_url"
        }

        /** Every chapter, a row's or a kept state's, as its owner and address. */
        val ownerAndUrl get() = if (storedType == StoredType.NOVELS) {
            "SELECT novel_id || '|' || url FROM novel_chapters UNION ALL " +
                "SELECT novel_id || '|' || url FROM novel_chapter_tombstone ORDER BY 1"
        } else {
            "SELECT manga_id || '|' || remote_url FROM chapter UNION ALL " +
                "SELECT manga_id || '|' || url FROM manga_chapter_tombstone ORDER BY 1"
        }

        val tombstoneUrls get() = if (storedType == StoredType.NOVELS) {
            "SELECT url FROM novel_chapter_tombstone ORDER BY url"
        } else {
            "SELECT url FROM manga_chapter_tombstone ORDER BY url"
        }

        val tombstoneState get() = if (storedType == StoredType.NOVELS) {
            "SELECT novel_id || '|' || url || '|' || read || '|' || last_text_progress FROM novel_chapter_tombstone"
        } else {
            "SELECT manga_id || '|' || url || '|' || read || '|' || last_page_read FROM manga_chapter_tombstone"
        }

        fun readAt(url: String) = if (storedType == StoredType.NOVELS) {
            "SELECT read FROM novel_chapters WHERE url = '$url'"
        } else {
            "SELECT user_read FROM chapter WHERE remote_url = '$url'"
        }
    }
}
