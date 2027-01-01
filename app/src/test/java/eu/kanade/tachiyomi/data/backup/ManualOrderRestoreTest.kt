package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupManualPosition
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.library.ContentType
import reikai.domain.library.FakeLibraryManualOrderRepository
import reikai.domain.library.ManualOrderPosition

class ManualOrderRestoreTest {

    @Test
    fun `a restore of library entries moves the device's Manual places out of the backup's way`() = runTest {
        val manualOrder = FakeLibraryManualOrderRepository().apply {
            upsert(listOf(ManualOrderPosition(ContentType.MANGA, 1, 4, 0)))
        }

        restoreEncoded(
            Backup(emptyList(), backupCategories = listOf(BackupCategory("Queue"))),
            RestoreOptions(categories = true, appSettings = false),
            manualOrder = manualOrder,
        )

        manualOrder.positions.value.single().position shouldBe -1L
    }

    /** Default is no category of the backup's, so its places came back with Categories off. */
    @Test
    fun `a restore without categories leaves every Manual order alone`() = runTest {
        val placed = ManualOrderPosition(ContentType.MANGA, entryId = 1, categoryId = 0, position = 0)
        val manualOrder = FakeLibraryManualOrderRepository().apply { positions.value = listOf(placed) }
        val restored = mutableListOf<BackupManualPosition>()
        val mangaRestorer = mockk<MangaRestorer>(relaxed = true) {
            coEvery { restore(any(), any(), any(), any(), any()) } answers {
                firstArg<List<BackupManga>>().forEach { restored += it.manualOrder }
            }
        }
        val manga = BackupManga(source = 1L, url = "/m").apply {
            this.manualOrder = listOf(BackupManualPosition(-1, 0))
        }

        restoreEncoded(
            Backup(listOf(manga)),
            RestoreOptions(categories = false, appSettings = false),
            mangaRestorer = mangaRestorer,
            manualOrder = manualOrder,
        )

        coVerify { mangaRestorer.restore(any(), any(), any(), any(), any()) }
        restored shouldBe emptyList()
        manualOrder.positions.value shouldBe listOf(placed)
    }
}
