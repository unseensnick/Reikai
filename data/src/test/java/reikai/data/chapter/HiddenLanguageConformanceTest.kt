package reikai.data.chapter

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.domain.chapter.groupsExcluded
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl

/** A hidden language leaves the list whatever its groups, on both types, by the views and by [groupsExcluded] alike. */
class HiddenLanguageConformanceTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database

    @BeforeEach
    fun setUp() = runTest {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        database = DatabaseBindings.providesDatabase(driver)
        Type.entries.forEach { type -> type.statements.forEach { driver.execute(null, it, 0).await() } }
    }

    @AfterEach
    fun tearDown() = driver.close()

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `the languages a series has are offered beside its groups`(type: Type) = runTest {
        type.available(database) shouldBe setOf("A", "B", "lang:fr", "lang:es-419")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `hiding a language hides its chapters and no others`(type: Type) = runTest {
        type.hide(database, setOf("lang:fr"))

        type.visible(database) shouldBe setOf("es", "unnamed")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a group stays hidden beside a language, and the two rules agree`(type: Type) = runTest {
        val hidden = setOf("lang:es-419", "A")
        type.hide(database, hidden)

        type.visible(database) shouldBe setOf("unnamed")
        type.rows(database).filterNot { (_, groups, language) -> groupsExcluded(groups, language, hidden) }
            .map { it.first }.toSet() shouldBe type.visible(database)
    }

    /** Chapter "fr" by A in French, "es" by A and B in Spanish, "unnamed" by B with no language given. */
    enum class Type(table: String, key: String, facts: String) {
        MANGA("chapter", "id", "manga_release_facts") {
            override val rowsSql = listOf(
                "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                    "user_reader_flags, user_chapter_flags, user_favorite_at, remote_update_strategy, " +
                    "state_chapter_fetch_interval, user_notes, remote_memo) " +
                    "VALUES (1, 1, 'u', 'T', 0, 0, 0, 0, 0, 0, 0, '', '{}')",
                "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_scanlator, user_read, " +
                    "user_bookmark, user_last_page_read, remote_chapter_number, remote_order, " +
                    "state_date_fetch, remote_date_upload, " +
                    "remote_memo) VALUES (1, 1, 'fr', 'n', 'A', 0, 0, 0, 1.0, 0, 0, 0, '{}'), " +
                    "(2, 1, 'es', 'n', 'A, B', 0, 0, 0, 2.0, 1, 0, 0, '{}'), " +
                    "(3, 1, 'unnamed', 'n', 'B', 0, 0, 0, 3.0, 2, 0, 0, '{}')",
            )

            override suspend fun available(database: Database) =
                ChapterRepositoryImpl(database).getScanlatorsByMangaId(1L).toSet()

            override suspend fun hide(database: Database, hidden: Set<String>) =
                MangaRepositoryImpl(database).setExcludedScanlators(1L, hidden)

            override suspend fun visible(database: Database) =
                ChapterRepositoryImpl(database).getChapterByMangaId(1L, applyScanlatorFilter = true)
                    .map { it.url }.toSet()

            override suspend fun rows(database: Database) =
                ChapterRepositoryImpl(database).getChapterByMangaId(1L)
                    .map { Triple(it.url, it.scanlators, it.match.language) }
        },
        NOVEL("novel_chapters", "_id", "novel_release_facts") {
            override val rowsSql = listOf(
                "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                    "VALUES (1, 's', 'u', 'T', 0, 0, 0, 0)",
                "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, last_text_progress, " +
                    "chapter_number, source_order, date_fetch, scanlator) VALUES " +
                    "(1, 1, 'fr', 'n', 0, 0, 0, 1.0, 0, 0, 'A'), " +
                    "(2, 1, 'es', 'n', 0, 0, 0, 2.0, 1, 0, 'A, B'), (3, 1, 'unnamed', 'n', 0, 0, 0, 3.0, 2, 0, 'B')",
            )

            override suspend fun available(database: Database) =
                NovelChapterRepositoryImpl(database).getAvailableScanlatorsAsFlow(1L).first()

            override suspend fun hide(database: Database, hidden: Set<String>) =
                NovelChapterRepositoryImpl(database).setExcludedScanlators(1L, hidden)

            override suspend fun visible(database: Database) =
                NovelChapterRepositoryImpl(database).getByNovelId(1L, applyScanlatorFilter = true)
                    .map { it.url }.toSet()

            override suspend fun rows(database: Database) =
                NovelChapterRepositoryImpl(database).getByNovelId(1L)
                    .map { Triple(it.url, it.scanlators, it.match.language) }
        },
        ;

        protected abstract val rowsSql: List<String>

        private val credits = if (table == "chapter") "remote_scanlators" else "scanlators"

        private val named = listOf(
            "UPDATE $table SET $credits = CASE $key WHEN 1 THEN json_array('A') WHEN 2 THEN json_array('A', 'B') " +
                "ELSE json_array('B') END",
            "INSERT INTO $facts(chapter_id, language) VALUES (1, 'fr'), (2, 'es-419')",
        )

        val statements: List<String> get() = rowsSql + named

        abstract suspend fun available(database: Database): Set<String>
        abstract suspend fun hide(database: Database, hidden: Set<String>)
        abstract suspend fun visible(database: Database): Set<String>
        abstract suspend fun rows(database: Database): List<Triple<String, List<String>, String?>>
    }
}
