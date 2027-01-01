package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupManualOrderFields
import eu.kanade.tachiyomi.data.backup.models.BackupManualPosition
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.library.ContentType
import reikai.domain.library.FakeLibraryManualOrderRepository
import reikai.domain.library.ManualOrderPosition
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.category.repository.CategoryRepository

/** An entry's places in Manual orders, written by category order and read back by this device's ids. */
class ManualOrderBackupTest {

    private class Entry(override var manualOrder: List<BackupManualPosition> = emptyList()) : BackupManualOrderFields

    private val categories = mockk<CategoryRepository> {
        coEvery { getUnfiltered() } returns listOf(
            Category(id = 0, name = "", order = -1, flags = 0),
            Category(id = 7, name = "Reading", order = 3, flags = 0),
        )
    }

    @Test
    fun `a backup names each place's category by its order`() = runTest {
        val manualOrder = FakeLibraryManualOrderRepository().apply {
            positions.value = listOf(
                ManualOrderPosition(ContentType.NOVELS, 1, 7, 4),
                ManualOrderPosition(ContentType.NOVELS, 1, 0, 2),
            )
        }
        val entry = Entry()

        listOf(1L to entry).writeManualOrder(ContentType.NOVELS, { it }, manualOrder, categories)

        entry.manualOrder.map { it.categoryOrder to it.position } shouldBe listOf(3L to 4L, -1L to 2L)
    }

    /** Written as they are, they would sort among another device's own places instead of after them. */
    @Test
    fun `places a restore left below zero are backed up counted from zero`() = runTest {
        val manualOrder = FakeLibraryManualOrderRepository().apply {
            positions.value = listOf(
                ManualOrderPosition(ContentType.NOVELS, 1, 7, -1),
                ManualOrderPosition(ContentType.NOVELS, 2, 7, 0),
                ManualOrderPosition(ContentType.MANGA, 1, 7, -3),
            )
        }
        val entries = listOf(1L to Entry(), 2L to Entry())

        entries.writeManualOrder(ContentType.NOVELS, { it }, manualOrder, categories)

        entries.map { (_, entry) -> entry.manualOrder.single().position } shouldBe listOf(2L, 3L)
    }

    /** Default is never among a backup's categories, so its fixed order maps straight to its id. */
    @Test
    fun `a restore maps Default by its order and others through the lookup`() {
        val entry = Entry(listOf(BackupManualPosition(-1, 2), BackupManualPosition(3, 4)))

        entry.restoredManualOrder { order -> if (order == 3L) 70L else null } shouldBe listOf(0L to 2L, 70L to 4L)
    }

    @Test
    fun `a place whose category this device lacks is dropped`() {
        val entry = Entry(listOf(BackupManualPosition(9, 1)))

        entry.restoredManualOrder { null } shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(WireType::class)
    fun `an entry's places survive the wire`(type: WireType) {
        type.placesAfterTheWire(listOf(BackupManualPosition(3, 4))).map { it.categoryOrder to it.position } shouldBe
            listOf(3L to 4L)
    }

    enum class WireType {
        MANGA {
            override fun placesAfterTheWire(places: List<BackupManualPosition>): List<BackupManualPosition> {
                val manga = BackupManga(source = 1L, url = "/m").apply { manualOrder = places }
                return ProtoBuf.decodeFromByteArray(
                    BackupManga.serializer(),
                    ProtoBuf.encodeToByteArray(BackupManga.serializer(), manga),
                ).manualOrder
            }
        },
        NOVEL {
            override fun placesAfterTheWire(places: List<BackupManualPosition>): List<BackupManualPosition> {
                val novel = BackupNovel(source = "src", url = "/n").apply { manualOrder = places }
                return ProtoBuf.decodeFromByteArray(
                    BackupNovel.serializer(),
                    ProtoBuf.encodeToByteArray(BackupNovel.serializer(), novel),
                ).manualOrder
            }
        },
        ;

        abstract fun placesAfterTheWire(places: List<BackupManualPosition>): List<BackupManualPosition>
    }
}
