package reikai.data.migration

import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.toDbValue
import reikai.data.translate.GlossaryRepositoryImpl
import reikai.domain.library.StoredType
import reikai.domain.translate.GlossaryTerm
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.io.File

class GlossaryLanguageMigrationTest {

    private lateinit var file: File
    private lateinit var driver: JdbcSqliteDriver

    @BeforeEach
    fun setUp() {
        file = File.createTempFile("glossary-language", ".db")
        File("src/main/sqldelight/43.db").copyTo(file, overwrite = true)
        driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
    }

    @AfterEach
    fun tearDown() {
        driver.close()
        file.delete()
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an upgraded library keeps different spellings for each language`(type: StoredType) = runTest {
        val database = DatabaseBindings.providesDatabase(driver)
        database.transaction { Database.Schema.migrate(driver, 43, 90).await() }
        SERIES.forEach { driver.execute(null, it, 0).await() }
        database.transaction { Database.Schema.migrate(driver, 90, Database.Schema.version).await() }
        val held = listOf(
            GlossaryTerm("가온", "Gaon", "character", uses = 3),
            GlossaryTerm("나래", "Narae", "place", learned = true, locked = true, uses = 1),
            GlossaryTerm("다솜", "Dasom", "character", learned = true),
        )
        held.forEach { term ->
            driver.execute(
                null,
                "INSERT INTO translation_glossary(content_type, entry_id, source, target, kind, origin, locked, " +
                    "uses) VALUES (${type.toDbValue()}, 1, ?, ?, ?, ?, ?, ?)",
                6,
            ) {
                bindString(0, term.source)
                bindString(1, term.target)
                bindString(2, term.kind)
                bindBoolean(3, term.learned)
                bindBoolean(4, term.locked)
                bindLong(5, term.uses?.toLong())
            }.await()
        }

        val glossary = GlossaryRepositoryImpl(database)
        val stored = glossary.terms(type, 1)
        glossary.stampLearned("en")
        glossary.learn(type, 1, listOf(GlossaryTerm("다솜", "Dásom", learned = true, language = "es")))

        stored shouldBe held
        glossary.terms(type, 1).filter { it.source == "다솜" }.map { it.target to it.language } shouldBe
            listOf("Dasom" to "en", "Dásom" to "es")
    }

    private companion object {
        val SERIES = listOf(
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                "user_reader_flags, user_chapter_flags, state_cover_last_modified, user_favorite_at, " +
                "remote_update_strategy, state_chapter_fetch_interval, user_notes, remote_memo) " +
                "VALUES (1, 7, '/m', 'M', 0, 0, 0, 0, 0, 0, 0, 0, '', '{}')",
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                "VALUES (1, 'src', '/n', 'N', 0, 0, 0, 0)",
        )
    }
}
