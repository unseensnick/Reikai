package reikai.data.chapter

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.chapter.LocalVolume
import reikai.domain.library.StoredType
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings

class LocalVolumeRepositoryTest {

    @Test
    fun `a restored volume with no name keeps the name set on the device`() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        val repository = LocalVolumeRepositoryImpl(DatabaseBindings.providesDatabase(driver), backgroundScope)
        repository.setLabel(StoredType.MANGA, "S", "v1", "Prologue")

        repository.restore(StoredType.MANGA, "S", listOf(LocalVolume("v1", position = 2, label = null)))

        repository.loadedVolumes(StoredType.MANGA).getValue("S").single() shouldBe LocalVolume("v1", 2, "Prologue")
        driver.close()
    }

    @Test
    fun `a restore keeps the device's order and puts the volumes it has not ordered after it`() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        val repository = LocalVolumeRepositoryImpl(DatabaseBindings.providesDatabase(driver), backgroundScope)
        repository.setOrder(StoredType.MANGA, "S", listOf("a", "c"))

        repository.restore(
            StoredType.MANGA,
            "S",
            listOf(
                LocalVolume("d", position = 3, label = null),
                LocalVolume("a", position = 0, label = null),
                LocalVolume("b", position = 1, label = null),
            ),
        )

        repository.loadedVolumes(StoredType.MANGA).getValue("S").sortedBy { it.position }.map { it.key } shouldBe
            listOf("a", "c", "b", "d")
        driver.close()
    }

    @Test
    fun `a restore keeps the name and notes set on the device over the backup's`() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        val repository = LocalVolumeRepositoryImpl(DatabaseBindings.providesDatabase(driver), backgroundScope)
        repository.setLabel(StoredType.NOVELS, "S", "v1", "Device name")
        repository.setNotes(StoredType.NOVELS, "S", "v1", "Device notes")

        repository.restore(StoredType.NOVELS, "S", listOf(LocalVolume("v1", null, "Backup name", "Backup notes")))

        repository.loadedVolumes(StoredType.NOVELS).getValue("S").single() shouldBe
            LocalVolume("v1", null, "Device name", "Device notes")
        driver.close()
    }

    @Test
    fun `a volume keeps its own notes beside its name`() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        val repository = LocalVolumeRepositoryImpl(DatabaseBindings.providesDatabase(driver), backgroundScope)
        repository.setLabel(StoredType.NOVELS, "S", "v1.epub", "Prologue")

        repository.setNotes(StoredType.NOVELS, "S", "v1.epub", "Proper translation")

        repository.loadedVolumes(StoredType.NOVELS).getValue("S").single() shouldBe
            LocalVolume("v1.epub", null, "Prologue", "Proper translation")
        driver.close()
    }

    @Test
    fun `blank notes clear a volume's notes`() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        val repository = LocalVolumeRepositoryImpl(DatabaseBindings.providesDatabase(driver), backgroundScope)
        repository.setNotes(StoredType.MANGA, "S", "v1", "MTL")

        repository.setNotes(StoredType.MANGA, "S", "v1", "  ")

        repository.loadedVolumes(StoredType.MANGA).getValue("S").single().notes shouldBe null
        driver.close()
    }

    @Test
    fun `a restored volume brings back its notes`() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        val repository = LocalVolumeRepositoryImpl(DatabaseBindings.providesDatabase(driver), backgroundScope)

        repository.restore(StoredType.MANGA, "S", listOf(LocalVolume("v1", null, null, "MTL")))

        repository.loadedVolumes(StoredType.MANGA).getValue("S").single().notes shouldBe "MTL"
        driver.close()
    }
}
