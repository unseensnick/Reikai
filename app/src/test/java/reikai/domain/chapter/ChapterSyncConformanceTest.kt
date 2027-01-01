package reikai.domain.chapter

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.manga.interactor.GetExcludedScanlators
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mihon.domain.chapter.interactor.FilterChaptersForDownload
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.data.chapter.ChapterCopyMarkRepositoryImpl
import reikai.data.chapter.ChapterFiles
import reikai.data.chapter.ChapterNumberOverrideRepositoryImpl
import reikai.data.chapter.DownloadReleases
import reikai.data.chapter.FileBinding
import reikai.data.chapter.ReleaseLedger
import reikai.data.chapter.ReleaseRow
import reikai.data.chapter.ReleaseTransfers
import reikai.data.library.UpdateRunLedger
import reikai.data.merge.MergedChapterUnitRepositoryImpl
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelChapterSyncRules
import reikai.data.novel.NovelRepositoryImpl
import reikai.data.novel.syncChaptersWithNovelSource
import reikai.domain.download.ChapterFileGuard
import reikai.domain.download.downloadRelease
import reikai.domain.entry.ChapterDetails
import reikai.domain.entry.putDetails
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaPreferences
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.interactor.FilterNovelChaptersForDownload
import reikai.domain.recovery.FakeRecoveryPurge
import reikai.novel.download.NovelDownloadProvider
import reikai.novel.host.ChapterItem
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.TranslationLinks
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.ShouldUpdateDbChapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.model.ContentAccess
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import java.sql.SQLException
import kotlin.time.Instant

/**
 * What each type's real sync over a real database reports back: whether it found a release, which the
 * next update is counted from, and which chapters it calls new. Both reach the rules through
 * [chapterArrivals] and [foundRelease]; the glue around them (the duplicate setting, and leaving a
 * changed or duplicate arrival out of the new chapters) is written in each sync, so it is pinned here.
 */
class ChapterSyncConformanceTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database
    private val recoverySettings = RecoveryPreferences(EmittingPreferenceStore())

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

        type.sync(database, bare).newUrls shouldBe emptyList()
        type.sync(database, bare, second).newUrls shouldBe listOf(second.url)
        type.isRead(database, first.url) shouldBe true
        type.isRead(database, second.url) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `wording alone at the same link keeps the read mark`(type: Type) = runTest {
        type.seed(driver)
        val _ = type.sync(database, Listed("/a", 5.0, name = "Chapter 5"))
        type.markRead(driver, "/a")

        type.sync(database, Listed("/a", 5.0, name = "Interlude 5")).newUrls shouldBe emptyList()
        type.isRead(database, "/a") shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a stable link accepts guessed positions and changed wording`(type: Type) = runTest {
        type.seed(driver)
        val first = Listed("/a", 1.0, name = "Opening")
        val _ = type.sync(database, first)
        type.markRead(driver, first.url)

        type.sync(database, first.copy(number = 20.0)).newUrls shouldBe emptyList()
        type.sync(database, first, first.copy(number = 2.0)).newUrls shouldBe emptyList()
        type.sync(database, first.copy(name = "Finale", number = 21.0)).newUrls shouldBe emptyList()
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

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an address spelling change commits without announcing a new release`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("https://reader.test:443/a", 5.0)
        val moved = old.copy(url = "https://reader.test/a")
        val stays = Listed("/stays", 6.0)
        val _ = type.sync(database, old, stays)
        type.markRead(driver, old.url)

        val result = h.sync(stays, moved)

        result shouldBe Synced(false, emptyList())
        type.isRead(database, moved.url) shouldBe true
        val row = h.row(moved.url)
        h.order(row.id) shouldBe 1L
        h.progress(row.id, 33)
        val move = h.review.moves().first().single()
        h.review.undo(move)

        val restored = h.row(old.url)
        restored.id shouldBe row.id
        restored.read shouldBe true
        restored.progress shouldBe 33L
        h.ledger.aliases(type.contentType, OWNER) shouldBe mapOf(row.id to setOf(moved.url))
        h.review.moves().first() shouldBe emptyList()

        repeat(2) {
            val _ = h.sync(stays, moved)
            val saved = h.row(old.url)
            saved.id shouldBe row.id
            (saved.since != null) shouldBe true
            saved.confirmed shouldBe null
            saved.progress shouldBe 33L
            saved.read shouldBe true
            type.isRead(database, moved.url) shouldBe false
            h.review.moves().first() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a new release stays unread despite another read copy while the missing one is retained`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/removed", 5.0)
        val copy = old.copy(url = "/still-listed")
        val arriving = old.copy(url = "/new")
        val _ = type.sync(database, old, copy)
        type.markRead(driver, copy.url)

        val result = h.sync(copy, arriving)

        result.newUrls shouldBe emptyList()
        h.row(arriving.url).since shouldBe null
        type.isRead(database, copy.url) shouldBe true
        type.isRead(database, arriving.url) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a reused address keeps progress until separation without blocking another release`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/reused", 5.0)
        val changed = Listed(old.url, 7.0)
        val other = Listed("/other", 6.0)
        val _ = type.sync(database, old)
        type.markRead(driver, old.url)

        val result = h.sync(changed, other)

        result.newUrls shouldBe listOf(other.url)
        type.isRead(database, other.url) shouldBe false
        h.row(old.url).read shouldBe true
        val change = h.review.moves().first().single()
        change.previousName shouldBe old.name
        h.review.decide(change, separate = true)
        val prior = h.rows().single { it.url == old.url && it.since != null }
        val active = h.rows().single { it.url == old.url && it.since == null }
        active.read shouldBe false
        active.name shouldBe changed.name
        prior.read shouldBe true
        prior.name shouldBe old.name
        (prior.since != null) shouldBe true
        prior.confirmed shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `separating a second part at the same address leaves the bookmark and download on the first`(
        type: Type,
    ) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = Listed("/same", 5.0, name = "Chapter 5 (1)")
        val _ = type.sync(database, first)
        val bookmark = when (type) {
            Type.MANGA -> "UPDATE chapter SET user_bookmark = 1"
            Type.NOVEL -> "UPDATE novel_chapters SET bookmark = 1"
        }
        driver.execute(null, bookmark, 0).await() shouldBe 1L
        val previous = h.row(first.url)
        previous.pending shouldBe 0L
        h.copies[previous.id] = VerifiedDownload("storage", "source/title/copy", "proof")

        h.sync(first.copy(name = "Chapter 5 (2)")).newUrls shouldBe emptyList()
        val correction = h.review.moves().first().single()
        correction.previousName shouldBe first.name
        h.review.decide(correction, separate = true)

        val retained = h.rows().single { it.since != null }
        val active = h.rows().single { it.since == null }
        active.bookmark shouldBe false
        active.read shouldBe false
        retained.id shouldBe previous.id
        retained.name shouldBe first.name
        retained.bookmark shouldBe true
        h.inspect(retained).downloaded shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an interrupted arrival rolls back retention in the enclosing transaction`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/removed", 5.0)
        val _ = type.sync(database, old)
        type.markRead(driver, old.url)
        val table = if (type == Type.MANGA) "chapter" else "novel_chapters"
        driver.execute(
            null,
            "CREATE TEMP TRIGGER interrupt_refresh BEFORE INSERT ON $table " +
                "BEGIN SELECT RAISE(ABORT, 'interrupt'); END",
            0,
        ).await()

        shouldThrow<SQLException> { h.sync(Listed("/new", 6.0)) }

        type.isRead(database, old.url) shouldBe true
        h.row(old.url).recovery shouldBe null
        h.ledger.retained(type.contentType, OWNER) shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a confirmed return preserves the original row and undo returns it to recovery`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/gone", 1.0)
        val stays = Listed("/stays", 2.0)
        val _ = type.sync(database, stays, old)
        type.markRead(driver, old.url)
        val previous = h.row(old.url)

        val _ = h.sync(stays)
        val retained = h.row(old.url)
        retained.id shouldBe previous.id
        retained.confirmed shouldBe checkNotNull(retained.since)
        h.sync(old, stays) shouldBe Synced(false, emptyList())

        val active = h.row(old.url)
        active.id shouldBe previous.id
        h.order(active.id) shouldBe 0L
        active.read shouldBe true
        active.since shouldBe null
        active.confirmed shouldBe null
        h.progress(active.id, 12)
        h.review.undo(h.review.moves().first().single())
        val recovered = h.row(old.url)
        recovered.confirmed shouldBe null
        recovered.since shouldBe retained.since
        recovered.progress shouldBe 12L

        repeat(2) {
            h.sync(old, stays) shouldBe Synced(false, emptyList())
            h.rows().single { it.id == recovered.id } shouldBe recovered
            h.rows().single { it.since == null && it.url == old.url }.read shouldBe false
            h.review.moves().first() shouldBe emptyList()
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `manual link displaces the unread target and undo keeps later progress on the original`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/gone", 1.0, name = "Opening")
        val next = Listed("/fresh", 1.0, name = "Arrival")
        val _ = type.sync(database, old)
        type.markRead(driver, old.url)
        val _ = h.sync(next)
        val item = h.inspect(h.row(old.url))
        val candidate = item.candidates.single()
        candidate.url shouldBe next.url
        candidate.read shouldBe false

        h.review.link(item, candidate)
        val active = h.rows().single { it.since == null }
        active.id shouldBe item.row.id
        active.url shouldBe next.url
        active.read shouldBe true
        h.progress(active.id, 27)
        h.sync(next) shouldBe Synced(false, emptyList())
        val live = h.rows().single { it.since == null }
        live.id shouldBe active.id
        live.url shouldBe next.url
        live.read shouldBe true
        live.progress shouldBe 27L
        h.checkDownload(live, candidate)
        h.review.undo(h.review.moves().first().single())

        val restored = h.row(old.url)
        restored.id shouldBe item.row.id
        restored.since shouldBe item.row.since
        restored.progress shouldBe 27L
        restored.read shouldBe true
        val target = h.row(next.url)
        target.id shouldBe candidate.id
        target.since shouldBe null
        target.read shouldBe false
        target.progress shouldBe 0L
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `manual link takes the target order and survives repeated disappearances and returns`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/gone", 1.0, name = "Opening")
        val next = old.copy(url = "/fresh", name = "Arrival")
        val stays = Listed("/stays", 2.0)
        val _ = type.sync(database, old)
        type.markRead(driver, old.url)
        val _ = h.sync(stays, next)
        val item = h.inspect(h.row(old.url))
        val target = item.candidates.single()
        h.order(target.id) shouldBe 1L

        h.review.link(item, target)
        h.order(item.row.id) shouldBe 1L
        h.progress(item.row.id, 31)
        repeat(2) {
            h.sync(stays) shouldBe Synced(false, emptyList())
            val gone = h.rows().single { it.id == item.row.id }
            gone.confirmed shouldBe checkNotNull(gone.since)
            h.sync(stays, next) shouldBe Synced(false, emptyList())
            h.sync(stays, next) shouldBe Synced(false, emptyList())

            val rows = h.rows().filter { it.url == next.url }
            rows.size shouldBe 2
            val live = rows.single { it.since == null }
            live.id shouldBe item.row.id
            live.read shouldBe true
            live.progress shouldBe 31L
            val shadow = rows.single { it.since != null }
            shadow.id shouldBe target.id
            shadow.read shouldBe false
            shadow.confirmed shouldBe null
        }
        h.review.undo(h.review.moves().first().single())
        val undone = h.rows().single { it.id == item.row.id }
        (undone.since != null) shouldBe true
        undone.confirmed shouldBe null
        undone.progress shouldBe 31L
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `bulk review still restores two returns at their original addresses`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type, bulk = true)
        val first = Listed("/one", 1.0)
        val second = Listed("/two", 2.0)
        val stays = Listed("/stays", 3.0)
        val _ = type.sync(database, stays, first, second)
        type.markRead(driver, second.url)
        val previous = h.rows().associate { it.url to it.id }

        val _ = h.sync(stays)
        h.rows().count { it.confirmed != null } shouldBe 2
        repeat(2) {
            h.sync(stays, first, second) shouldBe Synced(false, emptyList())
            h.rows().associate { it.url to it.id } shouldBe previous
            h.ledger.retained(type.contentType, OWNER) shouldBe false
            type.isRead(database, first.url) shouldBe false
            type.isRead(database, second.url) shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `unchanged listings do not open the recovery service to check the queue`(type: Type) = runTest {
        type.seed(driver)
        val chapter = Listed("/one", 1.0, scanlator = "A")
        val _ = type.sync(database, chapter)

        val result = type.sync(database, chapter, recovery = { error("Unchanged listing") })

        result shouldBe Synced(false, emptyList())
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `refresh defers renames and credit changes until a queued file move can finish`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/old", 1.0, scanlator = "A")
        val current = old.copy(url = "/live")
        val other = Listed("/two", 2.0)
        val _ = type.sync(database, old)
        h.queue(h.row(old.url), current.url)
        val pending = h.row(current.url)
        pending.pending shouldBe 1L
        val renamed = current.copy(name = "Chapter 1.0 Sunrise")

        h.sync(renamed, other) shouldBe Synced(true, listOf(other.url))
        h.row(current.url) shouldBe pending
        val _ = h.sync(current.copy(scanlator = "B"), other)
        h.row(current.url) shouldBe pending
        val _ = h.sync(Listed(current.url, 7.0, scanlator = "A"), other)
        h.row(current.url) shouldBe pending

        h.review.retry(h.review.moves().first().single())
        h.row(current.url).pending shouldBe 0L
        val _ = h.sync(renamed.copy(scanlator = "B"), other)
        val updated = h.row(current.url)
        updated.id shouldBe pending.id
        updated.name shouldBe renamed.name
        updated.groups shouldBe listOf("B")
        updated.since shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `manual links suggest exact names first but allow another translator with progress`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/gone", 1.0, scanlator = "A", name = "Vol. 1 Ch. 1")
        val _ = type.sync(database, old)
        val exact = old.copy(url = "/exact")
        val _ = h.sync(
            old.copy(url = "/volume", name = "Vol. 2 Ch. 1"),
            old.copy(url = "/revised", name = "Vol. 1 Ch. 1 revised"),
            old.copy(url = "/group", scanlator = "B"),
            exact,
            exact.copy(url = "/also-exact"),
        )

        val item = h.inspect(h.row(old.url))
        item.candidates.map { it.url }.toSet() shouldBe setOf(exact.url, "/also-exact", "/group")
        item.others.map { it.url }.toSet() shouldBe setOf("/revised", "/volume")
        h.progress(h.row("/group").id, 47)
        val fresh = h.inspect(h.row(old.url))
        h.review.link(fresh, h.row("/group"))
        h.rows().single { it.since == null && it.url == "/group" }.progress shouldBe 47L
        h.review.undo(h.review.moves().first().single())
        h.row("/group").progress shouldBe 47L
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `stale previews and failed snapshot purge cannot delete or relink a changed row`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val _ = type.sync(database, Listed("/gone", 1.0, name = "Opening"))
        val _ = h.sync(Listed("/fresh", 1.0, name = "Arrival"))
        val item = h.inspect(h.row("/gone"))
        item.deletable shouldBe true
        h.purge.blocked = true
        shouldThrow<IllegalStateException> { h.review.remove(item, files = false) }
        h.purge.blocked = false
        h.progress(item.row.id, 7)
        shouldThrow<IllegalStateException> { h.review.remove(item, files = false) }
        shouldThrow<IllegalStateException> { h.review.link(item, item.candidates.single()) }

        h.row("/gone").progress shouldBe 7L
        h.row("/fresh").read shouldBe false
        h.review.moves().first() shouldBe emptyList()
    }

    // A change that skipped them would leave the storage folder's lists saying what was so before
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `every change made by hand and every cleanup settles whose translations are whose`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val _ = type.sync(database, Listed("/gone", 1.0, name = "Opening"), Listed("/old", 9.0, name = "Closing"))
        val _ = h.sync(Listed("/fresh", 1.0, name = "Arrival"))
        suspend fun settles(change: suspend () -> Unit) {
            val before = h.settled.size
            change()
            h.settled.drop(before) shouldBe listOf(h.rows())
        }

        settles {
            val item = h.inspect(h.row("/gone"))
            h.review.link(item, item.candidates.single { it.url == "/fresh" })
        }
        settles { h.review.undo(h.review.moves().first().single()) }
        settles { h.review.remove(h.inspect(h.row("/gone")), files = false) }
        h.ledger.atomic {
            val _ = driver.execute(
                null,
                "UPDATE ${if (type == Type.MANGA) "chapter" else "novel_chapters"} SET unavailable_at = NULL",
                0,
            ).await()
            val _ = h.ledger.retain(type.contentType, h.row("/old"), 1, confirm = true)
        }
        settles { h.review.maintain() }
        h.rows().map { it.url } shouldBe listOf("/fresh")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `cleanup expires only inactive confirmed chapters with no owned file`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val _ = type.sync(
            database,
            Listed("/expired", 1.0),
            Listed("/progress", 2.0),
            Listed("/downloaded", 3.0),
            Listed("/unconfirmed", 4.0),
            Listed("/recent", 5.0),
        )
        val progress = h.row("/progress")
        h.progress(progress.id, 5)
        val downloaded = h.row("/downloaded")
        val file = VerifiedDownload("storage", "source/title/chapter", "proof")
        h.copies[downloaded.id] = file
        h.ledger.atomic {
            for (row in h.rows()) {
                val at = if (row.url == "/recent") System.currentTimeMillis() else 1L
                val id = h.ledger.retain(type.contentType, row, at, confirm = row.url != "/unconfirmed")
                if (row.id == downloaded.id) h.transfers.protect(id, file.root, file.path, file.proof)
            }
        }

        h.review.maintain()

        h.rows().map { it.url }.toSet() shouldBe setOf("/progress", "/downloaded", "/unconfirmed", "/recent")
        val item = h.inspect(h.row("/downloaded"))
        item.downloaded shouldBe true
        shouldThrow<IllegalStateException> { h.review.remove(item, files = false) }
        h.transfers.claims(checkNotNull(item.row.recovery)).single().proof shouldBe file.proof
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a legacy copy mark survives address reuse and returns only on the original release`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/a", 1.0, name = "Vol. 1 Ch. 1")
        val other = Listed("/other", 3.0)
        val _ = type.sync(database, old, other)
        val _ = when (type) {
            Type.MANGA -> database.chapter_copy_markQueries.upsertManga(OWNER, old.url, null)
            Type.NOVEL -> database.chapter_copy_markQueries.upsertNovel(OWNER, old.url, -1L)
        }
        val initial = h.row(old.url)
        val _ = h.sync(old.copy(name = "Vol. 2 Ch. 1"), other)
        h.review.decide(h.review.moves().first().single(), separate = true)
        h.rows().single { it.url == old.url && it.since == null }.marked shouldBe null
        val _ = h.sync(other)
        val _ = RecoveryHarness(type).sync(old, other)
        val returned = h.rows().single { it.url == old.url && it.since == null }
        returned.id shouldBe initial.id
        returned.marked shouldBe old.url
        returned.group shouldBe initial.group
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a second refresh cannot silently apply a bulk change awaiting review`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type, bulk = true)
        val old = Listed("https://reader.test:443/a", 1.0)
        val other = Listed("https://reader.test:443/b", 2.0)
        val _ = type.sync(database, old, other)
        type.markRead(driver, old.url)
        val first = old.copy(url = "https://reader.test/a")
        val second = other.copy(url = "https://reader.test/b")

        val _ = h.sync(first, second)
        val saved = h.row(old.url)
        (saved.since != null) shouldBe true
        saved.confirmed shouldBe null
        saved.read shouldBe true
        h.row(first.url).read shouldBe false
        h.inspect(saved).candidates.any { it.url == first.url } shouldBe true
        val _ = h.sync(first, second, Listed("/next", 3.0))

        h.row(old.url) shouldBe saved
        h.row(first.url).read shouldBe false
        h.review.moves().first() shouldBe emptyList()
        val resumed = RecoveryHarness(type)
        val _ = resumed.sync(Listed("/next", 3.0), first, second)
        val active = resumed.rows().single { it.since == null && it.url == first.url }
        active.id shouldBe saved.id
        active.read shouldBe true
        resumed.order(active.id) shouldBe 1L
        resumed.review.moves().first().size shouldBe 2
        resumed.review.undo(resumed.review.moves().first().single { it.id == saved.id })
        val _ = RecoveryHarness(type).sync(first, second, Listed("/next", 3.0))
        resumed.rows().single { it.since == null && it.url == first.url }.read shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a held link with a file collision cannot block a new chapter`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type, bulk = true)
        val old = (1..2).map { Listed("https://reader.test:443/$it", it.toDouble()) }
        val moved = old.map { it.copy(url = it.url.replace(":443", "")) }
        val _ = h.sync(*old.toTypedArray())
        type.markRead(driver, old.first().url)
        val _ = h.sync(*moved.toTypedArray())
        val resumed = RecoveryHarness(type)
        resumed.collision = true
        val next = Listed("/next", 3.0)
        resumed.sync(next, *moved.toTypedArray()).newUrls shouldBe listOf(next.url)
        resumed.rows().single { it.since == null && it.url == moved.first().url }.read shouldBe false
        resumed.review.moves().first() shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a stand-in the reader corrected, marked or split waits for review while the others reconnect`(
        type: Type,
    ) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type, bulk = true)
        val old = (1..4).map { Listed("https://reader.test:443/$it", it.toDouble()) }
        val moved = old.map { it.copy(url = it.url.replace(":443", "")) }
        val _ = h.sync(*old.toTypedArray())
        type.markRead(driver, old.first().url)
        val _ = h.sync(*moved.toTypedArray())
        ChapterNumberOverrideRepositoryImpl(database).set(type.contentType, OWNER, moved[1].url, 9.0)
        val _ = when (type) {
            Type.MANGA -> database.chapter_copy_markQueries.upsertManga(OWNER, moved[2].url, null)
            Type.NOVEL -> database.chapter_copy_markQueries.upsertNovel(OWNER, moved[2].url, null)
        }
        val marks = ChapterCopyMarkRepositoryImpl(database, backgroundScope)
        val part = h.row(moved[3].url)
        val edit = checkNotNull(marks.coverage(type.contentType, OWNER, part.id, part.url))
        val _ = marks.setCoverage(edit, ChapterCoverage(4, 4, 1, 2))
        val resumed = RecoveryHarness(type)
        val _ = resumed.sync(*moved.toTypedArray())
        resumed.rows().single { it.since == null && it.url == moved.first().url }.read shouldBe true
        resumed.row(moved[1].url).correction shouldBe 9.0
        resumed.row(moved[2].url).marked shouldBe moved[2].url
        resumed.row(moved[3].url).id shouldBe part.id
        resumed.review.moves().first().size shouldBe 1
    }

    /** The link would read it again, and a hand mark wins. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a stand-in the reader marked unread waits for review`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/old", 5.0, name = "Chapter 5")
        val next = old.copy(url = "/new")
        val _ = h.sync(old)
        type.markRead(driver, old.url)
        h.storageAvailable = false
        val _ = h.sync(next)
        h.storageAvailable = true
        val id = listOf(h.row(next.url).id)
        when (type) {
            Type.MANGA -> ChapterRepositoryImpl(database).let { repo ->
                repo.updateAll(id.map { ChapterUpdate(it) { read = true } })
                repo.updateAll(id.map { ChapterUpdate(it) { read = false } })
            }
            Type.NOVEL -> NovelChapterRepositoryImpl(database).let { repo ->
                val _ = repo.setReadBulk(id, true)
                val _ = repo.setReadBulk(id, false)
            }
        }

        val _ = h.sync(next)

        h.row(next.url).read shouldBe false
        h.row(old.url).read shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `temporary storage failure keeps the old copy until it can be verified`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/gone", 1.0)
        val stays = Listed("/stays", 2.0)
        val _ = type.sync(database, old, stays)
        val row = h.row(old.url)
        h.storageAvailable = false
        val _ = h.sync(stays)
        h.row(old.url).since shouldBe null

        h.storageAvailable = true
        h.copies[row.id] = VerifiedDownload("storage", "source/title/copy", "proof")
        val _ = h.sync(stays)
        h.inspect(h.row(old.url)).downloaded shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a read chapter needs explicit removal and never expires`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/gone", 1.0)
        val stays = Listed("/stays", 2.0)
        val _ = type.sync(database, old, stays)
        type.markRead(driver, old.url)
        val _ = h.sync(stays)
        val preview = h.inspect(h.row(old.url))
        preview.protected shouldBe true
        preview.deletable shouldBe true
        h.review.remove(preview, files = false)
        h.rows().map { it.url } shouldBe listOf(stays.url)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `inserting a prologue shifts list numbers without replacing the reading`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = Listed("/a", 1.0, name = "Opening")
        val second = Listed("/b", 2.0, name = "Arrival")
        val _ = type.sync(database, second, first)
        type.markRead(driver, first.url)
        val saved = h.row(first.url)
        val _ = h.sync(second.copy(number = 3.0), first.copy(number = 2.0), Listed("/p", 1.0, name = "Prologue"))
        val active = h.rows().filter { it.since == null }
        active.size shouldBe 3
        active.single { it.id == saved.id }.read shouldBe true
        h.row("/p").read shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a subtitle containing special keeps its active release`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/a", 100.0, name = "Chapter 100")
        val _ = type.sync(database, old)
        type.markRead(driver, old.url)
        val _ = h.sync(old.copy(name = "Chapter 100: Special Training"))
        h.row(old.url).since shouldBe null
        h.row(old.url).read shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a complete path rewrite preserves the original row and an undo survives the next listing`(
        type: Type,
    ) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/old/ch5", 5.0, "A", "Vol 1 Chapter 5: Return")
        val next = old.copy(url = "/read/chapter-five")
        val _ = type.sync(database, old)
        type.markRead(driver, old.url)
        val saved = h.row(old.url)
        h.sync(next) shouldBe Synced(false, emptyList())
        h.row(next.url).id shouldBe saved.id
        h.row(next.url).read shouldBe true
        h.review.undo(h.review.moves().first().single())
        val _ = h.sync(next)
        h.row(old.url).read shouldBe true
        h.review.moves().first() shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a part in a worded subtitle does not block a new link`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/old", 45.0, "A", "Chapter 45: The Fight, Part 2")
        val next = old.copy(url = "/new", name = "Chapter 45")
        val _ = h.sync(old)
        type.markRead(driver, old.url)
        val id = h.row(old.url).id
        val _ = h.sync(next)
        h.row(next.url).id shouldBe id
        h.row(next.url).read shouldBe true
        val _ = h.sync(old)
        h.row(old.url).id shouldBe id
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a standalone part or conflicting subtitle still identifies a different upload`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val previous = listOf(
            Listed("/1", 1.0, "A", "Chapter 1 (2)"),
            Listed("/2", 2.0, "A", "Chapter 2 Part 2"),
            Listed("/3", 3.0, "A", "Chapter 3: The Fight, Part 2"),
        )
        val _ = h.sync(*previous.toTypedArray())
        previous.forEach { type.markRead(driver, it.url) }
        val _ = h.sync(
            Listed("/new/1", 1.0, "A", "Chapter 1"),
            Listed("/new/2", 2.0, "A", "Chapter 2"),
            Listed("/new/3", 3.0, "A", "Chapter 3: The Fight, Part 3"),
        )
        h.rows().filter { it.since == null && it.read } shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a returning link survives an intermediate subtitle change`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/a", 5.0, "A", "Chapter 5")
        val next = old.copy(url = "/b")
        val _ = h.sync(old)
        type.markRead(driver, old.url)
        val id = h.row(old.url).id
        val _ = h.sync(next)
        val _ = h.sync(next.copy(name = "Chapter 5: Dawn"))
        val _ = RecoveryHarness(type).sync(old)
        h.row(old.url).id shouldBe id
        h.row(old.url).read shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a longer address cycle can return once but undo refuses the same return`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/a", 5.0, "A", "Chapter 5")
        val _ = h.sync(old)
        type.markRead(driver, old.url)
        val id = h.row(old.url).id
        h.progress(id, 27)
        for (url in listOf("/b", "/c", "/a")) {
            val _ = RecoveryHarness(type).sync(old.copy(url = url))
            h.row(url).id shouldBe id
            h.row(url).progress shouldBe 27L
        }
        h.review.undo(h.review.moves().first().maxBy { it.sequence })
        val _ = RecoveryHarness(type).sync(old)
        h.rows().single { it.since == null }.read shouldBe false
        h.rows().single { it.id == id }.progress shouldBe 27L
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a hidden chapter keeps its dated hide and progress through a move and undo`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/a", 5.0, "A", "Chapter 5")
        val next = old.copy(url = "/b")
        val _ = h.sync(old)
        type.markRead(driver, old.url)
        val id = h.row(old.url).id
        h.progress(id, 27)
        val key = "${type.source}|/a"
        val target = "${type.source}|/b"
        val marks = setOf(key, "at:17|$key", "other|/a")
        h.hidden.set(marks)
        val _ = h.sync(next)
        h.row(next.url).id shouldBe id
        h.row(next.url).read shouldBe true
        h.row(next.url).progress shouldBe 27L
        h.hidden.get() shouldBe setOf(target, "at:17|$target", "other|/a")
        h.review.undo(h.review.moves().first().single())
        h.row(old.url).id shouldBe id
        h.hidden.get() shouldBe marks
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a skipped link heals after storage and the download become available`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/old", 5.0, "A", "Chapter 5")
        val next = old.copy(url = "/new")
        val _ = h.sync(old)
        type.markRead(driver, old.url)
        val id = h.row(old.url).id
        h.progress(id, 27)
        h.storageAvailable = false
        val _ = h.sync(next)
        h.row(next.url).read shouldBe false
        h.storageAvailable = true
        h.busy = true
        val _ = h.sync(next)
        h.row(next.url).read shouldBe false
        val _ = RecoveryHarness(type).sync(next)
        val live = h.rows().single { it.since == null }
        live.id shouldBe id
        live.progress shouldBe 27L
        live.read shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `undo still blocks an equivalent spelling on the next refresh`(type: Type) = runTest {
        type.seed(driver)
        val title = when (type) {
            Type.MANGA -> "manga SET remote_url"
            Type.NOVEL -> "novels SET url"
        }
        driver.execute(null, "UPDATE $title = 'https://reader.test/book'", 0).await()
        val h = RecoveryHarness(type)
        val relative = Listed("/ch/5", 5.0)
        val absolute = relative.copy(url = "https://reader.test/ch/5")
        val _ = h.sync(relative)
        type.markRead(driver, relative.url)
        val _ = h.sync(absolute)
        h.review.undo(h.review.moves().first().single())
        val _ = h.sync(absolute)
        h.row(relative.url).read shouldBe true
        h.rows().none { it.url == absolute.url && it.read } shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a hidden chapter can be reviewed when several links change`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type, bulk = true)
        val old = Listed("/a", 1.0, "A", "Chapter 1")
        val other = Listed("/b", 2.0, "A", "Chapter 2")
        val _ = h.sync(old, other)
        type.markRead(driver, old.url)
        val key = "${type.source}|/a"
        h.hidden.set(setOf(key, "at:17|$key"))
        val _ = h.sync(old.copy(url = "/x"), other.copy(url = "/y"))
        val item = h.inspect(h.row(old.url))
        h.review.link(item, item.candidates.single())
        h.rows().single { it.url == "/x" && it.since == null }.read shouldBe true
        val moved = "${type.source}|/x"
        h.hidden.get() shouldBe setOf(moved, "at:17|$moved")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a hidden original can wait for a busy download without losing its hide`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/old", 5.0, "A", "Chapter 5")
        val next = old.copy(url = "/new")
        val _ = h.sync(old)
        type.markRead(driver, old.url)
        val key = "${type.source}|/old"
        h.hidden.set(setOf(key, "at:17|$key"))
        h.busy = true
        val _ = h.sync(next)
        h.row(next.url).read shouldBe false
        h.busy = false
        val _ = h.sync(next)
        h.rows().single { it.since == null }.read shouldBe true
        val moved = "${type.source}|/new"
        h.hidden.get() shouldBe setOf(moved, "at:17|$moved")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a source can reverse its own rewrite but an undo needs confirmation`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/old/ch5", 5.0, "A", "Vol 1 Chapter 5: Return")
        val next = old.copy(url = "/new/ch5")
        val _ = h.sync(old)
        type.markRead(driver, old.url)
        val saved = h.row(old.url)
        val _ = h.sync(next)
        val _ = h.sync(old)
        h.rows().single { it.since == null }.id shouldBe saved.id
        h.row(old.url).read shouldBe true
        h.review.undo(h.review.moves().first().maxBy { it.sequence })
        val _ = h.sync(old)
        val offered = h.rows().single { it.since == null }
        offered.url shouldBe old.url
        offered.read shouldBe false
        val kept = h.inspect(h.rows().single { it.id == saved.id })
        kept.candidates.single().id shouldBe offered.id
        h.review.link(kept, offered)
        h.rows().single { it.since == null }.read shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unconfirmed old row can be restored explicitly without authorizing automatic returns`(
        type: Type,
    ) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = Listed("/lost", 5.0)
        val _ = h.sync(first)
        type.markRead(driver, first.url)
        val prior = h.row(first.url)
        h.ledger.atomic { h.ledger.retain(type.contentType, prior, 1234L, confirm = false) }
        val saved = h.row(first.url)
        val item = h.inspect(saved)
        h.review.link(item, saved)
        val live = h.row(first.url)
        live.since shouldBe null
        live.read shouldBe true
        live.id shouldBe prior.id
        h.review.undo(h.review.moves().first().single())
        val _ = h.sync(first)
        h.rows().single { it.id == saved.id }.since shouldBe saved.since
        h.rows().single { it.id == saved.id }.read shouldBe true
        h.rows().single { it.since == null }.read shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a different volume at a confirmed missing address is visible without progress`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/a", 1.0, "Team", "Vol. 1 Ch. 1")
        val other = Listed("/other", 3.0)
        val next = old.copy(name = "Vol. 2 Ch. 1")
        val _ = h.sync(old, other)
        type.markRead(driver, old.url)
        val saved = h.row(old.url)
        val _ = h.sync(other)
        val _ = RecoveryHarness(type).sync(next, other)
        val rows = h.rows().filter { it.url == old.url }
        rows.single { it.since == null }.read shouldBe false
        rows.single { it.since != null }.id shouldBe saved.id
        rows.single { it.since != null }.read shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `another volume can use a former address alongside its current owner`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/a", 1.0, "Team", "Vol. 1 Ch. 1")
        val current = old.copy(url = "/b")
        val next = old.copy(name = "Vol. 2 Ch. 1")
        val _ = h.sync(old)
        type.markRead(driver, old.url)
        val saved = h.row(old.url)
        val _ = h.sync(current)
        h.row(current.url).id shouldBe saved.id
        repeat(2) {
            val _ = RecoveryHarness(type).sync(current, next)
            h.rows().count { it.since == null } shouldBe 2
            h.row(current.url).id shouldBe saved.id
            h.row(current.url).read shouldBe true
            h.row(next.url).read shouldBe false
        }
        val second = h.row(next.url)
        type.markRead(driver, next.url)
        val _ = h.sync(current)
        val _ = RecoveryHarness(type).sync(current, next)
        h.rows().count { it.since == null } shouldBe 2
        h.row(next.url).id shouldBe second.id
        h.row(next.url).read shouldBe true
        h.row(current.url).id shouldBe saved.id
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a verified former link can return after a confirmed gap`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/a", 1.0, "Team", "Vol. 1 Ch. 1")
        val other = Listed("/other", 3.0)
        val _ = h.sync(old, other)
        type.markRead(driver, old.url)
        val id = h.row(old.url).id
        val _ = h.sync(old.copy(url = "/b"), other)
        val _ = h.sync(other)
        val _ = RecoveryHarness(type).sync(old, other)
        val returned = h.rows().single { it.url == old.url && it.since == null }
        returned.id shouldBe id
        returned.read shouldBe true
    }

    /** The refresh that lists it again compares the names itself, and only the chapter's own past is asked here. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a former link still takes back a chapter retitled since it moved`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/a", 1.0, "Team", "Chapter 1: Dawn")
        val other = Listed("/other", 3.0)
        val _ = h.sync(old, other)
        type.markRead(driver, old.url)
        val id = h.row(old.url).id
        val moved = old.copy(url = "/b")
        val _ = h.sync(moved, other)
        val retitled = moved.copy(name = "Chapter 1: Dawn (fixed)")
        val _ = h.sync(retitled, other)
        val _ = h.sync(other)
        val _ = RecoveryHarness(type).sync(retitled.copy(url = old.url), other)
        val returned = h.rows().single { it.url == old.url && it.since == null }
        returned.id shouldBe id
        returned.read shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a later volume returns after a gap while the earlier volume remains unavailable`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/a", 1.0, name = "Vol. 1 Ch. 1")
        val next = old.copy(name = "Vol. 2 Ch. 1")
        val other = Listed("/other", 3.0)
        val _ = h.sync(old, other)
        type.markRead(driver, old.url)
        val _ = h.sync(next, other)
        h.review.decide(h.review.moves().first().single(), separate = true)
        val id = h.rows().single { it.url == next.url && it.since == null }.id
        val _ = h.sync(other)
        val _ = RecoveryHarness(type).sync(next, other)
        val returned = h.rows().single { it.url == next.url && it.since == null }
        returned.id shouldBe id
        returned.read shouldBe false
        h.rows().single { it.since != null }.read shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a dispute can reverse even when the contested address temporarily disappeared`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/a", 1.0, name = "Vol. 1 Ch. 1")
        val other = Listed("/other", 3.0)
        val _ = h.sync(old, other)
        type.markRead(driver, old.url)
        val saved = h.row(old.url)
        val _ = h.sync(old.copy(name = "Vol. 2 Ch. 1"), other)
        h.review.decide(h.review.moves().first().single(), separate = true)
        val _ = h.sync(other)
        val _ = RecoveryHarness(type).sync(old, other)
        val active = h.rows().single { it.url == old.url && it.since == null }
        active.id shouldBe saved.id
        active.read shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a disputed release can return after the listing reverts`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/a", 1.0, name = "Vol. 1 Ch. 1")
        val _ = type.sync(database, old)
        type.markRead(driver, old.url)
        val id = h.row(old.url).id
        val _ = h.sync(old.copy(name = "Vol. 2 Ch. 1"))
        h.review.decide(h.review.moves().first().single(), separate = true)
        h.rows().single { it.id == id }.read shouldBe true
        val _ = RecoveryHarness(type).sync(old)
        val active = h.rows().single { it.since == null }
        active.id shouldBe id
        active.read shouldBe true
        h.review.undo(h.review.moves().first().single())
        val _ = h.sync(old)
        val kept = h.rows().single { it.id == id }
        (kept.since != null) shouldBe true
        val explicit = h.inspect(kept)
        val visible = h.rows().single { it.since == null }
        visible.read shouldBe false
        h.review.link(explicit, visible)
        h.rows().single { it.since == null }.id shouldBe id
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `duplicate conflicting labels isolate one address without losing the unrelated update`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = Listed("/same", 1.0, name = "Vol. 1 Ch. 1")
        val _ = h.sync(first, first.copy(name = "Vol. 2 Ch. 1"), Listed("/clear", 2.0))
        h.rows().single { it.url == "/clear" }.since shouldBe null
    }

    /** Taken for one the source dropped, the chapter in doubt would leave the list with its progress. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a stored chapter whose address is listed under two labels stays as it was`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = Listed("/same", 1.0, name = "Vol. 1 Ch. 1")
        val other = Listed("/clear", 2.0)
        val _ = h.sync(first, other)
        type.markRead(driver, first.url)
        val before = h.row(first.url)

        val _ = h.sync(first, first.copy(name = "Vol. 2 Ch. 1"), other)

        h.row(first.url) shouldBe before
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `losing the volume label preserves the evidence and still updates the order`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = Listed("/one", 1.0, name = "Vol. 1 Ch. 1")
        val _ = type.sync(database, first)
        val old = h.row(first.url)
        val _ = h.sync(Listed("/two", 2.0), first.copy(name = "Ch. 1"))
        h.row(first.url).name shouldBe first.name
        h.order(old.id) shouldBe 1L
    }

    /** Read from "Bonus", the source's number would be lost, and clearing the correction would bring that back. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a label that lost its volume leaves the source number a correction replaced`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = Listed("/one", 1.0, name = "Vol. 1 Ch. 1")
        val _ = type.sync(database, first)
        val overrides = ChapterNumberOverrideRepositoryImpl(database)
        overrides.set(type.contentType, OWNER, first.url, 10.0)

        val _ = h.sync(first.copy(name = "Vol. 1", number = -1.0))

        overrides.getByOwner(type.contentType, OWNER).getValue(first.url).sourceNumber shouldBe 1.0
    }

    /** An extension can need the new memo to open the chapter at all. */
    @Test
    fun `a label that lost its volume still takes the new memo`() = runTest {
        Type.MANGA.seed(driver)
        val h = RecoveryHarness(Type.MANGA)
        val first = Listed("/one", 1.0, name = "Vol. 1 Ch. 1")
        val _ = Type.MANGA.sync(database, first)
        val memo = JsonObject(mapOf("id" to JsonPrimitive("new")))

        val _ = h.sync(first.copy(name = "Ch. 1", memo = memo))

        ChapterRepositoryImpl(database).getChapterByMangaId(OWNER).single().memo shouldBe memo
    }

    private suspend fun delivered(type: Type, result: Synced): Pair<Set<String>, Set<String>> {
        val store = EmittingPreferenceStore()
        val marks = InMemoryChapterCopyMarks()
        val at = Instant.fromEpochMilliseconds(1)
        fun <T> record(rows: List<T>, download: List<T>, url: (T) -> String): Pair<Set<String>, Set<String>> {
            val ledger = UpdateRunLedger<Long, T> { _, _ -> }
            ledger.arrived(OWNER, rows, download)
            return ledger.arrivals.flatMap { it.second.map(url) }.toSet() to
                ledger.downloads.flatMap { it.second.map(url) }.toSet()
        }
        return when (type) {
            Type.MANGA -> {
                val chapters = GetChaptersByMangaId(ChapterRepositoryImpl(database))
                val prefs = DownloadPreferences(store)
                prefs.downloadNewChapters.set(true)
                val filter = FilterChaptersForDownload(
                    chapters,
                    prefs,
                    mockk { coEvery { await(any<Long>()) } returns emptyList() },
                    marks,
                )
                val rows = chapters.await(OWNER).filter { it.url in result.newUrls }
                val title = Manga.create().copy(id = OWNER, favoriteAt = at)
                record(rows, filter.await(title, rows)) { it.url }
            }
            Type.NOVEL -> {
                val chapters = NovelChapterRepositoryImpl(database)
                val prefs = NovelPreferences(store)
                prefs.downloadNewChapters().set(true)
                val filter = FilterNovelChaptersForDownload(chapters, prefs, mockk(), marks)
                val rows = chapters.getByNovelId(OWNER).filter { it.url in result.newUrls }
                val title = checkNotNull(NovelRepositoryImpl(database).getById(OWNER)).copy(favoriteAt = at)
                record(rows, filter.await(title, rows)) { it.url }
            }
        }
    }

    enum class ListingChange {
        REPEATED_CAPTION,
        RESTARTED_VOLUMES,
        ODD_VOLUME,
        RENUMBERED,
        SEASON_CHANGE,
        ONE_CAPTION,
        DOUBLE_UPLOAD,
        RENAMED_UPLOADS,
        MIXED_UPLOADS,
        PARTIAL_UPLOADS,
        ARCHIVE_LATEST,
        NAMED_LATEST,
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("listings")
    fun `weekly source changes across a whole list`(type: Type, change: ListingChange) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val copies =
            change in
                setOf(
                    ListingChange.DOUBLE_UPLOAD,
                    ListingChange.RENAMED_UPLOADS,
                    ListingChange.MIXED_UPLOADS,
                    ListingChange.PARTIAL_UPLOADS,
                )
        val latest = change == ListingChange.ARCHIVE_LATEST || change == ListingChange.NAMED_LATEST
        val season = change == ListingChange.SEASON_CHANGE || change == ListingChange.ONE_CAPTION
        val original = (1..12).flatMap { i ->
            val n = if (change == ListingChange.RESTARTED_VOLUMES) (i - 1) % 6 + 1 else i
            val name = when (change) {
                ListingChange.RESTARTED_VOLUMES -> "Vol. ${(i - 1) / 6 + 1} Ch. $n"
                ListingChange.ODD_VOLUME -> "Vol. 1 Ch. $n"
                ListingChange.REPEATED_CAPTION, ListingChange.ONE_CAPTION, ListingChange.RENUMBERED,
                ListingChange.NAMED_LATEST,
                -> "Chapter $n: ${if (i == 1) "Prologue" else "Return $i"}"
                else -> "Chapter $n"
            }
            val path = when {
                latest && i == 12 -> "/latest"
                change == ListingChange.SEASON_CHANGE -> "/season-1/$i"
                else -> "/old/$i"
            }
            if (copies) {
                listOf("a", "b").map {
                    Listed(
                        "$path/$it",
                        n.toDouble(),
                        if (change ==
                            ListingChange.RENAMED_UPLOADS
                        ) {
                            it
                        } else {
                            null
                        },
                        name,
                    )
                }
            } else {
                listOf(Listed(path, n.toDouble(), "Team", name))
            }
        }
        val _ = h.sync(*original.toTypedArray())
        val saved = original.map { row ->
            if (change != ListingChange.MIXED_UPLOADS || row.url.endsWith("/a")) type.markRead(driver, row.url)
            val before = h.row(row.url)
            h.progress(before.id, 37)
            before.id
        }
        val moved = original.mapIndexed { index, row ->
            val i = index + 1
            val next = row.copy(url = "/new/$i")
            when {
                change == ListingChange.PARTIAL_UPLOADS && i > 12 -> row
                latest && i == 12 -> row.copy(number = 13.0, name = "Chapter 13")
                latest -> row
                change == ListingChange.ODD_VOLUME && i == 12 -> next.copy(name = "Vol. 2 Ch. 12")
                change == ListingChange.RENUMBERED && i == 12 -> next.copy(
                    number = 13.0,
                    name = "Chapter 13: Return 12",
                )
                change == ListingChange.SEASON_CHANGE -> next.copy(url = "/season-2/$i")
                change == ListingChange.ONE_CAPTION && i > 1 -> next.copy(name = "Chapter $i: Winter $i")
                change == ListingChange.RENAMED_UPLOADS -> next.copy(scanlator = "New ${row.scanlator}")
                else -> next
            }
        }
        val incoming = when {
            change == ListingChange.PARTIAL_UPLOADS -> moved.take(2) + moved.drop(12)
            latest -> moved.dropLast(1) + original.last().copy(url = "/archive/12") + moved.last()
            change == ListingChange.REPEATED_CAPTION -> moved + Listed("/new/13", 13.0, "Team", "Chapter 13: Prologue")
            else -> moved
        }
        val result = h.sync(*incoming.toTypedArray())
        val rows = h.rows()
        val live = rows.filter { it.since == null }.associateBy { it.url }
        val moves = h.review.moves().first()
        val delivered = delivered(type, result)
        assertSoftly {
            live.keys shouldBe incoming.map { it.url }.toSet()
            when {
                latest -> {
                    val current = live.getValue("/latest")
                    current.id shouldBe saved.last()
                    current.read shouldBe true
                    current.progress shouldBe 37L
                    moves.single().previousName shouldBe original.last().name
                    live.getValue("/archive/12").read shouldBe false
                    live.getValue("/archive/12").progress shouldBe 0L
                    delivered shouldBe (setOf("/archive/12") to setOf("/archive/12"))
                }
                season -> {
                    live.values.count { it.read } shouldBe 0
                    moves.size shouldBe 0
                }
                change == ListingChange.PARTIAL_UPLOADS -> {
                    live.values.count { it.read } shouldBe 14
                    for (url in listOf("/new/1", "/new/2")) {
                        live.getValue(url).read shouldBe true
                        live.getValue(url).progress shouldBe 0L
                    }
                    moves.size shouldBe 0
                    delivered shouldBe (emptySet<String>() to emptySet<String>())
                }
                copies -> {
                    live.values.count { it.read } shouldBe if (change == ListingChange.MIXED_UPLOADS) 0 else moved.size
                    live.values.count { it.progress != 0L } shouldBe 0
                    moves.size shouldBe 0
                    delivered shouldBe (emptySet<String>() to emptySet<String>())
                }
                else -> {
                    val exact = if (change == ListingChange.ODD_VOLUME || change == ListingChange.RENUMBERED) 11 else 12
                    moved.take(exact).map { live.getValue(it.url).id } shouldBe saved.take(exact)
                    moved.take(exact).all {
                        live.getValue(it.url).read && live.getValue(it.url).progress == 37L
                    } shouldBe
                        true
                    moves.map { it.id }.toSet().containsAll(saved.take(exact)) shouldBe true
                    val fresh = if (change == ListingChange.REPEATED_CAPTION) setOf("/new/13") else emptySet()
                    delivered.first.intersect(moved.take(exact).map { it.url }.toSet()) shouldBe emptySet()
                    if (exact == 12) delivered shouldBe (fresh to fresh)
                    if (exact == 11) {
                        // Another chapter now: the old one is set aside with its progress, the new one starts unread.
                        val old = rows.single { it.id == saved.last() }
                        old.url shouldBe "/old/12"
                        (old.since != null) shouldBe true
                        old.read shouldBe true
                        old.progress shouldBe 37L
                        live.getValue("/new/12").read shouldBe false
                        live.getValue("/new/12").progress shouldBe 0L
                        delivered.first shouldBe setOf("/new/12")
                    }
                }
            }
        }
    }

    enum class Change {
        SUBTITLE_PART,
        SUBTITLE_SCORE,
        SUBTITLE_YEARS,
        RETURN_NUMBER,
        EPILOGUE,
        UNCHANGED,
        HOST,
        PATH,
        QUERY_ID,
        FRAGMENT_ID,
        PATH_TO_QUERY,
        API_VERSION,
        SPACE,
        CORRECTED,
        INDEX_SHIFT,
        POSITION_NAMES,
        INDEX_AND_PATH,
        SUBTITLE,
        BONUS_TITLE,
        VOLUME,
        NUMBER,
        PART,
        SEASON_PATH,
        SEASON_OVERLAP,
        WEEKLY_SEASON,
        HALF,
        MAJORITY,
        LANGUAGE,
        DUPLICATE,
        DUPLICATE_NEW,
        VOLUME_PATH,
        ENCODED_SEASON,
        DECIMAL_VOLUME,
        WEEKLY_REUSE,
        LINK_AND_SUBTITLE,
        OBSERVATORY,
        BLANK,
        STAYS_BLANK,
        VOLUME_CORRECTION,
        LATEST,
        REUSED_RUN,
        SEASON_SLUG,
        CREDIT_AND_PATH,
        SUBTITLE_AND_PATH,
        REMOVE_POSITION,
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("changes")
    fun `weekly source changes retain only proven progress`(type: Type, change: Change) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = when (change) {
            Change.RETURN_NUMBER -> "Chapter 5"
            Change.OBSERVATORY -> "3341: Observatory"
            Change.BLANK -> "第一話　勇者召喚に巻き込まれた"
            Change.STAYS_BLANK -> ""
            Change.VOLUME_CORRECTION -> "Vol. 12 Ch. 100"
            Change.LATEST -> "Chapter 45"
            Change.VOLUME -> "Vol.10 Ch.85"
            Change.NUMBER -> "Chapter 11"
            Change.PART -> "Chapter 85: Home"
            Change.SUBTITLE, Change.BONUS_TITLE -> "Chapter 85"
            Change.INDEX_SHIFT, Change.INDEX_AND_PATH -> "Opening"
            else -> "Chapter 1"
        }
        val n = when (change) {
            Change.VOLUME, Change.SUBTITLE, Change.PART, Change.BONUS_TITLE -> 85.0
            Change.RETURN_NUMBER -> 5.0
            Change.OBSERVATORY -> 3341.0
            Change.VOLUME_CORRECTION -> 100.0
            Change.LATEST -> 45.0
            Change.NUMBER -> 11.0
            else -> 1.0
        }
        val watch = if (change == Change.SEASON_OVERLAP || change == Change.REMOVE_POSITION) 4 else 1
        val original = (1..if (change == Change.SEASON_OVERLAP) 20 else 4).map { i ->
            val url = when (change) {
                Change.OBSERVATORY -> "/${3342 - i}/"
                Change.BLANK, Change.STAYS_BLANK -> "/n2710db/$i/"
                Change.VOLUME_CORRECTION ->
                    "/the-simple-life-of-killing-demons/" +
                        "the-simple-life-of-killing-demons-volume-12-chapter-${99 + i}/"
                Change.LATEST -> if (i == 1) "/latest" else "/read/$i"
                Change.SEASON_SLUG -> "/season-2/ch-$i"
                Change.DECIMAL_VOLUME -> "/volume-1.5/ch-$i"
                Change.HOST -> "https://old.test/ch/$i"
                Change.QUERY_ID -> "slug?id=${i + 100}"
                Change.FRAGMENT_ID -> "slug#${i + 100}"
                Change.API_VERSION -> "/api/v1/$i"
                Change.LANGUAGE -> "/ch/$i?lang=en"
                else -> "/read/$i"
            }
            Listed(url, if (i == 1) n else i.toDouble(), "A", if (i == 1) first else "Chapter $i")
        }
        val old = original[watch - 1]
        val prior = if (change == Change.SEASON_OVERLAP) {
            (1..3).map {
                Listed("/next/$it", it.toDouble(), "A", "Chapter $it")
            }
        } else {
            emptyList()
        }
        val _ = h.sync(*(original + prior).toTypedArray())
        type.markRead(driver, old.url)
        val before = h.row(old.url)
        h.progress(before.id, 37)
        val freeLinks = change == Change.HALF || change == Change.LINK_AND_SUBTITLE
        val owners = if (freeLinks) {
            original.mapIndexed { index, chapter ->
                val id = h.row(chapter.url).id
                if (index != 0) h.progress(id, 37 + index)
                id
            }
        } else {
            emptyList()
        }
        val corrections = ChapterNumberOverrideRepositoryImpl(database)
        if (change == Change.CORRECTED) corrections.set(type.contentType, OWNER, old.url, 42.0)
        if (change == Change.RETURN_NUMBER) {
            val _ = h.sync(old.copy(name = "Chapter 4.5", number = 4.5), *original.drop(1).toTypedArray())
        }
        val moved = original.mapIndexed { index, row ->
            val i = index + 1
            when (change) {
                Change.SUBTITLE_PART -> if (i == 1) row.copy(name = "Chapter 1: The War Part 2") else row
                Change.SUBTITLE_SCORE -> if (i == 1) row.copy(name = "Chapter 1: Score 3-5") else row
                Change.SUBTITLE_YEARS -> if (i == 1) row.copy(name = "Chapter 1: Summer 2024-2025") else row
                Change.EPILOGUE -> if (i == 1) row.copy(name = "Epilogue") else row
                Change.RETURN_NUMBER -> row
                Change.OBSERVATORY -> if (i == 1) row.copy(name = "3341: Observatory (2)") else row
                Change.BLANK -> if (i == 1) row.copy(name = "") else row
                Change.STAYS_BLANK -> row
                Change.VOLUME_CORRECTION -> if (i == 1) row.copy(name = "Vol. 13 Ch. 100") else row
                Change.LATEST -> if (i == 1) row.copy(name = "Chapter 46", number = 46.0) else row
                Change.REUSED_RUN -> row.copy(name = "Chapter ${10 + i}", number = 10.0 + i)
                Change.SEASON_SLUG -> row.copy(url = "/${83420 + i}")
                Change.CREDIT_AND_PATH -> row.copy(url = "/next/$i", scanlator = "B")
                Change.SUBTITLE_AND_PATH -> row.copy(
                    url = "/next/$i",
                    name = if (i ==
                        1
                    ) {
                        "Chapter 1: Home"
                    } else {
                        row.name
                    },
                )
                Change.REMOVE_POSITION -> row.copy(name = "Chapter ${i - 1}", number = i - 1.0)
                Change.HOST -> row.copy(url = "https://new.test/read/$i")
                Change.QUERY_ID -> row.copy(url = "slug?id=${i + 200}")
                Change.FRAGMENT_ID -> row.copy(url = "slug#${i + 200}")
                Change.PATH_TO_QUERY -> row.copy(url = "/read?id=$i")
                Change.API_VERSION -> row.copy(url = "/api/v2/$i")
                Change.SPACE -> row.copy(url = "/new path/$i")
                Change.ENCODED_SEASON -> row.copy(url = "/Season%202/ch-$i")
                Change.DECIMAL_VOLUME -> row.copy(url = "/volume-1.6/ch-$i")
                Change.WEEKLY_REUSE -> row.copy(name = "Vol. 2 Chapter $i")
                Change.LINK_AND_SUBTITLE -> row.copy(url = "/next/$i", name = "Chapter $i: Home")
                Change.SEASON_PATH -> row.copy(url = "/season-2/ch-$i")
                Change.VOLUME_PATH -> row.copy(url = "/volume-2/ch-$i")
                Change.DUPLICATE_NEW -> row
                Change.LANGUAGE -> row.copy(url = "/ch/$i?lang=fr")
                Change.INDEX_SHIFT -> row.copy(number = i + 1.0)
                Change.POSITION_NAMES -> row.copy(name = "Chapter ${i + 1}", number = i + 1.0)
                Change.INDEX_AND_PATH -> row.copy(url = "/new/$i", number = i + 1.0)
                Change.SUBTITLE -> if (i == 1) row.copy(name = "Chapter 85: Home") else row
                Change.BONUS_TITLE -> if (i == 1) row.copy(name = "Chapter 85: Bonus Stage") else row
                Change.PART -> if (i == 1) row.copy(name = "Chapter 85 Part 1: Home") else row
                Change.VOLUME -> if (i == 1) row.copy(name = "Vol.11 Ch.85") else row
                Change.NUMBER -> if (i == 1) row.copy(name = "Chapter 10.5", number = 10.5) else row
                Change.UNCHANGED, Change.DUPLICATE -> row
                else -> row.copy(url = "/next/$i")
            }
        }
        val keep = Listed("/still", 99.0, name = "Chapter 99")
        val incoming = when (change) {
            Change.REMOVE_POSITION -> moved.drop(1)
            Change.HALF -> moved.take(2)
            Change.MAJORITY -> moved.take(3)
            Change.SEASON_OVERLAP -> moved.take(6)
            Change.DUPLICATE -> moved + old.copy(number = 51.0)
            Change.DUPLICATE_NEW -> moved + keep + keep.copy(number = 101.0)
            Change.WEEKLY_REUSE, Change.WEEKLY_SEASON -> {
                val _ = h.sync(keep)
                listOf(keep, moved.first())
            }
            Change.INDEX_SHIFT, Change.POSITION_NAMES -> listOf(Listed("/intro", 1.0, "A", "Chapter 1")) + moved
            else -> moved
        }
        val manual = change in setOf(
            Change.SEASON_OVERLAP,
            Change.DECIMAL_VOLUME,
            Change.LANGUAGE,
        )
        val automatic = change in setOf(
            Change.HALF, Change.LINK_AND_SUBTITLE,
            Change.INDEX_AND_PATH, Change.PATH, Change.HOST, Change.QUERY_ID, Change.FRAGMENT_ID,
            Change.PATH_TO_QUERY, Change.API_VERSION,
            Change.SPACE, Change.CORRECTED, Change.MAJORITY, Change.SEASON_SLUG,
            Change.SEASON_PATH, Change.VOLUME_PATH, Change.ENCODED_SEASON,
            Change.CREDIT_AND_PATH, Change.SUBTITLE_AND_PATH,
        )
        val fresh = when (change) {
            Change.SEASON_OVERLAP -> moved.drop(3).take(3)
            Change.WEEKLY_REUSE, Change.WEEKLY_SEASON -> moved.take(1)
            Change.DUPLICATE_NEW -> listOf(keep)
            Change.DECIMAL_VOLUME -> moved
            Change.INDEX_SHIFT, Change.POSITION_NAMES -> incoming.take(1)
            else -> emptyList()
        }.map { it.url }.toSet()
        val next = moved[watch - 1]
        val result = h.sync(*incoming.toTypedArray())
        val (alerts, downloads) = delivered(type, result)
        val live = h.rows().singleOrNull { it.since == null && it.url == next.url }
        val saved = h.rows().single { it.id == before.id }
        val moves = h.review.moves().first()
        val weekly = change == Change.WEEKLY_SEASON || change == Change.WEEKLY_REUSE
        val retained = manual || weekly
        val target = if (manual && saved.since != null) h.inspect(saved) else null
        assertSoftly {
            result.newUrls.toSet() shouldBe fresh
            alerts shouldBe fresh
            downloads shouldBe fresh
            saved.read shouldBe true
            saved.progress shouldBe 37L
            (saved.since != null) shouldBe retained
            live?.read shouldBe !retained
            live?.progress shouldBe if (retained) 0L else 37L
            moves.any { it.id == before.id && it.previousName == null } shouldBe automatic
            if (change == Change.EPILOGUE) live?.name shouldBe next.name
            val corrected = change in setOf(
                Change.PART,
                Change.VOLUME,
                Change.NUMBER,
                Change.VOLUME_CORRECTION,
                Change.LATEST,
                Change.REUSED_RUN,
                Change.POSITION_NAMES,
                Change.REMOVE_POSITION,
            )
            moves.any { it.id == before.id && it.previousName == old.name } shouldBe corrected
            if (manual) target?.candidates?.any { it.id == live?.id } shouldBe true
            if (change == Change.CORRECTED) live?.correction shouldBe 42.0
        }
        if (change == Change.EPILOGUE) {
            val latest = next.copy(name = "Chapter 5", number = 5.0)
            h.sync(latest, *incoming.drop(1).toTypedArray()).newUrls shouldBe emptyList()
            h.row(latest.url).id shouldBe before.id
            h.row(latest.url).read shouldBe true
            h.row(latest.url).progress shouldBe 37L
            h.review.moves().first().single().previousName shouldBe next.name
        }
        if (manual) {
            h.review.link(checkNotNull(target), checkNotNull(live))
            val _ = h.sync(*incoming.toTypedArray())
            h.rows().single { it.url == next.url && it.since == null }.name shouldBe next.name
            h.rows().single { it.id == before.id && it.since == null }.progress shouldBe 37L
        }
        suspend fun checkOtherOwners() {
            val rows = h.rows().associateBy { it.id }
            for (index in 1 until owners.size) {
                val row = rows.getValue(owners[index])
                val targetChapter = incoming.getOrNull(index)
                row.url shouldBe (targetChapter ?: original[index]).url
                row.name shouldBe (targetChapter ?: original[index]).name
                row.progress shouldBe 37L + index
                (row.since != null) shouldBe (targetChapter == null)
            }
        }
        if (freeLinks) {
            moves.map { it.id }.toSet() shouldBe owners.take(incoming.size).toSet()
            saved.url shouldBe next.url
            saved.name shouldBe next.name
            checkOtherOwners()
            if (change == Change.LINK_AND_SUBTITLE) {
                val updated = h.sync(next.copy(name = "${next.name}: Updated"), *incoming.drop(1).toTypedArray())
                delivered(type, updated) shouldBe (emptySet<String>() to emptySet<String>())
            }
        }
        if (manual || automatic) {
            h.review.undo(h.review.moves().first().single { it.id == before.id })
            val returned = h.rows().single { it.id == before.id }
            returned.url shouldBe old.url
            returned.progress shouldBe 37L
            if (manual) h.rows().single { it.id == live?.id }.read shouldBe false
            if (freeLinks) {
                returned.read shouldBe true
                checkOtherOwners()
            }
        }
        if (weekly) {
            for (week in 2..4) {
                val later = h.sync(keep, *moved.take(week).toTypedArray())
                val expected = setOf(moved[week - 1].url)
                delivered(type, later) shouldBe (expected to expected)
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a repeated caption keeps its mark on the latest link with a review`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val other = Listed("/one", 1.0, name = "Chapter 1: Dawn")
        val old = Listed("/latest", 5.0, name = "Chapter 5: Dawn")
        val _ = h.sync(old, other)
        type.markRead(driver, old.url)
        val next = old.copy(name = "Chapter 6: Dawn", number = 6.0)
        h.sync(next, other).newUrls shouldBe emptyList()
        h.row(next.url).read shouldBe true
        h.review.moves().first().single().previousName shouldBe old.name
    }

    @ParameterizedTest(name = "{0} {1} {2} archive={3}")
    @MethodSource("latestLabels")
    fun `the newest link keeps progress while its archive is a separate release`(
        type: Type,
        previous: String,
        next: String,
        archive: Boolean,
    ) = runTest {
        // The default series title "T" would be stripped from "The War" before matching.
        type.seed(driver, title = "Series")
        val h = RecoveryHarness(type)
        val old = Listed("/latest", 5.0, name = previous)
        val _ = h.sync(old)
        type.markRead(driver, old.url)
        val saved = h.row(old.url)
        saved.name shouldBe previous
        h.progress(saved.id, 37)
        val latest = old.copy(number = 6.0, name = next)
        val arriving = if (archive) arrayOf(latest, old.copy(url = "/archive")) else arrayOf(latest)
        val result = h.sync(*arriving)
        val live = h.rows().single { it.since == null && it.url == latest.url }
        val expected = if (archive) setOf("/archive") else emptySet()
        delivered(type, result) shouldBe (expected to expected)
        live.id shouldBe saved.id
        live.read shouldBe true
        live.progress shouldBe 37L
        h.review.moves().first().single().previousName shouldBe old.name
        if (archive) {
            h.row("/archive").read shouldBe false
            h.row("/archive").progress shouldBe 0L
        }
        h.sync(*arriving).newUrls shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a manually corrected latest slot cannot pass its edits to its successor`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = Listed("/latest", 45.0, name = "Chapter 45")
        val _ = h.sync(first)
        type.markRead(driver, first.url)
        val overrides = ChapterNumberOverrideRepositoryImpl(database)
        overrides.set(type.contentType, OWNER, first.url, 100.0)
        val next = first.copy(name = "Chapter 46", number = 46.0)
        val result = h.sync(next)
        result.newUrls shouldBe emptyList()
        h.row(first.url).read shouldBe true
        h.row(first.url).correction shouldBe 100.0
        h.review.decide(h.review.moves().first().single(), separate = true)
        val live = h.rows().single { it.since == null }
        live.read shouldBe false
        live.number shouldBe 46.0
        live.correction shouldBe null
        val prior = h.rows().single { it.since != null }
        prior.read shouldBe true
        prior.number shouldBe 100.0
        prior.savedSourceNumber shouldBe 45.0
        h.sync(next).newUrls shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a source correction can be accepted or separated after a restart`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/a", 6.0, name = "Chapter 6")
        val other = Listed("/b", 8.0, name = "Chapter 8")
        val _ = h.sync(old, other)
        type.markRead(driver, old.url)
        val next = old.copy(name = "Chapter 7", number = 7.0)
        val _ = h.sync(next, other)
        val restart = RecoveryHarness(type)
        val change = restart.review.moves().first().single()
        change.previousName shouldBe old.name
        restart.review.decide(change, separate = false)
        val _ = h.sync(next, other)
        h.review.moves().first() shouldBe emptyList()
        val _ = h.sync(old, other)
        restart.review.decide(h.review.moves().first().single(), separate = true)
        val (live, prior) = h.rows().filter { it.url == old.url }.partition { it.since == null }
        live.single().read shouldBe false
        prior.single().read shouldBe true
        prior.single().name shouldBe next.name
        h.review.moves().first() shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `one preview can link an entire translated list and undo every move`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = (1..5).map { Listed("/a/$it", it.toDouble(), "Team A", "Chapter $it: Sunrise") }
        val _ = h.sync(*old.toTypedArray())
        type.markRead(driver, old.first().url)
        val next = old.map {
            it.copy(url = "/b" + it.url, scanlator = "Team B", name = it.name.replace("Sunrise", "Aube"))
        }
        h.sync(*next.toTypedArray()).newUrls shouldBe emptyList()
        val batch = h.review.batch(type.contentType, OWNER, ReviewAction.LINK)
        batch.changes.size shouldBe 5
        val before = h.rows()
        driver.execute(
            null,
            "CREATE TEMP TRIGGER interrupt_bulk BEFORE INSERT ON chapter_relink " +
                "WHEN (SELECT COUNT(*) FROM chapter_relink) = 2 BEGIN SELECT RAISE(ABORT, 'interrupted'); END",
            0,
        ).await()
        h.applyWithOneScan(batch) shouldBe 5
        h.rows() shouldBe before
        h.review.moves().first() shouldBe emptyList()
        driver.execute(null, "DROP TRIGGER interrupt_bulk", 0).await()
        h.applyWithOneScan(batch) shouldBe 0
        type.isRead(database, next.first().url) shouldBe true
        val undo = h.review.batch(type.contentType, OWNER, ReviewAction.UNDO)
        undo.changes.size shouldBe 5
        h.applyWithOneScan(undo) shouldBe 0
        type.isRead(database, next.first().url) shouldBe false
        h.row(old.first().url).read shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unreviewed number correction that the source retracts needs no action`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val original = Listed("/first", 1.0, name = "Chapter 1")
        val last = Listed("/last", 8.0)
        val _ = h.sync(original, last)
        type.markRead(driver, original.url)
        val _ = h.sync(original.copy(name = "Chapter 2", number = 2.0), last)
        h.review.moves().first().size shouldBe 1
        val _ = h.sync(original, last)
        h.review.moves().first() shouldBe emptyList()
        h.row(original.url).read shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `manual move can be undone when the subtitle changes back`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = Listed("/original", 1.0, name = "Chapter 1: Twilight")
        val second = first.copy(url = "/other", name = "Chapter 1: Dusk")
        val other = first.copy(url = "/alternative", name = "Chapter 1: Night")
        val _ = h.sync(first, other)
        type.markRead(driver, first.url)
        val _ = h.sync(second)
        val item = h.inspect(h.row(first.url))
        h.review.link(item, item.candidates.single())
        val _ = h.sync(second.copy(name = first.name))
        h.review.undo(h.review.moves().first().single())
        h.row(first.url).read shouldBe true
        h.row(second.url).read shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a previous automatic link alone cannot pin an otherwise empty removed release`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = Listed("/old/ch5", 5.0, "A", "Vol 1 Chapter 5: Return")
        val second = first.copy(url = "/read/chapter-five")
        val _ = h.sync(first)
        val _ = h.sync(second)
        val row = h.rows().single()
        row.moves shouldBe 1L
        h.ledger.atomic { h.ledger.retain(type.contentType, row, 1L, confirm = true) }
        h.review.maintain()
        h.rows() shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `clearing a correction restores the new source number`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = Listed("/first", 5.0)
        val last = Listed("/last", 9.0)
        val _ = h.sync(first, last)
        val overrides = ChapterNumberOverrideRepositoryImpl(database)
        val editor =
            EditChapterNumber(overrides, ReconcileMergedChapters(MergedChapterUnitRepositoryImpl(database), emptySet()))
        val format = type.contentType
        editor.save(editor.edit(format, OWNER, first.url, first.name, 5.0, null), 6.0)
        val _ = h.sync(Listed(first.url, 5.5), last)
        val kept = h.row(first.url)
        kept.number shouldBe 6.0
        h.review.moves().first().single().previousName shouldBe first.name
        editor.save(editor.edit(format, OWNER, first.url, kept.name, kept.number, null), null)
        h.row(first.url).number shouldBe 5.5
    }

    private suspend fun RecoveryHarness.mixedMoves(): List<Listed> {
        val old = (1..4).map { Listed("/old/$it", it.toDouble(), "A", "Chapter $it: Harbor") }
        val _ = sync(*old.toTypedArray())
        val moved = old.zip(listOf("/old/2", "/old/1", "/new/3", "/new/4")) { row, url -> row.copy(url = url) }
        val _ = sync(*moved.toTypedArray())
        return old
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a swap leaves only the two independent moves available for undo`(type: Type) = runTest {
        type.seed(driver, title = "Series")
        val h = RecoveryHarness(type)
        val old = h.mixedMoves()
        val actions = h.review.moves().first()
        val independent = actions.filter { it.previousName == null }
        independent.map { it.name }.toSet() shouldBe old.drop(2).map { it.name }.toSet()
        actions.mapNotNull { it.previousName }.toSet() shouldBe old.take(2).map { it.name }.toSet()
        val moved = h.rows().associate { it.name to it.url }
        moved.getValue(old[0].name) shouldBe old[1].url
        moved.getValue(old[1].name) shouldBe old[0].url
        h.review.undo(independent.single { it.name == old[2].name })
        h.rows().associate { it.name to it.url } shouldBe (moved + (old[2].name to old[2].url))
        h.review.moves().first().single { it.previousName == null }.name shouldBe old[3].name
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a real move after a swap can be undone without reversing the labels`(type: Type) = runTest {
        type.seed(driver, title = "Series")
        val h = RecoveryHarness(type)
        val first = Listed("/one", 1.0, "A", "Chapter 1: Dawn")
        val second = Listed("/two", 2.0, "A", "Chapter 2: Dusk")
        val _ = h.sync(first, second)
        val owner = h.row(second.url)
        val _ = h.sync(first.copy(url = second.url), second.copy(url = first.url))
        h.review.moves().first().mapNotNull { it.previousName }.toSet() shouldBe setOf(first.name, second.name)
        val _ = h.sync(first.copy(url = "/later"), second.copy(url = first.url))
        val latest = h.review.moves().first().single { it.previousName == null }
        latest.id shouldBe owner.id
        val preview = h.review.batch(type.contentType, OWNER, ReviewAction.UNDO)
        preview.changes.map { it.move } shouldBe listOf(latest)
        h.row("/later").name shouldBe first.name
        h.review.undo(latest)
        h.row(first.url).name shouldBe second.name
        h.row(second.url).name shouldBe first.name
        h.row(second.url).id shouldBe owner.id
        h.review.batch(type.contentType, OWNER, ReviewAction.UNDO).changes shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `undo all reverses independent moves and keeps same-link label changes`(type: Type) = runTest {
        type.seed(driver, title = "Series")
        val h = RecoveryHarness(type)
        val old = h.mixedMoves()
        val changes = h.review.moves().first().filter { it.previousName != null }
        changes.size shouldBe 2
        val preview = h.review.batch(type.contentType, OWNER, ReviewAction.UNDO)
        preview.changes.size shouldBe 2
        h.review.apply(preview) shouldBe 0
        h.review.moves().first().toSet() shouldBe changes.toSet()
        h.row(old[0].url).name shouldBe old[1].name
        h.row(old[1].url).name shouldBe old[0].name
        for (row in old.drop(2)) h.row(row.url).name shouldBe row.name
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `overlapping chains keep active owners and preserve removed progress`(type: Type) = runTest {
        type.seed(driver, title = "Series")
        val h = RecoveryHarness(type)
        val old = (1..6).map { Listed("/old/$it", it.toDouble(), "A", "Chapter $it: Harbor") }
        val _ = h.sync(*old.toTypedArray())
        val owners = h.rows().associateBy { it.url }
        for (row in owners.values) h.progress(row.id, 31)
        val links = listOf("/old/2", "/old/3", "/end/a", "/old/5", "/old/6", "/end/b")
        val moved = old.zip(links) { row, link -> row.copy(url = link) }
        val _ = h.sync(*moved.toTypedArray())
        h.review.batch(type.contentType, OWNER, ReviewAction.UNDO).changes shouldBe emptyList()
        val active = h.rows().filter { it.since == null }.associateBy { it.url }
        active.keys shouldBe links.toSet()
        for ((url, row) in active) {
            val owner = owners[url]
            if (owner == null) {
                row.progress shouldBe 0L
                row.read shouldBe false
            } else {
                row.id shouldBe owner.id
                row.progress shouldBe 31L
            }
        }
        val missing = h.rows().filter { it.since != null }
        missing.map { it.url }.toSet() shouldBe setOf("/old/1", "/old/4")
        missing.all { it.progress == 31L } shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `undo keeps the verified download when another chapter now owns its old link`(type: Type) = runTest {
        type.seed(driver, title = "Series")
        val h = RecoveryHarness(type)
        val first = Listed("/slot", 4.0, name = "Opening")
        val _ = h.sync(first)
        val saved = h.row(first.url)
        val file = h.movingDownload(saved)
        val archive = first.copy(url = "/archive")
        val _ = h.sync(archive)
        h.row(archive.url).id shouldBe saved.id
        val _ = h.sync(first.copy(name = "Finale", number = 3.0), archive)
        val occupant = h.row(first.url)
        type.markRead(driver, occupant.url)
        val action = h.review.moves().first().single()
        action.pending shouldBe false
        h.review.undo(action)
        val retained = h.rows().single { it.id == saved.id }
        retained.pending shouldBe 0L
        (retained.since != null) shouldBe true
        val claim = h.transfers.claims(checkNotNull(retained.recovery)).single()
        claim.relative_path shouldBe file.to
        claim.proof shouldBe file.proof
        claim.verified shouldBe 1L
        h.rows().single { it.since == null }.id shouldBe occupant.id
        h.rows().single { it.since == null }.read shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `overlapping swaps create no moves and a stale single undo cannot replace a later one`(type: Type) = runTest {
        type.seed(driver, title = "Series")
        val h = RecoveryHarness(type)
        val a = Listed("/a", 1.0, name = "Chapter 1: Dawn")
        val b = Listed("/b", 2.0, name = "Chapter 2: Noon")
        val c = Listed("/c", 3.0, name = "Chapter 3: Dusk")
        val _ = h.sync(a, b, c)
        val _ = h.sync(a.copy(url = b.url), b.copy(url = a.url), c)
        val second = b.copy(url = a.url)
        val third = c.copy(url = b.url)
        val first = a.copy(url = c.url)
        val _ = h.sync(first, second, third)
        h.review.batch(type.contentType, OWNER, ReviewAction.UNDO).changes shouldBe emptyList()
        val owner = h.row(first.url)
        val _ = h.sync(first.copy(url = "/step"), second, third)
        val earlier = h.review.moves().first().single { it.previousName == null }
        val _ = h.sync(first.copy(url = "/later"), second, third)
        val current = h.review.moves().first().single { it.previousName == null }
        shouldThrow<IllegalStateException> { h.review.undo(earlier) }
        h.row("/later").id shouldBe owner.id
        h.review.undo(current)
        h.row("/step").id shouldBe owner.id
        h.row(second.url).name shouldBe second.name
        h.row(third.url).name shouldBe third.name
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a missing owner after a swap can return with its own progress`(type: Type) = runTest {
        type.seed(driver, title = "Series")
        val h = RecoveryHarness(type)
        val first = Listed("/one", 1.0, "A", "Chapter 1: Dawn")
        val second = Listed("/two", 2.0, "A", "Chapter 2: Dusk")
        val _ = h.sync(first, second)
        type.markRead(driver, second.url)
        val owner = h.row(second.url)
        h.progress(owner.id, 37)
        val left = second.copy(url = first.url)
        val right = first.copy(url = second.url)
        val _ = h.sync(left, right)
        val _ = h.sync(left)
        h.review.batch(type.contentType, OWNER, ReviewAction.UNDO).changes shouldBe emptyList()
        val missing = h.rows().single { it.since != null }
        missing.id shouldBe owner.id
        missing.read shouldBe true
        h.sync(left, right).newUrls shouldBe emptyList()
        h.row(right.url).id shouldBe owner.id
        h.row(right.url).read shouldBe true
        h.row(right.url).progress shouldBe 37L
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `swapping matching credits under one caption keeps progress at its address`(type: Type) = runTest {
        type.seed(driver, title = "Series")
        val h = RecoveryHarness(type)
        val first = Listed("/one", 5.0, "A", "Chapter 5: Dawn")
        val second = first.copy(url = "/two", scanlator = "B")
        val _ = h.sync(first, second)
        type.markRead(driver, first.url)
        val saved = h.row(first.url)
        h.progress(saved.id, 37)
        val moved = h.sync(first.copy(url = second.url), second.copy(url = first.url))
        moved.newUrls shouldBe emptyList()
        h.row(second.url).groups shouldBe listOf("A")
        h.row(first.url).groups shouldBe listOf("B")
        h.row(second.url).read shouldBe false
        h.row(second.url).progress shouldBe 0L
        h.row(first.url).read shouldBe true
        h.review.moves().first() shouldBe emptyList()
        h.row(first.url).id shouldBe saved.id
        h.row(first.url).progress shouldBe 37L
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `equivalent links retry both ways after a busy download or storage failure`(type: Type) = runTest {
        type.seed(driver)
        val title = when (type) {
            Type.MANGA -> "manga SET remote_url"
            Type.NOVEL -> "novels SET url"
        }
        driver.execute(null, "UPDATE $title = 'https://reader.test/book'", 0).await()
        val h = RecoveryHarness(type)
        val relative = Listed("/ch/5", 5.0)
        val absolute = relative.copy(url = "https://reader.test/ch/5")
        val _ = h.sync(relative)
        type.markRead(driver, relative.url)
        val id = h.rows().single().id
        for (target in listOf(absolute, relative)) {
            h.busy = true
            val _ = h.sync(target)
            h.rows().single().since shouldBe null
            h.busy = false
            h.storageAvailable = false
            val _ = h.sync(target)
            h.rows().single().since shouldBe null
            h.storageAvailable = true
            val _ = h.sync(target)
            val active = h.rows().single()
            active.url shouldBe target.url
            active.id shouldBe id
            active.read shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `storage denial leaves the new link visible and the old one recoverable`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/old/ch5", 5.0, "A", "Vol 1 Chapter 5: Return")
        val next = old.copy(url = "/read/chapter-five")
        val _ = h.sync(old)
        type.markRead(driver, old.url)
        h.storageAvailable = false
        repeat(2) {
            val _ = h.sync(next)
            h.rows().single { it.since == null }.url shouldBe next.url
            h.row(next.url).read shouldBe false
            h.row(old.url).read shouldBe true
        }
        h.storageAvailable = true
        val item = h.inspect(h.row(old.url))
        h.review.link(item, item.candidates.single())
        type.isRead(database, next.url) shouldBe true
    }

    /** Both were made on the chapter at the new link, which takes them back with its place. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `undoing a link by hand leaves the replacement's mark and number with it`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/old/ch5", 5.0, "A", "Vol 1 Chapter 5: Return")
        val next = old.copy(url = "/read/chapter-five")
        val _ = h.sync(old)
        h.storageAvailable = false
        val _ = h.sync(next)
        h.storageAvailable = true
        ChapterNumberOverrideRepositoryImpl(database).set(type.contentType, OWNER, next.url, 50.0)
        val _ = when (type) {
            Type.MANGA -> database.chapter_copy_markQueries.upsertManga(OWNER, next.url, null)
            Type.NOVEL -> database.chapter_copy_markQueries.upsertNovel(OWNER, next.url, null)
        }
        val item = h.inspect(h.row(old.url))
        h.review.link(item, item.candidates.single())

        h.review.undo(h.review.moves().first().first())

        val (kept, live) = h.rows().partition { it.since != null }
        kept.single().url shouldBe old.url
        kept.single().marked shouldBe null
        kept.single().savedSourceNumber shouldBe null
        live.single().marked shouldBe next.url
        live.single().correction shouldBe 50.0
    }

    /** Cleared long ago on the old chapter, it says nothing about the number given to its replacement. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `linking a chapter whose number was put back keeps the number given to its replacement`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val numbers = ChapterNumberOverrideRepositoryImpl(database)
        val old = Listed("/old/ch5", 5.0, "A", "Vol 1 Chapter 5: Return")
        val next = old.copy(url = "/read/chapter-five")
        val _ = h.sync(old)
        numbers.set(type.contentType, OWNER, old.url, 9.0)
        numbers.clear(type.contentType, OWNER, old.url)
        h.storageAvailable = false
        val _ = h.sync(next)
        h.storageAvailable = true
        numbers.set(type.contentType, OWNER, next.url, 50.0)
        val item = h.inspect(h.row(old.url))

        h.review.link(item, item.candidates.single())

        h.rows().single { it.since == null }.correction shouldBe 50.0
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `linking a chapter whose copy mark was cleared keeps the mark given to its replacement`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val marks = ChapterCopyMarkRepositoryImpl(database, backgroundScope)
        val old = Listed("/old/ch5", 5.0, "A", "Vol 1 Chapter 5: Return")
        val next = old.copy(url = "/read/chapter-five")
        suspend fun mark(url: String) = when (type) {
            Type.MANGA -> database.chapter_copy_markQueries.upsertManga(OWNER, url, null)
            Type.NOVEL -> database.chapter_copy_markQueries.upsertNovel(OWNER, url, null)
        }
        val _ = h.sync(old)
        val _ = mark(old.url)
        marks.clear(type.contentType, OWNER, listOf(old.url))
        h.storageAvailable = false
        val _ = h.sync(next)
        h.storageAvailable = true
        val _ = mark(next.url)
        val item = h.inspect(h.row(old.url))

        h.review.link(item, item.candidates.single())

        h.rows().single { it.since == null }.marked shouldBe next.url
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a failed reversal cannot leave both occupants unavailable`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/latest", 45.0, name = "Chapter 45")
        val _ = h.sync(old)
        type.markRead(driver, old.url)
        val _ = h.sync(old.copy(name = "Chapter 46", number = 46.0))
        h.storageAvailable = false
        val _ = h.sync(old)
        val rows = h.rows()
        rows.single { it.since == null }.name shouldBe old.name
        rows.single { it.read }.name shouldBe old.name
    }

    @ParameterizedTest
    @MethodSource("archiveTitles")
    fun `a moved caption reveals reuse without taking the new occupant’s edits`(type: Type, manual: Boolean) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = Listed("/slot", 4.0, name = "Opening")
        val _ = h.sync(first)
        type.markRead(driver, first.url)
        val saved = h.row(first.url)
        // An unverified change of host still needs the reader's confirmation.
        val archive = first.copy(url = if (manual) "https://other.test/archive" else "/archive")
        val _ = h.sync(archive)
        if (manual) {
            val item = h.inspect(h.rows().single { it.id == saved.id })
            item.candidates.single().url shouldBe archive.url
            h.review.link(item, item.candidates.single())
        }
        h.rows().single { it.since == null && it.url == archive.url }.id shouldBe saved.id
        val _ = h.sync(first.copy(name = "Finale", number = 3.0), archive)
        val format = type.contentType
        val overrides = ChapterNumberOverrideRepositoryImpl(database)
        overrides.set(format, OWNER, first.url, 33.0)
        repeat(2) { index ->
            val occupant = h.rows().single { it.since == null && it.url == first.url }
            occupant.correction shouldBe 33.0
            occupant.read shouldBe false
            if (index == 0) h.review.undo(h.review.moves().first().single())
        }
        h.rows().single { it.read }.id shouldBe saved.id
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `separating a correction restores the source number of each edition`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = Listed("/first", 5.0)
        val last = Listed("/last", 9.0)
        val _ = h.sync(first, last)
        ChapterNumberOverrideRepositoryImpl(database).set(type.contentType, OWNER, first.url, 42.0)
        val _ = h.sync(Listed(first.url, 6.0), last)
        h.review.decide(h.review.moves().first().single(), separate = true)
        val rows = h.rows().filter { it.url == first.url }
        rows.single { it.since == null }.number shouldBe 6.0
        rows.single { it.since != null }.savedSourceNumber shouldBe 5.0
        rows.single { it.since != null }.number shouldBe 42.0
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a surviving URL cannot vouch for translations if its own caption also changed`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = (1..3).map { Listed("/a/$it", it.toDouble(), name = "Chapter $it: Sunrise") }
        val _ = h.sync(*old.toTypedArray())
        type.markRead(driver, old.first().url)
        val next = old.mapIndexed { i, row ->
            row.copy(url = if (i == 2) row.url else "/b" + row.url, name = row.name.replace("Sunrise", "Aube"))
        }
        h.sync(*next.toTypedArray()).newUrls shouldBe emptyList()
        h.row(old.first().url).read shouldBe true
        h.row(next.first().url).read shouldBe false
        h.review.moves().first() shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `bulk removal will not purge a copy that appeared since preview`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/first", 1.0)
        val last = Listed("/last", 4.0)
        val _ = h.sync(old, last)
        val _ = h.sync(last)
        val batch = h.review.batch(type.contentType, OWNER, ReviewAction.REMOVE)
        batch.changes.size shouldBe 1
        batch.hasCopy shouldBe false
        h.purge.copyPresent = true
        h.review.apply(batch) shouldBe 1
        h.rows().size shouldBe 2
        h.review.batch(type.contentType, OWNER, ReviewAction.REMOVE).hasCopy shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a file free removal batch rolls back together and leaves active chapters alone`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val rows = (1..6).map { Listed("/$it", it.toDouble()) }
        val _ = h.sync(*rows.toTypedArray())
        val _ = h.sync(rows.last())
        val batch = h.review.batch(type.contentType, OWNER, ReviewAction.REMOVE)
        batch.changes.size shouldBe 5
        val before = h.rows()
        val table = if (type == Type.MANGA) "chapter" else "novel_chapters"
        driver.execute(
            null,
            "CREATE TEMP TRIGGER interrupt_cleanup BEFORE DELETE ON $table " +
                "WHEN (SELECT count(*) FROM $table) = 4 BEGIN SELECT RAISE(ABORT, 'interrupted'); END",
            0,
        ).await()
        h.applyWithOneScan(batch) shouldBe 5
        h.rows() shouldBe before
        driver.execute(null, "DROP TRIGGER interrupt_cleanup", 0).await()
        h.applyWithOneScan(batch) shouldBe 0
        h.rows().single().url shouldBe rows.last().url
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a later occupant after a gap never inherits the old hide or number`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val previous = Listed("/latest", 45.0, name = "Chapter 45")
        val other = Listed("/older", 40.0)
        val _ = h.sync(previous, other)
        val key = "${type.source}|/latest"
        h.hidden.set(setOf(key, "at:17|$key"))
        ChapterNumberOverrideRepositoryImpl(database).set(type.contentType, OWNER, previous.url, 42.0)
        type.markRead(driver, previous.url)
        val _ = h.sync(other)
        val fresh = Listed("/latest", 46.0, name = "Chapter 46")
        h.sync(fresh, other).newUrls shouldBe listOf(fresh.url)
        val rows = h.rows().filter { it.url == fresh.url }
        val live = rows.single { it.since == null }
        live.number shouldBe 46.0
        live.correction shouldBe null
        live.read shouldBe false
        val old = rows.single { it.since != null }
        old.number shouldBe 42.0
        old.savedSourceNumber shouldBe 45.0
        (key in h.hidden.get()) shouldBe false
        h.hidden.get().any { it.startsWith("at:17|release:") } shouldBe true
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a linked original keeps its corrected number immediately and can be undone after refresh`(
        type: Type,
    ) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val first = Listed("/slot", 45.0, name = "Chapter 45")
        val _ = h.sync(first)
        val overrides = ChapterNumberOverrideRepositoryImpl(database)
        overrides.set(type.contentType, OWNER, first.url, 42.0)
        val newest = Listed("/slot", 46.0, name = "Chapter 46")
        val archive = first.copy(url = "/archive")
        val _ = h.sync(newest, archive)
        h.row(newest.url).correction shouldBe 42.0
        h.review.decide(h.review.moves().first().single(), separate = true)
        val item = h.inspect(h.rows().single { it.since != null })
        h.review.link(item, item.candidates.single())
        h.rows().single { it.since == null && it.url == archive.url }.number shouldBe 42.0
        val _ = h.sync(newest, archive)
        h.review.undo(h.review.moves().first().single())
        h.rows().single { it.since == null && it.url == newest.url }.number shouldBe 46.0
        h.rows().single { it.since != null }.number shouldBe 42.0
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a blocked destination preserves proof of the original download`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/old/ch5", 5.0, "A", "Vol 1 Chapter 5: Return")
        val next = old.copy(url = "/read/chapter-five")
        val _ = h.sync(old)
        val saved = h.row(old.url)
        h.copies[saved.id] = VerifiedDownload("store", "s/t/original", "proof")
        h.collision = true
        val _ = h.sync(next)
        h.collision = false
        val item = h.inspect(h.row(old.url))
        item.downloaded shouldBe true
        h.transfers.claims(checkNotNull(item.row.recovery)).single().proof shouldBe "proof"
        h.review.link(item, item.candidates.single())
        h.rows().single { it.since == null }.id shouldBe saved.id
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a contradicted volume cannot block the exact moves of its neighbours`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = (1..3).map { Listed("/a/$it", it.toDouble(), "Team", if (it == 1) "Vol. 1 Ch. 1" else "Chapter $it") }
        val _ = h.sync(*old.toTypedArray())
        old.forEach { type.markRead(driver, it.url) }
        val next = old.mapIndexed { index, row ->
            row.copy(url = "/b/$index", name = if (index == 0) "Vol. 2 Ch. 1" else row.name)
        }
        val _ = h.sync(*next.toTypedArray())
        h.rows().single { it.since == null && !it.read }.url shouldBe next.first().url
        h.review.moves().first().size shouldBe 2
    }

    /** After the update that adds it every row is without one, and learning them all is no news about the series. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a refresh learns the source's own numbers without calling the series changed`(type: Type) = runTest {
        type.seed(driver)
        val list = listOf(Listed("/c3", 3.0), Listed("/c2", -1.0, name = "Interlude"), Listed("/c1", 1.0))
            .map { it.copy(date = 1_000) }.toTypedArray()
        val (table, number, url) = when (type) {
            Type.MANGA -> Triple("chapter", "remote_supplied_number", "remote_url")
            Type.NOVEL -> Triple("novel_chapters", "raw_chapter_number", "url")
        }
        suspend fun numbers() = driver.executeQuery(
            null,
            "SELECT $number FROM $table ORDER BY $url",
            { cursor -> QueryResult.Value(buildList { while (cursor.next().value) add(cursor.getDouble(0)) }) },
            0,
        ).await()
        val _ = type.sync(database, *list)
        numbers() shouldBe listOf(1.0, -1.0, 3.0)
        type.sync(database, *list).changed shouldBe false
        driver.execute(null, "UPDATE $table SET $number = NULL", 0).await()

        val relearned = type.sync(
            database,
            *list,
            recovery = { error("No chapter changed") },
            recoveryPreferences = recoverySettings,
        )

        relearned.changed shouldBe false

        numbers() shouldBe listOf(1.0, -1.0, 3.0)
    }

    /** The next link's source numbered it as this one was guessed, which an undo must not leave as this one's proof. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an undone link takes the number its source gave along`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/old/ch5", 5.0, "A", "Vol 1 Chapter 5: Return")
        val _ = h.sync(old)
        val _ = h.sync(old.copy(url = "/new/ch5"))
        val move = h.review.moves().first().single()

        h.review.undo(move)

        val number = when (type) {
            Type.MANGA -> "SELECT remote_supplied_number FROM chapter WHERE remote_url = '${old.url}'"
            Type.NOVEL -> "SELECT raw_chapter_number FROM novel_chapters WHERE url = '${old.url}'"
        }
        driver.executeQuery(
            null,
            number,
            { cursor -> QueryResult.Value(buildList { while (cursor.next().value) add(cursor.getDouble(0)) }) },
            0,
        ).await() shouldBe listOf(null)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `reading on while a refresh checks the downloads does not hold it back`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = (1..3).map { Listed("/old/$it", it.toDouble(), "A", "Chapter $it: Title $it") }
        val _ = h.sync(*old.toTypedArray())
        val reading = h.row("/old/2")
        h.whileChecking = {
            h.progress(reading.id, 7)
            type.markRead(driver, "/old/1")
        }

        val _ = h.sync(*old.map { it.copy(url = it.url.replace("old", "new")) }.toTypedArray())

        h.row("/new/2").id shouldBe reading.id
        h.row("/new/2").progress shouldBe 7L
        h.row("/new/1").read shouldBe true
    }

    /** A hand mark made meanwhile changes what the refresh decided by, so it waits for the next one. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a correction made while a refresh checks the downloads still holds it back`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = (1..3).map { Listed("/old/$it", it.toDouble(), "A", "Chapter $it: Title $it") }
        val _ = h.sync(*old.toTypedArray())
        h.whileChecking = {
            ChapterNumberOverrideRepositoryImpl(database).set(type.contentType, OWNER, "/old/2", 9.0)
        }

        shouldThrow<ChapterRefreshDeferred> {
            h.sync(*old.map { it.copy(url = it.url.replace("old", "new")) }.toTypedArray())
        }
        h.row("/old/2").number shouldBe 9.0
    }

    private inner class RecoveryHarness(private val type: Type, bulk: Boolean = false) {
        private val format = type.contentType
        suspend fun applyWithOneScan(batch: ReviewBatch): Int {
            io.mockk.clearMocks(downloads, answers = false)
            val skipped = review.apply(batch)
            io.mockk.coVerify(exactly = 1) { downloads.scan(format, OWNER) }
            return skipped
        }

        val ledger = ReleaseLedger(database)
        val transfers = ReleaseTransfers(ledger)
        val purge = FakeRecoveryPurge()
        val copies = mutableMapOf<Long, VerifiedDownload>()
        var busy = false
        var storageAvailable = true
        var collision = false

        /** What happens while a refresh checks a download. */
        var whileChecking: suspend () -> Unit = {}
        private val folder = mockk<ReleaseFiles> {
            every { readable } answers { storageAvailable }
            every { rootId } returns "storage"
            coEvery { locate(any(), any(), any()) } coAnswers {
                check(storageAvailable)
                whileChecking()
                copies[firstArg<ReleaseRow>().id]
            }
            coEvery { ensureEmpty(any(), any()) } answers { check(!collision) }
            coEvery { destination(any(), any(), any(), any()) } answers {
                check(!collision)
                null
            }
        }
        private val downloads = mockk<RecoveryDownloads> {
            coEvery { withOwnerFiles<Any?>(format, OWNER, any()) } coAnswers { thirdArg<suspend () -> Any?>().invoke() }
            every { ready(format, any()) } answers { !busy }
            coEvery { awaitReady(format) } returns Unit
            coEvery { scan(format, OWNER) } returns folder
            every { files(format, any()) } returns mockk(relaxed = true)
        }
        private val prefs = EmittingPreferenceStore()
        val hidden = when (type) {
            Type.MANGA -> MangaPreferences(prefs).hiddenChapters()
            Type.NOVEL -> NovelPreferences(prefs).hiddenChapters()
        }
        private val options = mockk<RecoveryOptions>(relaxUnitFun = true) {
            every { reviewMoves() } returns bulk
            every { held(any(), any()) } answers { recoverySettings.held(firstArg(), secondArg()) }
            every { hold(any(), any(), any(), any()) } answers {
                recoverySettings.hold(firstArg(), secondArg(), thirdArg(), arg(3))
            }
            every { days() } returns 30
        }
        private val service = ChapterRecovery(
            ledger,
            transfers,
            downloads,
            HiddenChapterCarry(MangaPreferences(prefs), NovelPreferences(prefs)),
            options,
        )

        // The rows each change settled whose translation files are whose for, as it left them
        val settled = mutableListOf<List<ReleaseRow>>()
        private val links = mockk<TranslationLinks> {
            coEvery { around<Any?>(format, OWNER, any()) } coAnswers {
                val before = ledger.rows(format, OWNER)
                thirdArg<suspend () -> Any?>().invoke().also {
                    ledger.rows(format, OWNER).let { if (it != before) settled += it }
                }
            }
        }
        val review = ChapterReview(ledger, transfers, downloads, service, purge, options, { links })

        suspend fun sync(vararg chapters: Listed) = type.sync(database, *chapters, recovery = {
            service
        }, recoveryPreferences = recoverySettings)

        /** A sync of part of a novel's list, which cannot show that anything else is gone. */
        suspend fun syncPart(vararg chapters: Listed) = syncChaptersWithNovelSource(
            chapters.map { ChapterItem(it.name, it.url, chapterNumber = it.number, page = "1") },
            NovelRepositoryImpl(database).getById(OWNER)!!,
            NovelChapterRepositoryImpl(database),
            NovelRepositoryImpl(database),
            libraryPreferences(true),
            NovelChapterSyncRules(
                ChapterNumberOverrideRepositoryImpl(database),
                InMemoryChapterCopyMarks(),
                NoChapterTombstones,
                noHiddenCarry(),
                { service },
            ),
            novelDownloadManager = mockk(relaxed = true),
            keepUnlisted = true,
        )

        suspend fun rows() = ledger.rows(format, OWNER)

        suspend fun row(url: String) = rows().single { it.url == url }

        suspend fun inspect(row: ReleaseRow) = review.inspect(format, OWNER, row.id, checkNotNull(row.since))

        suspend fun order(id: Long): Long = when (type) {
            Type.MANGA -> ChapterRepositoryImpl(database).getChapterByMangaId(OWNER).single { it.id == id }.sourceOrder
            Type.NOVEL -> NovelChapterRepositoryImpl(database).getByNovelId(OWNER).single { it.id == id }.sourceOrder
        }

        fun movingDownload(row: ReleaseRow): FileBinding {
            val file = FileBinding("storage", "source/title/slot", "source/title/archive", "proof")
            copies[row.id] = VerifiedDownload(file.root, file.from, file.proof)
            val disk = mockk<ChapterFiles>(relaxed = true)
            coEvery { folder.destination(any(), "/archive", any(), any()) } returns file
            coEvery { folder.requireVacant(file.from) } returns Unit
            every { downloads.files(format, file.root) } returns disk
            every { downloads.reindex(format) } returns Unit
            coEvery { downloads.transfer(format, OWNER, any(), true) } coAnswers {
                val id = thirdArg<Long>()
                transfers.finish(id, file.root, disk, fresh = true) { record, undo ->
                    ledger.checkTransfer(format, OWNER, id, record, undo) shouldBe row.id
                }
                copies[row.id] = VerifiedDownload(file.root, file.to, file.proof)
            }
            coEvery { downloads.finish(format, OWNER, any(), true) } coAnswers {
                val id = thirdArg<Long>()
                transfers.finish(id, file.root, disk, fresh = true) { record, undo ->
                    ledger.checkTransfer(format, OWNER, id, record, undo) shouldBe row.id
                }
            }
            return file
        }

        suspend fun queue(row: ReleaseRow, next: String) {
            val file = FileBinding("storage", "source/title/original", "source/title/moved", "proof")
            val recovery = ledger.atomic {
                val id = ledger.link(
                    format, row, next, null, "batch", System.currentTimeMillis(), false, false, file,
                )
                transfers.queue(id, row.moves + 1, file, undo = false)
                id
            }
            // Run the actual retry and ownership checks. Only file operations use a stand-in.
            val disk = mockk<ChapterFiles>(relaxed = true)
            coEvery { downloads.finish(format, OWNER, recovery, fresh = false) } coAnswers {
                transfers.finish(recovery, file.root, disk, fresh = false) { record, undo ->
                    ledger.checkTransfer(format, OWNER, recovery, record, undo) shouldBe row.id
                }
            }
        }

        suspend fun checkDownload(live: ReleaseRow, displaced: ReleaseRow) {
            val store = DownloadReleases(database)
            val preferences = libraryPreferences(markDuplicates = true)
            val manga = DownloadProvider(mockk(), mockk(), preferences)
            val novels = NovelDownloadProvider(mockk(), mockk(), manga, preferences, NovelPreferences(prefs))
            val guard = ChapterFileGuard(mockk(), store, manga, novels, mockk(), mockk())
            val chapter = when (type) {
                Type.MANGA -> ChapterRepositoryImpl(database).getChapterByMangaId(OWNER).single().downloadRelease()
                Type.NOVEL -> NovelChapterRepositoryImpl(database).getByNovelId(OWNER).single().downloadRelease()
            }
            val title = checkNotNull(store.owner(format, OWNER))
            val status = guard.inspect(format, title, listOf(chapter, chapter.copy(id = displaced.id)))
            status.blocked(live.id) shouldBe false
            status.blocked(displaced.id) shouldBe true
        }

        suspend fun progress(id: Long, value: Int) {
            val query = when (type) {
                Type.MANGA -> "UPDATE chapter SET user_last_page_read = ? WHERE id = ?"
                Type.NOVEL -> "UPDATE novel_chapters SET last_text_progress = ? WHERE _id = ?"
            }
            driver.execute(null, query, 2) {
                bindLong(0, value.toLong())
                bindLong(1, id)
            }.await() shouldBe 1L
        }
    }

    data class Listed(
        val url: String,
        val number: Double,
        val scanlator: String? = null,
        val name: String = "Chapter $number",
        val memo: JsonObject = JsonObject(emptyMap()),
        val language: String? = null,
        val details: ChapterDetails = ChapterDetails.NONE,
        /** Manga only, whose sync takes a chapter without one as changed on every refresh. */
        val date: Long = 0,
    )

    /** What a sync reports: whether it found a release, and the urls of the chapters it calls new. */
    data class Synced(val foundRelease: Boolean, val newUrls: List<String>) {
        /** Whether the sync took the series' list as changed, which moves its last update. */
        var changed = false
            private set

        constructor(foundRelease: Boolean, newUrls: List<String>, changed: Boolean) : this(foundRelease, newUrls) {
            this.changed = changed
        }
    }

    enum class Type(val contentType: StoredType, val source: String) {
        MANGA(StoredType.MANGA, "1") {
            override suspend fun seed(driver: JdbcSqliteDriver, title: String) {
                driver.execute(
                    null,
                    "INSERT INTO manga(id, source_id, remote_url, remote_title, remote_status, state_initialized, " +
                        "user_reader_flags, user_chapter_flags, user_favorite_at, remote_update_strategy, " +
                        "state_chapter_fetch_interval, user_notes, remote_memo) VALUES " +
                        "($OWNER, 1, 'u', ?, 0, 0, 0, 0, 0, 0, 0, '', '{}')",
                    1,
                ) { bindString(0, title) }.await()
            }

            override suspend fun sync(
                database: Database,
                vararg chapters: Listed,
                markDuplicates: Boolean,
                copyMarks: ChapterCopyMarkRepository,
                hiddenCarry: HiddenChapterCarry,
                recovery: (() -> ChapterRecovery)?,
                recoveryPreferences: RecoveryPreferences?,
                translationLinks: TranslationLinks?,
            ): Synced {
                val found = slot<Boolean>()
                val updateManga = mockk<UpdateManga> {
                    coEvery { awaitUpdateFetchInterval(any(), any(), any(), any()) } returns true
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
                    recovery = recovery,
                    recoveryPreferences = recoveryPreferences?.let { { it } },
                    translationLinks = translationLinks?.let { { it } },
                ).await(
                    chapters.map { listed ->
                        SChapter.create().apply {
                            url = listed.url
                            name = listed.name
                            chapter_number = listed.number.toFloat()
                            scanlator = listed.scanlator
                            memo = listed.memo
                            date_upload = listed.date
                            putDetails(listed.details, listed.language)
                        }
                    },
                    MangaRepositoryImpl(database).getMangaById(OWNER),
                    mockk<Source> { every { id } returns 1L },
                )
                // An unchanged listing only updates the interval, so it cannot announce a release.
                check(found.isCaptured || new.isEmpty())
                return Synced(found.isCaptured && found.captured, new.map { it.url }, found.isCaptured)
            }

            override suspend fun markRead(driver: JdbcSqliteDriver, url: String) {
                driver.execute(null, "UPDATE chapter SET user_read = 1 WHERE remote_url = '$url'", 0).await()
            }

            override suspend fun isRead(database: Database, url: String) =
                ChapterRepositoryImpl(database).getChapterByMangaId(OWNER).single { it.url == url }.read

            override suspend fun told(database: Database, url: String) =
                ChapterRepositoryImpl(database).getChapterByMangaId(OWNER).single { it.url == url }
                    .run { match.language to details }
        },
        NOVEL(StoredType.NOVELS, "src") {
            override suspend fun seed(driver: JdbcSqliteDriver, title: String) {
                driver.execute(
                    null,
                    "INSERT INTO novels(_id, source, url, title, status, initialized, chapter_flags, favorite_at) " +
                        "VALUES ($OWNER, 'src', 'u', ?, 0, 0, 0, 0)",
                    1,
                ) { bindString(0, title) }.await()
            }

            override suspend fun sync(
                database: Database,
                vararg chapters: Listed,
                markDuplicates: Boolean,
                copyMarks: ChapterCopyMarkRepository,
                hiddenCarry: HiddenChapterCarry,
                recovery: (() -> ChapterRecovery)?,
                recoveryPreferences: RecoveryPreferences?,
                translationLinks: TranslationLinks?,
            ): Synced {
                val result = syncChaptersWithNovelSource(
                    chapters.map {
                        ChapterItem(
                            it.name,
                            it.url,
                            chapterNumber = it.number,
                            scanlator = it.scanlator,
                            language = it.language,
                            details = it.details,
                        )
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
                        recovery,
                        recoveryPreferences?.let { { it } },
                        translationLinks?.let { { it } },
                    ),
                    novelDownloadManager = mockk(relaxed = true),
                )
                return Synced(result.foundRelease, result.newChapters.map { it.url }, result.changed)
            }

            override suspend fun markRead(driver: JdbcSqliteDriver, url: String) {
                driver.execute(null, "UPDATE novel_chapters SET read = 1 WHERE url = '$url'", 0).await()
            }

            override suspend fun isRead(database: Database, url: String) =
                NovelChapterRepositoryImpl(database).getByNovelId(OWNER).single { it.url == url }.read

            override suspend fun told(database: Database, url: String) =
                NovelChapterRepositoryImpl(database).getByNovelId(OWNER).single { it.url == url }
                    .run { match.language to details }
        },
        ;

        abstract suspend fun seed(driver: JdbcSqliteDriver, title: String = "T")

        /** Syncs a source listing [chapters], newest first; [markDuplicates] is the "mark duplicate read" setting. */
        abstract suspend fun sync(
            database: Database,
            vararg chapters: Listed,
            markDuplicates: Boolean = true,
            copyMarks: ChapterCopyMarkRepository = InMemoryChapterCopyMarks(),
            hiddenCarry: HiddenChapterCarry = noHiddenCarry(),
            recovery: (() -> ChapterRecovery)? = null,
            recoveryPreferences: RecoveryPreferences? = null,
            translationLinks: TranslationLinks? = null,
        ): Synced

        abstract suspend fun markRead(driver: JdbcSqliteDriver, url: String)

        abstract suspend fun isRead(database: Database, url: String): Boolean

        /** The language and details stored for the chapter at [url]. */
        abstract suspend fun told(database: Database, url: String): Pair<String?, ChapterDetails>
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a new link listed twice is in the list once and never left out`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val _ = h.sync(
            Listed("/box", 10.0, name = "Chapter 10"),
            Listed("/two", 1.0, name = "Vol. 1 Ch. 1"),
            Listed("/two", 1.0, name = "Vol. 2 Ch. 1"),
            Listed("/box", 10.0, name = "Vol. 2 Chapter 10"),
        )

        h.rows().associate { it.url to it.name } shouldBe
            mapOf("/box" to "Vol. 2 Chapter 10", "/two" to "Vol. 1 Ch. 1")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a correction left behind at a link gives way to the chapter that moves there`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val dawn = Listed("/b", 2.0, name = "Dawn")
        val _ = h.sync(dawn, Listed("/one", 1.0))
        val id = h.row("/b").id
        val (table, owner) = when (type) {
            Type.MANGA -> "manga_chapter_number_override" to "manga_id"
            Type.NOVEL -> "novel_chapter_number_override" to "novel_id"
        }
        for ((url, number) in listOf("/a" to 8, "/b" to 9)) {
            val columns = "$owner, url, number, source_number"
            driver.execute(null, "INSERT INTO $table($columns) VALUES ($OWNER, '$url', $number, 2)", 0).await()
        }

        val _ = h.sync(dawn.copy(url = "/a"), Listed("/one", 1.0))

        h.row("/a").run { id to correction } shouldBe (id to 9.0)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `undo goes back though the title and number changed since`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = listOf("Chapter 1: Dawn", "Chapter 2", "Rain").mapIndexed { i, name ->
            Listed("/old/$i", i + 1.0, name = name)
        }
        val _ = h.sync(*old.toTypedArray())
        type.markRead(driver, "/old/0")
        val ids = h.rows().map { it.id }.toSet()
        val new = listOf("Chapter 1: Dawn", "Chapter 2: Noon", "Rain").mapIndexed { i, name ->
            Listed("/new/$i", i + 1.0, name = name)
        }
        val _ = h.sync(*new.toTypedArray())
        val _ = h.sync(new[0].copy(name = "Chapter 1: Dusk"), new[1], new[2].copy(name = "Snow"))
        ChapterNumberOverrideRepositoryImpl(database).set(type.contentType, OWNER, "/new/1", 5.5)

        h.review.apply(h.review.batch(type.contentType, OWNER, ReviewAction.UNDO)) shouldBe 0

        h.rows().map { it.url }.toSet() shouldBe old.map { it.url }.toSet()
        h.rows().map { it.id }.toSet() shouldBe ids
        h.row("/old/0").read shouldBe true
        h.row("/old/1").run { number to correction } shouldBe (5.5 to 5.5)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter that moves takes what the source tells at its new link`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val old = Listed("/early", 5.0, name = "Chapter 5: Dawn", details = LOCKED)
        val _ = h.sync(old)
        val id = h.row(old.url).id

        val _ = h.sync(old.copy(url = "/open", language = "fr", details = ChapterDetails(note = "Now open")))

        h.row("/open").id shouldBe id
        type.told(database, "/open") shouldBe ("fr" to ChapterDetails(note = "Now open"))
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter linked by hand takes what the source tells at its new link`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val _ = type.sync(database, Listed("/gone", 1.0, name = "Opening", details = LOCKED))
        val _ = h.sync(Listed("/fresh", 1.0, name = "Arrival", details = ChapterDetails(note = "Now open")))
        val item = h.inspect(h.row("/gone"))

        h.review.link(item, item.candidates.single())

        type.told(database, "/fresh").second shouldBe ChapterDetails(note = "Now open")
    }

    // Only a manga source keeps data of its own on a chapter.
    @Test
    fun `a manga chapter that moves takes the new link's memo`() = runTest {
        Type.MANGA.seed(driver)
        val h = RecoveryHarness(Type.MANGA)
        val old = Listed("/old", 5.0, name = "Chapter 5: Dawn", memo = JsonObject(mapOf("id" to JsonPrimitive("1"))))
        val next = old.copy(url = "/new", memo = JsonObject(mapOf("id" to JsonPrimitive("2"))))
        val _ = h.sync(old)
        val id = h.row("/old").id
        val _ = h.sync(next)

        ChapterRepositoryImpl(database).getChapterById(id)!!.run { url to memo } shouldBe (next.url to next.memo)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a downloaded chapter that moves keeps its title until its file can be renamed`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val _ = h.sync(Listed("/old", 5.0, name = "Chapter 5"))
        val id = h.row("/old").id
        h.copies[id] = VerifiedDownload("storage", "source/title/Chapter 5", "proof")
        val next = Listed("/new", 5.0, name = "Chapter 5: Dawn")

        val _ = h.sync(next)
        h.row("/new").run { this.id to name } shouldBe (id to "Chapter 5")

        val _ = h.sync(next)
        h.row("/new").name shouldBe next.name
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a number a backup supplied goes when the source renumbers the chapter`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val _ = h.sync(Listed("/a", 5.0, name = "Chapter 5"), Listed("/1", 1.0))
        val table = if (type == Type.MANGA) "manga_release_facts" else "novel_release_facts"
        val id = h.row("/a").id
        driver.execute(
            null,
            "INSERT OR REPLACE INTO $table(chapter_id, volume, exact_number, language) VALUES ($id, '1', '5', 'en')",
            0,
        ).await()

        val _ = h.sync(Listed("/a", 6.0, name = "Chapter 6"), Listed("/1", 1.0))

        h.row("/a").run { listOf(exactNumber, volume, language) } shouldBe listOf(null, null, "en")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a hidden chapter that returns at its former link stays hidden`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val (old, other) = listOf(Listed("/a", 1.0), Listed("/other", 3.0))
        val _ = h.sync(old, other)
        val _ = h.sync(old.copy(url = "/b"), other)
        val key = "${type.source}|/b"
        h.hidden.set(setOf(key, "at:17|$key"))
        val _ = h.sync(other)
        val _ = h.sync(old, other)

        h.row("/a").since shouldBe null
        h.hidden.get() shouldBe setOf("${type.source}|/a", "at:17|${type.source}|/a")
    }

    @Test
    fun `restoring settings keeps the hide of a chapter whose link was taken`() {
        val prefs = EmittingPreferenceStore()
        val carry = HiddenChapterCarry(MangaPreferences(prefs), NovelPreferences(prefs))
        val parked = setOf("release:key", "at:17|release:key")
        MangaPreferences(prefs).hiddenChapters().set(parked + "1|/shown")

        carry.restoredMarks(StoredType.MANGA, setOf("1|/other"), emptySet()) shouldBe parked + "1|/other"
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `undo leaves a download fetched since the move and its title in place`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val _ = h.sync(Listed("/old", 5.0, name = "Chapter 5"))
        val _ = h.sync(Listed("/new", 5.0, name = "Chapter 5: Dawn"))
        val row = h.row("/new")
        h.copies[row.id] = VerifiedDownload("storage", "source/title/Chapter 5 Dawn", "proof")

        h.review.undo(h.review.moves().first().single())

        h.row("/old").run { id to name } shouldBe (row.id to "Chapter 5: Dawn")
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter that returns at its own link needs only its written number`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val before = listOf(
            Listed("/a", 91.0, "A", "Chapter 90: Rain"),
            Listed("/b", 5.0, name = "Chapter 5"),
            Listed("/c", 10.5, name = "Side Tale"),
            Listed("/d", 7.0, name = "Nightfall"),
        )
        val stays = Listed("/stays", 1.0)
        val _ = h.sync(*before.toTypedArray(), stays)
        before.forEach { type.markRead(driver, it.url) }
        val ids = before.associate { it.url to h.row(it.url).id }
        val _ = h.sync(stays)

        val _ = h.sync(
            Listed("/a", 92.0, "A", "Chapter 90: Rain"),
            Listed("/b", 5.0, "A", "Chapter 5: Dawn"),
            Listed("/c", 11.5, name = "Side Tale"),
            Listed("/d", 7.0, name = "Dusk"),
            stays,
        )

        val live = h.rows().filter { it.since == null }.associateBy { it.url }
        for (url in listOf("/a", "/b", "/c")) live.getValue(url).run { id to read } shouldBe (ids[url] to true)
        // Nothing written says these two are the same, so the old one waits for the reader.
        live.getValue("/d").run { (id == ids["/d"]) to read } shouldBe (false to false)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter missing for one refresh returns under a new link by its full name`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val (snow, other) = listOf(Listed("/a", 2.0, name = "Chapter 2: Snow"), Listed("/1", 1.0))
        val _ = h.sync(snow, other)
        type.markRead(driver, "/a")
        val id = h.row("/a").id
        val _ = h.sync(other)

        h.sync(snow.copy(url = "/b"), other).newUrls shouldBe emptyList()

        h.rows().filter { it.since == null }.single { it.url == "/b" }.run { this.id to read } shouldBe (id to true)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a returning name that is not the only one stays unread`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val (gone, other) = listOf(Listed("/a", 2.0, "A", "Chapter 2"), Listed("/other", 2.0, "B", "Chapter 2"))
        val _ = h.sync(gone, other)
        type.markRead(driver, "/a")
        val _ = h.sync(other)

        val _ = h.sync(gone.copy(url = "/b", scanlator = "C"), other)

        h.row("/b").read shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `linking to a chapter already started leaves one owner of its files`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val _ = h.sync(Listed("/a", 5.0, "A", "Chapter 5: Rain"), Listed("/1", 1.0))
        val _ = h.sync(Listed("/b", 5.0, "B", "Chapter 5: Hujan"), Listed("/1", 1.0))
        val target = h.row("/b")
        h.progress(target.id, 5)
        val item = h.inspect(h.row("/a"))
        h.review.link(item, h.row("/b"))

        h.ledger.placeholders(type.contentType, listOf(OWNER)) shouldBe setOf(target.id)
        h.rows().single { it.since == null && it.url == "/b" }.progress shouldBe 5L
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `after undoing a wrong match the reader can link the right chapter there`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val _ = h.sync(Listed("/a", 5.0, "A", "Chapter 5"), Listed("/b", 6.0, "A", "Chapter 6"), Listed("/1", 1.0))
        val right = h.row("/b").id
        type.markRead(driver, "/b")
        val found = arrayOf(Listed("/n", 5.0, "A", "Chapter 5"), Listed("/1", 1.0))
        val _ = h.sync(*found)
        h.review.undo(h.review.moves().first().single())
        val _ = h.sync(*found)

        val target = h.rows().single { it.url == "/n" && it.since == null }
        h.review.link(h.inspect(h.row("/b")), target)

        h.rows().single { it.url == "/n" && it.since == null }.run { id to read } shouldBe (right to true)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `the chapter at a link the reader rejected can save its own download`(type: Type) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val _ = h.sync(Listed("/a", 5.0, name = "Chapter 5"), Listed("/1", 1.0))
        type.markRead(driver, "/a")
        val moved = arrayOf(Listed("/b", 5.0, name = "Chapter 5"), Listed("/1", 1.0))
        val _ = h.sync(*moved)
        h.review.undo(h.review.moves().first().single())
        val _ = h.sync(*moved)

        val old = h.row("/a")
        h.ledger.aliases(type.contentType, OWNER)[old.id] shouldBe setOf("/b")
        val store = DownloadReleases(database)
        store.reserved(type.contentType, listOf(OWNER)).single { it.id == old.id }.aliases shouldBe emptyList()
        store.all(type.contentType, listOf(OWNER)).single { it.id == old.id }.aliases shouldBe emptyList()
    }

    @ParameterizedTest
    @CsvSource("MANGA,false", "NOVEL,false", "MANGA,true", "NOVEL,true")
    fun `a chapter returning while storage is unreadable keeps its progress`(type: Type, saved: Boolean) = runTest {
        type.seed(driver)
        val h = RecoveryHarness(type)
        val (gone, stays) = listOf(Listed("/gone", 2.0), Listed("/stays", 1.0))
        val _ = h.sync(gone, stays)
        type.markRead(driver, "/gone")
        val id = h.row("/gone").id
        if (saved) h.copies[id] = VerifiedDownload("storage", "source/title/two", "proof")
        val _ = h.sync(stays)
        h.row("/gone").since shouldNotBe null

        h.storageAvailable = false
        val _ = h.sync(gone, stays)
        h.rows().map { it.id }.size shouldBe 2
        (h.row("/gone").since == null) shouldBe !saved
        h.storageAvailable = true
        val _ = h.sync(gone, stays)

        h.row("/gone").run { Triple(this.id, since, read) } shouldBe Triple(id, null, true)
    }

    @ParameterizedTest
    @CsvSource("storage,true,true", "storage,false,false", "elsewhere,false,true")
    fun `only a move with no file left where it began can be given up`(root: String, gone: Boolean, given: Boolean) =
        runTest {
            Type.MANGA.seed(driver)
            val h = RecoveryHarness(Type.MANGA)
            val _ = h.sync(Listed("/old", 1.0))
            h.queue(h.row("/old"), "/live")
            val disk = mockk<ChapterFiles> { coEvery { missing(any(), any()) } returns gone }
            val row = h.row("/live")

            h.transfers.abandon(checkNotNull(row.recovery), root, disk) shouldBe given

            h.row("/live").pending shouldBe if (given) 0L else 1L
            h.transfers.claims(row.recovery!!).isEmpty() shouldBe given
        }

    // Only a novel is ever synced from part of its list.
    @Test
    fun `part of a list brings an unavailable chapter back at its own link`() = runTest {
        Type.NOVEL.seed(driver)
        val h = RecoveryHarness(Type.NOVEL)
        val (one, two) = listOf(Listed("/1", 1.0), Listed("/2", 2.0))
        val _ = h.sync(two, one)
        Type.NOVEL.markRead(driver, "/2")
        val id = h.row("/2").id
        val _ = h.sync(one)
        h.row("/2").since shouldNotBe null

        val _ = h.syncPart(two)

        h.row("/2").run { id to since } shouldBe (id to null)
        Type.NOVEL.isRead(database, "/2") shouldBe true
    }

    @Test
    fun `part of a list shows another chapter at an unavailable link as unread`() = runTest {
        Type.NOVEL.seed(driver)
        val h = RecoveryHarness(Type.NOVEL)
        val _ = h.sync(Listed("/2", 2.0), Listed("/1", 1.0))
        Type.NOVEL.markRead(driver, "/2")
        val old = h.row("/2").id
        val _ = h.sync(Listed("/1", 1.0))

        val _ = h.syncPart(Listed("/2", 9.0))

        h.rows().single { it.url == "/2" && it.since == null }.run { (id == old) to read } shouldBe (false to false)
        h.rows().single { it.id == old }.run { (since != null) to read } shouldBe (true to true)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a cycle keeps progress at its address without moving an active download`(type: Type) = runTest {
        type.seed(driver, title = "Series")
        val h = RecoveryHarness(type)
        val original = listOf("Rain", "Snow", "Fire").mapIndexed { i, name ->
            Listed("/$i", i + 1.0, name = name)
        }
        val _ = h.sync(*original.toTypedArray())
        type.markRead(driver, "/1")
        h.progress(h.row("/1").id, 37)
        val before = h.rows().associateBy { it.url }
        val shifted = original.mapIndexed { i, row -> row.copy(url = "/${(i + 1) % 3}") }
        h.busy = true
        h.sync(*shifted.toTypedArray()).newUrls shouldBe emptyList()
        h.rows().associate { it.url to it.id } shouldBe before.mapValues { it.value.id }
        h.row("/1").progress shouldBe 37L
        h.row("/1").read shouldBe true
        h.review.moves().first() shouldBe emptyList()
        h.busy = false
        h.sync(*shifted.toTypedArray()).newUrls shouldBe emptyList()
        h.row("/2").progress shouldBe 0L
        val after = h.rows().associateBy { it.url }
        after.mapValues { it.value.name } shouldBe shifted.associate { it.url to it.name }
        after.mapValues { it.value.id } shouldBe before.mapValues { it.value.id }
        after.values.all { it.since == null } shouldBe true
        h.row("/1").progress shouldBe 37L
        h.row("/1").read shouldBe true
        h.review.moves().first() shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `repeated insertions keep the positional link and announce only the new tail`(type: Type) = runTest {
        type.seed(driver, title = "Series")
        val h = RecoveryHarness(type)
        val words = listOf("Rain", "Snow", "Fire")
        fun position(titles: List<String>) = titles.mapIndexed { index, name ->
            Listed("/$index", index + 1.0, name = name)
        }.toTypedArray()
        val _ = h.sync(*position(words))
        type.markRead(driver, "/0")
        val rain = h.row("/0")
        val chapters = listOf("Dawn", "Night", "Dusk", "Clouds")
        chapters.indices.forEach { i ->
            val result = h.sync(*position(chapters.take(i + 1).reversed() + words))
            val tail = "/${words.size + i}"
            delivered(type, result) shouldBe (setOf(tail) to setOf(tail))
            val first = h.row("/0")
            first.id shouldBe rain.id
            first.read shouldBe true
            first.name shouldBe chapters[i]
            first.number shouldBe 1.0
            first.moves shouldBe 0L
            h.row(tail).read shouldBe false
        }
        h.ledger.aliases(type.contentType, OWNER) shouldBe emptyMap()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `inside the known range a changed number stays read and reviewable`(type: Type) = runTest {
        type.seed(driver, title = "Series")
        val h = RecoveryHarness(type)
        val old = Listed("/latest", 5.0, name = "Chapter 5: Dawn")
        val high = Listed("/high", 8.0, name = "Chapter 8")
        val _ = h.sync(high, old)
        type.markRead(driver, old.url)
        val next = old.copy(number = 6.0, name = "Chapter 6: Dawn")
        delivered(type, h.sync(high, next)) shouldBe (emptySet<String>() to emptySet<String>())
        h.row(old.url).read shouldBe true
        h.review.moves().first().single().previousName shouldBe old.name
    }

    private companion object {
        @JvmStatic
        fun archiveTitles() = Type.entries.flatMap { type -> listOf(false, true).map { Arguments.of(type, it) } }

        @JvmStatic
        fun latestLabels() = Type.entries.flatMap { type ->
            listOf(
                "Dawn" to "Chapter 6: Dawn",
                "Chapter 5: Dawn" to "Chapter 6: Dawn",
                "Chapter 5 (Raw)" to "Chapter 6 (Raw)",
                "The War Part 2" to "Chapter 6: The War Part 2",
                "Chapter 5: The War Part 2" to "Chapter 6: The War Part 2",
                "Chapter 5 Part 2" to "Chapter 6 Part 2",
                "Chapter 5 Part 2" to "Chapter 6",
                "Chapter 5" to "Chapter 6 Part 1",
            ).flatMap { (old, next) -> listOf(false, true).map { Arguments.of(type, old, next, it) } }
        }

        @JvmStatic
        fun listings() = Type.entries.flatMap { type -> ListingChange.entries.map { Arguments.of(type, it) } }

        @JvmStatic
        fun changes() = Type.entries.flatMap { type -> Change.entries.map { Arguments.of(type, it) } }

        const val OWNER = 1L
        val LOCKED = ChapterDetails(ContentAccess.Locked, "Early access")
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
