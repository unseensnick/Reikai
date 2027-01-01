package reikai.novel.download

import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.util.system.NetworkState
import eu.kanade.tachiyomi.util.system.activeNetworkState
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.domain.entry.EntryId
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.CustomNovelInfo
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.source.ReikaiSourcePreferences
import reikai.novel.install.LnPluginInstaller
import reikai.novel.install.LnPluginLoadFailure
import reikai.novel.source.NovelSource
import reikai.novel.source.NovelSourceManager
import reikai.util.byIdsFromById
import reikai.util.mockIoDispatcher
import reikai.util.resetIoDispatcher
import reikai.util.sourceContacts
import reikai.util.testAppScope
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.i18n.MR
import java.io.IOException
import kotlin.time.Instant

/**
 * Only a finished novel download leaves the saved queue, as Mihon's Downloader removes a download
 * from its store only once it is DOWNLOADED. A chapter that failed comes back after a restart and
 * waits for Resume, like a failed manga chapter. A chapter whose name another chapter's download already holds
 * counts as finished, as manga's downloader counts it.
 */
class NovelDownloadManagerFailureTest {

    private val novel = Novel.create().copy(id = 1L, source = "src", title = "Novel")
    private val chapter = NovelChapter(
        id = 10L,
        novelId = 1L,
        url = "u10",
        name = "Ch 10",
        read = false,
        bookmark = false,
        lastTextProgress = 0L,
        chapterNumber = 10.0,
        sourceOrder = 10L,
        dateFetch = Instant.fromEpochMilliseconds(0L),
        dateUpload = null,
        page = "",
    )

    private val prefs = FakeSharedPreferences()
    private val context = mockk<Context>(relaxed = true) {
        every { getSharedPreferences(any(), any()) } returns prefs
        every { getSystemService(NotificationManager::class.java) } returns mockk<NotificationManager>(relaxed = true)
    }
    private val sameName = chapter.copy(id = 11L, url = "u11")
    private val queuedLater = chapter.copy(id = 12L, url = "u12")
    private val uninstalled = novel.copy(id = 2L, source = "gone")
    private val uninstalledChapter = chapter.copy(id = 20L, novelId = 2L, url = "u20")
    private val unloaded = novel.copy(id = 3L, source = "broken")
    private val unloadedChapter = chapter.copy(id = 30L, novelId = 3L, url = "u30")
    private val alsoUnloaded = unloadedChapter.copy(id = 31L, url = "u31")
    private val orphaned = chapter.copy(id = 40L, novelId = 4L, url = "u40")
    private val empty = chapter.copy(id = 13L, url = "u13")
    private val chapterRepo = mockk<NovelChapterRepository> {
        coEvery { getById(10L) } returns chapter
        coEvery { getById(11L) } returns sameName
        coEvery { getById(20L) } returns uninstalledChapter
        coEvery { getById(30L) } returns unloadedChapter
        coEvery { getById(31L) } returns alsoUnloaded
        coEvery { getById(12L) } returns queuedLater
        coEvery { getById(40L) } returns orphaned
        coEvery { getById(13L) } returns empty
    }
    private val loadFailures = MutableStateFlow(
        mapOf(
            "https://repo/broken.js" to LnPluginLoadFailure(
                url = "https://repo/broken.js",
                pluginId = "broken",
                name = "Broken",
                iconUrl = null,
                lang = null,
                version = null,
                customCssUrl = null,
                reason = LnPluginLoadFailure.Reason.Malformed,
            ),
        ),
    )
    private var emptyFetches = 0
    private val source = mockk<NovelSource> {
        every { minimumRequestDelayMs } returns 0L
        coEvery { parseChapter("u10") } throws IOException("source down")
        coEvery { parseChapter("u11") } returns "text"
        coEvery { parseChapter("u13") } answers {
            emptyFetches++
            ""
        }
    }

    // Stubbed outside a mockk block, where a bare get binds to MockK's own.
    private val sourceManager = mockk<NovelSourceManager>().also {
        coEvery { it.get("src") } returns source
        coEvery { it.get("gone") } returns null
        coEvery { it.nameOf("gone") } returns "Gone"
        coEvery { it.get("broken") } returns null
        coEvery { it.nameOf("broken") } returns "Broken"
    }

    // Counted here rather than with coVerify, which reads the mocked Dispatchers.Default once IO is virtual.
    private val reloads = mutableListOf<String>()

    private val installer = mockk<LnPluginInstaller> {
        coEvery { ensureLoaded() } just runs
        coEvery { retryLoad(any()) } answers { reloads += firstArg<String>() }
        every { failures } returns loadFailures
    }

    // Built on first use, after setUp put IO on the scheduler, so its own launches run in virtual time too.
    private val manager by lazy {
        NovelDownloadManager(
            fileGuard = reikai.domain.download.openDownloadGuard(),
            scope = testAppScope(),
            context = context,
            provider = mockk { every { availableSpace() } returns -1L },
            cache = mockk { coEvery { indexedChapterIds(any(), any()) } returns emptySet() },
            chapterRepo = chapterRepo,
            novelRepo = mockk<NovelRepository> {
                byIdsFromById()

                coEvery { getById(1L) } returns novel
                coEvery { getById(2L) } returns uninstalled
                coEvery { getById(3L) } returns unloaded
                coEvery { getById(4L) } returns null
            },
            sourceManager = sourceManager,
            installer = installer,
            downloadPreferences = DownloadPreferences(InMemoryPreferenceStore()),
            sourcePreferences = ReikaiSourcePreferences(InMemoryPreferenceStore()),
            novelPreferences = NovelPreferences(InMemoryPreferenceStore()),
            saver = mockk {
                coEvery { prepare(any(), any(), any()) } answers { secondArg() }
                coEvery { write(any(), any(), any()) } returns NovelChapterSaver.SaveResult.NAME_TAKEN
            },
            securityPreferences = SecurityPreferences(InMemoryPreferenceStore()),
            adultChecker = mockk { coEvery { adultNovelIdsAmong(any()) } returns emptySet() },
            sourceTitles = mockk(),
            getEntryCustomInfo = mockk {
                coEvery { await(EntryId.Novel(1L)) } returns CustomNovelInfo(novelId = 1L, title = "Mine")
                coEvery { await(EntryId.Novel(2L)) } returns null
                coEvery { await(EntryId.Novel(3L)) } returns null
            },
            sourceContacts = scheduler.sourceContacts(),
            chapterSaved = { _, _, _ -> },
        )
    }

    // The drain runs on IO and retries with a real backoff, so IO is put on the scheduler runTest drives.
    private val scheduler = TestCoroutineScheduler()

    @BeforeEach
    fun setUp() {
        mockIoDispatcher(StandardTestDispatcher(scheduler))
        mockkObject(NovelDownloadWorker.Companion)
        every { NovelDownloadWorker.start(any(), any()) } just runs
        mockkStatic(Context::activeNetworkState)
        every { any<Context>().activeNetworkState() } returns NetworkState(true, true, true)
        mockkStatic(LOCALIZE)
        every { any<Context>().stringResource(MR.strings.source_not_installed, *anyVararg()) } returns
            "Source not installed"
        every { any<Context>().stringResource(MR.strings.ext_malformed_message) } returns "Malformed"
        every { any<Context>().stringResource(MR.strings.details_not_found) } returns "Entry gone"
        every { any<Context>().stringResource(MR.strings.novel_chapter_empty) } returns "Empty"
    }

    @AfterEach
    fun tearDown() {
        resetIoDispatcher()
        unmockkObject(NovelDownloadWorker.Companion)
        unmockkStatic(Context::activeNetworkState)
        unmockkStatic(LOCALIZE)
    }

    @Test
    fun `a chapter that failed to download is still in the saved queue after a restart`() = runTest(scheduler) {
        manager.downloadChapters(listOf(chapter))

        manager.runQueue(onProgress = {}, onError = { _, _, _, _ -> })

        NovelDownloadStore(context, chapterRepo).restore().map { it.chapterId } shouldBe listOf(10L)
    }

    /** The live queue keeps a retried chapter in place, so a restart must not move it last. */
    @Test
    fun `a failed chapter queued again keeps its place in the saved queue`() = runTest(scheduler) {
        manager.downloadChapters(listOf(chapter))
        manager.runQueue(onProgress = {}, onError = { _, _, _, _ -> })
        manager.downloadChapters(listOf(queuedLater))

        manager.downloadChapters(listOf(chapter))

        NovelDownloadStore(context, chapterRepo).restore().map { it.chapterId } shouldBe listOf(10L, 12L)
    }

    @Test
    fun `a chapter whose name another chapter's download holds leaves the saved queue`() = runTest(scheduler) {
        manager.downloadChapters(listOf(sameName))

        manager.runQueue(onProgress = {}, onError = { _, _, _, _ -> })

        NovelDownloadStore(context, chapterRepo).restore().map { it.chapterId } shouldBe emptyList()
    }

    @Test
    fun `a chapter whose source is not installed fails with the reason`() = runTest(scheduler) {
        var reason: String? = null
        manager.downloadChapters(listOf(uninstalledChapter))

        manager.runQueue(onProgress = {}, onError = { _, _, error, _ -> reason = error })

        reason shouldBe "Source not installed"
    }

    /** The source answers the same again, so it is asked once. */
    @Test
    fun `an empty chapter fails with its reason without a retry`() = runTest(scheduler) {
        var reason: String? = null
        manager.downloadChapters(listOf(empty))

        manager.runQueue(onProgress = {}, onError = { _, _, error, _ -> reason = error })

        reason shouldBe "Empty"
        emptyFetches shouldBe 1
    }

    /** Nothing can fetch it, so it spends no retries and leaves the saved queue. */
    @Test
    fun `a chapter whose novel is gone fails at once and leaves the saved queue`() = runTest(scheduler) {
        var reason: String? = null
        manager.downloadChapters(listOf(orphaned))

        manager.runQueue(onProgress = {}, onError = { _, _, error, _ -> reason = error })

        reason shouldBe "Entry gone"
        testScheduler.currentTime shouldBe 0L
        NovelDownloadStore(context, chapterRepo).restore().map { it.chapterId } shouldBe emptyList()
    }

    /** No Resume can fetch it, as a manga row of a removed source is dropped on restore. */
    @Test
    fun `a chapter whose source is not installed leaves the saved queue`() = runTest(scheduler) {
        manager.downloadChapters(listOf(uninstalledChapter))

        manager.runQueue(onProgress = {}, onError = { _, _, _, _ -> })

        NovelDownloadStore(context, chapterRepo).restore().map { it.chapterId } shouldBe emptyList()
    }

    /** Its source back, queueing it again saves it again, though it is still in the queue as failed. */
    @Test
    fun `a chapter its missing source took out of the saved queue is saved when queued again`() = runTest(scheduler) {
        manager.downloadChapters(listOf(uninstalledChapter))
        manager.runQueue(onProgress = {}, onError = { _, _, _, _ -> })

        manager.downloadChapters(listOf(uninstalledChapter))

        NovelDownloadStore(context, chapterRepo).restore().map { it.chapterId } shouldBe listOf(20L)
    }

    /** A rewrite of the saved queue, such as Download now on another chapter, keeps the failed row out. */
    @Test
    fun `a chapter its missing source took out of the saved queue stays out when the queue is rewritten`() =
        runTest(scheduler) {
            manager.downloadChapters(listOf(uninstalledChapter, unloadedChapter))
            manager.runQueue(onProgress = {}, onError = { _, _, _, _ -> })

            manager.startDownloadNow(unloadedChapter.id)
            advanceUntilIdle()

            NovelDownloadStore(context, chapterRepo).restore().map { it.chapterId } shouldBe listOf(30L)
        }

    @Test
    fun `a chapter whose installed plugin failed to load fails with the load's reason`() = runTest(scheduler) {
        var reason: String? = null
        manager.downloadChapters(listOf(unloadedChapter))

        manager.runQueue(onProgress = {}, onError = { _, _, error, _ -> reason = error })

        reason shouldBe "Malformed"
    }

    /** A run is asked for, as a reader or details Retry is, so it does not wait out the automatic load's pause. */
    @Test
    fun `a chapter whose installed plugin failed to load loads the plugin again first`() = runTest(scheduler) {
        manager.downloadChapters(listOf(unloadedChapter, alsoUnloaded))

        manager.runQueue(onProgress = {}, onError = { _, _, _, _ -> })

        reloads shouldBe listOf("broken")
    }

    @Test
    fun `a chapter whose plugin loads on the second try downloads`() = runTest(scheduler) {
        val reloaded = mockk<NovelSource> {
            every { minimumRequestDelayMs } returns 0L
            coEvery { parseChapter("u30") } returns "text"
        }
        coEvery { installer.retryLoad("broken") } answers { coEvery { sourceManager.get("broken") } returns reloaded }
        manager.downloadChapters(listOf(unloadedChapter))

        manager.runQueue(onProgress = {}, onError = { _, _, _, _ -> })

        NovelDownloadStore(context, chapterRepo).restore().map { it.chapterId } shouldBe emptyList()
    }

    /** Only a plugin that failed to load is loaded again; a source that is not installed has nothing to load. */
    @Test
    fun `a chapter whose source is not installed loads no plugin again`() = runTest(scheduler) {
        manager.downloadChapters(listOf(uninstalledChapter))

        manager.runQueue(onProgress = {}, onError = { _, _, _, _ -> })

        reloads shouldBe emptyList()
    }

    /** Each run is asked for afresh, so the plugin a run reloaded is reloaded by the next one too. */
    @Test
    fun `every run loads a failed plugin again`() = runTest(scheduler) {
        repeat(2) {
            manager.downloadChapters(listOf(unloadedChapter))
            manager.runQueue(onProgress = {}, onError = { _, _, _, _ -> })
        }

        reloads shouldBe listOf("broken", "broken")
    }

    /** The next run's plugin load retries it, so a Resume can still fetch it. */
    @Test
    fun `a chapter whose installed plugin failed to load stays in the saved queue`() = runTest(scheduler) {
        manager.downloadChapters(listOf(unloadedChapter))

        manager.runQueue(onProgress = {}, onError = { _, _, _, _ -> })

        NovelDownloadStore(context, chapterRepo).restore().map { it.chapterId } shouldBe listOf(30L)
    }
}

private const val LOCALIZE = "tachiyomi.core.common.i18n.LocalizeKt"

/** An in-memory SharedPreferences, enough for the download stores' strings and the tracking queues' floats and flags. */
internal class FakeSharedPreferences : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()

    /** Edits written, since each one rewrites the whole file on a device. */
    var writes = 0
        private set

    // Reversed: the real one is a HashMap and promises no order, so a reader relying on insertion order must fail
    override fun getAll(): Map<String, *> = values.entries.reversed().associate { it.key to it.value }
    override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
    override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? = defValues
    override fun getInt(key: String, defValue: Int): Int = defValue
    override fun getLong(key: String, defValue: Long): Long = defValue
    override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
    override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
    override fun contains(key: String): Boolean = key in values
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val puts = mutableMapOf<String, Any?>()
        private val removes = mutableSetOf<String>()
        private var clear = false

        override fun putString(key: String, value: String?) = apply { puts[key] = value }
        override fun putStringSet(key: String, values: Set<String>?) = apply { puts[key] = values }
        override fun putInt(key: String, value: Int) = apply { puts[key] = value }
        override fun putLong(key: String, value: Long) = apply { puts[key] = value }
        override fun putFloat(key: String, value: Float) = apply { puts[key] = value }
        override fun putBoolean(key: String, value: Boolean) = apply { puts[key] = value }
        override fun remove(key: String) = apply { removes += key }
        override fun clear() = apply { clear = true }
        override fun commit(): Boolean {
            writes++
            if (clear) values.clear()
            removes.forEach { values.remove(it) }
            values.putAll(puts)
            return true
        }
        override fun apply() {
            commit()
        }
    }
}
