package reikai.data.chapter

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.domain.chapter.ChapterMatch
import reikai.domain.library.StoredType
import reikai.domain.novel.model.NovelChapter
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.domain.chapter.model.Chapter
import java.sql.SQLException
import kotlin.time.Instant

/**
 * A source sync adds a chapter only when the entry does not already have one at that url, read inside
 * the sync's own transaction, so two syncs racing on one entry cannot store it twice (mihon 6ee529c5a).
 */
class ChapterSyncConformanceTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database

    @BeforeEach
    fun setUp() = runTest {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        database = DatabaseBindings.providesDatabase(driver)
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter the entry already has is not added again`(type: Type) = runTest {
        type.seed(database, url = "c")

        type.sync(database, urls = listOf("c", "d"))

        type.urls(database) shouldBe listOf("c", "d")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a sync reports only the chapters it added`(type: Type) = runTest {
        type.seed(database, url = "c")

        type.sync(database, urls = listOf("c", "d")) shouldBe listOf("d")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a reused url finds only the active chapter and keeps the old one accessible by id`(type: Type) = runTest {
        type.seed(database, url = "c")
        val flags = when (type) {
            Type.MANGA -> "user_read = 1, user_bookmark = 1"
            Type.NOVEL -> "read = 1, bookmark = 1, page = 'old'"
        }
        exec("UPDATE ${type.table} SET unavailable_at = 500, $flags")
        type.urls(database) shouldBe emptyList()
        activeId(type) shouldBe null

        type.sync(database, listOf("c")) shouldBe listOf("c")
        type.sync(database, listOf("c")) shouldBe emptyList()
        type.urls(database) shouldBe listOf("c")
        activeId(type) shouldBe 2L

        when (type) {
            Type.MANGA -> {
                val chapters = ChapterRepositoryImpl(database)
                chapters.getChapterById(1)?.bookmark shouldBe true
                chapters.getChapterByUrl("c").map { it.id } shouldBe listOf(2L)
                chapters.getChapterByMangaId(1, applyScanlatorFilter = true).map { it.id } shouldBe listOf(2L)
                chapters.getChapterSummaryByMangaId(1).chapterCount shouldBe 1L
                database.libraryViewQueries.library().awaitAsOne().run {
                    Triple(totalCount, readCount, bookmarkCount) shouldBe Triple(1L, 0.0, 0.0)
                }
            }
            Type.NOVEL -> {
                val chapters = NovelChapterRepositoryImpl(database)
                chapters.getById(1)?.bookmark shouldBe true
                chapters.getByNovelId(1, applyScanlatorFilter = true).map { it.id } shouldBe listOf(2L)
                chapters.getByNovelIdAndPageAsFlow(1, "old").first() shouldBe emptyList()
                chapters.getDistinctPages(1) shouldBe emptyList()
                chapters.getChapterSummaryByNovelId(1).chapterCount shouldBe 1L
                database.novelLibraryViewQueries.novelLibrary().awaitAsOne().run {
                    Triple(totalCount, readCount, bookmarkCount) shouldBe Triple(1L, 0.0, 0.0)
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `only one chapter at a url can be active even on reactivation`(type: Type) = runTest {
        type.seed(database, url = "c")
        type.sync(database, listOf("d"))
        val url = if (type == Type.MANGA) "remote_url" else "url"
        val reuse = "UPDATE ${type.table} SET $url = 'c' WHERE rowid = 2"
        val reactivate = "UPDATE ${type.table} SET unavailable_at = NULL WHERE rowid = 1"

        shouldThrow<SQLException> { exec(reuse) }
        exec("UPDATE ${type.table} SET unavailable_at = 500 WHERE rowid = 1")
        exec(reuse)
        shouldThrow<SQLException> { exec(reactivate) }
        activeId(type) shouldBe 2L

        exec("UPDATE ${type.table} SET unavailable_at = 500 WHERE rowid = 2")
        activeId(type) shouldBe null
        exec(reactivate)
        activeId(type) shouldBe 1L
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unavailable release keeps its key and decisions until it is deleted`(type: Type) = runTest {
        exec("PRAGMA foreign_keys = ON")
        type.seed(database, url = "c")
        val prefix = type.name.lowercase()
        val keys = "${prefix}_release_reference"
        val decisions = "${prefix}_release_decision"
        val queries = database.release_referenceQueries
        suspend fun resolve(owner: Long) = when (type) {
            Type.MANGA -> queries.mangaReleases(listOf(owner)).awaitAsList().singleOrNull {
                it.release_key == "key"
            }?.id
            Type.NOVEL -> queries.novelReleases(listOf(owner)).awaitAsList().singleOrNull {
                it.release_key == "key"
            }?._id
        }
        exec("INSERT INTO $keys VALUES (1, 'key')")
        exec("INSERT INTO $decisions VALUES (1, 'copy', 0, NULL, 'local', 1)")
        exec("UPDATE ${type.table} SET unavailable_at = 42")
        type.sync(database, listOf("c"))
        resolve(1) shouldBe 1L
        resolve(2) shouldBe null
        shouldThrow<SQLException> { exec("INSERT INTO $keys VALUES (2, 'key')") }
        shouldThrow<SQLException> { exec("INSERT INTO $decisions VALUES (1, 'copy', 1, NULL, 'local', 2)") }
        exec("UPDATE $decisions SET cleared = 1, revision = 2")
        shouldThrow<SQLException> { exec("UPDATE $decisions SET value = '-1'") }
        exec("DELETE FROM ${type.table} WHERE rowid = 1")
        resolve(1) shouldBe null
        exec("INSERT INTO $keys VALUES (2, 'key')")
        resolve(1) shouldBe 2L
        activeId(type) shouldBe 2L
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `correcting and clearing the active release leaves its predecessor alone`(type: Type) = runTest {
        type.seed(database, url = "c")
        val number = if (type == Type.MANGA) "remote_chapter_number" else "chapter_number"
        val format = if (type == Type.MANGA) StoredType.MANGA else StoredType.NOVELS
        val repository = ChapterNumberOverrideRepositoryImpl(database)
        exec("UPDATE ${type.table} SET unavailable_at = 42, $number = 8")
        type.sync(database, listOf("c"))
        exec("UPDATE ${type.table} SET $number = 9 WHERE rowid = 2")
        suspend fun numbers() = when (type) {
            Type.MANGA -> ChapterRepositoryImpl(database).getForBackup(listOf(1L))
                .getValue(1L).associate { it.id to it.chapterNumber }
            Type.NOVEL -> NovelChapterRepositoryImpl(database).getForBackup(listOf(1L))
                .getValue(1L).associate { it.id to it.chapterNumber }
        }

        repository.set(format, 1, "c", 10.0)
        numbers() shouldBe mapOf(1L to 8.0, 2L to 10.0)
        repository.clear(format, 1, "c")
        numbers() shouldBe mapOf(1L to 8.0, 2L to 9.0)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `only the active copy at a reused address supplies matching evidence`(type: Type) = runTest {
        type.seed(database, url = "c")
        exec("UPDATE ${type.table} SET unavailable_at = 42")
        type.sync(database, listOf("c"))
        val prefix = type.name.lowercase()
        val decisions = "${prefix}_release_decision"
        exec("INSERT INTO ${prefix}_release_facts VALUES (1, '1', '1.5a', 'de', 1.5)")
        exec("INSERT INTO ${prefix}_release_facts VALUES (2, '2', '1.5b', 'en', 1.5)")
        exec("INSERT INTO $decisions VALUES (2, 'coverage', 0, '4:4:1:2', 'local', 1)")
        exec("INSERT INTO $decisions VALUES (2, 'read', 0, '0', 'local', 1)")
        val format = when (type) {
            Type.MANGA -> StoredType.MANGA
            Type.NOVEL -> StoredType.NOVELS
        }
        ChapterNumberOverrideRepositoryImpl(database).set(format, 1, "c", 4.0)

        val expected = ChapterMatch("1.5b", "2", "en", "4:4:1:2", explicitUnread = true, corrected = true)
        val old = ChapterMatch("1.5a", "1", "de")
        when (type) {
            Type.MANGA -> {
                val chapters = ChapterRepositoryImpl(database)
                chapters.getChaptersByMangaIds(listOf(1L)).getValue(1L).single().match shouldBe expected
                chapters.getChapterByMangaIdAsFlow(1).first().single().match shouldBe expected
                chapters.getChapterById(1)?.match shouldBe old
            }
            Type.NOVEL -> {
                val chapters = NovelChapterRepositoryImpl(database)
                chapters.getByNovelIds(listOf(1L)).getValue(1L).single().match shouldBe expected
                chapters.getByNovelIdAsFlow(1).first().single().match shouldBe expected
                chapters.getById(1)?.match shouldBe old
            }
        }
        exec("UPDATE $decisions SET cleared = 1, value = NULL, revision = 2 WHERE chapter_id = 2")
        val cleared = when (type) {
            Type.MANGA -> ChapterRepositoryImpl(database).getChapterByUrlAndMangaId("c", 1)?.match
            Type.NOVEL -> NovelChapterRepositoryImpl(database).getByUrlAndNovelId("c", 1)?.match
        }
        cleared shouldBe expected.copy(coverage = null, explicitUnread = false)
    }

    private suspend fun activeId(type: Type) = when (type) {
        Type.MANGA -> ChapterRepositoryImpl(database).getChapterByUrlAndMangaId("c", 1)?.id
        Type.NOVEL -> NovelChapterRepositoryImpl(database).getByUrlAndNovelId("c", 1)?.id
    }

    private suspend fun exec(sql: String) {
        driver.execute(null, sql, 0).await()
    }

    enum class Type(val table: String) {
        MANGA("chapter") {
            override suspend fun seed(database: Database, url: String) {
                database.mangaQueries.insertReturningId(
                    sourceId = 1, remoteUrl = "m", remoteArtist = null, remoteAuthor = null, remoteDescription = null,
                    remoteGenre = null, remoteTitle = "T", remoteStatus = 0, remoteCover = null,
                    userFavoriteAt = Instant.fromEpochMilliseconds(1000),
                    stateChapterLastUpdate = null, stateChapterNextUpdate = null, stateInitialized = false,
                    userReaderFlags = 0, userChapterFlags = 0, stateCoverLastModified = null,
                    remoteUpdateStrategy = UpdateStrategy.ALWAYS_UPDATE,
                    stateChapterFetchInterval = 0, userNotes = "", remoteMemo = JsonObject(emptyMap()),
                ).awaitAsOne()
                sync(database, listOf(url))
            }

            override suspend fun sync(database: Database, urls: List<String>) = ChapterRepositoryImpl(database)
                .updateFromRemote(
                    emptyList(),
                    urls.map {
                        Chapter.create().copy(mangaId = 1, url = it, name = it)
                    },
                    emptyList(),
                )
                .map { it.url }

            override suspend fun urls(database: Database) =
                ChapterRepositoryImpl(database).getChapterByMangaId(1).map { it.url }.sorted()
        },
        NOVEL("novel_chapters") {
            override suspend fun seed(database: Database, url: String) {
                database.novelsQueries.insert(
                    source = "src", url = "n", title = "T", author = null, artist = null, description = null,
                    genre = null, status = 0, thumbnailUrl = null,
                    favoriteAt = Instant.fromEpochMilliseconds(1000),
                    lastUpdate = null, initialized = false,
                    chapterFlags = 0, updateStrategy = UpdateStrategy.ALWAYS_UPDATE,
                    coverLastModified = null, totalPages = 1, notes = "", viewerFlags = 0,
                ).awaitAsOne()
                sync(database, listOf(url))
            }

            override suspend fun sync(database: Database, urls: List<String>) = NovelChapterRepositoryImpl(database)
                .updateFromRemote(emptyList(), urls.map { chapter(it) }, emptyList())
                .map { it.url }

            override suspend fun urls(database: Database) =
                NovelChapterRepositoryImpl(database).getByNovelId(1).map { it.url }.sorted()

            private fun chapter(url: String) = NovelChapter(
                id = -1L, novelId = 1L, url = url, name = url, read = false, bookmark = false,
                lastTextProgress = 0L, chapterNumber = 1.0, sourceOrder = 0L,
                dateFetch = Instant.fromEpochMilliseconds(
                    0,
                ),
                dateUpload = null, page = "",
            )
        }, ;

        abstract suspend fun seed(database: Database, url: String)

        abstract suspend fun sync(database: Database, urls: List<String>): List<String>

        abstract suspend fun urls(database: Database): List<String>
    }
}
