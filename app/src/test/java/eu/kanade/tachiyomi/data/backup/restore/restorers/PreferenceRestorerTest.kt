package eu.kanade.tachiyomi.data.backup.restore.restorers

import android.content.Context
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.core.security.PrivacyPreferences
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.core.security.SecurityPreferences.SecureScreenMode
import eu.kanade.tachiyomi.data.backup.MangaRestoreHarness
import eu.kanade.tachiyomi.data.backup.create.BackupCreateWorker
import eu.kanade.tachiyomi.data.backup.mangaRestorer
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelChapter
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BooleanPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.PreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.backup.novelBackupRestorer
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.backup.restoreEncoded
import eu.kanade.tachiyomi.data.library.LibraryUpdateWorker
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.network.interceptor.FLARESOLVERR_URL_KEY
import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton
import exh.eh.EHentaiUpdateWorker
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.protobuf.ProtoBuf
import mihon.domain.extension.model.ContentWarning
import mihon.domain.migration.models.MigrationFlag
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.data.backup.AppPreferenceCarry
import reikai.data.backup.IncomingHiddenMarks
import reikai.data.backup.ReleaseBackupStore
import reikai.data.chapter.ChapterCopyMarkRepositoryImpl
import reikai.data.novel.update.NovelUpdateWorker
import reikai.data.recommendation.taste.TrackerLibraryRefreshWorker
import reikai.domain.backup.ReleaseActivity
import reikai.domain.backup.ReleaseInfo
import reikai.domain.category.CategoryIdPreferences
import reikai.domain.chapter.HiddenChapterCarry
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaPreferences
import reikai.domain.novel.DEAD_READER_AUTO_SCROLL_KEY
import reikai.domain.novel.DEAD_READER_PADDING_KEY
import reikai.domain.novel.DEAD_READER_TAP_TO_SCROLL_KEY
import reikai.domain.novel.DEAD_READER_TTS_ENABLED_KEY
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelTapLayout
import reikai.domain.novel.model.NovelMigrationFlag
import reikai.domain.source.ReikaiSourcePreferences
import reikai.domain.translate.TranslationPreferences
import reikai.novel.content.NovelCodeSnippet
import reikai.novel.content.NovelSnippets
import reikai.novel.host.LnPluginHost
import reikai.novel.source.NovelSourceManager
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.engine.AiPreset
import reikai.util.testAppScope
import tachiyomi.domain.category.interactor.GetCategories

/**
 * What a restore does with a preference key the app has retired. The store answers null for a key it
 * does not hold, which satisfies the restorer's type check, so a retired key is written back unless
 * the restorer says otherwise: every key in AppPreferenceCarry.SKIPPED_KEYS, and the novel reader's page
 * padding, whose value has somewhere to go. Also that a restore re-arms the periodic jobs.
 */
class PreferenceRestorerTest {

    private val store = EmittingPreferenceStore()
    private val novelPreferences = NovelPreferences(store)
    private val sourcePreferences = SourcePreferences(store)
    private val networkPreferences = NetworkPreferences(store, isDebugBuild = false)
    private val securityPreferences = SecurityPreferences(store)
    private val privacyPreferences = PrivacyPreferences(store)
    private val novelSources = NovelSourceManager(
        scope = testAppScope(),
        installer = { error("loaded the plugins") },
        extensionManager = mockk<ExtensionManager> { every { loadedNovelExtensionsFlow } returns flowOf(emptyList()) },
        prefs = novelPreferences,
    )
    private val context = mockk<Context>()
    private val translationPreferences = TranslationPreferences(store)

    private val pluginHost = mockk<LnPluginHost>(relaxed = true)

    private val releases = mockk<ReleaseBackupStore>(relaxed = true)
    private val restorer = preferences(releases)

    private fun preferences(releases: ReleaseBackupStore) = PreferenceRestorer(
        hidden = HiddenChapterCarry(MangaPreferences(store), NovelPreferences(store)),
        releases = releases,
        lnPluginHost = { pluginHost },
        context = context,
        getCategories = mockk<GetCategories>(),
        preferenceStore = store,
        categoryIdPreferences = mockk<CategoryIdPreferences>(relaxed = true),
        getNovelCategories = mockk(),
        appPreferenceCarry = AppPreferenceCarry(
            novelPreferences,
            sourcePreferences,
            networkPreferences,
            TrackPreferences(store),
            mockk<BasePreferences> { every { extensionInstaller.key() } returns INSTALLER_KEY },
            securityPreferences,
            privacyPreferences,
            novelSources,
            mockk(relaxed = true),
            ReikaiLibraryPreferences(store),
            translationPreferences,
        ),
    )

    /** All five are WorkManager scheduling the restore does on its way out, which needs a real app. */
    @BeforeEach
    fun stubTheJobs() {
        mockkObject(
            LibraryUpdateWorker,
            BackupCreateWorker,
            NovelUpdateWorker,
            TrackerLibraryRefreshWorker,
            EHentaiUpdateWorker,
        )
        every { LibraryUpdateWorker.setupTask(any(), any()) } returns Unit
        every { BackupCreateWorker.setupTask(any(), any()) } returns Unit
        every { NovelUpdateWorker.setupTask(any(), any()) } returns Unit
        every { TrackerLibraryRefreshWorker.setupTask(any(), any()) } returns Unit
        every { EHentaiUpdateWorker.setupTask(any(), any()) } returns Unit
    }

    @AfterEach
    fun releaseTheJobs() {
        unmockkObject(
            LibraryUpdateWorker,
            BackupCreateWorker,
            NovelUpdateWorker,
            TrackerLibraryRefreshWorker,
            EHentaiUpdateWorker,
        )
    }

    /** A job reads its interval only when set up, so one left alone keeps running on the pre-restore one. */
    @ParameterizedTest(name = "a restore re-arms {0} from the restored settings")
    @MethodSource("rearmedJobs")
    fun restoreRearmsThePeriodicJobs(name: String, check: (Context) -> Unit) = runTest {
        val _ = restorer.restoreApp(emptyList(), backupCategories = null)

        check(context)
    }

    @Test
    fun `restoring the library brings back hidden marks only for sole unavailable owners`() = runTest {
        MangaRestoreHarness.create().use { device ->
            val manga = MangaPreferences(store).hiddenChapters()
            val novel = novelPreferences.hiddenChapters()
            val gone = ReleaseInfo("gone", unavailableAt = 12L, unsafe = true)
            val old = gone.copy(key = "old")
            val live = ReleaseInfo("new", unsafe = true)
            val history = listOf(ReleaseActivity("gone", "c", 300L, 50L, unsafe = true))
            val book = BackupManga(
                7L,
                "book",
                separateChapters = listOf(
                    BackupChapter("c", "One", release = gone),
                    BackupChapter("d", "Two", release = old),
                    BackupChapter("d", "Other", release = live),
                ),
                releaseActivity = history,
            )
            val text = BackupNovel(
                "7",
                "book",
                separateChapters = listOf(
                    BackupNovelChapter("c", "One", release = gone),
                    BackupNovelChapter("d", "Two", release = old),
                    BackupNovelChapter("d", "Other", release = live),
                ),
                releaseActivity = history,
            )
            val value = StringSetPreferenceValue(setOf("7|c", "at:1|7|c", "7|d", "at:2|7|d"))
            val prefs = listOf(BackupPreference(manga.key(), value), BackupPreference(novel.key(), value))
            val marks = ChapterCopyMarkRepositoryImpl(device.database, backgroundScope)
            repeat(2) {
                restoreEncoded(
                    Backup(listOf(book), backupPreferences = prefs, backupNovels = listOf(text)),
                    RestoreOptions(
                        libraryEntries = true,
                        categories = false,
                        appSettings = true,
                        sourceSettings = false,
                    ),
                    mangaRestorer = mangaRestorer(device.database, copyMarks = marks),
                    novelRestorer = novelBackupRestorer(device.database, marks),
                    preferenceRestorer = preferences(ReleaseBackupStore(device.database)),
                )
                manga.get() shouldBe setOf("7|c", "at:1|7|c")
                novel.get() shouldBe manga.get()
            }
        }
    }

    /** The series was added again after its site changed links, so the settings alone name a link it no longer has. */
    @ParameterizedTest(name = "another series still at the old link: {0}")
    @ValueSource(booleans = [false, true])
    fun `a hidden chapter stays hidden, and dated, when the library has it under another link`(shared: Boolean) =
        runTest {
            MangaRestoreHarness.create().use { device ->
                val manga = MangaPreferences(store).hiddenChapters()
                val novel = novelPreferences.hiddenChapters()
                val marks = ChapterCopyMarkRepositoryImpl(device.database, backgroundScope)
                suspend fun restore(link: String, prefs: List<BackupPreference>) {
                    val books = listOfNotNull("book" to link, ("other" to "/a").takeIf { shared })
                    restoreEncoded(
                        Backup(
                            books.map { (book, at) ->
                                BackupManga(
                                    7L,
                                    book,
                                    title = book,
                                    chapters = listOf(
                                        BackupChapter("$at/5", "Chapter 5: Rain", chapterNumber = 5f),
                                        BackupChapter("$at/6", "Chapter 6: Snow", chapterNumber = 6f),
                                    ),
                                )
                            },
                            backupPreferences = prefs,
                            backupNovels = books.map { (book, at) ->
                                BackupNovel(
                                    "7",
                                    book,
                                    title = book,
                                    chapters = listOf(
                                        BackupNovelChapter("$at/5", "Chapter 5: Rain", chapterNumber = 5.0),
                                        BackupNovelChapter("$at/6", "Chapter 6: Snow", chapterNumber = 6.0),
                                    ),
                                )
                            },
                        ),
                        RestoreOptions(
                            libraryEntries = true,
                            categories = false,
                            appSettings = true,
                            sourceSettings = false,
                        ),
                        mangaRestorer = mangaRestorer(device.database, copyMarks = marks),
                        novelRestorer = novelBackupRestorer(device.database, marks),
                        preferenceRestorer = preferences(ReleaseBackupStore(device.database)),
                    )
                }
                restore("/b", emptyList())
                val value = StringSetPreferenceValue(setOf("7|/a/5", "at:1|7|/a/5", "7|away"))
                restore("/a", listOf(BackupPreference(manga.key(), value), BackupPreference(novel.key(), value)))

                val moved = setOf("7|/b/5", "at:1|7|/b/5", "7|away")
                manga.get() shouldBe if (shared) moved + setOf("7|/a/5", "at:1|7|/a/5") else moved
                novel.get() shouldBe manga.get()
            }
        }

    /** The hide names the link alone, and only the library says which of the two chapters has it. */
    @Test
    fun `a chapter hidden at a link another once had stays hidden on a new device`() = runTest {
        MangaRestoreHarness.create().use { device ->
            val manga = MangaPreferences(store).hiddenChapters()
            val novel = novelPreferences.hiddenChapters()
            val marks = ChapterCopyMarkRepositoryImpl(device.database, backgroundScope)
            val moved = ReleaseInfo("moved", aliases = listOf("/latest"))
            val book = BackupManga(
                7L,
                "book",
                chapters = listOf(
                    BackupChapter("/5", "Chapter 5: Rain", chapterNumber = 5f, release = moved),
                    BackupChapter("/latest", "Chapter 6: Snow", chapterNumber = 6f, release = ReleaseInfo("now")),
                ),
            )
            val text = BackupNovel(
                "7",
                "book",
                chapters = listOf(
                    BackupNovelChapter("/5", "Chapter 5: Rain", chapterNumber = 5.0, release = moved),
                    BackupNovelChapter("/latest", "Chapter 6: Snow", chapterNumber = 6.0, release = ReleaseInfo("now")),
                ),
            )
            val hides = setOf("7|/latest", "at:1|7|/latest")
            val value = StringSetPreferenceValue(hides)
            restoreEncoded(
                Backup(
                    listOf(book),
                    backupPreferences = listOf(
                        BackupPreference(manga.key(), value),
                        BackupPreference(novel.key(), value),
                    ),
                    backupNovels = listOf(text),
                ),
                RestoreOptions(libraryEntries = true, categories = false, appSettings = true, sourceSettings = false),
                mangaRestorer = mangaRestorer(device.database, copyMarks = marks),
                novelRestorer = novelBackupRestorer(device.database, marks),
                preferenceRestorer = preferences(ReleaseBackupStore(device.database)),
            )

            manga.get() shouldBe hides
            novel.get() shouldBe hides
        }
    }

    @Test
    fun `settings cannot hide a new occupant or erase an existing mark at a reserved address`() = runTest {
        val pref = novelPreferences.hiddenChapters()
        pref.set(setOf("s|old", "at:7|s|old"))
        coEvery { releases.reservedAddresses(StoredType.NOVELS) } returns listOf("s" to "old", "s" to "moved")
        val incoming = StringSetPreferenceValue(setOf("s|moved", "at:3|s|moved", "s|free"))
        val _ = restorer.restoreApp(listOf(BackupPreference(pref.key(), incoming)), backupCategories = null)
        pref.get() shouldBe setOf("s|old", "at:7|s|old", "s|free")
    }

    @Test
    fun `addresses disputed only in the incoming file keep the device marks and times per type`() = runTest {
        val manga = MangaPreferences(store).hiddenChapters()
        val novel = novelPreferences.hiddenChapters()
        manga.set(setOf("7|kept", "at:8|7|kept"))
        novel.set(setOf("7|novel", "at:9|7|novel"))
        coEvery { releases.reservedAddresses(any()) } returns emptyList()
        val moved = ReleaseInfo("moved", aliases = listOf("old", "kept"), unsafe = true)
        val gone = ReleaseInfo("gone", unavailableAt = 12L, unsafe = true)
        val book = BackupManga(
            7L,
            "book",
            separateChapters = listOf(BackupChapter("new", "Chapter", release = moved)),
            releaseActivity = listOf(ReleaseActivity("history", "past", unsafe = true)),
        )
        val text = BackupNovel(
            "7",
            "book",
            separateChapters = listOf(BackupNovelChapter("novel", "Chapter", release = gone)),
            releaseActivity = listOf(ReleaseActivity("history", "other", unsafe = true)),
        )
        val value = StringSetPreferenceValue(
            setOf("7|old", "at:1|7|old", "7|new", "7|past", "7|other", "8|old"),
        )
        val preferences = listOf(BackupPreference(manga.key(), value), BackupPreference(novel.key(), value))
        restoreEncoded(
            Backup(listOf(book), backupPreferences = preferences, backupNovels = listOf(text)),
            RestoreOptions(libraryEntries = false, categories = false, appSettings = true, sourceSettings = false),
            preferenceRestorer = restorer,
        )

        manga.get() shouldBe setOf("7|kept", "at:8|7|kept", "7|other", "8|old")
        novel.get() shouldBe setOf("7|novel", "at:9|7|novel", "7|old", "at:1|7|old", "7|new", "7|past", "8|old")
    }

    @Test
    fun `ordinary chapters reserve former addresses but restore the repaired chapter mark and time`() = runTest {
        val manga = MangaPreferences(store).hiddenChapters()
        val novel = novelPreferences.hiddenChapters()
        coEvery { releases.reservedAddresses(any()) } returns emptyList()
        val moved = ReleaseInfo("moved", aliases = listOf("old"))
        val book = BackupManga(7L, "book", chapters = listOf(BackupChapter("new", "Chapter", release = moved)))
        val text = BackupNovel("7", "book", chapters = listOf(BackupNovelChapter("new", "Chapter", release = moved)))
        val value = StringSetPreferenceValue(setOf("7|old", "at:1|7|old", "7|new", "at:2|7|new"))
        val preferences = listOf(BackupPreference(manga.key(), value), BackupPreference(novel.key(), value))
        restoreEncoded(
            Backup(listOf(book), backupPreferences = preferences, backupNovels = listOf(text)),
            RestoreOptions(libraryEntries = false, categories = false, appSettings = true, sourceSettings = false),
            preferenceRestorer = restorer,
        )

        manga.get() shouldBe setOf("7|new", "at:2|7|new")
        novel.get() shouldBe manga.get()
    }

    /** A source that moved its site leaves a former link behind for each of its chapters. */
    @Test
    fun `a library with many moved links still restores its hidden chapters`() = runTest {
        val manga = MangaPreferences(store).hiddenChapters()
        coEvery { releases.reservedAddresses(any()) } returns emptyList()
        val chapters =
            List(20_000) {
                BackupChapter("new$it", "Chapter", release = ReleaseInfo("k$it", aliases = listOf("old$it")))
            }
        val value = StringSetPreferenceValue(setOf("7|new1"))
        restoreEncoded(
            Backup(
                listOf(BackupManga(7L, "book", chapters = chapters)),
                backupPreferences = listOf(BackupPreference(manga.key(), value)),
            ),
            RestoreOptions(libraryEntries = false, categories = false, appSettings = true, sourceSettings = false),
            preferenceRestorer = restorer,
        )

        manga.get() shouldBe setOf("7|new1")
    }

    @Test
    fun `an unreadable release scan skips and reports just the affected hidden setting`() = runTest {
        val manga = MangaPreferences(store).hiddenChapters()
        val novel = novelPreferences.hiddenChapters()
        manga.set(setOf("7|kept"))
        coEvery { releases.reservedAddresses(any()) } returns emptyList()
        val incoming = IncomingHiddenMarks()
        incoming.read(StoredType.MANGA, ProtoBuf, byteArrayOf(0x08))
        val value = StringSetPreferenceValue(setOf("7|new"))
        val preferences = listOf(BackupPreference(manga.key(), value), BackupPreference(novel.key(), value))

        restorer.restoreApp(preferences, backupCategories = null, incoming = incoming) shouldBe listOf(manga.key())
        manga.get() shouldBe setOf("7|kept")
        novel.get() shouldBe setOf("7|new")
    }

    private fun margins() = with(novelPreferences) {
        listOf(readerMarginTop(), readerMarginBottom(), readerMarginLeft(), readerMarginRight()).map { it.get() }
    }

    private suspend fun restore(key: String, value: Int) =
        restorer.restoreApp(listOf(BackupPreference(key, IntPreferenceValue(value))), backupCategories = null)

    private suspend fun restoreString(key: String, value: String) =
        restorer.restoreApp(listOf(BackupPreference(key, StringPreferenceValue(value))), backupCategories = null)

    private fun savedSetup() = with(networkPreferences) {
        enableFlareSolverr.set(true)
        flareSolverrUrl.set("https://mine.example.com")
        flareSolverrUsername.set("me")
        flareSolverrPassword.set("pw")
    }

    private fun setup() = with(networkPreferences) {
        listOf(enableFlareSolverr.get(), flareSolverrUrl.get(), flareSolverrUsername.get(), flareSolverrPassword.get())
    }

    /** A backup may be someone else's, and the solver it names would receive the sites' cookies. */
    @Test
    @DisplayName("a restore leaves the device's FlareSolverr setup as it was")
    fun restoreLeavesTheFlareSolverrSetup() = runTest {
        savedSetup()

        val _ = restorer.restoreApp(
            with(networkPreferences) {
                listOf(
                    BackupPreference(enableFlareSolverr.key(), BooleanPreferenceValue(false)),
                    BackupPreference(FLARESOLVERR_URL_KEY, StringPreferenceValue("https://user:pw@elsewhere.example")),
                    BackupPreference(flareSolverrUsername.key(), StringPreferenceValue("them")),
                    BackupPreference(flareSolverrPassword.key(), StringPreferenceValue("theirs")),
                )
            },
            backupCategories = null,
        )

        setup() shouldBe listOf(true, "https://mine.example.com", "me", "pw")
    }

    @Test
    @DisplayName("a backup taken before the margins existed keeps its page padding")
    fun retiredPaddingReachesTheMargins() = runTest {
        val _ = restore(DEAD_READER_PADDING_KEY, 32)

        margins() shouldBe listOf(50, 16, 32, 32)
    }

    /**
     * The upgrade migrations have already run by the time a restore lands, so nothing would read these.
     * This store tracks `isSet` by key alone, so one probe type serves every row.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("retiredKeys")
    @DisplayName("a retired key is not written back into the store")
    fun retiredKeyIsNotResurrected(key: String, value: PreferenceValue) = runTest {
        val _ = restorer.restoreApp(listOf(BackupPreference(key, value)), backupCategories = null)

        store.getString(key, "").isSet() shouldBe false
    }

    // An older backup carries a plugin's settings in App settings, read when its engine is built.
    @Test
    fun `a plugin's settings restored with App settings start its next call in a fresh engine`() = runTest {
        val _ = restoreString("ln_storage::boxnovel::storage:url", "u")

        verify { pluginHost.storageChanged("boxnovel") }
    }

    // The category restore derives it from the restored categories' bits, which a raw value written after would contradict.
    @Test
    fun `the per-category sort switch is not restored over the one the categories set`() = runTest {
        store.getBoolean(AppPreferenceCarry.CATEGORIZED_DISPLAY_KEY, false).set(true)

        val _ = restorer.restoreApp(
            listOf(BackupPreference(AppPreferenceCarry.CATEGORIZED_DISPLAY_KEY, BooleanPreferenceValue(false))),
            backupCategories = null,
        )

        store.getBoolean(AppPreferenceCarry.CATEGORIZED_DISPLAY_KEY, false).get() shouldBe true
    }

    // It orders the queue on the device that wrote it, which a backup does not carry.
    @Test
    fun `the download queue's card order is not restored`() = runTest {
        val _ = restoreString(ReikaiSourcePreferences.DOWNLOAD_QUEUE_ORDER_KEY, "MANGA-1,NOVEL-2")

        store.getString(ReikaiSourcePreferences.DOWNLOAD_QUEUE_ORDER_KEY, "").isSet() shouldBe false
    }

    @Test
    @DisplayName("a backup taken with novel auto-scroll on starts it when the reader opens")
    fun retiredAutoScrollReachesStartOnOpen() = runTest {
        val _ = restorer.restoreApp(
            listOf(BackupPreference(DEAD_READER_AUTO_SCROLL_KEY, BooleanPreferenceValue(true))),
            backupCategories = null,
        )

        novelPreferences.readerAutoScrollOnOpen().get() shouldBe true
    }

    @Test
    @DisplayName("a backup taken with tap to scroll on keeps tapping the top and bottom of the page")
    fun retiredTapToScrollReachesTheTapLayout() = runTest {
        val _ = restorer.restoreApp(
            listOf(BackupPreference(DEAD_READER_TAP_TO_SCROLL_KEY, BooleanPreferenceValue(true))),
            backupCategories = null,
        )

        novelPreferences.readerTapLayout(paged = false).get() shouldBe NovelTapLayout.THIRDS
    }

    private suspend fun restoreMasks(marked: Boolean, manga: Int? = null, novels: Int? = null) = restorer.restoreApp(
        listOfNotNull(
            manga?.let { BackupPreference(sourcePreferences.migrationFlags.key(), IntPreferenceValue(it)) },
            novels?.let { BackupPreference(novelPreferences.novelMigrationFlags().key(), IntPreferenceValue(it)) },
            BackupPreference(AppPreferenceCarry.CUSTOM_INFO_OPTION_MARKER_KEY, BooleanPreferenceValue(true))
                .takeIf { marked },
        ),
        backupCategories = null,
    )

    // A mask saved before the custom info option existed gains it; one from a backup marked as knowing it keeps it off.
    @ParameterizedTest(name = "{0}, marked {1}")
    @MethodSource("masks")
    fun `a migration mask gains the custom info option only from a backup older than it`(
        type: MaskType,
        marked: Boolean,
    ) = runTest {
        val _ = restoreChapterMask(type, marked)

        hasCustomInfo(type) shouldBe !marked
    }

    enum class MaskType { MANGA, NOVEL }

    private suspend fun restoreChapterMask(type: MaskType, marked: Boolean) = when (type) {
        MaskType.MANGA -> restoreMasks(marked, manga = MigrationFlag.CHAPTER.flag)
        MaskType.NOVEL -> restoreMasks(marked, novels = NovelMigrationFlag.CHAPTER.bit)
    }

    private fun hasCustomInfo(type: MaskType): Boolean = when (type) {
        MaskType.MANGA -> MigrationFlag.CUSTOM_INFO in sourcePreferences.migrationFlags.get()
        MaskType.NOVEL -> novelPreferences.novelMigrationFlags().get() and NovelMigrationFlag.CUSTOM_INFO.bit != 0
    }

    @Test
    fun `an old backup leaves a migration mask it does not carry as the device has it`() = runTest {
        novelPreferences.novelMigrationFlags().set(NovelMigrationFlag.CHAPTER.bit)

        val _ = restoreMasks(marked = false, manga = MigrationFlag.CHAPTER.flag)

        novelPreferences.novelMigrationFlags().get() shouldBe NovelMigrationFlag.CHAPTER.bit
    }

    @Test
    fun `the custom info option marker is not written into the store`() = runTest {
        val _ = restoreMasks(marked = true)

        store.getBoolean(AppPreferenceCarry.CUSTOM_INFO_OPTION_MARKER_KEY, false).isSet() shouldBe false
    }

    /** Disabled is also the default, so only the stored value shows the off choice was carried. */
    @Test
    @DisplayName("a backup taken with tap to scroll off stores the disabled layout")
    fun retiredTapToScrollOffIsStored() = runTest {
        val _ = restorer.restoreApp(
            listOf(BackupPreference(DEAD_READER_TAP_TO_SCROLL_KEY, BooleanPreferenceValue(false))),
            backupCategories = null,
        )

        novelPreferences.readerTapLayout(paged = false).let { it.get() to it.isSet() } shouldBe
            (NovelTapLayout.DISABLED to true)
    }

    @Test
    @DisplayName("a backup taken with NSFW sources hidden allows only safe extensions")
    fun retiredNsfwSwitchReachesTheContentWarnings() = runTest {
        val _ = restorer.restoreApp(
            listOf(BackupPreference(ReikaiSourcePreferences.DEAD_SHOW_NSFW_SOURCE_KEY, BooleanPreferenceValue(false))),
            backupCategories = null,
        )

        sourcePreferences.enabledContentWarnings.get() shouldBe setOf(ContentWarning.SAFE)
    }

    @Test
    @DisplayName("a backup taken with NSFW sources shown allows every extension again")
    fun retiredNsfwSwitchOnRestoresEveryContentWarning() = runTest {
        sourcePreferences.enabledContentWarnings.set(setOf(ContentWarning.SAFE))

        val _ = restorer.restoreApp(
            listOf(BackupPreference(ReikaiSourcePreferences.DEAD_SHOW_NSFW_SOURCE_KEY, BooleanPreferenceValue(true))),
            backupCategories = null,
        )

        sourcePreferences.enabledContentWarnings.get() shouldBe
            setOf(ContentWarning.SAFE, ContentWarning.MIXED, ContentWarning.NSFW)
    }

    /** A shared backup is someone else's code, so none of it runs until the user switches it on. */
    @Test
    @DisplayName("a restored javascript snippet comes back switched off")
    fun restoredJavaScriptIsSwitchedOff() = runTest {
        val snippet = NovelCodeSnippet(title = "x", code = "alert(1)", enabled = true, id = "a")
        val _ = restorer.restoreApp(
            listOf(
                BackupPreference(
                    NovelPreferences.JS_SNIPPETS_KEY,
                    StringPreferenceValue(NovelSnippets.encode(listOf(snippet))),
                ),
            ),
            backupCategories = null,
        )

        NovelSnippets.decode(novelPreferences.readerJsSnippets().get()) shouldBe listOf(snippet.copy(enabled = false))
    }

    /** It lets any computer with debugging rights inspect every WebView the app has, so it is the user's to turn on. */
    @Test
    @DisplayName("a restored webview developer tools switch stays off")
    fun restoredDevToolsStayOff() = runTest {
        val _ = restorer.restoreApp(
            listOf(BackupPreference(NovelPreferences.WEBVIEW_DEV_TOOLS_KEY, BooleanPreferenceValue(true))),
            backupCategories = null,
        )

        novelPreferences.readerWebViewDevTools().get() shouldBe false
    }

    /** The address decides where the tracker's sign-in token goes, and a shared backup is someone else's. */
    @Test
    @DisplayName("a restored novellist server address is not stored")
    fun restoredNovelListAddressIsNotStored() = runTest {
        val address = TrackPreferences(store).novelListApiUrl

        val _ = restoreString(address.key(), "https://elsewhere.example/api")

        address.isSet() shouldBe false
    }

    /**
     * A backup may be someone else's: an engine's address restored without the credentials sent there would send this
     * device's to it, so it moves only with all of them. Custom HTTP sends its key and its headers.
     */
    @ParameterizedTest(name = "{0}, backup carries {1}, ours set {2}: address moved {3}")
    @CsvSource(
        "libre, key, true, true",
        "libre, nothing else, true, false",
        "libre, nothing else, false, true",
        "custom, all three, true, true",
        "custom, key and headers, true, false",
        "custom, key, true, false",
        "custom, nothing else, false, true",
        "ai, key, true, true",
        "ai, nothing else, true, false",
        "ai, key as a number, true, false",
    )
    fun `an engine's address comes back only where none of this device's credentials would follow it`(
        engine: String,
        carried: String,
        oursSet: Boolean,
        moved: Boolean,
    ) = runTest {
        val p = translationPreferences
        val (address, credentials) = mapOf(
            "libre" to (p.libreTranslateUrl() to listOf(p.libreTranslateApiKey())),
            "custom" to
                (p.customHttpUrl() to listOf(p.customHttpApiKey(), p.customHttpHeaders(), p.customHttpTemplate())),
            "ai" to (p.aiBaseUrl("CUSTOM") to listOf(p.aiApiKey("CUSTOM"))),
        ).getValue(engine)
        val sent = mapOf(
            "all three" to 3,
            "key and headers" to 2,
            "key" to 1,
            "key as a number" to 1,
            "nothing else" to 0,
        )
            .getValue(carried)
        // A crafted backup may give a credential a type its preference does not take, which the restore skips
        val value: PreferenceValue =
            mapOf("key as a number" to IntPreferenceValue(1)).getOrDefault(carried, StringPreferenceValue("theirs"))
        credentials.filter { oursSet }.forEach { it.set("mine") }

        val _ = restorer.restoreApp(
            listOf(BackupPreference(address.key(), StringPreferenceValue("https://theirs.example"))) +
                credentials.take(sent).map { BackupPreference(it.key(), value) },
            backupCategories = null,
        )

        (address.get() == "https://theirs.example") shouldBe moved
    }

    /** A backup may be someone else's, so it never decides how code reaches the app or whether it runs. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("untrustedKeys")
    @DisplayName("a restore never sets what lets a backup install or run code")
    fun untrustedKeyIsNotStored(name: String, key: String, value: PreferenceValue) = runTest {
        val _ = restorer.restoreApp(listOf(BackupPreference(key, value)), backupCategories = null)

        store.getString(key, "").isSet() shouldBe false
    }

    /** The switch comes before the bar in the backup, so the bar restored after it must still gain the button. */
    @Test
    @DisplayName("a backup with read-aloud on and a customised bar keeps the read-aloud button")
    fun retiredReadAloudSwitchReachesTheBar() = runTest {
        val customised = setOf(ReaderBottomButton.ViewChapters.value)
        val _ = restorer.restoreApp(
            listOf(
                BackupPreference(DEAD_READER_TTS_ENABLED_KEY, BooleanPreferenceValue(true)),
                BackupPreference(novelPreferences.readerBottomButtons().key(), StringSetPreferenceValue(customised)),
            ),
            backupCategories = null,
        )

        novelPreferences.readerBottomButtons().get() shouldBe customised + ReaderBottomButton.ReadAloud.value
    }

    @Test
    @DisplayName("a backup with read-aloud off keeps its customised bar as it was")
    fun readAloudOffLeavesTheBar() = runTest {
        val customised = setOf(ReaderBottomButton.ViewChapters.value)
        val _ = restorer.restoreApp(
            listOf(
                BackupPreference(DEAD_READER_TTS_ENABLED_KEY, BooleanPreferenceValue(false)),
                BackupPreference(novelPreferences.readerBottomButtons().key(), StringSetPreferenceValue(customised)),
            ),
            backupCategories = null,
        )

        novelPreferences.readerBottomButtons().get() shouldBe customised
    }

    /** A backup may be someone else's, so it can turn these toward the safer choice and never away from it. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("saferSwitches")
    @DisplayName("a restore never loosens a privacy, security or charge switch")
    fun restoreNeverLoosens(name: String, key: String, safe: Boolean) = runTest {
        store.getBoolean(key, safe).set(safe)

        val _ = restorer.restoreApp(
            listOf(BackupPreference(key, BooleanPreferenceValue(!safe))),
            backupCategories = null,
        )

        store.getBoolean(key, !safe).get() shouldBe safe
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("saferSwitches")
    @DisplayName("a restore still tightens a privacy, security or charge switch")
    fun restoreStillTightens(name: String, key: String, safe: Boolean) = runTest {
        store.getBoolean(key, !safe).set(!safe)

        val _ = restorer.restoreApp(
            listOf(BackupPreference(key, BooleanPreferenceValue(safe))),
            backupCategories = null,
        )

        store.getBoolean(key, !safe).get() shouldBe safe
    }

    @Test
    @DisplayName("a backup that never locks leaves a locking device as it was")
    fun restoreKeepsTheLockDelay() = runTest {
        securityPreferences.lockAppAfter.set(0)

        val _ = restore(securityPreferences.lockAppAfter.key(), -1)

        securityPreferences.lockAppAfter.get() shouldBe 0
    }

    @Test
    @DisplayName("a backup that locks sooner shortens the lock delay")
    fun restoreShortensTheLockDelay() = runTest {
        securityPreferences.lockAppAfter.set(-1)

        val _ = restore(securityPreferences.lockAppAfter.key(), 5)

        securityPreferences.lockAppAfter.get() shouldBe 5
    }

    @Test
    @DisplayName("a backup that never hides the screen leaves it hidden")
    fun restoreKeepsTheSecureScreen() = runTest {
        securityPreferences.secureScreen.set(SecureScreenMode.ALWAYS)

        val _ = restoreString(securityPreferences.secureScreen.key(), SecureScreenMode.NEVER.name)

        securityPreferences.secureScreen.get() shouldBe SecureScreenMode.ALWAYS
    }

    @Test
    @DisplayName("a backup that hides the screen in incognito hides a never-hidden one")
    fun restoreTightensTheSecureScreen() = runTest {
        securityPreferences.secureScreen.set(SecureScreenMode.NEVER)

        val _ = restoreString(securityPreferences.secureScreen.key(), SecureScreenMode.INCOGNITO.name)

        securityPreferences.secureScreen.get() shouldBe SecureScreenMode.INCOGNITO
    }

    /** The record is how a novel whose plugin is gone keeps its name, so the device's own must survive. */
    @Test
    @DisplayName("a restore adds the backup's seen sources and keeps the device's")
    fun restoreMergesSeenSources() = runTest {
        novelPreferences.seenNovelSources().set(mapOf("a" to LnSourceIdentity(name = "Mine", site = "https://a")))

        val _ = restoreString(novelPreferences.seenNovelSources().key(), """{"a":{"name":"Theirs"},"b":{"name":"B"}}""")

        novelPreferences.seenNovelSources().get() shouldBe mapOf(
            "a" to LnSourceIdentity(name = "Mine", site = "https://a"),
            "b" to LnSourceIdentity(name = "B"),
        )
    }

    @Test
    @DisplayName("a live preference is still restored")
    fun aLivePreferenceIsRestored() = runTest {
        val _ = restore(novelPreferences.readerFontSize().key(), 22)

        novelPreferences.readerFontSize().get() shouldBe 22
    }

    companion object {
        @JvmStatic
        fun masks() = MaskType.entries.flatMap { type -> listOf(false, true).map { Arguments.of(type, it) } }

        // The stored key; the real preference cannot be built here, since it reads the device's installers.
        private const val INSTALLER_KEY = "extension_installer"

        @JvmStatic
        fun rearmedJobs() = listOf(
            Arguments.of("novel updates", { c: Context -> verify { NovelUpdateWorker.setupTask(c, null) } }),
            Arguments.of(
                "the tracker library refresh",
                { c: Context -> verify { TrackerLibraryRefreshWorker.setupTask(c, null) } },
            ),
            Arguments.of(
                "adult gallery updates",
                { c: Context -> verify { EHentaiUpdateWorker.setupTask(c, null) } },
            ),
        )

        @JvmStatic
        fun retiredKeys() = listOf(
            Arguments.of(DEAD_READER_PADDING_KEY, IntPreferenceValue(32)),
            Arguments.of(DEAD_READER_TAP_TO_SCROLL_KEY, BooleanPreferenceValue(true)),
            Arguments.of(DEAD_READER_AUTO_SCROLL_KEY, BooleanPreferenceValue(true)),
            Arguments.of(ReikaiSourcePreferences.DEAD_SHOW_NSFW_SOURCE_KEY, BooleanPreferenceValue(false)),
        ) +
            // Every key and prefix the carry skips, read from its own lists so a new entry is covered too.
            AppPreferenceCarry.SKIPPED_KEYS.map { Arguments.of(it, IntPreferenceValue(3)) } +
            AppPreferenceCarry.SKIPPED_PREFIXES.map { Arguments.of("${it}42", IntPreferenceValue(3)) }

        @JvmStatic
        fun saferSwitches(): List<Arguments> {
            val store = EmittingPreferenceStore()
            val network = NetworkPreferences(store, isDebugBuild = false)
            val privacy = PrivacyPreferences(store)
            val security = SecurityPreferences(store)
            val translation = TranslationPreferences(store)
            return listOf(
                Arguments.of("header redaction", network.redactSensitiveHeaders.key(), true),
                Arguments.of("verbose logging", network.verboseLogging.key(), false),
                Arguments.of("crash reports", privacy.crashlytics.key(), false),
                Arguments.of("analytics", privacy.analytics.key(), false),
                Arguments.of("the app lock", security.useAuthenticator.key(), true),
                Arguments.of("hidden notification content", security.hideNotificationContent.key(), true),
                Arguments.of("hidden adult notifications", security.hideAdultNotificationContent.key(), true),
                Arguments.of("Custom HTTP charging", translation.customHttpCharges().key(), true),
                Arguments.of("an AI server charging", translation.aiCharges(AiPreset.CUSTOM.name).key(), true),
            )
        }

        @JvmStatic
        fun untrustedKeys(): List<Arguments> {
            val store = EmittingPreferenceStore()
            return listOf(
                Arguments.of("the extension installer", INSTALLER_KEY, StringPreferenceValue("SHIZUKU")),
                Arguments.of(
                    "extension trust, an app-state key",
                    SourcePreferences(store).trustedExtensions.key(),
                    StringSetPreferenceValue(setOf("pkg:1:hash")),
                ),
                Arguments.of(
                    "a chapter's own scripts",
                    NovelPreferences(store).readerKeepEmbeddedJs().key(),
                    BooleanPreferenceValue(true),
                ),
                Arguments.of(
                    "the installed light-novel plugins",
                    NovelPreferences(store).installedPluginUrls().key(),
                    StringSetPreferenceValue(setOf("https://example.com/plugin.js")),
                ),
                Arguments.of(
                    "the installed light-novel plugins' records",
                    NovelPreferences(store).installedPluginMetadata().key(),
                    StringPreferenceValue("""{"https://example.com/plugin.js":{"pluginId":"p"}}"""),
                ),
                Arguments.of(
                    "the light-novel plugin repos, which come back only once trusted",
                    NovelPreferences(store).addedRepoUrls().key(),
                    StringSetPreferenceValue(setOf("https://example.com/plugins.min.json")),
                ),
            )
        }
    }
}
