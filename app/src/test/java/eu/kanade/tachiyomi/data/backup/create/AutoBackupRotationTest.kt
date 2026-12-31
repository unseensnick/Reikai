package eu.kanade.tachiyomi.data.backup.create

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.backup.BackupFileValidator
import eu.kanade.tachiyomi.data.backup.create.creators.CategoriesBackupCreator
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException

/** Automatic backups keep the newest four, and a run that fails costs none of them. */
@RunWith(RobolectricTestRunner::class)
class AutoBackupRotationTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val folder = File(context.cacheDir, "autobackup").apply {
        deleteRecursively()
        mkdirs()
    }
    private val old = (1..4).map { "${BuildConfig.APPLICATION_ID}_2020-01-0${it}_10-00.tachibk" }

    @After
    fun tearDown() {
        folder.deleteRecursively()
    }

    private suspend fun backUp(valid: Boolean, existing: List<String> = old): Result<String> {
        existing.forEach { File(folder, it).writeText("backup") }
        val creator = BackupCreator(
            isAutoBackup = true,
            context = context,
            parser = ProtoBuf,
            backupPreferences = mockk(relaxed = true),
            mangaRepository = mockk(),
            mergeGroupRepository = mockk(),
            categoriesBackupCreator = mockk<CategoriesBackupCreator> {
                coEvery { this@mockk.invoke() } returns listOf(BackupCategory("Queue"))
            },
            mangaBackupCreator = mockk(),
            preferenceBackupCreator = mockk(),
            extensionStoresBackupCreator = mockk(),
            sourcesBackupCreator = mockk(relaxed = true),
            backupFileValidator = mockk<BackupFileValidator> {
                coEvery { checkReadable(any()) } answers { if (!valid) throw IOException("damaged") }
            },
            novelBackupCreator = mockk(relaxed = true),
            extensionBackupCreator = mockk(relaxed = true),
            feedBackupCreator = mockk(),
            novelPreferences = mockk(relaxed = true),
            novelFonts = mockk { every { backedUp() } returns emptyFlow() },
        )
        val options = BackupOptions(
            libraryEntries = false,
            appSettings = false,
            extensionStores = false,
            sourceSettings = false,
            savedSearches = false,
        )
        return runCatching { creator.backup(Uri.fromFile(folder), options) }
    }

    @Test
    fun `a backup that fails keeps every older one`() = runTest {
        val _ = backUp(valid = false)

        folder.list().orEmpty().sorted() shouldBe old
    }

    @Test
    fun `rotation recognizes backups with seconds and keeps old minute names eligible`() = runTest {
        val existing = old.mapIndexed { index, name ->
            if (index == 0) name.replace(".tachibk", "-59.tachibk") else name
        }

        val written = backUp(valid = true, existing = existing).getOrThrow()

        val name = File(checkNotNull(Uri.parse(written).path)).name
        name.substringAfterLast('_').substringBefore('.').split('-').size shouldBe 3
        folder.list().orEmpty().toSet() shouldBe existing.drop(1).toSet() + name
    }

    @Test
    fun `a backup that works replaces the oldest one`() = runTest {
        val _ = backUp(valid = true).getOrThrow()

        folder.list().orEmpty().sorted().take(3) shouldBe old.drop(1)
        folder.list().orEmpty().size shouldBe 4
    }

    @Test
    fun `a backup named earlier than the ones a fast clock wrote is still kept`() = runTest {
        val ahead = old.map { it.replace("2020", "2999") }

        val written = backUp(valid = true, existing = ahead).getOrThrow()

        folder.list().orEmpty().toSet() shouldBe
            ahead.drop(1).toSet() + File(checkNotNull(Uri.parse(written).path)).name
    }
}
