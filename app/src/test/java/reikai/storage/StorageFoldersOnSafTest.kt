package reikai.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import java.io.File

/** The storage folder's own subfolders, which every download reads through, are found by a listing too. */
@RunWith(RobolectricTestRunner::class)
class StorageFoldersOnSafTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var base: File

    @Before
    fun setUp() {
        FakeSafProvider.install(context, tmp.root)
        base = tmp.newFolder("Reikai")
    }

    @Test
    fun `a downloads folder whose own lookup fails is used instead of a second one`() {
        File(base, "downloads").mkdir()
        FakeSafProvider.failingDocuments += File(base, "downloads")
        val preferences = StoragePreferences(mockk { every { path() } returns "" }, InMemoryPreferenceStore())
        preferences.baseStorageDirectory.set(FakeSafProvider.treeUri(base).toString())

        val downloads = StorageManager(CoroutineScope(Dispatchers.Unconfined), context, preferences)
            .getDownloadsDirectory()

        (downloads?.name to base.list()!!.toList()) shouldBe ("downloads" to listOf("downloads"))
    }

    /** The phone started with its card out, and nothing but a restart found the folder again. */
    @Test
    fun `a storage folder that comes back after the app started is used`() {
        val preferences = StoragePreferences(mockk { every { path() } returns "" }, InMemoryPreferenceStore())
        preferences.baseStorageDirectory.set(FakeSafProvider.treeUri(base).toString())
        val away = File(tmp.root, "away")
        check(base.renameTo(away))
        val storage = StorageManager(CoroutineScope(Dispatchers.Unconfined), context, preferences)
        val missing = storage.getDownloadsDirectory()

        check(away.renameTo(base))

        listOf(missing?.name, storage.getDownloadsDirectory()?.name) shouldBe listOf(null, "downloads")
    }
}
