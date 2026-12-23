package reikai.data.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.hippo.unifile.UniFile
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.data.chapter.ChapterTombstoneRepositoryImpl
import reikai.data.chapter.LocalVolumeRepositoryImpl
import reikai.data.chapter.VolumePickRepositoryImpl
import reikai.data.exec
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelRepositoryImpl
import reikai.data.rows
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.library.StoredType
import reikai.domain.local.LocalSeriesLocks
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.novel.local.LocalNovelSource
import reikai.novel.local.epub.EpubChapterKey
import reikai.storage.FakeSafProvider
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.LocalSource
import java.io.File
import kotlin.time.Instant

/**
 * A local series whose folder was renamed outside the app: the folders holding its chapter files are offered,
 * the one the user picks takes the entry and its read state, and nothing is ever picked for them. Both
 * content types on the fake picked-folder provider.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class LocalSeriesRelinkTest(private val type: StoredType) {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var root: File
    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database
    private lateinit var relink: LocalSeriesRelink
    private var nextMangaId = 1L
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Before
    fun setUp() = runTest {
        FakeSafProvider.install(context, tmp.root)
        root = tmp.newFolder("Reikai", "local")
        Class.forName("org.sqlite.JDBC", true, ClassLoader.getSystemClassLoader())
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
        Database.Schema.create(driver).await()
        database = DatabaseBindings.providesDatabase(driver)
        val storage = mockk<StorageManager> {
            every { getLocalSourceDirectory() } answers { FakeSafProvider.picked(context, root) }
            every { getLocalNovelsDirectory() } answers { FakeSafProvider.picked(context, root) }
        }
        relink = LocalSeriesRelink(
            context = context,
            mangaRepository = MangaRepositoryImpl(database),
            chapterRepository = ChapterRepositoryImpl(database),
            novelRepository = NovelRepositoryImpl(database),
            novelChapterRepository = NovelChapterRepositoryImpl(database),
            storageManager = storage,
            chapterMoves = LocalChapterMoveRepositoryImpl(database, ChapterTombstoneRepositoryImpl(database)) { _, _ ->
                true
            },
            seriesLocks = LocalSeriesLocks(NoLocalVolumes).apply { open() },
            owners = LocalVolumeRepositoryImpl(database, scope),
            volumePicks = VolumePickRepositoryImpl(database, scope),
            appScope = scope,
        )
    }

    @After
    fun tearDown() {
        // Joined, not only cancelled: a repair still retrying would otherwise reach the next test's fakes.
        runTest { scope.coroutineContext.job.cancelAndJoin() }
        driver.close()
    }

    @Test
    fun `the folder a series was renamed to is offered and, once picked, takes the entry with its read state`() =
        runTest {
            val id = seeded("Saga")
            markRead(chapterUrls("Saga").first())
            File(root, "Saga").renameTo(File(root, "Saga Renamed"))

            val offered = relink.candidates(type, id)
            val result = relink.relink(type, id, "Saga Renamed")

            listOf(
                offered,
                result is LocalMoveResult.Moved,
                urls(id),
                readUrls(id),
                relink.candidates(type, id),
            ) shouldBe
                listOf(
                    listOf("Saga Renamed"),
                    true,
                    chapterUrls("Saga Renamed").sorted(),
                    chapterUrls("Saga Renamed").take(1),
                    null,
                )
        }

    // The rule both details screens ask, so a refresh failure reads the same on each.
    @Test
    fun `a failed refresh of a renamed series offers the folder it moved to`() = runTest {
        val id = seeded("Saga")
        File(root, "Saga").renameTo(File(root, "Saga Renamed"))

        relink.offerAfterFailure(type, id, isLocal = true) shouldBe listOf("Saga Renamed")
    }

    @Test
    fun `a failed refresh of a series that is not local offers no folder`() = runTest {
        val id = seeded("Saga")
        File(root, "Saga").renameTo(File(root, "Saga Renamed"))

        relink.offerAfterFailure(type, id, isLocal = false) shouldBe null
    }

    @Test
    fun `a failed refresh with no folder holding the files shows the failure, not an empty offer`() = runTest {
        val id = seeded("Saga")
        File(root, "Saga").deleteRecursively()

        relink.offerAfterFailure(type, id, isLocal = true) shouldBe null
    }

    @Test
    fun `a picked folder is linked and then the series is refreshed`() = runTest {
        val id = seeded("Saga")
        File(root, "Saga").renameTo(File(root, "Saga Renamed"))
        val calls = mutableListOf<String>()

        relink.relinkThenRefresh(type, id, "Saga Renamed", refresh = { calls += "refresh" }, failed = {
            calls +=
                "failed"
        })

        calls shouldBe listOf("refresh")
    }

    @Test
    fun `a link that is refused reports the failure and refreshes nothing`() = runTest {
        val id = seeded("Saga")
        val calls = mutableListOf<String>()

        relink.relinkThenRefresh(type, id, "Nowhere", refresh = { calls += "refresh" }, failed = { calls += "failed" })

        calls shouldBe listOf("failed")
    }

    @Test
    fun `a relinked series takes the kept state of a chapter whose file was already gone`() = runTest {
        val id = seeded("Saga")
        // The chapter's file went before the rename: no row, only its kept state at the old address.
        val lost = chapterUrls("Saga").last()
        driver.exec(deleteRow(lost))
        driver.exec(tombstone(id, lost))
        File(root, "Saga").renameTo(File(root, "Saga Renamed"))

        val _ = relink.relink(type, id, "Saga Renamed")

        driver.rows(tombstoneUrls(id)) { it.getString(0)!! } shouldBe listOf(chapterUrls("Saga Renamed").last())
    }

    /** A picked folder answers each isDirectory with a provider query, which a file that names no volume need not pay. */
    @Test
    fun `finding a renamed series' folder asks the provider nothing about a file that names no volume`() = runTest {
        val id = seeded("Saga")
        File(root, "Saga").renameTo(File(root, "Saga Renamed"))
        File(root, "Saga Renamed/Notes.txt").writeText("notes")
        var asked = 0
        FakeSafProvider.onCall = { call, target -> if (call == "queryDocument" && target.name == "Notes.txt") asked++ }

        val _ = relink.candidates(type, id)
        FakeSafProvider.onCall = null

        asked shouldBe 0
    }

    @Test
    fun `a relink of a series with no row fails rather than throws`() = runTest {
        relink.relink(type, 999L, "Saga").javaClass shouldBe LocalMoveResult.Failed::class.java
    }

    @Test
    fun `two folders holding the files are both offered and neither is taken`() = runTest {
        val id = seeded("Saga")
        File(root, "Saga").renameTo(File(root, "Saga A"))
        File(root, "Saga A").copyRecursively(File(root, "Saga B"))

        val offered = relink.candidates(type, id)

        (offered to urls(id)) shouldBe (listOf("Saga A", "Saga B") to chapterUrls("Saga").sorted())
    }

    @Test
    fun `a folder another entry already holds is not offered`() = runTest {
        val id = seeded("Saga")
        File(root, "Saga").renameTo(File(root, "Saga A"))
        File(root, "Saga A").copyRecursively(File(root, "Saga B"))
        val _ = entry("Saga B")

        relink.candidates(type, id) shouldBe listOf("Saga A")
    }

    /** A missing group member keeps its rows under its old name, which a series linked there would meet. */
    @Test
    fun `a folder a group's owner row names is not offered, nor taken by a link`() = runTest {
        val id = seeded("Saga")
        File(root, "Saga").renameTo(File(root, "Gone"))
        driver.exec(
            "INSERT INTO local_volume_owner(content_type, folder, volume_key, owner) VALUES ($dbType, 'Gone', '/', 'Other')",
        )

        (relink.candidates(type, id) to (relink.relink(type, id, "Gone") is LocalMoveResult.Failed)) shouldBe
            (emptyList<String>() to true)
    }

    @Test
    fun `a folder a system keeps is no folder to link a missing member to`() = runTest {
        File(root, "Free").mkdirs()
        File(root, "@eaDir").mkdirs()

        relink.memberChoices(type, "Gone") shouldBe listOf("Free")
    }

    /** The question is asked from a refresh's failure handler, so it answers "nothing to offer" rather than throwing. */
    @Test
    fun `a local folder that cannot be listed whole offers nothing instead of failing`() = runTest {
        val id = seeded("Saga")
        File(root, "Saga").renameTo(File(root, "Saga Renamed"))
        FakeSafProvider.faultedFolder = root
        FakeSafProvider.childListingFaults += FakeSafProvider.ChildListingFault.Throw

        relink.candidates(type, id) shouldBe emptyList()
    }

    /** A folder's own query fails on a provider hiccup; the root's trusted listing still shows it there. */
    @Test
    fun `a series whose folder query fails is not read as missing, so its own folder is never offered`() = runTest {
        val id = seeded("Saga")
        FakeSafProvider.failingDocuments += File(root, "Saga")

        relink.candidates(type, id) shouldBe null
    }

    @Test
    fun `a missing folder nothing stands in for offers nothing and loses no row`() = runTest {
        val id = seeded("Saga")
        File(root, "Saga").deleteRecursively()

        (relink.candidates(type, id) to urls(id)) shouldBe (emptyList<String>() to chapterUrls("Saga").sorted())
    }

    @Test
    fun `a link is refused once the folder is back where the address says`() = runTest {
        val id = seeded("Saga")
        File(root, "Saga").renameTo(File(root, "Saga Renamed"))
        val offered = relink.candidates(type, id)
        // Put back as a copy, so the offered folder still holds the files when the answer arrives.
        File(root, "Saga Renamed").copyRecursively(File(root, "Saga"))

        val result = relink.relink(type, id, "Saga Renamed")

        listOf(offered, result is LocalMoveResult.Failed, urls(id)) shouldBe
            listOf(listOf("Saga Renamed"), true, chapterUrls("Saga").sorted())
    }

    private val dbType get() = if (type == StoredType.NOVELS) 1 else 0

    /** Series [folder] on disk and in the database, with a row for each of its chapter files. */
    private suspend fun seeded(folder: String): Long {
        if (type == StoredType.NOVELS) {
            File(root, folder).mkdirs()
            File(root, "$folder/$folder - Vol. 1.epub").writeBytes(byteArrayOf(1))
            File(root, "$folder/$folder - Vol. 2.epub").writeBytes(byteArrayOf(2))
        } else {
            File(root, "$folder/Vol 1/Ch 1").mkdirs()
            File(root, "$folder/Vol 1/Ch 1/001.jpg").writeBytes(byteArrayOf(1))
            File(root, "$folder/Vol 1/Ch 2").mkdirs()
            File(root, "$folder/Vol 1/Ch 2/001.jpg").writeBytes(byteArrayOf(1))
            File(root, "$folder/Extra.cbz").writeBytes(byteArrayOf(3))
            // A loose chapter that is a folder of pages, named by its address as a folder is.
            File(root, "$folder/Ch 3").mkdirs()
            File(root, "$folder/Ch 3/001.jpg").writeBytes(byteArrayOf(4))
        }
        val id = entry(folder)
        val urls = chapterUrls(folder)
        if (type == StoredType.NOVELS) {
            urls.forEach { url ->
                val _ = NovelChapterRepositoryImpl(database).insert(
                    NovelChapter(
                        id = -1L, novelId = id, url = url, name = url, read = false, bookmark = false,
                        lastTextProgress = 0L, chapterNumber = 1.0, sourceOrder = 0L,
                        dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null, page = "",
                    ),
                )
            }
        } else {
            val _ = ChapterRepositoryImpl(database).updateFromRemote(
                removedIds = emptyList(),
                added = urls.map { Chapter.create().copy(mangaId = id, url = it, name = it) },
                updated = emptyList(),
            )
        }
        return id
    }

    /** The chapter addresses series [folder] has, as each local source lists them. */
    private fun chapterUrls(folder: String): List<String> = if (type == StoredType.NOVELS) {
        listOf(
            LocalNovelSource.chapterPath(folder, "Saga - Vol. 1.epub", EpubChapterKey("c1.xhtml")),
            LocalNovelSource.chapterPath(folder, "Saga - Vol. 2.epub", EpubChapterKey("c2.xhtml")),
        )
    } else {
        listOf("$folder/Ch 3", "$folder/Vol 1/Ch 1", "$folder/Vol 1/Ch 2", "$folder/Extra.cbz")
    }

    private suspend fun entry(url: String): Long = if (type == StoredType.NOVELS) {
        NovelRepositoryImpl(
            database,
        ).insert(Novel.create().copy(source = LocalNovelSource.ID, url = url, title = url))!!
    } else {
        val id = nextMangaId++
        driver.exec(
            "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                "user_reader_flags, user_chapter_flags, user_favorite_at, remote_update_strategy, " +
                "state_chapter_fetch_interval, user_notes, remote_memo) VALUES " +
                "($id, ${LocalSource.ID}, '$url', '$url', 0, 0, 0, 0, 0, 0, 0, '', '{}')",
        )
        id
    }

    private suspend fun markRead(url: String) = driver.exec(
        if (type == StoredType.NOVELS) {
            "UPDATE novel_chapters SET read = 1 WHERE url = '$url'"
        } else {
            "UPDATE chapter SET user_read = 1 WHERE remote_url = '$url'"
        },
    )

    private suspend fun urls(owner: Long, readOnly: Boolean = false): List<String> {
        val sql = if (type == StoredType.NOVELS) {
            "SELECT url FROM novel_chapters WHERE novel_id = $owner${if (readOnly) " AND read = 1" else ""} ORDER BY url"
        } else {
            "SELECT remote_url FROM chapter WHERE manga_id = $owner${if (readOnly) " AND user_read = 1" else ""} " +
                "ORDER BY remote_url"
        }
        return driver.rows(sql) { it.getString(0)!! }
    }

    private suspend fun readUrls(owner: Long) = urls(owner, readOnly = true)

    private fun deleteRow(url: String) = if (type == StoredType.NOVELS) {
        "DELETE FROM novel_chapters WHERE url = '$url'"
    } else {
        "DELETE FROM chapter WHERE remote_url = '$url'"
    }

    private fun tombstone(owner: Long, url: String) = if (type == StoredType.NOVELS) {
        "INSERT INTO novel_chapter_tombstone(novel_id, url, read, bookmark, last_text_progress, " +
            "date_fetch, removed_at) VALUES ($owner, '$url', 1, 0, 0, 0, 0)"
    } else {
        "INSERT INTO manga_chapter_tombstone(manga_id, url, read, bookmark, last_page_read, " +
            "page_count, date_fetch, removed_at) VALUES ($owner, '$url', 1, 0, 0, 0, 0, 0)"
    }

    private fun tombstoneUrls(owner: Long) = if (type == StoredType.NOVELS) {
        "SELECT url FROM novel_chapter_tombstone WHERE novel_id = $owner"
    } else {
        "SELECT url FROM manga_chapter_tombstone WHERE manga_id = $owner"
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun types() = listOf(StoredType.MANGA, StoredType.NOVELS)
    }
}
