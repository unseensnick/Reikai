package reikai.data.character

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.character.CharacterText
import reikai.domain.character.PortableRelation
import reikai.domain.character.PortableSheet
import reikai.domain.character.SheetRelation
import reikai.domain.library.StoredType
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings

/** Each type's own queries: what a delete takes with it, and a carry written through. */
class CharacterRepositoryTest {

    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    private lateinit var repository: CharacterRepositoryImpl

    @BeforeEach
    fun setUp() = runTest {
        Database.Schema.create(driver).await()
        driver.execute(null, "PRAGMA foreign_keys=ON", 0).await()
        driver.execute(
            null,
            "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                "VALUES (1, 'src', '/novel', 'Title', 0, 0, 0, 0)",
            0,
        ).await()
        driver.execute(
            null,
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                "user_reader_flags, user_chapter_flags, state_cover_last_modified, user_favorite_at, " +
                "remote_update_strategy, state_chapter_fetch_interval, user_notes, remote_memo) " +
                "VALUES (1, 7, '/manga', 'Title', 0, 0, 0, 0, 0, 0, 0, 0, '', '{}')",
            0,
        ).await()
        repository = CharacterRepositoryImpl(DatabaseBindings.providesDatabase(driver))
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    private suspend fun add(type: StoredType, name: String) = repository.insert(type, 1, CharacterText(name, "", ""))

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a deleted character takes its relations both ways`(type: StoredType) = runTest {
        val leon = add(type, "Leon")
        val mira = add(type, "Mira")
        val kai = add(type, "Kai")
        repository.setRelation(type, leon, mira, "brother", null)
        repository.setRelation(type, kai, leon, "master", null)
        repository.setRelation(type, mira, kai, "friend", null)

        repository.delete(type, leon)

        repository.sheet(type, 1).first().relations shouldBe listOf(SheetRelation(mira, kai, "friend"))
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `deleting the entry empties its sheet`(type: StoredType) = runTest {
        repository.setRelation(type, add(type, "Leon"), add(type, "Mira"), "brother", null)
        val table = if (type == StoredType.MANGA) "manga WHERE id" else "novels WHERE _id"

        driver.execute(null, "DELETE FROM $table = 1", 0).await()

        repository.getSheets(type, listOf(1L)) shouldBe emptyMap()
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a carry writes the added characters and their relations`(type: StoredType) = runTest {
        val leon = add(type, "Leon")
        val from = PortableSheet(
            listOf(CharacterText("Leon", "", ""), CharacterText("Mira", "Mi", "Healer")),
            listOf(PortableRelation(1, 0, "sister"), PortableRelation(1, 0, "sister")),
        )

        repository.carry(type, 1, from)

        val sheet = repository.sheet(type, 1).first()
        val mira = sheet.characters.single { it.name == "Mira" }
        sheet.characters.map { it.text } shouldBe
            listOf(CharacterText("Leon", "", ""), CharacterText("Mira", "Mi", "Healer"))
        sheet.relations shouldBe listOf(SheetRelation(mira.id, leon, "sister"))
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a label renamed to match another relation merges with it`(type: StoredType) = runTest {
        val leon = add(type, "Leon")
        val mira = add(type, "Mira")
        repository.setRelation(type, leon, mira, "brother", null)
        repository.setRelation(type, leon, mira, "sibling", null)

        repository.setRelation(type, leon, mira, "brother", replacing = SheetRelation(leon, mira, "sibling"))

        repository.sheet(type, 1).first().relations shouldBe listOf(SheetRelation(leon, mira, "brother"))
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a relation moved to another character leaves only the new link`(type: StoredType) = runTest {
        val leon = add(type, "Leon")
        val mira = add(type, "Mira")
        val kai = add(type, "Kai")
        repository.setRelation(type, leon, mira, "brother", null)

        repository.setRelation(type, leon, kai, "brother", replacing = SheetRelation(leon, mira, "brother"))

        repository.sheet(type, 1).first().relations shouldBe listOf(SheetRelation(leon, kai, "brother"))
    }
}
