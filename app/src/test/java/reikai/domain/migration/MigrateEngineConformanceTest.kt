package reikai.domain.migration

import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.source.Source
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import mihon.domain.migration.models.MigrationFlag
import mihon.domain.migration.usecases.MigrateMangaUseCase
import mihon.domain.source.interactor.UpdateMangaFromRemote
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.data.novel.NovelChapterSyncRules
import reikai.data.novel.PagedSource
import reikai.domain.category.GetNovelCategories
import reikai.domain.chapter.ChapterCopyMark
import reikai.domain.chapter.ChapterMatch
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.HiddenChapterCarry
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterNumberOverrides
import reikai.domain.chapter.NoChapterTombstones
import reikai.domain.chapter.hiddenChapterKey
import reikai.domain.chapter.hiding
import reikai.domain.chapter.noHiddenCarry
import reikai.domain.character.CarryCharacterSheet
import reikai.domain.character.CharacterSheet
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.character.PortableSheet
import reikai.domain.character.SheetCharacter
import reikai.domain.db.Transactions
import reikai.domain.entry.CarryCustomInfo
import reikai.domain.entry.CoverColors
import reikai.domain.entry.EntryCustomInfo
import reikai.domain.entry.EntryId
import reikai.domain.entry.GetEntryCustomInfo
import reikai.domain.entry.signedKey
import reikai.domain.library.ContentType
import reikai.domain.library.FakeLibraryHiddenRepository
import reikai.domain.library.HideSeries
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaGroupCategories
import reikai.domain.manga.MangaMergeManager
import reikai.domain.manga.MangaPreferences
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelGroupCategories
import reikai.domain.novel.NovelHistoryRepository
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.NovelTrackRepository
import reikai.domain.novel.interactor.GetCustomNovelInfo
import reikai.domain.novel.interactor.MigrateNovelUseCase
import reikai.domain.novel.interactor.SetCustomNovelInfo
import reikai.domain.novel.interactor.UpdateNovel
import reikai.domain.novel.interactor.UpsertNovelTrack
import reikai.domain.novel.model.CustomNovelInfo
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelHistory
import reikai.domain.novel.model.NovelHistoryUpdate
import reikai.domain.novel.model.NovelMigrationFlag
import reikai.domain.novel.model.NovelTrack
import reikai.domain.novel.model.NovelUpdate
import reikai.domain.novel.repository.CustomNovelInfoRepository
import reikai.domain.readinglog.NoReadingLog
import reikai.domain.readinglog.NoReadingPace
import reikai.domain.readinglog.ReadingActivity
import reikai.domain.readinglog.ReadingLogRepository
import reikai.domain.track.source.SourceTrackerDispatcher
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationSwitch
import reikai.domain.translate.carryTranslation
import reikai.novel.download.NovelDownloadManager
import reikai.novel.source.NovelSource
import reikai.novel.source.NovelSourceManager
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.model.History
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.history.repository.HistoryRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetCustomMangaInfo
import tachiyomi.domain.manga.interactor.SetCustomMangaInfo
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.CustomMangaInfoRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.model.Track
import tachiyomi.domain.track.repository.TrackRepository
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import kotlin.time.Instant

/**
 * The one pin on the two migrate engines, Mihon's MigrateMangaUseCase and its novel twin: each case
 * runs both through the same harness, so a rule cannot hold on one type and drift on the other.
 * The harness fakes storage in memory and reads back what landed, rather than which call was made.
 */
class MigrateEngineConformanceTest {
    @Test
    fun `a listed upload wins an activity tie before a read unavailable copy`() {
        fun upload(id: Long, read: Boolean) = MigrationChapter(
            id, "/$id", "Chapter 1", 1.0, ChapterMatch.Empty, read, false, Instant.fromEpochMilliseconds(id),
            emptyList(), "en",
        )
        val result = matchedSourceChapters(
            listOf(upload(1, true), upload(2, false)),
            listOf(upload(3, false)),
            listed = setOf(2L),
        ).single()
        result.from.id shouldBe 2L
        result.read shouldBe true
        result.unique shouldBe false
    }

    // Guards

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `migrating an entry onto itself fails the row`(engine: MigrateEngine) = runTest {
        val outcome = engine.migrate(Setup(), replace = true, targetId = SOURCE)

        outcome.error.shouldBeInstanceOf<IllegalStateException>()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `migrating an entry onto itself writes nothing`(engine: MigrateEngine) = runTest {
        val outcome = engine.migrate(Setup(), replace = true, targetId = SOURCE)

        outcome.swap shouldBe null
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a missing target source fails the row even when the refresh is skipped`(engine: MigrateEngine) = runTest {
        val outcome = engine.migrate(Setup(targetSourceMissing = true), replace = true)

        outcome.error.shouldBeInstanceOf<IllegalStateException>()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a failed target refresh fails the row`(engine: MigrateEngine) = runTest {
        // Each harness source fails its refresh, so letting the refresh run is what breaks it.
        val outcome = engine.migrate(Setup(), replace = true, skipTargetRefresh = false)

        outcome.error.shouldBeInstanceOf<Injected>()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a target with no chapters fails the row and keeps the original and its downloads`(
        engine: MigrateEngine,
    ) = runTest {
        val outcome = engine.migrate(
            Setup(targetChapters = emptyList()),
            replace = true,
            flags = setOf(Flag.REMOVE_DOWNLOAD),
        )

        outcome.error.shouldBeInstanceOf<NoChaptersException>()
        outcome.swap shouldBe null
        outcome.downloadsDeleted shouldBe emptyList()
    }

    @Test
    fun `a novel migration to an empty paged target preserves the original and its downloads`() = runTest {
        val source = PagedSource(emptyList(), otherPages = mapOf("2" to emptyList()))

        val outcome = NovelEngine(source).migrate(
            Setup(targetChapters = emptyList()),
            replace = true,
            flags = setOf(Flag.REMOVE_DOWNLOAD),
            skipTargetRefresh = false,
        )

        outcome.error.shouldBeInstanceOf<NoChaptersException>()
        outcome.swap shouldBe null
        outcome.downloadsDeleted shouldBe emptyList()
    }

    // The favorite swap

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a replace swaps both entries in one write`(engine: MigrateEngine) = runTest {
        engine.migrate(Setup(), replace = true).swap?.map { it.id to it.favorite } shouldBe
            listOf(SOURCE to false, TARGET to true)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a replace carries the source's library date onto the target`(engine: MigrateEngine) = runTest {
        engine.migrate(Setup(), replace = true).targetSwap?.favoriteAt shouldBe SOURCE_ADDED
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a copy stamps the target as added now`(engine: MigrateEngine) = runTest {
        engine.migrate(Setup(), replace = false).targetSwap?.favoriteAt shouldNotBe SOURCE_ADDED
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a copy leaves the source favorited`(engine: MigrateEngine) = runTest {
        engine.migrate(Setup(), replace = false).swap?.map { it.id } shouldBe listOf(TARGET)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a failed favorite swap fails the row and keeps the original downloads`(engine: MigrateEngine) = runTest {
        val outcome = engine.migrate(Setup(swapFails = true), replace = true, flags = setOf(Flag.REMOVE_DOWNLOAD))

        outcome.error.shouldBeInstanceOf<IllegalStateException>()
        outcome.downloadsDeleted shouldBe emptyList()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `the chapter and viewer flags move onto the target`(engine: MigrateEngine) = runTest {
        val target = engine.migrate(Setup(chapterFlags = 42L, viewerFlags = 7L), replace = false).targetSwap

        (target?.chapterFlags to target?.viewerFlags) shouldBe (42L to 7L)
    }

    // The target takes the source's translate switch, which a chapter of it being translated must hear of
    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `the target's translate switch is announced once the swap lands, and never by one that failed`(
        engine: MigrateEngine,
    ) = runTest {
        val announced = mutableListOf<EntryId?>()
        val listening = launch(UnconfinedTestDispatcher(testScheduler)) {
            TranslationSwitch.switched.collect { announced += it }
        }

        val _ = engine.migrate(Setup(swapFails = true), replace = true)
        val afterFailing = announced.toList()
        val _ = engine.migrate(Setup(), replace = true)
        listening.cancel()

        (afterFailing to announced) shouldBe (emptyList<EntryId?>() to listOf(engine.entryId(TARGET)))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `the notes flag carries the source's notes`(engine: MigrateEngine) = runTest {
        val outcome = engine.migrate(Setup(notes = "my note"), replace = false, flags = setOf(Flag.NOTES))

        outcome.targetSwap?.notes shouldBe "my note"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a blank source note leaves the target note alone even with the notes flag`(engine: MigrateEngine) = runTest {
        val outcome = engine.migrate(Setup(notes = " \t"), replace = true, flags = setOf(Flag.NOTES))

        checkNotNull(outcome.targetSwap).notes shouldBe null
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `without the notes flag the note stays behind`(engine: MigrateEngine) = runTest {
        engine.migrate(Setup(notes = "my note"), replace = false).targetSwap?.notes shouldBe null
    }

    @ParameterizedTest(name = "{0} with notes {1}")
    @MethodSource("enginesWithNotes")
    fun `the notes option carries the character sheet onto the target`(engine: MigrateEngine, notes: Boolean) =
        runTest {
            val flags = if (notes) setOf(Flag.NOTES) else emptySet()

            val outcome = engine.migrate(Setup(), replace = true, flags = flags)

            outcome.sheetCarries shouldBe listOf(TARGET to SHEET.toPortable()).takeIf { notes }.orEmpty()
        }

    @ParameterizedTest(name = "{0} with notes {1}")
    @MethodSource("enginesWithNotes")
    fun `the notes option carries the translation glossary and settings onto the target`(
        engine: MigrateEngine,
        notes: Boolean,
    ) = runTest {
        val flags = if (notes) setOf(Flag.NOTES) else emptySet()

        val outcome = engine.migrate(Setup(), replace = true, flags = flags)

        outcome.targetTranslation shouldBe
            ((listOf(TERM) to TRANSLATION).takeIf { notes } ?: (emptyList<GlossaryTerm>() to null))
    }

    // The merge group

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a replace moves the target into the source's place in its group`(engine: MigrateEngine) = runTest {
        engine.migrate(Setup(group = longArrayOf(SOURCE, 7L)), replace = true).groupWrites shouldBe
            listOf("replace $SOURCE->$TARGET")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a copy of a grouped entry adds the target to the group`(engine: MigrateEngine) = runTest {
        engine.migrate(Setup(group = longArrayOf(SOURCE, 7L)), replace = false).groupWrites shouldBe
            listOf("merge [$SOURCE, 7, $TARGET]")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a copy of an ungrouped entry groups nothing`(engine: MigrateEngine) = runTest {
        engine.migrate(Setup(group = longArrayOf(SOURCE)), replace = false).groupWrites shouldBe emptyList()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `without the category option a target joining a group takes the group's categories`(engine: MigrateEngine) =
        runTest {
            val setup = Setup(group = longArrayOf(SOURCE, 7L), categories = mapOf(SOURCE to listOf(5L)))

            engine.migrate(setup, replace = false).categoryWrites shouldBe mapOf(TARGET to listOf(5L))
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `the category option files the target in the source's categories`(engine: MigrateEngine) = runTest {
        val setup = Setup(group = longArrayOf(SOURCE), categories = mapOf(SOURCE to listOf(5L)))

        engine.migrate(setup, replace = true, flags = setOf(Flag.CATEGORY)).categoryWrites shouldBe
            mapOf(TARGET to listOf(5L))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `the category option files a target already grouped together with its group`(engine: MigrateEngine) =
        runTest {
            val setup = Setup(
                group = longArrayOf(SOURCE),
                targetGroup = longArrayOf(TARGET, 7L),
                categories = mapOf(SOURCE to listOf(5L), TARGET to listOf(9L), 7L to listOf(9L)),
            )

            engine.migrate(setup, replace = true, flags = setOf(Flag.CATEGORY)).categoryWrites shouldBe
                mapOf(TARGET to listOf(5L), 7L to listOf(5L))
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `without the category option an ungrouped target is filed nowhere`(engine: MigrateEngine) = runTest {
        val setup = Setup(group = longArrayOf(SOURCE), categories = mapOf(SOURCE to listOf(5L)))

        engine.migrate(setup, replace = true).categoryWrites shouldBe emptyMap()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `the glossary carry, the group rewrite and the swap share one transaction, swap last`(
        engine: MigrateEngine,
    ) = runTest {
        // Two transactions let a cancelled batch commit the swap and never reach the rewrite; swap
        // first and the departing member is unfavorited before the group dissolves. A carry outside
        // leaves a failed swap's target with the source's glossary.
        val outcome = engine.migrate(
            Setup(group = longArrayOf(SOURCE, 7L)),
            replace = true,
            flags = setOf(Flag.NOTES),
        )

        outcome.writeOrder shouldBe listOf("glossary in tx", "replace $SOURCE->$TARGET in tx", "swap in tx")
        outcome.transactionsCompleted shouldBe 1
    }

    // A write that catches its own failure still rolls the transaction back, which plain run() does in silence.
    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a migration whose transaction rolled back in silence fails the row`(engine: MigrateEngine) = runTest {
        engine.migrate(Setup(group = longArrayOf(SOURCE, 7L), rollsBackSilently = true), replace = true).error
            .shouldBeInstanceOf<IllegalStateException>()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a failing swap rolls back the transaction that moved the group`(engine: MigrateEngine) = runTest {
        val outcome = engine.migrate(Setup(group = longArrayOf(SOURCE, 7L), swapFails = true), replace = true)

        (outcome.transactionsEntered to outcome.transactionsCompleted) shouldBe (1 to 0)
    }

    // The chapter carry

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a unique chapter transfers when one edition adds a subtitle`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 12.0, read = true, bookmark = true, name = "Chapter 12: Home")),
            targetChapters = listOf(Ch(10, 12.0, name = "Ch. 12")),
        )
        val row = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).targetChapters.single()
        row.read shouldBe true
        row.bookmark shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `two agreeing numbers carry activity when every caption is translated`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(
                Ch(1, 1.0, read = true, bookmark = true, dateFetch = 123, name = "Chapter 1: Rain"),
                Ch(2, 2.0, name = "Chapter 2: Dawn"),
            ),
            targetChapters = listOf(Ch(11, 1.0, name = "Capitulo 1: Lluvia"), Ch(12, 2.0, name = "Capitulo 2: Alba")),
            sourceLanguage = "en",
            targetLanguage = "es",
            history = listOf(Hist(1, 200, 60)),
        )
        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))
        outcome.error shouldBe null
        outcome.targetChapters.first { it.id == 11L } shouldBe
            setup.targetChapters.first().copy(read = true, bookmark = true, dateFetch = 123)
        outcome.targetHistory shouldBe listOf(Hist(11, 200, 60))
        outcome.sessionMoves shouldBe mapOf(1L to 11L, 2L to 12L)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `punctuation and translation changes on aligned chapter lists preserve activity`(engine: MigrateEngine) =
        runTest {
            val source = listOf(
                Ch(1, 5.0, name = "Chapter 5 Title"),
                Ch(2, 6.0, name = "Chapter 6: The Owl’s Nest"),
                Ch(3, 7.0, name = "Chapter 7: Return!"),
                Ch(4, 8.0, name = "Chapter 8: Reunited"),
            ).map { it.copy(read = true, bookmark = true) }
            val target = listOf(
                Ch(11, 5.0, name = "Chapter 5: Title"),
                Ch(12, 6.0, name = "Chapter 6: The Owl's Nest"),
                Ch(13, 7.0, name = "Chapter 7: Return"),
                Ch(14, 8.0, name = "Chapter 8: Together again"),
            )
            val setup = Setup(sourceChapters = source, targetChapters = target)
            val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))

            outcome.error shouldBe null
            outcome.targetChapters.filter { it.read && it.bookmark }.map { it.id } shouldBe target.map { it.id }
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `an exact unread upload keeps its own activity and the aligned read flag`(engine: MigrateEngine) = runTest {
        val read = Ch(1, 1.0, read = true, name = "Chapter 1", groups = listOf("A"))
        val exact = read.copy(id = 2, read = false, bookmark = true, dateFetch = 123, groups = listOf("B"))
        val title = Ch(4, 2.0, name = "Chapter 2: Rain")
        val setup = Setup(
            sourceChapters = listOf(read, exact, Ch(3, 2.0, read = true, bookmark = true, name = "Chapter 2"), title),
            targetChapters = listOf(exact.copy(id = 11, bookmark = false, dateFetch = 0), title.copy(id = 12)),
            history = listOf(Hist(1, 500, 10), Hist(2, 600, 20)),
        )
        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))
        outcome.error shouldBe null
        outcome.targetHistory shouldBe listOf(Hist(11, 600, 20))
        outcome.targetChapters.sortedBy { it.id }.map { Triple(it.read, it.bookmark, it.dateFetch) } shouldBe
            listOf(Triple(true, true, 123L), Triple(true, false, 0L))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `tied original uploads supply activity from the read copy first`(engine: MigrateEngine) = runTest {
        val source = (1L..50L).flatMap {
            val first = Ch(it, it.toDouble(), name = "Chapter $it: Morning")
            listOf(first, first.copy(id = it + 100L, read = it < 50, bookmark = true, dateFetch = 123))
        }
        val target = (1L..50L).map { Ch(it + 200L, it.toDouble(), name = "Chapter $it: Matin") }
        val setup = Setup(
            sourceChapters = source,
            targetChapters = target,
            sourceLanguage = "en",
            targetLanguage = "fr",
            history = listOf(Hist(101, readAt = 200, duration = 60)),
            hidden = listOf(Hide(101, at = 5)),
        )

        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))

        outcome.error shouldBe null
        outcome.targetChapters.sortedBy { it.id } shouldBe target.map {
            if (it.number < 50) it.copy(read = true, bookmark = true, dateFetch = 123) else it
        }
        outcome.targetHistory shouldBe listOf(Hist(201, 200, 60))
        outcome.sessionMoves shouldBe (1L..50L).associate { (if (it < 50) it + 100 else it) to it + 200 }
        outcome.hidden.filter { "2|u" in it } shouldBe emptyList()
    }

    /** Updates lists what was fetched after the series was added, so a later date reads as a new release. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `every upload of a chapter the series had is as old as that chapter`(engine: MigrateEngine) = runTest {
        val source = listOf(
            Ch(1, 1.0, read = true, dateFetch = 100, name = "Chapter 1"),
            Ch(2, 2.0, dateFetch = 200, name = "Chapter 2"),
        )
        val target = listOf(
            Ch(11, 1.0, dateFetch = 900, groups = listOf("A")),
            Ch(12, 1.0, dateFetch = 900, groups = listOf("B")),
            Ch(13, 2.0, dateFetch = 900, groups = listOf("A")),
            Ch(14, 2.0, dateFetch = 900, groups = listOf("B")),
            Ch(15, 2.0, dateFetch = 900, match = ChapterMatch(explicitUnread = true)),
            Ch(16, 3.0, dateFetch = 900),
        )
        val outcome = engine.migrate(
            Setup(sourceChapters = source, targetChapters = target),
            replace = true,
            flags = setOf(Flag.CHAPTER),
        )
        outcome.error shouldBe null
        outcome.targetChapters.sortedBy { it.id }.map { it.read to it.dateFetch } shouldBe
            listOf(true to 100L, true to 100L, false to 200L, false to 200L, false to 200L, false to 900L)
    }

    /** Only the clear match takes the hide. An older copy beside it, not hidden, would show the merged row again. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `the extra upload of a hidden chapter does not look older than the hide`(engine: MigrateEngine) = runTest {
        val outcome = engine.migrate(
            Setup(
                sourceChapters = listOf(Ch(1, 1.0, dateFetch = 100, groups = listOf("A"))),
                targetChapters = listOf(
                    Ch(11, 1.0, dateFetch = 900, groups = listOf("A")),
                    Ch(12, 1.0, dateFetch = 900, groups = listOf("B")),
                ),
                hidden = listOf(Hide(1, at = 500)),
            ),
            replace = true,
            flags = setOf(Flag.CHAPTER),
        )
        outcome.error shouldBe null
        outcome.targetChapters.sortedBy { it.id }.map { it.dateFetch } shouldBe listOf(100L, 900L)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `translated uploads share read flags but only one receives activity`(engine: MigrateEngine) =
        runTest {
            val source = (1L..50L).map {
                Ch(it, it.toDouble(), read = true, bookmark = true, dateFetch = 123, name = "Chapter $it: Morning")
            }
            val target = source.flatMap {
                val first = Ch(it.id + 100L, it.number, name = "Chapter ${it.id}: Matin")
                listOf(first, first.copy(id = it.id + 200L))
            }
            val setup = Setup(
                sourceChapters = source,
                targetChapters = target,
                sourceLanguage = "en",
                targetLanguage = "fr",
                history = listOf(Hist(1, readAt = 200, duration = 60)),
                marks = mapOf(1L to CopyMark.KeepSeparate),
                hidden = listOf(Hide(1, at = 5)),
            )

            val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))

            outcome.error shouldBe null
            outcome.targetChapters.sortedBy { it.id } shouldBe target.map {
                if (it.id < 200) it.copy(read = true, bookmark = true, dateFetch = 123) else it.copy(read = true)
            }.sortedBy { it.id }
            outcome.targetHistory shouldBe listOf(Hist(101, 200, 60))
            outcome.targetMarks shouldBe emptyMap()
            outcome.sessionMoves shouldBe (1L..50L).associateWith { it + 100 }
            outcome.hidden.filter { "2|u" in it } shouldBe emptyList()
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `written numbers carry read marks when captions trade places`(engine: MigrateEngine) = runTest {
        val source = (1L..4L).map { Ch(it, it.toDouble(), read = true, name = "Chapter $it: Day $it") }
        val target = source.map { it.copy(id = 10 + it.id, read = false) }.toMutableList()
        target[2] = target[2].copy(name = "Chapter 3: Day 4")
        target[3] = target[3].copy(name = "Chapter 4: Day 3")
        val setup = Setup(sourceChapters = source, targetChapters = target)

        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))
        outcome.targetChapters.filter { it.read }.map { it.id } shouldBe listOf(11L, 12L, 13L, 14L)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `copies share read marks by number when captions trade places`(engine: MigrateEngine) = runTest {
        val source = (1L..4L).flatMap { n ->
            val row = Ch(n, n.toDouble(), name = "Chapter $n: Day $n")
            listOf(row, row.copy(id = 100 + n, read = n <= 3))
        }
        val target = (1L..4L).map { n ->
            Ch(10 + n, n.toDouble(), name = "Chapter $n: Day ${if (n <= 2) n else 7 - n}")
        }
        val setup = Setup(sourceChapters = source, targetChapters = target)
        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))
        outcome.targetChapters.filter { it.read }.map { it.id } shouldBe listOf(11L, 12L, 13L)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a standalone oneshot carries progress`(engine: MigrateEngine) = runTest {
        checkNamedMigration(engine, listOf(Ch(1, -1.0, name = "Oneshot")))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `unique titles survive different supplied positions`(engine: MigrateEngine) = runTest {
        val titles = listOf(Ch(1, 1.0, name = "Rain"), Ch(2, 2.0, name = "Snow"), Ch(3, 3.0, name = "Fire"))
        checkNamedMigration(engine, titles, titles.map { it.copy(number = it.number + 1) })
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a clean numbered run carries its prologue and afterword`(engine: MigrateEngine) = runTest {
        checkNamedMigration(
            engine,
            listOf(Ch(1, 0.0, name = "Prologue"), Ch(2, 1.0), Ch(3, 2.0), Ch(4, 3.0, name = "Afterword")),
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `missing half the list does not contradict the chapters that remain`(engine: MigrateEngine) = runTest {
        val original = listOf(Ch(1, 1.0), Ch(2, 2.0), Ch(3, 3.0), Ch(4, 4.0, name = "Afterword"))
        checkNamedMigration(engine, original, original.takeLast(2))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `one matching title balances one conflict but cannot outweigh two`(engine: MigrateEngine) = runTest {
        val title = Ch(1, -1.0, name = "Afterword", read = true, bookmark = true)
        for (count in 1..2) {
            val chapters = (1..count).map { Ch(it + 1L, it.toDouble(), name = "Volume 1 Chapter $it") }
            val setup = Setup(
                sourceChapters = chapters + title,
                targetChapters =
                chapters.map { it.copy(id = it.id + 10, name = "Volume 2 Chapter ${it.number.toInt()}") } +
                    title.copy(id = 11, read = false, bookmark = false),
                history = listOf(Hist(title.id, 200, 10)),
            )
            val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))
            outcome.error shouldBe null
            val afterword = outcome.targetChapters.single { it.id == 11L }
            afterword.read shouldBe (count == 1)
            afterword.bookmark shouldBe (count == 1)
            outcome.targetHistory shouldBe if (count == 1) listOf(Hist(11, 200, 10)) else emptyList()
        }
    }

    private suspend fun checkNamedMigration(engine: MigrateEngine, before: List<Ch>, after: List<Ch> = before) {
        val setup = Setup(
            sourceChapters = before.map { it.copy(read = true, bookmark = true) },
            targetChapters = after.map { it.copy(id = it.id + 10) },
            history = before.map { Hist(it.id, 200, 10) },
        )
        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))
        outcome.error shouldBe null
        outcome.targetChapters.filter { it.read && it.bookmark }.map { it.id } shouldBe after.map { it.id + 10 }
        outcome.targetHistory shouldBe after.map { Hist(it.id + 10, 200, 10) }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `an unnumbered title must identify one release on each side`(engine: MigrateEngine) = runTest {
        val source = listOf("The Glass Castle", "The Crossing", "The Crossing", "Homecoming").mapIndexed { i, name ->
            Ch(i + 1L, -1.0, name = name, read = true, bookmark = true)
        }
        val target = listOf("The Glass Castle", "The Crossing", "Homecoming", "Homecoming").mapIndexed { i, name ->
            Ch(i + 11L, -1.0, name = name)
        }
        val setup = Setup(sourceChapters = source, targetChapters = target)
        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))

        outcome.error shouldBe null
        outcome.targetChapters.filter { it.read || it.bookmark }.map { it.id } shouldBe listOf(11L)
        outcome.targetChapters.first().let { it.read && it.bookmark } shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `volume labels fractions and corrections can identify the same release`(engine: MigrateEngine) = runTest {
        val corrected = ChapterMatch(corrected = true)
        val source = listOf(
            Ch(1, 5.0, name = "Vol. 1 Ch. 5"),
            Ch(2, 5.5, name = "Chapter 5.5"),
            Ch(3, 6.5, name = "Chapter 6.5"),
            Ch(4, 7.0, name = "Chapter 70: Home", match = corrected),
            Ch(5, 8.0, name = "Chapter 8"),
            Ch(6, 9.0, name = "Chapter 9: A Special Day"),
        ).map { it.copy(read = true, bookmark = true) }
        val target = listOf(
            Ch(11, 5.0, name = "Volume 1 Chapter 5"),
            Ch(12, 5.5, name = "Ch. 5.5"),
            Ch(13, 6.5, name = "Chapter 6.5: Home"),
            Ch(14, 7.0, name = "Ch. 7: Home"),
            Ch(15, 8.0, name = "Chapter 80", match = corrected),
            Ch(16, 9.0, name = "Chapter 9"),
        )
        val setup = Setup(sourceChapters = source, targetChapters = target)
        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))

        outcome.error shouldBe null
        outcome.targetChapters.filter { it.read && it.bookmark }.map { it.id } shouldBe target.map { it.id }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a bare chapter cannot donate activity to extras or conflicting editions`(engine: MigrateEngine) = runTest {
        val corrected = ChapterMatch(corrected = true)
        val source = listOf(
            Ch(1, 5.0, name = "Chapter 5"),
            Ch(2, 6.0, name = "Chapter 6"),
            Ch(3, 7.0, name = "Chapter 7"),
            Ch(4, 8.5, name = "Ch. 8.5: Bridge"),
            Ch(5, 9.0, name = "Chapter 90: Bridge", match = corrected),
            Ch(6, 10.0, name = "Vol. 1 Ch. 100", match = corrected),
            Ch(7, 11.0, name = "Chapter 110 Part 1", match = corrected),
            Ch(8, 12.0, name = "Chapter 120a", match = corrected),
        ).map { it.copy(read = true, bookmark = true) }
        val target = listOf(
            Ch(11, 5.0, name = "Chapter 5: Bonus Art"),
            Ch(12, 6.0, name = "Chapter 6: 番外"),
            Ch(13, 7.0, name = "Chapter 7: Side Story Home"),
            Ch(14, 8.5, name = "Chapter 8.5: Home"),
            Ch(15, 9.0, name = "Chapter 9: Home"),
            Ch(16, 10.0, name = "Volume 2 Chapter 10"),
            Ch(17, 11.0, name = "Chapter 11"),
            Ch(18, 12.0, name = "Chapter 12"),
        )
        val setup = Setup(sourceChapters = source, targetChapters = target)
        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))

        outcome.error shouldBe null
        outcome.targetChapters shouldBe target
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a later read chapter leaves deliberate gaps and target-only releases unread`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0, read = true), Ch(2, 2.0), Ch(3, 3.0, read = true)),
            targetChapters = listOf(Ch(10, 1.5), Ch(11, 2.0), Ch(12, 3.0)),
        )

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).targetChapters.filter { it.read }
            .map { it.id } shouldBe listOf(12L)
    }

    /** A join was between two exact chapters, and the target's one of that number may be another. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a replace carries what the user split and not what they joined`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = (1L..5L).map { Ch(it, it.toDouble()) },
            targetChapters = (1L..5L).map { Ch(it + 10, it.toDouble()) },
            marks = mapOf(
                1L to CopyMark.Group(7L),
                2L to CopyMark.KeepSeparate,
                3L to CopyMark.Group(7L, isApart = true),
                4L to CopyMark.NeverSkip,
                5L to CopyMark.KeepSeparate,
                15L to CopyMark.NeverSkip,
            ),
        )

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).targetMarks shouldBe mapOf(
            "u12" to CopyMark.KeepSeparate,
            "u13" to CopyMark.KeepSeparate,
            "u14" to CopyMark.NeverSkip,
            "u15" to CopyMark.NeverSkip,
        )
        engine.migrate(setup, replace = false, flags = setOf(Flag.CHAPTER)).targetMarks shouldBe
            mapOf("u15" to CopyMark.NeverSkip)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a number two chapters of either entry share carries no mark`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 5.0), Ch(2, 6.0), Ch(3, 6.0)),
            targetChapters = listOf(Ch(10, 5.0), Ch(11, 5.0), Ch(12, 6.0)),
            marks = mapOf(1L to CopyMark.KeepSeparate, 2L to CopyMark.KeepSeparate),
        )

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).targetMarks shouldBe emptyMap()
    }

    /** With the old fetch date alone the new copy would read as one the user had seen, and bring the chapter back. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a hidden chapter stays hidden on the target, dated as it was`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0), Ch(2, 2.0), Ch(3, 3.0), Ch(4, -1.0)),
            targetChapters = listOf(Ch(11, 1.0), Ch(12, 2.0), Ch(13, 3.0), Ch(14, -1.0)),
            hidden = listOf(Hide(1L, at = 5L), Hide(2L, at = null), Hide(4L, at = 5L)),
        )
        val from = setOf("at:5|1|u1", "1|u1", "1|u2", "at:5|1|u4", "1|u4")

        listOf(true, false).forEach { replace ->
            withClue("replace=$replace") {
                engine.migrate(setup, replace, setOf(Flag.CHAPTER)).hidden shouldBe
                    from + setOf("at:5|2|u11", "2|u11", "2|u12")
                engine.migrate(setup, replace).hidden shouldBe from
            }
        }
    }

    /** One left in view says the user still wanted that number, and the target's own hide is not the source's to undo. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a number still in view on the source hides nothing on the target`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0), Ch(2, 1.0), Ch(3, 3.0)),
            targetChapters = listOf(Ch(11, 1.0), Ch(13, 3.0)),
            hidden = listOf(Hide(1L, at = 5L), Hide(13L, at = 9L)),
        )

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).hidden shouldBe
            setOf("at:5|1|u1", "1|u1", "at:9|2|u13", "2|u13")
    }

    // A source's own number is a widened float, one read from a name a double: both are 10.1
    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a fractional number matches whichever way each source gave it`(engine: MigrateEngine) = runTest {
        val widened = 10.1f.toDouble()
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 10.1, read = true, bookmark = true, dateFetch = 1234)),
            targetChapters = listOf(Ch(10, widened)),
        )

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).targetChapters.single() shouldBe
            Ch(10, widened, read = true, bookmark = true, dateFetch = 1234)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a fractional upload tie carries the read copy's activity once`(engine: MigrateEngine) =
        runTest {
            val setup = Setup(
                sourceChapters = listOf(Ch(1, 10.1), Ch(2, 10.1, read = true, bookmark = true, dateFetch = 123)),
                targetChapters = listOf(Ch(10, 10.1f.toDouble())),
                history = listOf(Hist(2, 200, 10)),
            )

            val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))
            outcome.targetChapters.single() shouldBe
                Ch(10, 10.1f.toDouble(), read = true, bookmark = true, dateFetch = 123)
            outcome.targetHistory shouldBe listOf(Hist(10, 200, 10))
            outcome.sessionMoves shouldBe mapOf(2L to 10L)
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `with nothing read in the source nothing is swept to read`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0, bookmark = true)),
            targetChapters = listOf(Ch(10, 1.0), Ch(11, 2.0)),
        )

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).targetChapters.none { it.read } shouldBe
            true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a matched chapter takes the source's bookmark and fetch date`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0, bookmark = true, dateFetch = 1234)),
            targetChapters = listOf(Ch(10, 1.0, dateFetch = 9999)),
        )

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).targetChapters.single() shouldBe
            Ch(10, 1.0, bookmark = true, dateFetch = 1234)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a read target chapter is never un-read`(engine: MigrateEngine) = runTest {
        val setup = Setup(sourceChapters = listOf(Ch(1, 1.0)), targetChapters = listOf(Ch(10, 1.0, read = true)))

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).targetChapters.single().read shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `an unrecognised target chapter number is left alone`(engine: MigrateEngine) = runTest {
        val setup = Setup(sourceChapters = listOf(Ch(1, 1.0, read = true)), targetChapters = listOf(Ch(10, -1.0)))

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).targetChapters.single() shouldBe
            Ch(10, -1.0)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `source positions never displace the target edition's own positions`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0, position = 15), Ch(2, 2.0, position = 90)),
            targetChapters = listOf(Ch(10, 1.0, position = 80), Ch(11, 2.0, position = 2)),
        )

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).targetChapters.map { it.position } shouldBe
            listOf(80L, 2L)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `an uninstalled source's remembered language still matches the target`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceUninstalled = true,
            sourceLanguage = "en",
            targetLanguage = "en",
            sourceChapters = listOf(Ch(1, 1.0, read = true)),
            targetChapters = listOf(Ch(11, 1.0)),
        )
        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))

        outcome.error shouldBe null
        outcome.targetChapters.single().read shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `release language wins over conflicting source languages`(engine: MigrateEngine) = runTest {
        val french = ChapterMatch(language = "fr")
        val setup = Setup(
            sourceLanguage = "en",
            targetLanguage = "ja",
            sourceChapters = listOf(Ch(1, 1.0, read = true), Ch(2, 2.0, read = true, match = french)),
            targetChapters = listOf(Ch(11, 1.0), Ch(12, 2.0, match = french)),
        )
        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))

        outcome.error shouldBe null
        outcome.targetChapters.filter { it.read }.map { it.id } shouldBe listOf(12L)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `conflicting labels cannot donate history progress bookmarks or a hide`(engine: MigrateEngine) = runTest {
        val source = listOf(
            Ch(1, 1.0, match = ChapterMatch(volume = "1")),
            Ch(2, 1.5, name = "Chapter 1.5a"),
            Ch(3, 19.1, name = "Chapter 19a"),
            Ch(4, 2.0, match = ChapterMatch(language = "en")),
            Ch(5, 3.0, match = ChapterMatch(coverage = "3:3:1:2")),
            Ch(6, 4.0, name = "Chapter 4 The Bridge"),
            Ch(7, 5.0, match = ChapterMatch(exactNumber = "5a")),
            Ch(8, 6.0, name = "Afterword"),
        ).map { it.copy(read = true, bookmark = true, position = 12, dateFetch = 100) }
        val target = listOf(
            Ch(11, 1.0, match = ChapterMatch(volume = "2")),
            Ch(12, 1.5, name = "Chapter 1.5b"),
            Ch(13, 19.1),
            Ch(14, 2.0, match = ChapterMatch(language = "ja")),
            Ch(15, 3.0),
            Ch(16, 4.0, name = "Chapter 4 Home"),
            Ch(17, 5.0, match = ChapterMatch(exactNumber = "5b")),
            Ch(18, 6.0, name = "Afterword"),
        )
        val setup = Setup(
            sourceChapters = source,
            targetChapters = target,
            history = source.map { Hist(it.id, readAt = 200, duration = 10) },
            hidden = source.map { Hide(it.id, at = 5L) },
            marks = source.associate { it.id to CopyMark.KeepSeparate },
        )

        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))

        outcome.error shouldBe null
        outcome.targetChapters shouldBe target.map { if (it.id == 16L) it.copy(read = true) else it }
        outcome.targetHistory shouldBe emptyList()
        outcome.targetMarks shouldBe emptyMap()
        outcome.sessionMoves shouldBe emptyMap()
        outcome.hidden.filter { "2|u" in it } shouldBe emptyList()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `an explicit unread and existing bookmark survive a matched transfer`(engine: MigrateEngine) = runTest {
        val target = Ch(11, 1.0, bookmark = true, match = ChapterMatch(explicitUnread = true))
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0, read = true, dateFetch = 500)),
            targetChapters = listOf(target),
        )

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))
            .targetChapters.single() shouldBe target.copy(dateFetch = 500)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a failed chapter carry fails the row before the library changes`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0, read = true)),
            targetChapters = listOf(Ch(10, 1.0)),
            carryWriteFails = true,
        )

        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))

        ((outcome.error != null) to outcome.swap) shouldBe (true to null)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `the chapter flag carries each matched chapter's reading history`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0, read = true), Ch(2, 2.0, read = true)),
            targetChapters = listOf(Ch(10, 1.0), Ch(11, 3.0)),
            history = listOf(Hist(1, readAt = 500, duration = 60), Hist(2, readAt = 700, duration = 5)),
        )

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).targetHistory shouldBe
            listOf(Hist(10, readAt = 500, duration = 60))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a clear during migration drops stale history without discarding chapter progress`(engine: MigrateEngine) =
        runTest {
            val setup = Setup(
                sourceChapters = listOf(Ch(1, 1.0, read = true)),
                targetChapters = listOf(Ch(10, 1.0)),
                history = listOf(Hist(1, readAt = 500, duration = 60)),
                clearDuringHistoryRead = true,
            )

            val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))

            outcome.error shouldBe null
            outcome.targetHistory shouldBe emptyList()
            outcome.sessionMoves shouldBe emptyMap()
            outcome.targetChapters.single().read shouldBe true
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `without the chapter flag reading history stays behind`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0, read = true)),
            targetChapters = listOf(Ch(10, 1.0)),
            history = listOf(Hist(1, readAt = 500, duration = 60)),
        )

        engine.migrate(setup, replace = true).targetHistory shouldBe emptyList()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `the chapter flag copies each matched chapter's reading sessions`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0, read = true), Ch(2, 2.0, read = true)),
            targetChapters = listOf(Ch(10, 1.0), Ch(11, 3.0)),
        )

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).sessionMoves shouldBe mapOf(1L to 10L)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `copying to tied targets sends the sessions to the first one only`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0, read = true)),
            targetChapters = listOf(Ch(10, 1.0), Ch(11, 1.0)),
        )

        engine.migrate(setup, replace = false, flags = setOf(Flag.CHAPTER)).sessionMoves shouldBe mapOf(1L to 10L)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `without the chapter flag reading sessions stay behind`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0, read = true)),
            targetChapters = listOf(Ch(10, 1.0)),
        )

        engine.migrate(setup, replace = true).sessionMoves shouldBe emptyMap()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a retried history carry adds no reading time`(engine: MigrateEngine) = runTest {
        // What a retry finds after an earlier attempt carried the history and then failed a later step.
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0, read = true)),
            targetChapters = listOf(Ch(10, 1.0)),
            history = listOf(Hist(1, readAt = 500, duration = 60), Hist(10, readAt = 500, duration = 60)),
        )

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).targetHistory shouldBe
            listOf(Hist(10, readAt = 500, duration = 60))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a newer read on the target is kept and the longer time wins`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0, read = true)),
            targetChapters = listOf(Ch(10, 1.0)),
            history = listOf(Hist(1, readAt = 500, duration = 60), Hist(10, readAt = 900, duration = 20)),
        )

        engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER)).targetHistory shouldBe
            listOf(Hist(10, readAt = 900, duration = 60))
    }

    // Cover, downloads and trackers

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `the cover flag copies the custom cover onto the target and bumps its timestamp`(engine: MigrateEngine) =
        runTest {
            val outcome = engine.migrate(Setup(customCover = "COVER-BYTES"), replace = false, flags = setOf(Flag.COVER))

            // Without the bump a target that already had a custom cover keeps showing the old one.
            (outcome.coverOf(TARGET) to outcome.coverBumped) shouldBe ("COVER-BYTES" to listOf(TARGET))
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `without the cover flag the cover stays behind`(engine: MigrateEngine) = runTest {
        engine.migrate(Setup(customCover = "COVER-BYTES"), replace = false).coverOf(TARGET) shouldBe null
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `the remove-download flag deletes the source's downloads`(engine: MigrateEngine) = runTest {
        engine.migrate(Setup(), replace = true, flags = setOf(Flag.REMOVE_DOWNLOAD)).downloadsDeleted shouldBe
            listOf(SOURCE)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `the remove-download flag deletes the downloads of an uninstalled source`(engine: MigrateEngine) = runTest {
        val setup = Setup(sourceUninstalled = true)

        engine.migrate(setup, replace = true, flags = setOf(Flag.REMOVE_DOWNLOAD)).downloadsDeleted shouldBe
            listOf(SOURCE)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a migration never downloads chapters onto the target`(engine: MigrateEngine) = runTest {
        // A silent re-fetch costs metered data.
        val setup = Setup(sourceChapters = listOf(Ch(1, 1.0)), targetChapters = listOf(Ch(10, 1.0)))

        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER, Flag.REMOVE_DOWNLOAD))

        outcome.downloadsQueued shouldBe 0
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `tracker links are re-pointed at the target, keeping their ids`(engine: MigrateEngine) = runTest {
        engine.migrate(Setup(sourceTrackId = 5L), replace = true).tracksWritten shouldBe listOf(5L to TARGET)
    }

    /** Reading time is moved, not copied, so a migration that stops short must leave it with the old series. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a migration that fails after the chapter carry leaves the reading time where it was`(engine: MigrateEngine) =
        runTest {
            val setup = Setup(
                sourceChapters = listOf(Ch(1, 1.0, read = true)),
                targetChapters = listOf(Ch(10, 1.0)),
                sourceTrackId = 5L,
                trackWriteFails = true,
            )
            val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))

            outcome.sessionMoves shouldBe emptyMap()
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a failed tracker carry fails the row before the library changes`(engine: MigrateEngine) = runTest {
        val outcome = engine.migrate(Setup(sourceTrackId = 5L, trackWriteFails = true), replace = true)

        ((outcome.error != null) to outcome.swap) shouldBe (true to null)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a failed tracker read fails the row before the library changes`(engine: MigrateEngine) = runTest {
        val outcome = engine.migrate(Setup(sourceTrackId = 5L, trackReadFails = true), replace = true)

        ((outcome.error != null) to outcome.swap) shouldBe (true to null)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a failed history carry fails the row before the library changes`(engine: MigrateEngine) = runTest {
        val setup = Setup(
            sourceChapters = listOf(Ch(1, 1.0, read = true)),
            targetChapters = listOf(Ch(10, 1.0)),
            history = listOf(Hist(1, readAt = 500, duration = 60)),
            historyWriteFails = true,
        )

        val outcome = engine.migrate(setup, replace = true, flags = setOf(Flag.CHAPTER))

        ((outcome.error != null) to outcome.swap) shouldBe (true to null)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a committed migration is passed to the source tracker`(engine: MigrateEngine) = runTest {
        engine.migrate(Setup(), replace = true, flags = setOf(Flag.CHAPTER)).sourceTrackerCalls shouldBe
            listOf("$SOURCE->$TARGET replace=true chapters=true")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a failed swap tells the source tracker nothing`(engine: MigrateEngine) = runTest {
        engine.migrate(Setup(swapFails = true), replace = true).sourceTrackerCalls shouldBe emptyList()
    }

    // Cover colours

    /** No cover load follows a replace for the old entry, so the swap's own follow-up moves its colour. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a replace leaves the old entry's cover colour evictable`(engine: MigrateEngine) = runTest {
        val key = engine.entryId(SOURCE).signedKey()
        CoverColors.put(key, COLOR, inLibrary = true)

        val _ = engine.migrate(Setup(), replace = true)
        (1L..CoverColors.CAP).forEach { CoverColors.put(BROWSE_BASE + it, COLOR, inLibrary = false) }

        CoverColors[key] shouldBe null
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a migration target keeps its cover colour past the browse cap`(engine: MigrateEngine) = runTest {
        val key = engine.entryId(TARGET).signedKey()
        CoverColors.put(key, COLOR, inLibrary = false)

        val _ = engine.migrate(Setup(), replace = true)
        (1L..CoverColors.CAP).forEach { CoverColors.put(BROWSE_BASE + it, COLOR, inLibrary = false) }

        CoverColors[key] shouldBe COLOR
    }

    @AfterEach
    fun clearColors() {
        CoverColors.clear()
    }

    // Custom info

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `the custom info option carries the Edit info title and alternative titles`(engine: MigrateEngine) = runTest {
        val setup = Setup(sourceCustomInfo = "Mine" to listOf("Alt A", "Alt, B"))
        val target = engine.migrate(setup, replace = true, flags = setOf(Flag.CUSTOM_INFO)).targetCustomInfo

        (target?.title to target?.altTitles) shouldBe ("Mine" to listOf("Alt A", "Alt, B"))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `without the custom info option the target gets no row`(engine: MigrateEngine) = runTest {
        val setup = Setup(sourceCustomInfo = "Mine" to listOf("Alt A"))

        engine.migrate(setup, replace = true).targetCustomInfo shouldBe null
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("engines")
    fun `a source with no custom info leaves the target's own row`(engine: MigrateEngine) = runTest {
        val setup = Setup(targetCustomTitle = "Target's")
        val target = engine.migrate(setup, replace = false, flags = setOf(Flag.CUSTOM_INFO)).targetCustomInfo

        target?.title shouldBe "Target's"
    }

    companion object {
        const val SOURCE = 1L
        const val TARGET = 2L
        const val SOURCE_ADDED = 1234L
        const val COLOR = 0x123456
        const val BROWSE_BASE = 10_000L
        val SHEET = CharacterSheet(listOf(SheetCharacter(1, "Leon", "", "")), emptyList())
        val TERM = GlossaryTerm("레온", "Leon")
        val TRANSLATION = EntryTranslationSettings(promptId = "p", improvePromptId = "w")

        @JvmStatic
        fun engines() = listOf(MangaEngine(), NovelEngine())

        @JvmStatic
        fun enginesWithNotes() = engines().flatMap { listOf(Arguments.of(it, true), Arguments.of(it, false)) }
    }
}

/** The migration flags both engines take, named once; each engine maps them onto its own enum. */
enum class Flag { CHAPTER, CATEGORY, COVER, NOTES, REMOVE_DOWNLOAD, CUSTOM_INFO }

/** A chapter in neither type's model: [position] is manga's page or a novel's text offset. */
data class Ch(
    val id: Long,
    val number: Double,
    val read: Boolean = false,
    val bookmark: Boolean = false,
    val dateFetch: Long = 0,
    val position: Long = 0,
    val name: String = "Chapter ${number.toFloat()}",
    val match: ChapterMatch = ChapterMatch.Empty,
    val groups: List<String> = emptyList(),
)

/** One history row, keyed by its chapter; [readAt] is epoch millis on both types. */
data class Hist(val chapterId: Long, val readAt: Long, val duration: Long)

/** A chapter the user hid, on either entry; [at] is null for a hide with no time. */
data class Hide(val chapterId: Long, val at: Long?)

/** What the stored world looks like before the migration, and which write to break. */
data class Setup(
    val sourceChapters: List<Ch> = emptyList(),
    val targetChapters: List<Ch> = listOf(Ch(10, 1.0)),
    /** Stored history rows, on either entry's chapters. */
    val history: List<Hist> = emptyList(),
    val group: LongArray = longArrayOf(),
    /** The target's own group of library members, the target included, when it is already in one. */
    val targetGroup: LongArray = longArrayOf(),
    /** Each entry's stored categories. */
    val categories: Map<Long, List<Long>> = emptyMap(),
    val customCover: String? = null,
    /** The source's Edit info row: its title and alternative titles; null for no row. */
    val sourceCustomInfo: Pair<String, List<String>>? = null,
    /** The target's own row before the migration. */
    val targetCustomTitle: String? = null,
    val notes: String = "",
    val chapterFlags: Long = 0,
    val viewerFlags: Long = 0,
    val sourceTrackId: Long? = null,
    val targetSourceMissing: Boolean = false,
    val sourceLanguage: String = "",
    val targetLanguage: String = "",
    /** The source entry's extension is uninstalled. */
    val sourceUninstalled: Boolean = false,
    val carryWriteFails: Boolean = false,
    val trackWriteFails: Boolean = false,
    val trackReadFails: Boolean = false,
    val historyWriteFails: Boolean = false,
    val clearDuringHistoryRead: Boolean = false,
    val swapFails: Boolean = false,
    /** A write inside the migration's transaction swallows its own failure, which rolls the whole of it back. */
    val rollsBackSilently: Boolean = false,
    /** The user's copy marks on either entry's chapters, by chapter id. */
    val marks: Map<Long, CopyMark> = emptyMap(),
    val hidden: List<Hide> = emptyList(),
)

/** The manga source id no installed extension answers for, used by [Setup.sourceUninstalled]. */
private const val UNINSTALLED_SOURCE = 5L

/** The library members of [id]'s group once the migration has run: the group's, with the target added. */
fun Setup.libraryMembersAfter(id: Long): List<Long> = when {
    id == MigrateEngineConformanceTest.TARGET && targetGroup.isNotEmpty() -> targetGroup.toList()
    group.size > 1 -> group.toList() + MigrateEngineConformanceTest.TARGET
    else -> listOf(id)
}

/** [id]'s related ids: the source's group as stored, the target's as it stands once the migration has run. */
fun Setup.relatedIdsOf(id: Long): LongArray =
    if (id ==
        MigrateEngineConformanceTest.TARGET
    ) {
        libraryMembersAfter(id).toLongArray()
    } else {
        group.takeIf { it.isNotEmpty() }
            ?: longArrayOf(id)
    }

private fun category(id: Long) = Category(id = id, name = "c$id", order = 0L, flags = 0L)

/** One entry's part of the favourite swap; [Swap.favorite] is null when the write leaves membership alone. */
fun swapOf(
    id: Long,
    favoriteAtSet: Boolean,
    favoriteAt: Long?,
    notes: String?,
    chapterFlags: Long?,
    viewerFlags: Long?,
) =
    Swap(id, (favoriteAt != null).takeIf { favoriteAtSet }, favoriteAt, notes, chapterFlags, viewerFlags)

data class Swap(
    val id: Long,
    val favorite: Boolean?,
    val favoriteAt: Long?,
    val notes: String?,
    val chapterFlags: Long?,
    val viewerFlags: Long?,
)

/** What landed. [swap] is null unless a favorite swap was written; a failed row reports [error]. */
class Outcome(
    val error: Throwable?,
    val swap: List<Swap>?,
    val targetChapters: List<Ch>,
    val groupWrites: List<String>,
    val writeOrder: List<String>,
    val transactionsEntered: Int,
    val transactionsCompleted: Int,
    private val coverDir: File,
    val coverBumped: List<Long>,
    val downloadsDeleted: List<Long>,
    val downloadsQueued: Int,
    val tracksWritten: List<Pair<Long, Long>>,
    val sourceTrackerCalls: List<String>,
    /** The target's stored history after the migration, by chapter id. */
    val targetHistory: List<Hist>,
    /** The target's copy marks, by chapter url. */
    val targetMarks: Map<String, CopyMark>,
    /** The hidden set, where source 1 is the source entry's and source 2 the target's. */
    val hidden: Set<String>,
    /** Every category write, by entry. */
    val categoryWrites: Map<Long, List<Long>>,
    /** The reading-log moves asked for, source chapter id to target chapter id. */
    val sessionMoves: Map<Long, Long>,
    /** The target's Edit info row after the migration. */
    val targetCustomInfo: EntryCustomInfo?,
    /** Each character sheet carry, the entry it went onto first. */
    val sheetCarries: List<Pair<Long, PortableSheet>>,
    /** The target's translation glossary and its own translation settings. */
    val targetTranslation: Pair<List<GlossaryTerm>, EntryTranslationSettings?>,
) {
    val targetSwap: Swap? get() = swap?.singleOrNull { it.favorite == true }

    fun coverOf(id: Long): String? = coverFile(coverDir, id).takeIf { it.exists() }?.readText()
}

/** The failure a case injects, so a test can tell it from the engine failing some other way. */
class Injected : RuntimeException("injected")

private fun coverFile(dir: File, id: Long) = File(dir, "cover-$id")

/** Records every write the harness observes, and whether it happened inside a transaction. */
private class Recorder(private val type: StoredType) : Transactions {
    var entered = 0
    var completed = 0
    private var inside = false
    val groupWrites = mutableListOf<String>()
    val writeOrder = mutableListOf<String>()
    var swap: List<Swap>? = null
    val coverBumped = mutableListOf<Long>()
    val downloadsDeleted = mutableListOf<Long>()
    var downloadsQueued = 0
    val tracksWritten = mutableListOf<Pair<Long, Long>>()
    val sourceTrackerCalls = mutableListOf<String>()
    val categoryWrites = mutableMapOf<Long, List<Long>>()
    val periods = ReadingActivity()
    val sessionMoves = mutableMapOf<Long, Long>()
    val readingLog = object : ReadingLogRepository by NoReadingLog {
        override suspend fun move(contentType: ContentType, targetBySourceChapter: Map<Long, Long>) {
            sessionMoves.putAll(targetBySourceChapter)
        }
    }
    val copyMarks = InMemoryChapterCopyMarks()
    private val preferences = EmittingPreferenceStore()
    private val hidden = when (type) {
        StoredType.MANGA -> MangaPreferences(preferences).hiddenChapters()
        StoredType.NOVELS -> NovelPreferences(preferences).hiddenChapters()
    }
    val hiddenCarry = HiddenChapterCarry(MangaPreferences(preferences), NovelPreferences(preferences))
    private val history = mutableMapOf<Long, Hist>()
    val customInfo = CustomInfoStore()
    val characters = FakeCharacterRepository(MigrateEngineConformanceTest.SHEET)
    private val glossary = FakeGlossaryRepository().apply {
        stored[type to MigrateEngineConformanceTest.SOURCE] = listOf(MigrateEngineConformanceTest.TERM)
    }
    private val translationSettings = FakeEntryTranslationSettings().apply {
        stored(type)[MigrateEngineConformanceTest.SOURCE] = MigrateEngineConformanceTest.TRANSLATION
    }
    val carryTranslation = carryTranslation(
        object : GlossaryRepository by glossary {
            override suspend fun carry(
                type: StoredType,
                entryId: Long,
                terms: List<GlossaryTerm>,
                language: String,
            ) {
                writeOrder += if (inside) "glossary in tx" else "glossary"
                glossary.carry(type, entryId, terms, language)
            }
        },
        translationSettings,
    )
    val coverDir: File = Files.createTempDirectory("migrate-covers").toFile().apply { deleteOnExit() }

    override suspend fun <T> run(block: suspend () -> T): T {
        entered++
        inside = true
        try {
            return block().also { completed++ }
        } finally {
            inside = false
        }
    }

    // The real store throws here when the transaction rolled back though its block returned; run() does not.
    var rollsBackSilently = false

    override suspend fun <T> runThrowingOnRollback(block: suspend () -> T): T =
        run(block).also { if (rollsBackSilently) throw IllegalStateException("rolled back") }

    fun group(write: String) {
        groupWrites += write
        writeOrder += if (inside) "$write in tx" else write
    }

    fun swap(updates: List<Swap>, succeeds: Boolean): Boolean {
        writeOrder += if (inside) "swap in tx" else "swap"
        if (succeeds) swap = updates
        return succeeds
    }

    fun seedCover(setup: Setup) {
        setup.customCover?.let { coverFile(coverDir, MigrateEngineConformanceTest.SOURCE).writeText(it) }
    }

    fun sourceTracker(from: EntryId, to: EntryId, replace: Boolean, chapters: Boolean) {
        sourceTrackerCalls += "${from.rawId}->${to.rawId} replace=$replace chapters=$chapters"
    }

    suspend fun seedHistory(setup: Setup) {
        setup.hidden.forEach { hide ->
            val source = if (setup.sourceChapters.any { it.id == hide.chapterId }) "1" else "2"
            val key = hiddenChapterKey(source, "u${hide.chapterId}")
            hidden.set(hidden.get().hiding(setOf(key), hide.at?.let(Instant::fromEpochMilliseconds)))
        }
        setup.history.forEach { history[it.chapterId] = it }
        copyMarks.set(
            type,
            setup.marks.map { (id, mark) ->
                val ofSource = setup.sourceChapters.any { it.id == id }
                val owner = MigrateEngineConformanceTest.run { if (ofSource) SOURCE else TARGET }
                ChapterCopyMark(owner, "u$id", mark)
            },
        )
    }

    suspend fun historyForCarry(ids: Collection<Long>, setup: Setup): List<Hist> {
        val result = historyOf(ids)
        if (setup.clearDuringHistoryRead && result.isNotEmpty()) periods.clear { history.clear() }
        return result
    }

    fun historyOf(chapterIds: Collection<Long>) = history.values.filter { it.chapterId in chapterIds }

    /** Both engines' upsert: the read time is replaced and the duration added to what is stored. */
    fun upsertHistory(chapterId: Long, readAt: Long, addedDuration: Long) {
        history[chapterId] = Hist(chapterId, readAt, (history[chapterId]?.duration ?: 0L) + addedDuration)
    }

    fun outcome(error: Throwable?, targetChapters: List<Ch>) = Outcome(
        error = error,
        swap = swap,
        targetChapters = targetChapters,
        groupWrites = groupWrites,
        writeOrder = writeOrder,
        transactionsEntered = entered,
        transactionsCompleted = completed,
        coverDir = coverDir,
        coverBumped = coverBumped,
        downloadsDeleted = downloadsDeleted,
        downloadsQueued = downloadsQueued,
        tracksWritten = tracksWritten,
        sourceTrackerCalls = sourceTrackerCalls,
        targetHistory = historyOf(targetChapters.map { it.id }).sortedBy { it.chapterId },
        targetMarks = copyMarks.marks(type).value[MigrateEngineConformanceTest.TARGET].orEmpty(),
        hidden = hidden.get(),
        categoryWrites = categoryWrites,
        sessionMoves = sessionMoves,
        targetCustomInfo = customInfo.of(MigrateEngineConformanceTest.TARGET),
        sheetCarries = characters.carried,
        targetTranslation = glossary.stored[type to MigrateEngineConformanceTest.TARGET].orEmpty() to
            translationSettings.stored(type)[MigrateEngineConformanceTest.TARGET],
    )
}

interface MigrateEngine {
    suspend fun migrate(
        setup: Setup,
        replace: Boolean,
        flags: Set<Flag> = emptySet(),
        skipTargetRefresh: Boolean = true,
        targetId: Long = MigrateEngineConformanceTest.TARGET,
    ): Outcome

    fun entryId(id: Long): EntryId
}

class MangaEngine : MigrateEngine {
    override fun toString() = "manga"

    override fun entryId(id: Long) = EntryId.Manga(id)

    override suspend fun migrate(
        setup: Setup,
        replace: Boolean,
        flags: Set<Flag>,
        skipTargetRefresh: Boolean,
        targetId: Long,
    ): Outcome {
        val rec = Recorder(StoredType.MANGA).apply {
            seedCover(setup)
            customInfo.seed(setup, manga = true)
            seedHistory(setup)
            rollsBackSilently = setup.rollsBackSilently
        }
        val chapters = (
            setup.sourceChapters.map { it.toChapter(MigrateEngineConformanceTest.SOURCE) } +
                setup.targetChapters.map { it.toChapter(MigrateEngineConformanceTest.TARGET) }
            ).associateBy { it.id }.toMutableMap()
        val source = mockk<Source>(relaxed = true) { every { lang } returns setup.targetLanguage }
        val sourceManager = mockk<SourceManager>()
        coEvery { sourceManager.get(any()) } returns source.takeUnless { setup.targetSourceMissing }
        val original = mockk<Source>(relaxed = true) { every { lang } returns setup.sourceLanguage }
        coEvery { sourceManager.get(1L) } returns original
        coEvery { sourceManager.get(UNINSTALLED_SOURCE) } returns null
        coEvery { sourceManager.getOrStub(any()) } returns original
        val getChapters = mockk<GetChaptersByMangaId> {
            coEvery { await(any(), any()) } answers { chapters.values.filter { it.mangaId == firstArg<Long>() } }
        }
        val chapterRepository = mockk<ChapterRepository> {
            coEvery { getChaptersByMangaIds(any(), true) } answers {
                chapters.values.filter { it.mangaId in firstArg<List<Long>>() }.groupBy { it.mangaId }
            }
            coEvery { updateAll(any()) } answers {
                if (setup.carryWriteFails) throw Injected()
                firstArg<List<ChapterUpdate>>().forEach { u ->
                    val c = chapters.getValue(u.id)
                    chapters[u.id] = c.copy(
                        read = u.read ?: c.read,
                        bookmark = u.bookmark ?: c.bookmark,
                        lastPageRead = u.lastPageRead ?: c.lastPageRead,
                        dateFetch = u.dateFetch ?: c.dateFetch,
                    )
                }
            }
        }
        val updateManga = mockk<UpdateManga>(relaxed = true) {
            coEvery { awaitAll(any<List<MangaUpdate>>()) } answers {
                val updates = firstArg<List<MangaUpdate>>()
                    .map {
                        swapOf(
                            it.id,
                            it.isSet(it::favoriteAt),
                            it.favoriteAt?.toEpochMilliseconds(),
                            it.notes,
                            it.chapterFlags,
                            it.viewerFlags,
                        )
                    }
                rec.swap(updates, succeeds = !setup.swapFails)
            }
            coEvery { awaitUpdateCoverLastModified(any()) } answers {
                rec.coverBumped += firstArg<Long>()
                true
            }
        }
        val merge = mockk<MangaMergeManager> {
            coEvery { computeRelatedIds(any()) } answers { setup.relatedIdsOf(firstArg()) }
            coEvery { groupLibraryMembers(any()) } answers { setup.libraryMembersAfter(firstArg()) }
            coEvery { merge(any()) } answers { rec.group("merge ${firstArg<List<Long>>()}") }
            coEvery { replaceInGroup(any(), any()) } answers
                { rec.group("replace ${firstArg<Long>()}->${secondArg<Long>()}") }
        }
        val coverCache = mockk<CoverCache> {
            every { getCustomCoverFile(any<Long>()) } answers { coverFile(rec.coverDir, firstArg<Long>()) }
            every { hasCustomCover(any<Long>()) } answers { coverFile(rec.coverDir, firstArg<Long>()).exists() }
            every { setCustomCoverToCache(any<Manga>(), any()) } answers {
                coverFile(rec.coverDir, firstArg<Manga>().id).writeBytes(secondArg<InputStream>().readBytes())
            }
        }
        val downloadManager = mockk<DownloadManager>(relaxed = true) {
            coEvery { deleteManga(any(), any(), any()) } answers { rec.downloadsDeleted += firstArg<Manga>().id }
            coEvery { downloadChapters(any(), any(), any()) } answers { rec.downloadsQueued++ }
        }
        val track = setup.sourceTrackId?.let { mangaTrack(it) }
        val trackRepository = mockk<TrackRepository> {
            coEvery { getTracksByMangaId(any()) } answers {
                if (setup.trackReadFails) throw Injected()
                listOfNotNull(track)
            }
            coEvery { upsertAll(any()) } answers {
                if (setup.trackWriteFails) throw Injected()
                firstArg<List<Track>>().forEach { rec.tracksWritten += it.id to it.mangaId }
            }
        }
        // Reached only when a case lets the refresh run, which is the case that breaks it. Stubbed
        // outside a mockk block, where a bare invoke binds to the matcher scope.
        val updateFromRemote = mockk<UpdateMangaFromRemote>()
        coEvery { updateFromRemote(any<Manga>(), any(), any(), any(), any()) } returns Result.failure(Injected())
        val sourceTracker = mockk<SourceTrackerDispatcher> {
            every { migrated(any(), any(), any(), any()) } answers {
                rec.sourceTracker(firstArg(), secondArg(), thirdArg(), arg(3))
            }
        }
        val getHistory = mockk<GetHistory> {
            coEvery { await(any<Long>()) } coAnswers {
                val ids = chapters.values.filter { it.mangaId == firstArg<Long>() }.map { it.id }
                rec.historyForCarry(ids, setup).map {
                    History(it.chapterId, it.chapterId, Instant.fromEpochMilliseconds(it.readAt), it.duration)
                }
            }
        }
        val historyRepository = mockk<HistoryRepository> {
            every { activity } returns rec.periods
            coEvery { upsertAllHistory(any()) } answers {
                if (setup.historyWriteFails) throw Injected()
                firstArg<List<HistoryUpdate>>().forEach { u ->
                    rec.upsertHistory(u.chapterId, u.readAt.toEpochMilliseconds(), u.sessionReadDuration)
                }
            }
        }
        val getCategories = mockk<GetCategories> {
            coEvery { await(any<Long>()) } answers { setup.categories[firstArg()].orEmpty().map(::category) }
        }
        val useCase = MigrateMangaUseCase(
            sourcePreferences = mockk(relaxed = true),
            trackerManager = mockk(relaxed = true) { every { trackers } returns emptyList() },
            sourceManager = sourceManager,
            downloadManager = downloadManager,
            updateManga = updateManga,
            getChaptersByMangaId = getChapters,
            updateChapter = mockk(relaxed = true),
            getCategories = getCategories,
            trackRepository = trackRepository,
            coverCache = coverCache,
            updateMangaFromRemote = updateFromRemote,
            mangaMergeManager = merge,
            chapterRepository = chapterRepository,
            transactions = rec,
            swapEffects = MigrationSwapEffects(
                mangaCategories = MangaGroupCategories(
                    getCategories,
                    mockk {
                        coEvery { await(any(), any()) } answers { rec.categoryWrites[firstArg()] = secondArg() }
                    },
                ),
                novelCategories = mockk(),
                mangaMerge = merge,
                novelMerge = mockk(),
                sourceTracker = sourceTracker,
                copyMarks = rec.copyMarks,
                hiddenCarry = rec.hiddenCarry,
            ),
            getHistory = getHistory,
            historyRepository = historyRepository,
            readingLog = rec.readingLog,
            hideSeries = HideSeries(FakeLibraryHiddenRepository(), mockk(relaxed = true), mockk(relaxed = true)),
            carryCustomInfo = rec.customInfo.carry,
            carryCharacterSheet = CarryCharacterSheet(rec.characters),
            carryTranslation = rec.carryTranslation,
        )
        val current = Manga.create().copy(
            id = MigrateEngineConformanceTest.SOURCE,
            favoriteAt = Instant.fromEpochMilliseconds(MigrateEngineConformanceTest.SOURCE_ADDED),
            source = if (setup.sourceUninstalled) UNINSTALLED_SOURCE else 1L,
            url = "/1",
            notes = setup.notes,
            chapterFlags = setup.chapterFlags,
            viewerFlags = setup.viewerFlags,
        )
        val target = Manga.create().copy(id = targetId, source = 2L, url = "/$targetId")
        val mangaFlags = flags.map {
            when (it) {
                Flag.CHAPTER -> MigrationFlag.CHAPTER
                Flag.CATEGORY -> MigrationFlag.CATEGORY
                Flag.COVER -> MigrationFlag.CUSTOM_COVER
                Flag.NOTES -> MigrationFlag.NOTES
                Flag.REMOVE_DOWNLOAD -> MigrationFlag.REMOVE_DOWNLOAD
                Flag.CUSTOM_INFO -> MigrationFlag.CUSTOM_INFO
            }
        }.toSet()
        val error = runCatching { useCase(current, target, replace, mangaFlags, skipTargetRefresh) }.exceptionOrNull()
        val targetChapters = chapters.values.filter { it.mangaId == MigrateEngineConformanceTest.TARGET }
            .sortedBy { it.id }
            .map {
                val fetched = it.dateFetch.toEpochMilliseconds()
                Ch(it.id, it.chapterNumber, it.read, it.bookmark, fetched, it.lastPageRead.toLong(), it.name, it.match)
            }
        return rec.outcome(error, targetChapters)
    }

    private fun Ch.toChapter(mangaId: Long) = Chapter.create().copy(
        id = id,
        mangaId = mangaId,
        url = "u$id",
        name = name,
        scanlators = groups,
        match = match,
        chapterNumber = number,
        read = read,
        bookmark = bookmark,
        dateFetch = Instant.fromEpochMilliseconds(dateFetch),
        lastPageRead = position.toInt(),
    )

    private fun mangaTrack(id: Long) = Track(
        id = id,
        mangaId = MigrateEngineConformanceTest.SOURCE,
        trackerId = 3L,
        remoteId = 9L,
        libraryId = null,
        title = "t",
        lastChapterRead = 0.0,
        totalChapters = 0L,
        status = 0L,
        score = 0.0,
        remoteUrl = "",
        startDate = null,
        finishDate = null,
        private = false,
    )
}

class NovelEngine(private val targetSource: NovelSource? = null) : MigrateEngine {
    override fun toString() = "novel"

    override fun entryId(id: Long) = EntryId.Novel(id)

    override suspend fun migrate(
        setup: Setup,
        replace: Boolean,
        flags: Set<Flag>,
        skipTargetRefresh: Boolean,
        targetId: Long,
    ): Outcome {
        val rec = Recorder(StoredType.NOVELS).apply {
            seedCover(setup)
            customInfo.seed(setup, manga = false)
            seedHistory(setup)
            rollsBackSilently = setup.rollsBackSilently
        }
        val chapters = (
            setup.sourceChapters.map { it.toChapter(MigrateEngineConformanceTest.SOURCE) } +
                setup.targetChapters.map { it.toChapter(MigrateEngineConformanceTest.TARGET) }
            ).associateBy { it.id }.toMutableMap()
        val source = targetSource ?: mockk<NovelSource>(relaxed = true) {
            every { lang } returns setup.targetLanguage
            // Reached only when a case lets the refresh run, which is the case that breaks it.
            coEvery { parseNovel(any()) } throws Injected()
        }
        val sourceManager = mockk<NovelSourceManager>()
        coEvery { sourceManager.get(any<String>()) } returns source.takeUnless { setup.targetSourceMissing }
        val original = mockk<NovelSource> { every { lang } returns setup.sourceLanguage }
        coEvery { sourceManager.get("1") } returns original.takeUnless { setup.sourceUninstalled }
        coEvery { sourceManager.langOf("1") } returns setup.sourceLanguage
        val chapterRepository = mockk<NovelChapterRepository>(relaxed = true) {
            coEvery { getByNovelIds(any(), true) } answers {
                chapters.values.filter { it.novelId in firstArg<List<Long>>() }.groupBy { it.novelId }
            }
            coEvery { getByNovelId(any()) } answers { chapters.values.filter { it.novelId == firstArg<Long>() } }
            coEvery { updateAll(any()) } answers {
                if (setup.carryWriteFails) {
                    false
                } else {
                    firstArg<List<NovelChapter>>().forEach { chapters[it.id] = it }
                    true
                }
            }
        }
        val novelRepository = mockk<NovelRepository>(relaxed = true) {
            coEvery { updateAll(any()) } answers {
                val updates = firstArg<List<NovelUpdate>>()
                    .map {
                        swapOf(
                            it.id,
                            it.isSet(it::favoriteAt),
                            it.favoriteAt?.toEpochMilliseconds(),
                            it.notes,
                            it.chapterFlags,
                            it.viewerFlags,
                        )
                    }
                rec.swap(updates, succeeds = !setup.swapFails)
            }
        }
        val updateNovel = mockk<UpdateNovel>(relaxed = true) {
            coEvery { awaitUpdateCoverLastModified(any()) } answers {
                rec.coverBumped += firstArg<Long>()
                true
            }
        }
        val merge = mockk<NovelMergeManager> {
            coEvery { computeRelatedIds(any()) } answers { setup.relatedIdsOf(firstArg()) }
            coEvery { groupLibraryMembers(any()) } answers { setup.libraryMembersAfter(firstArg()) }
            coEvery { merge(any()) } answers { rec.group("merge ${firstArg<List<Long>>()}") }
            coEvery { replaceInGroup(any(), any()) } answers
                { rec.group("replace ${firstArg<Long>()}->${secondArg<Long>()}") }
        }
        val coverCache = mockk<CoverCache> {
            every { getCustomCoverFile(any<EntryId>()) } answers { coverFile(rec.coverDir, firstArg<EntryId>().rawId) }
            every { hasCustomCover(any<EntryId>()) } answers
                { coverFile(rec.coverDir, firstArg<EntryId>().rawId).exists() }
            every { setCustomCoverToCache(any<EntryId>(), any()) } answers {
                coverFile(rec.coverDir, firstArg<EntryId>().rawId).writeBytes(secondArg<InputStream>().readBytes())
            }
        }
        val downloadManager = mockk<NovelDownloadManager>(relaxed = true) {
            coEvery { awaitDeleteNovel(any()) } answers { rec.downloadsDeleted += firstArg<Novel>().id }
            coEvery { downloadChapters(any()) } answers { rec.downloadsQueued++ }
        }
        val track = setup.sourceTrackId?.let { novelTrack(it) }
        val trackRepository = mockk<NovelTrackRepository> {
            coEvery { getTracksByNovelId(any()) } answers {
                if (setup.trackReadFails) throw Injected()
                listOfNotNull(track)
            }
        }
        val upsertTrack = mockk<UpsertNovelTrack> {
            coEvery { awaitAll(any()) } answers {
                firstArg<List<NovelTrack>>().forEach { rec.tracksWritten += it.id to it.novelId }
                !setup.trackWriteFails
            }
        }
        val sourceTracker = mockk<SourceTrackerDispatcher> {
            every { migrated(any(), any(), any(), any()) } answers {
                rec.sourceTracker(firstArg(), secondArg(), thirdArg(), arg(3))
            }
        }
        val history = mockk<NovelHistoryRepository> {
            every { activity } returns rec.periods
            coEvery { getHistoryByNovelId(any()) } coAnswers {
                val ids = chapters.values.filter { it.novelId == firstArg<Long>() }.map { it.id }
                rec.historyForCarry(ids, setup).map {
                    NovelHistory(it.chapterId, Instant.fromEpochMilliseconds(it.readAt), it.duration)
                }
            }
            coEvery { upsertAllNovelHistory(any()) } answers {
                if (setup.historyWriteFails) {
                    false
                } else {
                    firstArg<List<NovelHistoryUpdate>>().forEach { u ->
                        rec.upsertHistory(u.chapterId, u.readAt.toEpochMilliseconds(), u.sessionReadDuration)
                    }
                    true
                }
            }
        }
        val getCategories = mockk<GetNovelCategories> {
            coEvery { awaitByNovelId(any()) } answers { setup.categories[firstArg()].orEmpty().map(::category) }
        }
        val useCase = MigrateNovelUseCase(
            novelChapterRepository = chapterRepository,
            getNovelCategories = getCategories,
            novelMergeManager = merge,
            novelDownloadManagerProvider = { downloadManager },
            updateNovel = updateNovel,
            coverCache = coverCache,
            novelTrackRepository = trackRepository,
            upsertNovelTrack = upsertTrack,
            sourceManager = sourceManager,
            novelRepository = novelRepository,
            libraryPreferences = LibraryPreferences(InMemoryPreferenceStore()),
            transactions = rec,
            swapEffects = MigrationSwapEffects(
                mangaCategories = mockk(),
                novelCategories = NovelGroupCategories(
                    getCategories,
                    mockk {
                        coEvery { await(any(), any()) } answers { rec.categoryWrites[firstArg()!!] = secondArg() }
                    },
                ),
                mangaMerge = mockk(),
                novelMerge = merge,
                sourceTracker = sourceTracker,
                copyMarks = rec.copyMarks,
                hiddenCarry = rec.hiddenCarry,
            ),
            novelHistoryRepository = history,
            syncRules = NovelChapterSyncRules(
                NoChapterNumberOverrides,
                InMemoryChapterCopyMarks(),
                NoChapterTombstones,
                noHiddenCarry(),
            ),
            readingLog = rec.readingLog,
            readingPace = NoReadingPace,
            hideSeries = HideSeries(FakeLibraryHiddenRepository(), mockk(relaxed = true), mockk(relaxed = true)),
            carryCustomInfo = rec.customInfo.carry,
            carryCharacterSheet = CarryCharacterSheet(rec.characters),
            carryTranslation = rec.carryTranslation,
        )
        val current = Novel.create().copy(
            id = MigrateEngineConformanceTest.SOURCE,
            source = "1",
            favoriteAt = Instant.fromEpochMilliseconds(MigrateEngineConformanceTest.SOURCE_ADDED),
            notes = setup.notes,
            chapterFlags = setup.chapterFlags,
            viewerFlags = setup.viewerFlags,
        )
        val target = Novel.create().copy(id = targetId, source = "2")
        val novelFlags = flags.map {
            when (it) {
                Flag.CHAPTER -> NovelMigrationFlag.CHAPTER
                Flag.CATEGORY -> NovelMigrationFlag.CATEGORY
                Flag.COVER -> NovelMigrationFlag.COVER
                Flag.NOTES -> NovelMigrationFlag.NOTES
                Flag.REMOVE_DOWNLOAD -> NovelMigrationFlag.REMOVE_DOWNLOAD
                Flag.CUSTOM_INFO -> NovelMigrationFlag.CUSTOM_INFO
            }
        }.toSet()
        val error = runCatching { useCase(current, target, novelFlags, replace, skipTargetRefresh) }.exceptionOrNull()
        val targetChapters = chapters.values.filter { it.novelId == MigrateEngineConformanceTest.TARGET }
            .sortedBy { it.id }
            .map {
                Ch(
                    it.id,
                    it.chapterNumber,
                    it.read,
                    it.bookmark,
                    it.dateFetch.toEpochMilliseconds(),
                    it.lastTextProgress,
                    it.name,
                    it.match,
                )
            }
        return rec.outcome(error, targetChapters)
    }

    private fun Ch.toChapter(novelId: Long) = NovelChapter(
        id = id,
        novelId = novelId,
        url = "u$id",
        name = name,
        scanlators = groups,
        match = match,
        read = read,
        bookmark = bookmark,
        lastTextProgress = position,
        chapterNumber = number,
        sourceOrder = id,
        dateFetch = Instant.fromEpochMilliseconds(dateFetch),
        dateUpload = null,
        page = "",
    )

    private fun novelTrack(id: Long) = NovelTrack(
        id = id, novelId = MigrateEngineConformanceTest.SOURCE, trackerId = 1, remoteId = 1, libraryId = null,
        title = "t", lastChapterRead = 0.0, totalChapters = 0, status = 0, score = 0.0, remoteUrl = "",
        startDate = null, finishDate = null, private = false,
    )
}

/** Both types' Edit info rows in memory, behind the real interactors the carry calls. */
class CustomInfoStore {
    private val manga = MutableStateFlow<Map<Long, CustomMangaInfo>>(emptyMap())
    private val novels = MutableStateFlow<Map<Long, CustomNovelInfo>>(emptyMap())

    private val mangaRepo = object : CustomMangaInfoRepository {
        override fun getByMangaIdAsFlow(mangaId: Long) = manga.map { it[mangaId] }
        override fun getAllAsFlow() = manga.map { it.values.toList() }
        override suspend fun getByMangaId(mangaId: Long) = manga.value[mangaId]
        override suspend fun set(info: CustomMangaInfo) = manga.update { it + (info.mangaId to info) }
        override suspend fun delete(mangaId: Long) = manga.update { it - mangaId }
    }
    private val novelRepo = object : CustomNovelInfoRepository {
        override fun getByNovelIdAsFlow(novelId: Long) = novels.map { it[novelId] }
        override fun getAllAsFlow() = novels.map { it.values.toList() }
        override suspend fun getByNovelId(novelId: Long) = novels.value[novelId]
        override suspend fun set(info: CustomNovelInfo) = novels.update { it + (info.novelId to info) }
        override suspend fun delete(novelId: Long) = novels.update { it - novelId }
    }

    val carry = CarryCustomInfo(
        GetEntryCustomInfo(GetCustomMangaInfo(mangaRepo), GetCustomNovelInfo(novelRepo)),
        SetCustomMangaInfo(mangaRepo),
        SetCustomNovelInfo(novelRepo),
    )

    fun seed(setup: Setup, manga: Boolean) {
        val source = MigrateEngineConformanceTest.SOURCE
        val target = MigrateEngineConformanceTest.TARGET
        setup.sourceCustomInfo?.let { (title, alts) ->
            if (manga) {
                this.manga.update { it + (source to CustomMangaInfo(source, title = title, altTitles = alts)) }
            } else {
                novels.update { it + (source to CustomNovelInfo(source, title = title, altTitles = alts)) }
            }
        }
        setup.targetCustomTitle?.let { title ->
            if (manga) {
                this.manga.update { it + (target to CustomMangaInfo(target, title = title)) }
            } else {
                novels.update { it + (target to CustomNovelInfo(target, title = title)) }
            }
        }
    }

    fun of(id: Long): EntryCustomInfo? = manga.value[id] ?: novels.value[id]
}
