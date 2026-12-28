package reikai.domain.chapter

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.manga.interactor.GetExcludedScanlators
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.chapter.ChapterNumberOverrideRepositoryImpl
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelChapterSyncRules
import reikai.data.novel.NovelRepositoryImpl
import reikai.data.novel.syncChaptersWithNovelSource
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaPreferences
import reikai.domain.novel.NovelPreferences
import reikai.novel.host.ChapterItem
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.domain.chapter.interactor.ShouldUpdateDbChapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import java.sql.SQLException

/**
 * What each type's real sync over a real database reports back: whether it found a release, which the
 * next update is counted from, and which chapters it calls new. Both reach the rules through
 * [chapterArrivals] and [foundRelease]; the glue around them (the duplicate setting, and leaving a
 * changed or duplicate arrival out of the new chapters) is written in each sync, so it is pinned here.
 */
class ChapterSyncConformanceTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database

    @BeforeEach
    fun setUp() = runTest {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
        database = DatabaseBindings.providesDatabase(driver)
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a full link change leaves the last good list readable with duplicate marking off`(type: Type) = runTest {
        type.seed(driver)
        val _ = type.sync(database, Listed("/old", 1.0, name = "Vol. 1 Ch. 1"))
        type.markRead(driver, "/old")

        shouldThrow<ChapterRefreshDeferred> {
            type.sync(database, Listed("/new", 1.0, name = "Vol. 2 Ch. 1"), markDuplicates = false)
        }

        type.isRead(database, "/old") shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an interrupted insert rolls back the whole chapter batch and a retry adds both`(type: Type) = runTest {
        type.seed(driver)
        val old = Listed("/old", 1.0)
        val _ = type.sync(database, old)
        type.markRead(driver, old.url)
        val table = if (type == Type.MANGA) "chapter" else "novel_chapters"
        driver.execute(
            null,
            "CREATE TEMP TRIGGER interrupt_batch BEFORE INSERT ON $table " +
                "WHEN (SELECT count(*) FROM $table) = 2 BEGIN SELECT RAISE(ABORT, 'second insert'); END",
            0,
        ).await()
        val listing = arrayOf(Listed("/c3", 3.0), Listed("/c2", 2.0), old)

        shouldThrow<SQLException> { type.sync(database, *listing) }

        type.isRead(database, old.url) shouldBe true
        driver.execute(null, "DROP TRIGGER interrupt_batch", 0).await()
        type.sync(database, *listing).newUrls.toSet() shouldBe setOf("/c2", "/c3")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a first fetch is the back catalogue, not a release`(type: Type) = runTest {
        type.seed(driver)

        type.sync(database, Listed("/c1", 1.0), Listed("/c2", 2.0)).foundRelease shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a new chapter on a stored entry is a release`(type: Type) = runTest {
        type.seed(driver)
        val _ = type.sync(database, Listed("/c1", 1.0))

        type.sync(database, Listed("/c2", 2.0), Listed("/c1", 1.0)).foundRelease shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread chapter missing from a partial link rewrite prevents the whole refresh`(type: Type) = runTest {
        type.seed(driver)
        val _ = type.sync(database, Listed("/c2", 2.0), Listed("/c1", 1.0))

        shouldThrow<ChapterRefreshDeferred> {
            type.sync(database, Listed("/c2-new", 2.0), Listed("/c1", 1.0))
        }
        type.isRead(database, "/c2") shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a new chapter only from an excluded group is not a release`(type: Type) = runTest {
        type.seed(driver)
        if (type == Type.NOVEL) {
            NovelChapterRepositoryImpl(database).setExcludedScanlators(OWNER, setOf(EXCLUDED))
        }
        val _ = type.sync(database, Listed("/c1", 1.0))

        type.sync(database, Listed("/c2", 2.0, EXCLUDED), Listed("/c1", 1.0)).foundRelease shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a new chapter numbered like a read one arrives read and is not reported new`(type: Type) = runTest {
        type.seed(driver)
        val _ = type.sync(database, Listed("/c5-a", 5.0))
        type.markRead(driver, "/c5-a")

        val synced = type.sync(database, Listed("/c5-b", 5.0), Listed("/c5-a", 5.0))

        (type.isRead(database, "/c5-b") to synced.newUrls) shouldBe (true to emptyList())
    }

    /** Never skip keeps a chapter out of every set of copies, the duplicate read on sync's among them. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a read chapter marked Never skip marks no new copy of it read`(type: Type) = runTest {
        type.seed(driver)
        val _ = type.sync(database, Listed("/c5-a", 5.0))
        type.markRead(driver, "/c5-a")
        val marks = InMemoryChapterCopyMarks()
        marks.set(type.contentType, listOf(ChapterCopyMark(OWNER, "/c5-a", CopyMark.NeverSkip)))

        val _ = type.sync(database, Listed("/c5-b", 5.0), Listed("/c5-a", 5.0), copyMarks = marks)

        type.isRead(database, "/c5-b") shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `with duplicate marking off, a new chapter numbered like a read one is unread and new`(type: Type) =
        runTest {
            type.seed(driver)
            val _ = type.sync(database, Listed("/c5-a", 5.0))
            type.markRead(driver, "/c5-a")

            val synced = type.sync(database, Listed("/c5-b", 5.0), Listed("/c5-a", 5.0), markDuplicates = false)

            (type.isRead(database, "/c5-b") to synced.newUrls) shouldBe (false to listOf("/c5-b"))
        }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a volume supplied during refresh prevents read transfer to another volume`(type: Type) = runTest {
        type.seed(driver)
        val _ = type.sync(database, Listed("/old", 1.0))
        type.markRead(driver, "/old")

        val result = type.sync(
            database,
            Listed("/new", 1.0, name = "Vol. 2 Ch. 1"),
            Listed("/old", 1.0, name = "Vol. 1 Ch. 1"),
        )

        type.isRead(database, "/new") shouldBe false
        result.newUrls shouldBe listOf("/new")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `losing a volume cannot erase evidence before another volume arrives`(type: Type) = runTest {
        type.seed(driver)
        val first = Listed("/a", 1.0, name = "Vol. 1 Ch. 1")
        val _ = type.sync(database, first)
        type.markRead(driver, first.url)
        val bare = first.copy(name = "Ch. 1")
        val second = Listed("/b", 1.0, name = "Vol. 2 Ch. 1")

        shouldThrow<ChapterRefreshDeferred> { type.sync(database, bare) }
        shouldThrow<ChapterRefreshDeferred> { type.sync(database, bare, second) }

        type.sync(database, first, second).newUrls shouldBe listOf(second.url)
        type.isRead(database, second.url) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an interlude cannot take the place of a read chapter`(type: Type) = runTest {
        type.seed(driver)
        val _ = type.sync(database, Listed("/a", 5.0, name = "Chapter 5"))
        type.markRead(driver, "/a")

        shouldThrow<ChapterRefreshDeferred> { type.sync(database, Listed("/a", 5.0, name = "Interlude 5")) }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a repeated title does not excuse conflicting source numbers`(type: Type) = runTest {
        type.seed(driver)
        val first = Listed("/a", 1.0, name = "Opening")
        val _ = type.sync(database, first)
        type.markRead(driver, first.url)

        shouldThrow<ChapterRefreshDeferred> { type.sync(database, first.copy(number = 20.0)) }
        shouldThrow<ChapterRefreshDeferred> { type.sync(database, first, first.copy(number = 2.0)) }
        shouldThrow<ChapterRefreshDeferred> { type.sync(database, first.copy(name = "Finale", number = 20.0)) }
        type.isRead(database, first.url) shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `conflicting releases at one address cannot be discarded by deduplication`(type: Type) = runTest {
        type.seed(driver)
        val _ = type.sync(database, Listed("/same", 1.0))

        shouldThrow<ChapterRefreshDeferred> {
            type.sync(
                database,
                Listed("/same", 1.0),
                Listed("/same", 1.0, name = "Vol. 1 Ch. 1"),
                Listed("/same", 1.0, name = "Vol. 2 Ch. 1"),
            )
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a recycled address cannot give another volume a read chapter`(type: Type) = runTest {
        type.seed(driver)
        val _ = type.sync(database, Listed("/same", 1.0, name = "Vol. 1 Ch. 1"))
        type.markRead(driver, "/same")

        shouldThrow<ChapterRefreshDeferred> {
            type.sync(database, Listed("/same", 1.0, name = "Vol. 2 Ch. 1"))
        }
        type.isRead(database, "/same") shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a changed link cannot hide a new chapter with the same number`(type: Type) = runTest {
        type.seed(driver)
        val _ = type.sync(database, Listed("/c3", 3.0), Listed("/c2", 2.0), Listed("/c1", 1.0))
        val old = setOf("${type.source}|/c2", "at:5|${type.source}|/c2")
        val preferences = EmittingPreferenceStore()
        val hidden = when (type) {
            Type.MANGA -> MangaPreferences(preferences).hiddenChapters()
            Type.NOVEL -> NovelPreferences(preferences).hiddenChapters()
        }
        hidden.set(old)

        shouldThrow<ChapterRefreshDeferred> {
            type.sync(
                database,
                Listed("/c3-new", 3.0),
                Listed("/c2-new", 2.0),
                Listed("/c1", 1.0),
                hiddenCarry = HiddenChapterCarry(MangaPreferences(preferences), NovelPreferences(preferences)),
            )
        }

        hidden.get() shouldBe old
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a confirmed local revival moves only its own hidden mark and timestamp`(type: Type) = runTest {
        val preferences = EmittingPreferenceStore()
        val manga = MangaPreferences(preferences)
        val novels = NovelPreferences(preferences)
        val hidden = when (type) {
            Type.MANGA -> manga.hiddenChapters()
            Type.NOVEL -> novels.hiddenChapters()
        }
        val old = "${type.source}|/A"
        val new = "${type.source}|/a"
        hidden.set(setOf(old, "at:5|$old", "other|/A"))

        HiddenChapterCarry(manga, novels).revived(type.contentType, type.source, mapOf("/a" to "/A"))

        hidden.get() shouldBe setOf(new, "at:5|$new", "other|/A")
    }

    data class Listed(
        val url: String,
        val number: Double,
        val scanlator: String? = null,
        val name: String = "Chapter $number",
    )

    /** What a sync reports: whether it found a release, and the urls of the chapters it calls new. */
    data class Synced(val foundRelease: Boolean, val newUrls: List<String>)

    enum class Type(val contentType: StoredType, val source: String) {
        MANGA(StoredType.MANGA, "1") {
            override suspend fun seed(driver: JdbcSqliteDriver) {
                driver.execute(
                    null,
                    "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                        "user_reader_flags, user_chapter_flags, user_favorite_at, remote_update_strategy, " +
                        "state_chapter_fetch_interval, user_notes, remote_memo) VALUES " +
                        "($OWNER, 1, 'u', 'T', 0, 0, 0, 0, 0, 0, 0, '', '{}')",
                    0,
                ).await()
            }

            override suspend fun sync(
                database: Database,
                vararg chapters: Listed,
                markDuplicates: Boolean,
                copyMarks: ChapterCopyMarkRepository,
                hiddenCarry: HiddenChapterCarry,
            ): Synced {
                val found = slot<Boolean>()
                val updateManga = mockk<UpdateManga> {
                    coEvery {
                        awaitUpdateFetchIntervalAndLastUpdate(any(), any(), any(), any(), capture(found))
                    } returns
                        true
                }
                val excluded = mockk<GetExcludedScanlators> { coEvery { await(OWNER) } returns setOf(EXCLUDED) }
                val new = SyncChaptersWithSource(
                    downloadManager = mockk(relaxed = true),
                    downloadProvider = mockk(relaxed = true),
                    chapterRepository = ChapterRepositoryImpl(database),
                    shouldUpdateDbChapter = ShouldUpdateDbChapter(),
                    updateManga = updateManga,
                    getExcludedScanlators = excluded,
                    libraryPreferences = libraryPreferences(markDuplicates),
                    chapterNumberOverrides = ChapterNumberOverrideRepositoryImpl(database),
                    chapterCopyMarks = copyMarks,
                    localTombstones = NoChapterTombstones,
                    hiddenCarry = hiddenCarry,
                ).await(
                    chapters.map { listed ->
                        SChapter.create().apply {
                            url = listed.url
                            name = listed.name
                            chapter_number = listed.number.toFloat()
                            scanlator = listed.scanlator
                        }
                    },
                    Manga.create().copy(id = OWNER, title = "T", source = 1),
                    mockk<Source> { every { id } returns 1L },
                )
                return Synced(found.captured, new.map { it.url })
            }

            override suspend fun markRead(driver: JdbcSqliteDriver, url: String) {
                driver.execute(null, "UPDATE chapter SET user_read = 1 WHERE remote_url = '$url'", 0).await()
            }

            override suspend fun isRead(database: Database, url: String) =
                ChapterRepositoryImpl(database).getChapterByMangaId(OWNER).single { it.url == url }.read
        },
        NOVEL(StoredType.NOVELS, "src") {
            override suspend fun seed(driver: JdbcSqliteDriver) {
                driver.execute(
                    null,
                    "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                        "VALUES ($OWNER, 'src', 'u', 'T', 0, 0, 0, 0)",
                    0,
                ).await()
            }

            override suspend fun sync(
                database: Database,
                vararg chapters: Listed,
                markDuplicates: Boolean,
                copyMarks: ChapterCopyMarkRepository,
                hiddenCarry: HiddenChapterCarry,
            ): Synced {
                val result = syncChaptersWithNovelSource(
                    chapters.map {
                        ChapterItem(it.name, it.url, chapterNumber = it.number, scanlator = it.scanlator)
                    },
                    NovelRepositoryImpl(database).getById(OWNER)!!,
                    NovelChapterRepositoryImpl(database),
                    NovelRepositoryImpl(database),
                    libraryPreferences(markDuplicates),
                    NovelChapterSyncRules(
                        ChapterNumberOverrideRepositoryImpl(database),
                        copyMarks,
                        NoChapterTombstones,
                        hiddenCarry,
                    ),
                    novelDownloadManager = mockk(relaxed = true),
                )
                return Synced(result.foundRelease, result.newChapters.map { it.url })
            }

            override suspend fun markRead(driver: JdbcSqliteDriver, url: String) {
                driver.execute(null, "UPDATE novel_chapters SET read = 1 WHERE url = '$url'", 0).await()
            }

            override suspend fun isRead(database: Database, url: String) =
                NovelChapterRepositoryImpl(database).getByNovelId(OWNER).single { it.url == url }.read
        },
        ;

        abstract suspend fun seed(driver: JdbcSqliteDriver)

        /** Syncs a source listing [chapters], newest first; [markDuplicates] is the "mark duplicate read" setting. */
        abstract suspend fun sync(
            database: Database,
            vararg chapters: Listed,
            markDuplicates: Boolean = true,
            copyMarks: ChapterCopyMarkRepository = InMemoryChapterCopyMarks(),
            hiddenCarry: HiddenChapterCarry = noHiddenCarry(),
        ): Synced

        abstract suspend fun markRead(driver: JdbcSqliteDriver, url: String)

        abstract suspend fun isRead(database: Database, url: String): Boolean
    }

    private companion object {
        const val OWNER = 1L
        const val EXCLUDED = "Excluded group"

        // The default turns both duplicate modes on; a write to the in-memory store is silent, so off is seeded.
        fun libraryPreferences(markDuplicates: Boolean) = LibraryPreferences(
            if (markDuplicates) {
                InMemoryPreferenceStore()
            } else {
                InMemoryPreferenceStore(
                    sequenceOf(InMemoryPreference("mark_duplicate_read_chapter_read", emptySet<String>(), emptySet())),
                )
            },
        )
    }
}
