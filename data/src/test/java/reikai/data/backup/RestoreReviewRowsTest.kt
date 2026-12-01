package reikai.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.library.StoredType
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import kotlin.time.Instant

/** The duplicate review's two queries run different SQL per content type, so each is checked over both. */
class RestoreReviewRowsTest {

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `the review reads favourites with their library date, marks the hidden and merged and leaves long text unread`(
        type: Type,
    ) = runTest {
        withRows(type) { rows ->
            val favorites = rows.favorites(type.stored, limit = 10, maxTextBytes = 5)

            favorites.map { it.id }.toSet() shouldBe setOf(1L, 2L, 3L)
            favorites.filter { it.blocked }.map { it.id }.toSet() shouldBe setOf(2L, 3L)
            favorites.all { it.title == "Title" && it.author == null } shouldBe true
            favorites.all { it.favoriteAt == Instant.fromEpochMilliseconds(1) } shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `the highest row id counts rows outside the library too`(type: Type) = runTest {
        withRows(type) { rows -> rows.maxId(type.stored) shouldBe 4L }
    }

    private suspend fun withRows(type: Type, block: suspend (RestoreReviewRowsImpl) -> Unit) {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            Database.Schema.create(driver).await()
            // Three favourites (one hidden, one merged) and one row outside the library, all titled "Title" by an
            // author too long to read.
            type.rows.forEach { driver.execute(null, it, 0).await() }
            block(RestoreReviewRowsImpl(DatabaseBindings.providesDatabase(driver)))
        }
    }

    enum class Type(val stored: StoredType, val rows: List<String>) {
        MANGA(
            StoredType.MANGA,
            listOf(
                """
                INSERT INTO manga (
                    id, source_id, remote_url, remote_title, remote_author, remote_status,
                    remote_update_strategy, remote_memo, user_favorite_at, user_notes,
                    user_reader_flags, user_chapter_flags, state_chapter_fetch_interval, state_initialized
                ) VALUES
                    (1, 1, '/a', 'Title', 'Author', 0, 0, '{}', 1, '', 0, 0, 0, 1),
                    (2, 2, '/a', 'Title', 'Author', 0, 0, '{}', 1, '', 0, 0, 0, 1),
                    (3, 3, '/a', 'Title', 'Author', 0, 0, '{}', 1, '', 0, 0, 0, 1),
                    (4, 4, '/a', 'Title', 'Author', 0, 0, '{}', NULL, '', 0, 0, 0, 1)
                """.trimIndent(),
                "INSERT INTO library_hidden_manga (manga_id) VALUES (2)",
                "INSERT INTO merge_group (_id, content_type) VALUES (1, 0)",
                "INSERT INTO merge_group_manga (group_id, manga_id) VALUES (1, 3)",
            ),
        ),
        NOVELS(
            StoredType.NOVELS,
            listOf(
                """
                INSERT INTO novels (_id, source, url, title, author, status, initialized, chapter_flags, favorite_at)
                VALUES
                    (1, 'a', '/a', 'Title', 'Author', 0, 0, 0, 1),
                    (2, 'b', '/a', 'Title', 'Author', 0, 0, 0, 1),
                    (3, 'c', '/a', 'Title', 'Author', 0, 0, 0, 1),
                    (4, 'd', '/a', 'Title', 'Author', 0, 0, 0, NULL)
                """.trimIndent(),
                "INSERT INTO library_hidden_novel (novel_id) VALUES (2)",
                "INSERT INTO merge_group (_id, content_type) VALUES (1, 1)",
                "INSERT INTO merge_group_novel (group_id, novel_id) VALUES (1, 3)",
            ),
        ),
    }
}
