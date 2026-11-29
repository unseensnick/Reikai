package reikai.data.backup

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.MangaRestoreHarness
import eu.kanade.tachiyomi.data.backup.create.BackupProtoWriter
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupFields
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelCategory
import eu.kanade.tachiyomi.data.backup.restore.restorers.CategoriesRestorer
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.category.CategoryContentType
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.NewCategory
import tachiyomi.domain.manga.model.Manga
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/** The preview counts what the restore will do, over a real database for both content types. */
class RestorePreviewReaderTest {

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a series already on the device counts as on the device, and another as new`(type: Type) = runTest {
        MangaRestoreHarness.create().use { device ->
            type.seedEntry(device, "/here")

            val preview = preview(device, type.entry("/here"), type.entry("/new"), type.entry("/new"))

            (preview.newEntries to preview.entriesOnDevice) shouldBe (1 to 1)
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `only a category the device lacks counts as new`(type: Type) = runTest {
        MangaRestoreHarness.create().use { device ->
            device.categories.insert(NewCategory(name = "Reading", flags = 0, contentType = type.contentType))

            val preview = preview(device, type.category("Reading", 1), type.category("Later", 2))

            preview.newCategories shouldBe 1
        }
    }

    @Test
    fun `a category both libraries share counts once, as the restore adds it once`() = runTest {
        MangaRestoreHarness.create().use { device ->
            val shared = BackupCategory(name = "Shared", order = 1, contentType = CategoryContentType.UNIVERSAL)

            val preview = preview(
                device,
                BackupFields.CATEGORIES to ProtoBuf.encodeToByteArray(BackupCategory.serializer(), shared),
                BackupFields.NOVEL_CATEGORIES to
                    ProtoBuf.encodeToByteArray(BackupNovelCategory.serializer(), BackupNovelCategory("Shared", 1)),
            )

            preview.newCategories shouldBe 1
        }
    }

    private suspend fun preview(device: MangaRestoreHarness, vararg fields: Pair<Int, ByteArray>): RestorePreview {
        val file = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { gzip ->
                fields.forEach { (n, data) -> BackupProtoWriter.writeField(gzip, n, data) }
            }
        }.toByteArray()
        val context = mockk<Context> { every { contentResolver.openInputStream(any()) } answers { file.inputStream() } }
        return RestorePreviewReader(
            context = context,
            parser = ProtoBuf,
            onDevice = RestorePreviewKeysImpl(device.database),
            categoriesRestorer = CategoriesRestorer(
                device.categories,
                GetCategories(device.categories),
                mockk(relaxed = true),
                mockk(relaxed = true),
            ),
            novelRestorer = device.novelCategoryRestorer(),
        ).preview(mockk<Uri>())
    }

    enum class Type(val contentType: Long) {
        MANGA(CategoryContentType.MANGA) {
            override suspend fun seedEntry(device: MangaRestoreHarness, url: String) {
                device.insert(Manga.create().copy(url = url, source = 1L, title = "T"))
            }

            override fun entry(url: String) =
                BackupFields.MANGA to ProtoBuf.encodeToByteArray(BackupManga.serializer(), BackupManga(1L, url))

            override fun category(name: String, order: Long) = BackupFields.CATEGORIES to
                ProtoBuf.encodeToByteArray(BackupCategory.serializer(), BackupCategory(name = name, order = order))
        },
        NOVELS(CategoryContentType.NOVEL) {
            override suspend fun seedEntry(device: MangaRestoreHarness, url: String) {
                device.driver.execute(
                    null,
                    "INSERT INTO novels(source, url, title, status, initialized, chapter_flags) " +
                        "VALUES ('s', '$url', 'T', 0, 0, 0)",
                    0,
                ).await()
            }

            override fun entry(url: String) = BackupFields.NOVELS to
                ProtoBuf.encodeToByteArray(BackupNovel.serializer(), BackupNovel(source = "s", url = url))

            override fun category(name: String, order: Long) = BackupFields.NOVEL_CATEGORIES to
                ProtoBuf.encodeToByteArray(
                    BackupNovelCategory.serializer(),
                    BackupNovelCategory(name = name, order = order),
                )
        },
        ;

        abstract suspend fun seedEntry(device: MangaRestoreHarness, url: String)

        abstract fun entry(url: String): Pair<Int, ByteArray>

        abstract fun category(name: String, order: Long): Pair<Int, ByteArray>
    }
}
