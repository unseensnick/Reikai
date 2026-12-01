package reikai.presentation.widget

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.data.novel.NovelRepositoryImpl
import reikai.domain.entry.GetEntryCustomInfo
import reikai.domain.library.ContentType
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.merge.TestMergeManagers
import reikai.domain.novel.model.CustomNovelInfo
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.updates.UpdatesRepositoryImpl
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.updates.interactor.GetUpdates

/**
 * The widget shows unread updates only, and its refresh driver watches the same rows, so reading a
 * chapter has to change that set on both content types or the driver never redraws the widget.
 */
internal class UnifiedWidgetUpdatesTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database

    @BeforeEach
    fun setUp() {
        runTest {
            driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            Database.Schema.create(driver).await()
            database = DatabaseBindings.providesDatabase(driver)
        }
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a read chapter leaves the widget's set on either content type`(probe: WidgetUpdatesProbe) = runTest {
        probe.seed(driver, System.currentTimeMillis())
        probe.markRead(driver)

        probe.chapterIds(updates(ContentType.ALL)).shouldBeEmpty()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a hidden type leaves the widget`(probe: WidgetUpdatesProbe) = runTest {
        probe.seed(driver, System.currentTimeMillis())

        probe.chapterIds(updates(probe.hiddenBy)).shouldBeEmpty()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a seeded update shows while its type does`(probe: WidgetUpdatesProbe) = runTest {
        probe.seed(driver, System.currentTimeMillis())

        probe.chapterIds(updates(ContentType.ALL)) shouldBe listOf(1L)
    }

    /** Two sections split the rows, never below one each; the one section Show leaves takes them all. */
    @ParameterizedTest(name = "{0} over {1} rows")
    @MethodSource("sectionRowCases")
    fun `each section gets its share of the rows`(shown: ContentType, rowCount: Int, rows: Int) {
        UnifiedWidgetUpdates(emptyList(), emptyList(), shown).sectionRows(rowCount) shouldBe rows
    }

    @Test
    fun `the updates carry what Show leaves`() = runTest {
        updates(ContentType.NOVELS).shown shouldBe ContentType.NOVELS
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `an edited cover shows on the widget on either content type`(probe: WidgetUpdatesProbe) = runTest {
        probe.seed(driver, System.currentTimeMillis())

        probe.covers(updates(ContentType.ALL, editedCovers = true)) shouldBe listOf(EDITED_COVER)
    }

    private suspend fun updates(shown: ContentType, editedCovers: Boolean = false): UnifiedWidgetUpdates {
        val merges = TestMergeManagers(emptyMap(), mergingOn = true)
        val mangaCovers = if (editedCovers) listOf(CustomMangaInfo(1L, thumbnailUrl = EDITED_COVER)) else emptyList()
        val novelCovers = if (editedCovers) listOf(CustomNovelInfo(1L, thumbnailUrl = EDITED_COVER)) else emptyList()
        val customInfo = GetEntryCustomInfo(
            mockk { every { subscribeAll() } returns flowOf(mangaCovers) },
            mockk { every { subscribeAll() } returns flowOf(novelCovers) },
        )
        return unifiedWidgetUpdates(
            GetUpdates(UpdatesRepositoryImpl(database)),
            NovelRepositoryImpl(database),
            flowOf(shown),
            flowOf(true),
            MergedMangaUpdatesPerSeries(merges.manga, customInfo, ReikaiLibraryPreferences(InMemoryPreferenceStore())),
            merges.novel,
            customInfo.subscribeAll(),
        ).first()
    }

    companion object {
        private const val EDITED_COVER = "https://covers/edited.png"

        @JvmStatic
        fun sectionRowCases() = listOf(
            Arguments.of(ContentType.ALL, 4, 2),
            Arguments.of(ContentType.ALL, 1, 1),
            Arguments.of(ContentType.MANGA, 4, 4),
            Arguments.of(ContentType.NOVELS, 4, 4),
        )

        @JvmStatic
        fun probes() = listOf(
            WidgetUpdatesProbe(
                label = "manga",
                hiddenBy = ContentType.NOVELS,
                seed = { driver, now ->
                    driver.execute(
                        null,
                        "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, " +
                            "state_initialized, user_reader_flags, user_chapter_flags, " +
                            "state_cover_last_modified, user_favorite_at, remote_update_strategy, " +
                            "state_chapter_fetch_interval, user_notes, remote_memo) VALUES (1, 1, 'm', 't', " +
                            "0, 0, 0, 0, 0, 0, 0, 0, '', '{}')",
                        0,
                    ).await()
                    driver.execute(
                        null,
                        "INSERT INTO chapter(id, manga_id, remote_url, remote_name, remote_scanlator, " +
                            "user_read, user_bookmark, user_last_page_read, remote_chapter_number, " +
                            "remote_order, state_date_fetch, remote_date_upload, remote_memo) VALUES (1, 1, " +
                            "'c', 'n', NULL, 0, 0, 0, 1.0, 0, $now, $now, '{}')",
                        0,
                    ).await()
                },
                markRead = { driver ->
                    driver.execute(null, "UPDATE chapter SET user_read = 1 WHERE id = 1", 0).await()
                },
                chapterIds = { updates -> updates.manga.map { it.chapterId } },
                covers = { updates -> updates.manga.map { it.coverData.url } },
            ),
            WidgetUpdatesProbe(
                label = "novels",
                hiddenBy = ContentType.MANGA,
                seed = { driver, now ->
                    driver.execute(
                        null,
                        "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, " +
                            "favorite_at) VALUES (1, 'src', 'n', 't', 0, 0, 0, 0)",
                        0,
                    ).await()
                    driver.execute(
                        null,
                        "INSERT INTO novel_chapters(_id, novel_id, url, name, read, bookmark, last_text_progress, " +
                            "chapter_number, source_order, date_fetch, date_upload) " +
                            "VALUES (1, 1, 'c', 'n', 0, 0, 0, 1.0, 0, $now, $now)",
                        0,
                    ).await()
                },
                markRead = { driver ->
                    driver.execute(null, "UPDATE novel_chapters SET read = 1 WHERE _id = 1", 0).await()
                },
                chapterIds = { updates -> updates.novel.map { it.chapterId } },
                covers = { updates -> updates.novel.map { it.coverData.url } },
            ),
        )
    }
}

/** One content type's half: how a recent unread chapter is stored, read, and found in the widget's set. */
internal class WidgetUpdatesProbe(
    private val label: String,
    val hiddenBy: ContentType,
    val seed: suspend (JdbcSqliteDriver, Long) -> Unit,
    val markRead: suspend (JdbcSqliteDriver) -> Unit,
    val chapterIds: (UnifiedWidgetUpdates) -> List<Long>,
    val covers: (UnifiedWidgetUpdates) -> List<String?>,
) {
    override fun toString() = label
}
