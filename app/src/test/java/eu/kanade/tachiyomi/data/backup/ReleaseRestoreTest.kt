package eu.kanade.tachiyomi.data.backup

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import eu.kanade.tachiyomi.data.backup.create.creators.toBackupNovelChapter
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupChapterTombstone
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelChapter
import eu.kanade.tachiyomi.data.backup.models.BackupNovelHistory
import eu.kanade.tachiyomi.data.backup.models.BackupReleaseFields
import eu.kanade.tachiyomi.data.backup.models.toBackupChapter
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.backup.ChapterBackupParts
import reikai.data.backup.ReleaseBackupStore
import reikai.data.backup.writeReleases
import reikai.data.chapter.ChapterCopyMarkRepositoryImpl
import reikai.data.chapter.ChapterNumberOverrideRepositoryImpl
import reikai.data.chapter.ChapterTombstoneRepositoryImpl
import reikai.data.chapter.ReleaseLedger
import reikai.data.chapter.ReleaseTransfers
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.translate.TranslationCacheRepositoryImpl
import reikai.data.translate.TranslationFileBindings
import reikai.domain.backup.ReleaseActivity
import reikai.domain.backup.ReleaseDecision
import reikai.domain.backup.ReleaseInfo
import reikai.domain.backup.ReleaseLabel
import reikai.domain.backup.ReleaseSession
import reikai.domain.backup.RestoredChapterState
import reikai.domain.chapter.ChapterCoverage
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeEpochFiles
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.RenewedChapter
import reikai.domain.translate.noTranslationBackup
import reikai.domain.translate.translationBackup
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationFiles
import tachiyomi.domain.chapter.model.ChapterUpdate
import java.sql.SQLException

class ReleaseRestoreTest {
    private val current = ReleaseInfo("new", volume = "2", number = "1.5b", language = "en")
    private val prior = ReleaseInfo("old", 100L, "1", "1.5a", "en", unsafe = true)
    private val oldTime = ReleaseActivity(
        "old",
        "c",
        200L,
        100L,
        sessions = listOf(ReleaseSession(200, 100)),
        unsafe = true,
    )

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `two releases at one address survive wire and repeated restore without swapping history`(type: StoredType) =
        checkRestore(type) {
            val chapters = listOf(Row(prior, true), Row(current.copy(unsafe = true)))
            restore(chapters, listOf(oldTime))
            val initial = export()
            restore(chapters.reversed(), listOf(oldTime))
            export() shouldBe initial
            initial.values.map { it.key }.sorted() shouldBe listOf("new", "old")
            val file = TranslationFileBindings(device.database).addresses().values.single()
            initial.values.single { it.key == "old" } shouldBe prior.copy(fileAddress = file)
            activity() shouldBe listOf(oldTime)
            state() shouldBe RestoredChapterState(false, false, 0)
            restore(listOf(Row(null, true)))
            conflicts shouldBe 1
            state() shouldBe RestoredChapterState(false, false, 0)
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `unrelated backup keys leave history at its address when captions trade places`(type: StoredType) {
        for (keyed in listOf(false, true)) {
            checkRestore(type) {
                fun key(n: Int) = ReleaseInfo("r:" + n.toString().padStart(32, '0'))
                val rain = Row(key(1), url = "c", name = "Rain", number = 1.0)
                val snow = Row(key(2), url = "d", name = "Snow", number = 2.0)
                restore(listOf(rain, snow))
                val entries = listOf(
                    rain.copy(info = key(3), url = "d", number = 2.0),
                    snow.copy(info = key(4), url = "c", number = 1.0, read = true, progress = 4L),
                )
                val log = if (keyed) listOf(ReleaseActivity(key(4).key, "c", 300, 20)) else emptyList()
                repeat(2) {
                    restore(entries, log, legacyHistory = true)
                    state("c") shouldBe RestoredChapterState(true, true, 4)
                    state("d") shouldBe RestoredChapterState(false, false, 0)
                    val history = activity().single()
                    history.url shouldBe "c"
                    history.key shouldBe key(1).key
                    history.duration shouldBe if (keyed) 20L else 50L
                    conflicts shouldBe 0
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a proven move follows the release while a stale alias cannot claim the new occupant`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(current, url = "now"), Row(ReleaseInfo("other"))))
            restore(listOf(Row(current, true)), listOf(ReleaseActivity("new", "c", 111L, 40L)))
            state("now") shouldBe RestoredChapterState(true, true, 4)
            state() shouldBe RestoredChapterState(false, false, 0)
            activity().single().url shouldBe "now"
            restore(listOf(Row(null, true)))
            state() shouldBe RestoredChapterState(false, false, 0)
            conflicts shouldBe 1
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a foreign title key and conflicting exact labels never authorize a URL merge`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(current)))
            restore(listOf(Row(current, true)), owner = "foreign")
            store.export(type, listOf(2L)) shouldBe emptyMap()
            restore(listOf(Row(current.copy(number = "1.5a"), true)))
            restore(listOf(Row(current.copy(key = "another"), true)))
            state() shouldBe RestoredChapterState(false, false, 0)
            conflicts shouldBe 3
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `the newest ordered resets beat older and unversioned flags and edits`(type: StoredType) =
        checkRestore(type) {
            val first = Row(edited(true, 1), true)
            val reset = Row(edited(false, 2))
            restore(listOf(first))
            state() shouldBe RestoredChapterState(true, true, 4)
            export().values.single().copyMark shouldBe 0L
            restore(listOf(reset))
            restore(listOf(first))
            restore(listOf(Row(null, true)))
            restore(listOf(reset))
            val restored = export().values.single()
            restored.decisions.associateBy { it.field } shouldBe reset.info!!.decisions.associateBy { it.field }
            restored.sourceNumber shouldBe null
            restored.copyMark shouldBe null
            state() shouldBe RestoredChapterState(false, false, 0)
            conflicts shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an unordered remote edit cannot displace a local reset even at a larger revision`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(edited(false, 2))))
            restore(listOf(Row(edited(true, 90, "other"), true)))
            state() shouldBe RestoredChapterState(false, false, 0)
            export().values.single().decisions.map { it.origin }.distinct() shouldBe listOf("writer")
            conflicts shouldBe 4
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an old backup cannot erase precise labels or acquire a second row`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(current)))
            restore(listOf(Row(null, true), Row(null)))
            export().values.single() shouldBe current
            state() shouldBe RestoredChapterState(true, true, 4)
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `new progress after the same unread action survives both restore orders`(type: StoredType) =
        checkRestore(type) {
            val row = Row(edited(false, 2))
            restore(listOf(row))
            restore(listOf(row.copy(progress = 12)))
            restore(listOf(row))
            state() shouldBe RestoredChapterState(false, false, 12)
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an older live backup cannot undo a reset settled while restoring a missing local file`(type: StoredType) =
        checkRestore(type) {
            val _ = device.driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
            restore(listOf(Row(null)), local = true)
            val id = export().keys.single()
            val start = checkNotNull(marks.coverage(type, 1, id, "c"))
            val part = checkNotNull(marks.setCoverage(start, ChapterCoverage(5, 5, 1, 2)))
            val backup = Row(export().values.single())
            part.revision shouldBe 1L
            val reset = checkNotNull(marks.setCoverage(part, null))
            reset.revision shouldBe 2L
            val tombstones = removeLocal(id)
            tombstones.byOwner(type, 1) shouldBe listOf("c")

            repeat(2) {
                restore(listOf(backup), local = true)
                tombstones.byOwner(type, 1) shouldBe emptyList()
                export().values.single().decisions.single { it.field == "coverage" } shouldBe
                    ReleaseDecision("coverage", true, null, checkNotNull(reset.origin), 2)
            }
            conflicts shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a restored older read cannot erase an explicit reset while a local file is missing`(type: StoredType) =
        checkRestore(type) {
            val _ = device.driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
            fun flags(set: Boolean, revision: Long) = edited(set, revision).let { info ->
                ReleaseInfo(info.key, decisions = info.decisions.take(2))
            }
            val old = Row(flags(true, 1), true)
            restore(listOf(old), local = true)
            restore(listOf(Row(flags(false, 2))), local = true)
            val id = export().keys.single()
            val tombstones = removeLocal(id)
            val saved = tombstones.getByOwners(type, listOf(1L)).getValue(1L).single()
            saved.flags.map { it.revision } shouldBe listOf(2L, 2L)
            repeat(2) {
                restore(listOf(old), local = true)
                state() shouldBe RestoredChapterState(false, false, 0)
            }
            restore(listOf(Row(flags(true, 3), true)), local = true)
            state() shouldBe RestoredChapterState(true, true, 4)
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an older release cannot reset a recreated file after it disappears again`(type: StoredType) =
        checkRestore(type) {
            val _ = device.driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
            val fresh = ReleaseInfo("r:0123456789abcdef0123456789abcdef", decisions = edited(true, 1).decisions.take(2))
            val former =
                ReleaseInfo("r:fedcba9876543210fedcba9876543210", decisions = edited(false, 9).decisions.take(2))
            restore(listOf(Row(fresh, true)), local = true)
            val id = export().keys.single()
            val tombstones = removeLocal(id)
            tombstones.byOwner(type, 1) shouldBe listOf("c")

            rejectFormer { restore(listOf(Row(former)), local = true) }
            restore(listOf(Row(ReleaseInfo(fresh.key))), local = true)
            state() shouldBe RestoredChapterState(true, true, 4)
            val saved = export().values.single()
            saved.key shouldBe fresh.key
            saved.decisions.toSet() shouldBe fresh.decisions.toSet()
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a former local release cannot supply progress or legacy history for a returning file`(type: StoredType) =
        checkRestore(type) {
            val key = "r:0123456789abcdef0123456789abcdef"
            val saved = BackupChapterTombstone("c", bookmark = true, progress = 2, releaseKey = key)
            restore(emptyList(), removed = listOf(saved), local = true)
            val former = ReleaseInfo("r:fedcba9876543210fedcba9876543210")
            val input = Row(former, true, progress = 9, name = "Chapter 999")

            rejectFormer { restore(listOf(input), legacyHistory = true, local = true) }
            conflicts shouldBe 2
            restore(listOf(Row(ReleaseInfo(key), name = "Chapter 1.5")), local = true)
            state() shouldBe RestoredChapterState(false, true, 2)
            export().values.single().key shouldBe key
            activity() shouldBe emptyList()
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `replaying a former local release cannot attach its bookmark or keyed history`(type: StoredType) =
        checkRestore(type) {
            val key = "r:0123456789abcdef0123456789abcdef"
            val saved = BackupChapterTombstone("c", progress = 2, releaseKey = key)
            restore(emptyList(), removed = listOf(saved), local = true)
            val former = ReleaseInfo("r:fedcba9876543210fedcba9876543210")
            val input = Row(former, true, progress = 9, name = "Chapter 999")
            val time = ReleaseActivity(former.key, "c", 300, 50, label = ReleaseLabel(input.name, input.number))

            rejectFormer {
                restore(listOf(input), listOf(time), local = true)
                restore(emptyList(), listOf(time), local = true)
            }
            conflicts shouldBe 4
            restore(listOf(Row(null)), local = true)
            state() shouldBe RestoredChapterState(false, false, 2)
            export().values.single().key shouldBe key
            activity() shouldBe emptyList()
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a former release cannot correct the number or copy mark of a returning file`(type: StoredType) =
        checkRestore(type) {
            val key = "r:0123456789abcdef0123456789abcdef"
            val flags = edited(false, 1).decisions.take(2)
            val saved = BackupChapterTombstone("c", flags = flags, releaseKey = key)
            restore(emptyList(), removed = listOf(saved), local = true)
            val former = edited(true, 9).copy(key = "r:fedcba9876543210fedcba9876543210")

            rejectFormer { restore(listOf(Row(former, true)), local = true) }
            restore(listOf(Row(ReleaseInfo(key))), local = true)
            val (id, info) = export().entries.single()
            info.key shouldBe key
            number(id) shouldBe 1.5
            if (type == StoredType.NOVELS) {
                NovelChapterRepositoryImpl(device.database).getById(id)?.rawChapterNumber shouldBe null
            }
            info.sourceNumber shouldBe null
            info.copyMark shouldBe null
            info.decisions.toSet() shouldBe flags.toSet()
            state() shouldBe RestoredChapterState(false, false, 0)
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a returning chapter keeps its local correction and copy mark across repeated restores`(type: StoredType) =
        checkRestore(type) {
            val _ = device.driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
            val local = edited(true, 2).copy(key = "r:0123456789abcdef0123456789abcdef")
            restore(listOf(Row(local, true)), local = true)
            val former = edited(false, 9).copy(key = "r:fedcba9876543210fedcba9876543210")
            val older = edited(false, 1).copy(key = local.key)

            for (input in listOf(older, older.copy(key = ""))) {
                val _ = removeLocal(export().keys.single())
                rejectFormer { restore(listOf(Row(former)), local = true) }
                repeat(2) {
                    restore(listOf(Row(input)), local = true)
                    val (id, info) = export().entries.single()
                    info.key shouldBe local.key
                    number(id) shouldBe 5.0
                    info.sourceNumber shouldBe 1.5
                    info.copyMark shouldBe 0L
                }
            }
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `settling a missing file keeps later progress under the same unread revision`(type: StoredType) =
        checkRestore(type) {
            val flags = edited(false, 2).decisions.take(2)
            val removed = BackupChapterTombstone("c", progress = 2, flags = flags, releaseKey = current.key)
            restore(emptyList(), removed = listOf(removed), local = true)
            restore(listOf(Row(current.copy(decisions = flags), progress = 7)), local = true)
            state() shouldBe RestoredChapterState(false, false, 7)
            restore(emptyList(), removed = listOf(removed), local = true)
            state() shouldBe RestoredChapterState(false, false, 7)
            conflicts shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a newer tombstone reset advances live flags and progress together`(type: StoredType) =
        checkRestore(type) {
            val before = edited(true, 1)
            restore(listOf(Row(ReleaseInfo(before.key, decisions = before.decisions.take(2)), true)), local = true)
            val flags = edited(false, 2).decisions.take(2)
            val removed = BackupChapterTombstone("c", progress = 2, flags = flags, releaseKey = current.key)
            repeat(2) {
                restore(emptyList(), removed = listOf(removed), local = true)
                state() shouldBe RestoredChapterState(false, false, 2)
                export().values.single().decisions.toSet() shouldBe flags.toSet()
            }
            restore(emptyList(), removed = listOf(BackupChapterTombstone("c", flags = flags)), local = true)
            state() shouldBe RestoredChapterState(false, false, 2)
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a missing file from an older release cannot reset live or missing flags`(type: StoredType) =
        checkRestore(type) {
            val fresh = edited(true, 1).decisions.take(2)
            val former = edited(false, 9).decisions.take(2)
            val saved =
                BackupChapterTombstone(
                    "c",
                    read = true,
                    bookmark = true,
                    progress = 4,
                    flags = fresh,
                    releaseKey = "new",
                )
            restore(emptyList(), removed = listOf(saved), local = true)
            val foreign = BackupChapterTombstone("c", flags = former, releaseKey = "old")
            val legacy = BackupChapterTombstone("c", flags = former)
            for (stale in listOf(foreign, legacy)) {
                restore(emptyList(), removed = listOf(stale), local = true)
            }
            val kept = ChapterTombstoneRepositoryImpl(
                device.database,
            ).getByOwners(type, listOf(1L)).getValue(1L).single()
            kept.releaseKey shouldBe "new"
            kept.flags.toSet() shouldBe fresh.toSet()

            restore(listOf(Row(null)), local = true)
            for (stale in listOf(foreign, legacy)) {
                restore(emptyList(), removed = listOf(stale), local = true)
                state() shouldBe RestoredChapterState(true, true, 4)
                export().values.single().key shouldBe "new"
            }
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a backup cannot give another title the key of a missing file`(type: StoredType) =
        checkRestore(type) {
            val saved = BackupChapterTombstone("c", read = true, releaseKey = "held")
            restore(emptyList(), removed = listOf(saved), local = true)
            restore(listOf(Row(ReleaseInfo("held"))), owner = "other", local = true)
            restore(emptyList(), removed = listOf(saved), owner = "other", local = true)
            conflicts shouldBe 2
            restore(listOf(Row(null)), local = true)
            export().values.single().key shouldBe "held"
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `history cannot give a different file the key of a missing chapter`(type: StoredType) =
        checkRestore(type) {
            val saved = BackupChapterTombstone("c", read = true, releaseKey = "held")
            restore(listOf(Row(null, url = "other")), removed = listOf(saved), local = true)
            val record = oldTime.copy(key = "held", url = "other", unsafe = false)
            restore(emptyList(), listOf(record), local = true)
            conflicts shouldBe 1
            activity() shouldBe emptyList()
            (export().values.single().key == "held") shouldBe false
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `keyless decisions from an older backup cannot inherit a later backup's key`(type: StoredType) =
        checkRestore(type) {
            val flags = edited(true, 1).decisions.take(2)
            val saved = BackupChapterTombstone("c", read = true, bookmark = true, progress = 4, flags = flags)
            restore(emptyList(), removed = listOf(saved), local = true)
            val former = ReleaseInfo("other", decisions = edited(false, 9).decisions.take(2))
            repeat(2) {
                restore(listOf(Row(former)), local = true)
                state() shouldBe RestoredChapterState(true, true, 4)
            }
            val kept = export().values.single()
            (kept.key == former.key) shouldBe false
            kept.decisions.toSet() shouldBe flags.toSet()
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a reset in an imported tombstone cannot order an unstamped live read`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(null, true)), local = true)
            val removed = BackupChapterTombstone("c", flags = edited(false, 2).decisions.take(2))
            restore(emptyList(), removed = listOf(removed), local = true)
            state() shouldBe RestoredChapterState(true, true, 4)
            export().values.single().decisions.isEmpty() shouldBe true
            conflicts shouldBe 1
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an imported tombstone cannot reset unstamped activity while a file is missing`(type: StoredType) =
        checkRestore(type) {
            val saved = BackupChapterTombstone("c", read = true, bookmark = true, progress = 4)
            restore(emptyList(), removed = listOf(saved), local = true)
            val reset = BackupChapterTombstone("c", flags = edited(false, 2).decisions.take(2))
            restore(emptyList(), removed = listOf(reset), local = true)
            val kept = ChapterTombstoneRepositoryImpl(device.database)
                .getByOwners(type, listOf(1L)).getValue(1L).single()
            kept.read shouldBe true
            kept.bookmark shouldBe true
            kept.progress shouldBe 4L
            kept.flags shouldBe emptyList()
            conflicts shouldBe 1
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a returning file keeps unstamped progress and bookmark against an imported reset`(type: StoredType) =
        checkRestore(type) {
            val saved = BackupChapterTombstone("c", bookmark = true, progress = 4)
            restore(emptyList(), removed = listOf(saved), local = true)
            val reset = current.copy(decisions = edited(false, 2).decisions.take(2))
            restore(listOf(Row(reset)), local = true)
            state() shouldBe RestoredChapterState(false, true, 4)
            export().values.single().decisions shouldBe emptyList()
            conflicts shouldBe 2
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a tombstone alone cannot undo explicit resets`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(edited(false, 2))))
            val removed = BackupChapterTombstone("c", read = true, bookmark = true, progress = 4)
            restore(emptyList(), removed = listOf(removed))
            state() shouldBe RestoredChapterState(false, false, 0)
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a retained correction clears by release without changing the active number`(type: StoredType) =
        checkRestore(type) {
            val corrected = edited(true, 1).copy(unavailableAt = 42, unsafe = true)
            val cleared = edited(false, 2).copy(unavailableAt = 42, unsafe = true)
            val live = Row(ReleaseInfo("live", unsafe = true))
            restore(listOf(Row(corrected, true), live))
            restore(listOf(Row(cleared)))
            restore(listOf(Row(corrected, true)))
            val old = export().entries.single { it.value.key == "new" }
            old.value.sourceNumber shouldBe null
            number(old.key) shouldBe 1.5
            number(export().entries.single { it.value.key == "live" }.key) shouldBe 1.5
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `different activity and chapter keys in a single backup cannot meet by URL`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(current)), listOf(oldTime.copy(unsafe = false)))
            conflicts shouldBe 1
            activity() shouldBe emptyList()
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `history alone can reserve one unclaimed row but competing keys cannot`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(null)))
            val time = oldTime.copy(key = "r:0123456789abcdef0123456789abcdef", unsafe = false)
            restore(emptyList(), listOf(time, time.copy(key = "another")))
            conflicts shouldBe 2
            activity() shouldBe emptyList()
            restore(emptyList(), listOf(time))
            export().values.single().key shouldBe time.key
            restore(emptyList(), listOf(time.copy(duration = 200L)))
            activity().single().duration shouldBe 200L
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `marking an unfinished chapter unread prevents an older backup restoring its position`(type: StoredType) =
        checkRestore(type) {
            val partial = Row(current, progress = 18)
            restore(listOf(partial))
            rewind()
            restore(listOf(partial))
            state().progress shouldBe 0L
            export().values.single().decisions.single().value shouldBe "0"
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `conflicting printed volumes cannot share an unkeyed backup address on a clean device`(type: StoredType) =
        checkRestore(type) {
            val first = Row(null, name = "Vol. 1 Ch. 1", number = 1.0)
            val second = Row(null, read = true, name = "Vol. 2 Ch. 1", number = 1.0)
            restore(listOf(first, second))
            (conflicts > 0) shouldBe true
            ReleaseLedger(device.database).rows(type, 1L).isEmpty() shouldBe true
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an incomplete restore cannot assign a swapped caption to its former slot`(type: StoredType) =
        checkRestore(type) {
            val rain = Row(null, url = "a", number = 1.0, name = "Rain")
            val snow = Row(null, url = "b", number = 2.0, name = "Snow")
            restore(listOf(rain, snow))
            val dispute = Row(ReleaseInfo(unsafe = true), url = "c")
            restore(listOf(rain.copy(name = "Snow", read = true), snow.copy(name = "Rain"), dispute))
            state("a").read shouldBe false
            state("b").read shouldBe false
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `compatible old duplicates retain all supplied facts on the first pass`(type: StoredType) =
        checkRestore(type) {
            val copies = listOf(Row(ReleaseInfo(volume = "2")), Row(ReleaseInfo(number = "1.5b")))
            restore(copies)
            val first = export().values.single()
            first.volume shouldBe "2"
            first.number shouldBe "1.5b"
            restore(copies.reversed())
            export().values.single() shouldBe first
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `activity alone proves a former address and isolates its next occupant`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(current, url = "now"), Row(ReleaseInfo("other"))))
            restore(emptyList(), listOf(ReleaseActivity("new", "c", 900L, 50L)))
            restore(listOf(Row(null, true)))
            state().read shouldBe false
            activity().single().url shouldBe "now"
            conflicts shouldBe 1
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a known move wins over a preceding legacy row at the target`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(current, url = "now")))
            restore(listOf(Row(null, url = "now"), Row(current, true)))
            state("now") shouldBe RestoredChapterState(true, true, 4)
            conflicts shouldBe 1
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `legacy history without chapters reports a reused address once`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(prior), Row(current.copy(unsafe = true))))
            restore(emptyList(), legacyHistory = true)
            conflicts shouldBe 1
            activity() shouldBe emptyList()
        }

    @Test
    fun `a legacy novel timestamp cannot seed the new occupant of a disputed address`() =
        checkRestore(StoredType.NOVELS) {
            restore(listOf(Row(prior), Row(current.copy(unsafe = true))))
            restore(listOf(Row(null, true)), lastRead = 500L)
            restore(emptyList(), lastRead = 500L)
            activity() shouldBe emptyList()
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an isolated record without a portable key cannot fall back to a shared URL`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(current)))
            restore(listOf(Row(null, true)), forceSeparate = true)
            restore(listOf(Row(ReleaseInfo("  "), true)))
            state().read shouldBe false
            conflicts shouldBe 2
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an incompatible volume blocks the incomplete duplicate even when last`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(current)))
            val copies = listOf(Row(null, true), Row(ReleaseInfo(volume = "1")))
            restore(copies)
            state().read shouldBe false
            restore(copies.reversed())
            state().read shouldBe false
        }

    @ParameterizedTest
    @CsvSource(
        "MANGA,unavailable",
        "NOVELS,unavailable",
        "MANGA,corrected",
        "NOVELS,corrected",
        "MANGA,backup corrected",
        "NOVELS,backup corrected",
        "MANGA,backup unavailable",
        "NOVELS,backup unavailable",
    )
    fun `one odd chapter holds back only itself`(type: StoredType, odd: String) = checkRestore(type) {
        fun chapter(n: Int, at: String) =
            Row(null, url = "/$at/$n", number = n.toDouble(), name = "Chapter $n: Title $n")
        val extra = Row(null, url = "odd", number = 50.0, name = "Chapter 50: Odd")
        val gone = extra.copy(info = prior.copy(key = "r:0123456789abcdef0123456789abcdef"))
        val corrected = extra.copy(info = ReleaseInfo(sourceNumber = 50.0), number = 51.0)
        val listed = (1..6).map { chapter(it, "new") } + Row(null, url = "same", number = 9.0, name = "Rain")
        val saved = (1..6).map { chapter(it, "old").copy(read = true) } +
            Row(null, read = true, url = "same", number = 10.0, name = "Chapter 10: Rain")
        restore(
            listed + when (odd) {
                "unavailable" -> gone
                "corrected" -> corrected
                else -> extra
            },
        )

        restore(
            saved + when (odd) {
                "backup corrected" -> corrected
                "backup unavailable" -> gone.copy(url = "gone")
                else -> extra
            },
        )

        listed.forEach { state(it.url).read shouldBe true }
        // The unavailable chapter is not taken for the one the backup lists at its link.
        conflicts shouldBe if (odd == "unavailable") 1 else 0
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a moved link does not take marks an odd chapter could own`(type: StoredType) = checkRestore(type) {
        val twin = Row(prior, url = "gone", number = 5.0, name = "Chapter 5")
        val other = Row(null, url = "x", number = 1.0)
        restore(listOf(twin, Row(null, url = "/new/5", number = 5.0, name = "Chapter 5"), other))

        restore(listOf(Row(null, true, url = "/old/5", number = 5.0, name = "Chapter 5"), other))

        state("/new/5").read shouldBe false
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an edit made before chapters had keys reaches a device with keys of its own`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(null)))
            val local = export().values.single()
            val edited = ReleaseInfo("r:0123456789abcdef0123456789abcdef", sourceNumber = 1.5, copyMark = 0L)

            repeat(2) { restore(listOf(Row(edited, number = 5.0))) }

            val saved = export().values.single()
            saved.key shouldBe local.key
            saved.sourceNumber shouldBe 1.5
            saved.copyMark shouldBe 0L
            conflicts shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `independently backed up copies of a legacy library still restore by an undisputed address`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(null)))
            val local = export().values.single()
            val (other, later) = MangaRestoreHarness.create().use { second ->
                val copy = Device(type, second, scope)
                copy.restore(listOf(Row(null)))
                val info = copy.export().values.single()
                copy.restore(emptyList(), listOf(ReleaseActivity(info.key, "c", 300L, 100L)))
                info to copy.activity()
            }
            (local.key == other.key) shouldBe false
            val log = ReleaseActivity(other.key, "c", 150L, 50L)
            restore(listOf(Row(other, true)), listOf(log))
            state() shouldBe RestoredChapterState(true, true, 4)
            export().values.single().key shouldBe local.key
            activity().single().duration shouldBe 50L
            val next = later.single()
            val label = checkNotNull(next.label)
            restore(emptyList(), listOf(next.copy(label = label.copy(name = "Other", sourceNumber = 3.0))))
            activity().single().duration shouldBe 50L
            conflicts shouldBe 1
            // An unchanged caption at a new inferred position follows the same rule as refresh.
            restore(emptyList(), listOf(next.copy(label = label.copy(sourceNumber = 2.0))))
            activity().single().duration shouldBe 100L
            repeat(2) { restore(emptyList(), later) }
            activity().single().duration shouldBe 100L
            export().values.single().key shouldBe local.key
            conflicts shouldBe 1
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `legacy float rounding cannot block a match or override conflicting labels`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(ReleaseInfo(number = "1.1a"), number = 1.1)))
            val local = export().values.single()
            val rounded = 1.1f.toDouble()
            val other = local.copy(key = "r:0123456789abcdef0123456789abcdef")
            restore(listOf(Row(other.copy(number = "1.1b"), true, number = rounded)))
            state().read shouldBe false
            conflicts shouldBe 1
            restore(listOf(Row(other, true, number = rounded)))
            state().read shouldBe true
            conflicts shouldBe 1
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `history cannot claim a different unkeyed chapter or contradict a known release`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(current.copy(key = ""))))
            val wrong = ReleaseActivity("wrong", "c", 300, 90, label = ReleaseLabel("Other", 2.0))
            restore(emptyList(), listOf(wrong))
            conflicts shouldBe 1
            activity() shouldBe emptyList()
            val local = export().values.single()
            (local.key == wrong.key) shouldBe false
            val label = ReleaseLabel("Chapter", 1.5, volume = "3")
            restore(emptyList(), listOf(wrong.copy(key = local.key, label = label)))
            conflicts shouldBe 2
            activity() shouldBe emptyList()
            restore(emptyList(), listOf(wrong.copy(key = local.key, label = label.copy(volume = "2"))))
            activity().single().duration shouldBe 90L
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a keyed chapter must match the source number even before the first export`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(null)))
            restore(listOf(Row(current, true, number = 2.0)))
            state().read shouldBe false
            conflicts shouldBe 1
            restore(listOf(Row(current, true)))
            state().read shouldBe true
            export().values.single().key shouldBe current.key
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `history for a moved key reserves both addresses before any fallback`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(null)))
            val key = export().values.single().key
            val known = ReleaseActivity(key, "before", 300, 100)
            val other = "r:0123456789abcdef0123456789abcdef"
            val rival = ReleaseActivity(other, "c", 400, 30, label = ReleaseLabel("Chapter", 1.5))
            restore(emptyList(), listOf(known, rival))
            activity().single().duration shouldBe 100L
            conflicts shouldBe 1
            restore(emptyList(), listOf(rival, known))
            activity().single().duration shouldBe 100L
            conflicts shouldBe 2
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `restoring a large title writes portable keys in batches and leaves them alone on repeat`(type: StoredType) =
        runTest {
            var writes = 0
            var reads = 0
            MangaRestoreHarness.create { driver ->
                object : SqlDriver by driver {
                    override fun <R> executeQuery(
                        identifier: Int?,
                        sql: String,
                        mapper: (SqlCursor) -> QueryResult<R>,
                        parameters: Int,
                        binders: (SqlPreparedStatement.() -> Unit)?,
                    ): QueryResult<R> {
                        if ("_release_reference" in sql && "_release_facts" in sql) reads++
                        return driver.executeQuery(identifier, sql, mapper, parameters, binders)
                    }

                    override fun execute(
                        identifier: Int?,
                        sql: String,
                        parameters: Int,
                        binders: (SqlPreparedStatement.() -> Unit)?,
                    ): QueryResult<Long> {
                        if ("_release_reference" in sql && "INSERT" in sql) writes++
                        return driver.execute(identifier, sql, parameters, binders)
                    }
                }
            }.use { harness ->
                val device = Device(type, harness, backgroundScope)
                val rows = keyedRows()
                val log = rows.map { ReleaseActivity(checkNotNull(it.info).key, it.url, 300L, 100L) }
                device.restore(rows, log)
                val initial = writes
                initial shouldBe 3
                reads shouldBe 2
                reads = 0
                val advanced = rows.last().copy(progress = 3L)
                val later = log.last().copy(readAt = 500L)
                device.restore(listOf(advanced) + rows.dropLast(1).reversed(), listOf(later))
                reads shouldBe 1
                writes shouldBe initial
                device.conflicts shouldBe 0
                device.state(advanced.url).progress shouldBe 3L
                val activity = device.activity()
                activity.single { it.key == later.key }.readAt shouldBe later.readAt
                activity.associate { it.url to it.key } shouldBe log.associate { it.url to it.key }
            }
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a failure in the last key batch rolls back chapters and earlier batches`(type: StoredType) =
        checkRestore(type) {
            val rows = keyedRows()
            val table = when (type) {
                StoredType.MANGA -> "manga_release_reference"
                StoredType.NOVELS -> "novel_release_reference"
            }
            device.driver.execute(
                null,
                """
                CREATE TRIGGER reject_last BEFORE INSERT ON $table
                WHEN NEW.release_key = '${checkNotNull(rows.last().info).key}'
                BEGIN SELECT RAISE(ABORT, 'last key'); END
                """.trimIndent(),
                0,
            ).await()
            shouldThrow<SQLException> { restore(rows) }
            store.export(type, listOf(1L)).isEmpty() shouldBe true
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a corrected chapter can return and be reset after a retained backup crosses devices`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(current)))
            ChapterNumberOverrideRepositoryImpl(device.database).set(type, 1L, "c", 5.0)
            val ledger = ReleaseLedger(device.database)
            val _ = ledger.retain(type, ledger.rows(type, 1L).single(), at = 100, confirm = false)

            val backup = backupChapters()
            backup.separateChapters.single().sourceChapterNumber shouldBe 1.5
            MangaRestoreHarness.create().use { fresh ->
                val copy = Device(type, fresh, scope)
                copy.restore(backup)
                copy.conflicts shouldBe 0
                val restored = ReleaseLedger(fresh.database)
                val row = restored.rows(type, 1L).single()
                row.since shouldBe 100L
                val _ = restored.link(type, row, row.url, null, "return", 200, false, false, null)
                copy.number(row.id) shouldBe 5.0
                ChapterNumberOverrideRepositoryImpl(fresh.database).clear(type, row.owner, row.url)
                copy.number(row.id) shouldBe 1.5
                copy.export().values.single().sourceNumber shouldBe null
                val active = restored.rows(type, row.owner).single()
                val _ = restored.retain(type, active, at = 300, confirm = false)
                copy.export().values.single().sourceNumber shouldBe null
            }
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a legacy correction survives retention and a manual link on another device`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(current.copy(sourceNumber = 1.5))))
            val ledger = ReleaseLedger(device.database)
            val _ = ledger.retain(type, ledger.rows(type, 1L).single(), at = 100, confirm = false)
            val backup = backupChapters()
            backup.separateChapters.single().release?.decisions shouldBe emptyList()

            MangaRestoreHarness.create().use { fresh ->
                val copy = Device(type, fresh, scope)
                copy.restore(backup)
                copy.restore(listOf(Row(ReleaseInfo("target"), url = "next", number = 5.0)))
                val restored = ReleaseLedger(fresh.database)
                val rows = restored.rows(type, 1L)
                val row = rows.single { it.since != null }
                val target = rows.single { it.since == null }
                val _ = restored.link(type, row, target.url, target, "manual", 200, false, false, null)
                copy.export().getValue(row.id).sourceNumber shouldBe 1.5
                ChapterNumberOverrideRepositoryImpl(fresh.database).clear(type, row.owner, target.url)
                copy.number(row.id) shouldBe 1.5
                copy.conflicts shouldBe 0
            }
        }

    @Test
    fun `a keyed retained manga chapter keeps the larger page count in either restore order`() =
        checkRestore(StoredType.MANGA) {
            restore(listOf(Row(prior)))
            val id = export().keys.single()
            val backup = backupChapters() as BackupManga
            val chapter = backup.separateChapters.single()
            chapter.pageCount = 12L
            restore(backup)
            device.chapters.getChapterById(id)?.pageCount shouldBe 12
            chapter.pageCount = 42L
            restore(backup)
            device.chapters.getChapterById(id)?.pageCount shouldBe 42
            chapter.pageCount = 12L
            restore(backup)
            device.chapters.getChapterById(id)?.pageCount shouldBe 42
            conflicts shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a retained row accepts both numbers of a legacy correction before returning`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(prior)))
            restore(listOf(Row(prior.copy(sourceNumber = 1.5), number = 5.0)))
            val ledger = ReleaseLedger(device.database)
            val row = ledger.rows(type, 1L).single()
            row.number shouldBe 5.0
            val _ = ledger.link(type, row, row.url, null, "return", 200, false, false, null)
            export().getValue(row.id).sourceNumber shouldBe 1.5
            ChapterNumberOverrideRepositoryImpl(device.database).clear(type, row.owner, row.url)
            number(row.id) shouldBe 1.5
            conflicts shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `undo keeps the original number of a correction made after linking`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(prior, url = "before"), Row(current)))
            val ledger = ReleaseLedger(device.database)
            val rows = ledger.rows(type, 1L)
            val old = rows.single { it.since != null }
            val target = rows.single { it.since == null }
            val id = ledger.link(type, old, target.url, target, "manual", 200, false, false, null)
            ChapterNumberOverrideRepositoryImpl(device.database).set(type, 1L, target.url, 5.0)
            val linked = ledger.rows(type, 1L)
            val record = checkNotNull(ledger.record(id))
            ledger.undo(type, linked.single { it.id == old.id }, record, linked.single { it.id == target.id })
            ledger.forget(id, record.sequence)
            val backup = backupChapters()
            backup.separateChapters.single().sourceChapterNumber shouldBe 1.5
            backup.chapters.single().sourceChapterNumber shouldBe null
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `export omits the empty undo target until it gains a file claim`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(prior, url = "before"), Row(current)))
            val ledger = ReleaseLedger(device.database)
            val rows = ledger.rows(type, 1L)
            val old = rows.single { it.since != null }
            val target = rows.single { it.since == null }
            val _ = ledger.link(type, old, target.url, target, "manual", 200, false, false, null)
            ChapterNumberOverrideRepositoryImpl(device.database).set(type, 1L, target.url, 5.0)

            val backup = backupChapters()
            backup.chapters.single().release?.key shouldBe prior.key
            backup.separateChapters shouldBe emptyList()

            val shadow = ledger.rows(type, 1L).single { it.id == target.id }
            ReleaseTransfers(ledger).protect(checkNotNull(shadow.recovery), "root", "source/title/c", "proof")
            backupChapters().separateChapters.map { it.release?.key }.toSet() shouldBe setOf(prior.key, current.key)
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `both restore directions recognize a prologue insertion across later backups`(type: StoredType) {
        for (expanded in listOf(false, true)) {
            checkRestore(type) {
                val local = if (expanded) listOf("p", "a", "b") else listOf("a", "b")
                val incoming = if (expanded) listOf("a", "b") else listOf("p", "a", "b")
                restore(positions(local))
                val earlier = export().keys
                val rows = positions(incoming, keyed = true)
                for (progress in listOf(3L, 7L)) {
                    val entries = rows.map { if (it.url == "a") it.copy(progress = progress) else it }
                    val key = checkNotNull(rows.single { it.url == "a" }.info).key
                    restore(entries.reversed(), listOf(ReleaseActivity(key, "a", 300L, progress)))
                    state("a").progress shouldBe progress
                    state("b").read shouldBe false
                    state("p").progress shouldBe 0L
                    activity().single().duration shouldBe progress
                    activity().single().url shouldBe "a"
                    export().keys.containsAll(earlier) shouldBe true
                    conflicts shouldBe 0
                }
            }
        }
    }

    private fun positions(urls: List<String>, keyed: Boolean = false) = urls.mapIndexed { index, url ->
        val key = if (keyed) ReleaseInfo("r:" + url.first().code.toString(16).padStart(32, '0')) else null
        Row(key, url = url, number = index + 1.0, name = "Chapter ${index + 1}")
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an undisputed link keeps progress across gaps and changes of numbering`(type: StoredType) {
        val incoming = positions(listOf("p", "a", "b"), keyed = true)
        val (intro, first, second) = incoming
        val cases = listOf(
            incoming.drop(1),
            listOf(intro, first, second.copy(number = 4.0, name = "Chapter 4")),
            listOf(intro, first, second.copy(name = "Volume 2 Chapter 3")),
        )
        for (rows in cases) {
            checkRestore(type) {
                restore(positions(listOf("a", "b")))
                restore(rows.map { if (it.url == "a") it.copy(progress = 9) else it })
                state("a").progress shouldBe 9L
                conflicts shouldBe 0
            }
        }
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a disputed run cannot authorize a restore by list position`(type: StoredType) {
        val incoming = positions(listOf("p", "a", "b"), keyed = true)
        val (intro, first, second) = incoming
        val label = checkNotNull(second.info)
        val cases = listOf(
            incoming + second,
            listOf(intro, first, second.copy(info = label.copy(sourceNumber = 2.0))),
            listOf(intro, first, second.copy(info = label.copy(unsafe = true))),
            listOf(intro, first, second.copy(info = first.info)),
        )
        for (rows in cases) {
            checkRestore(type) {
                restore(positions(listOf("a", "b")))
                restore(rows.map { if (it.url == "a") it.copy(progress = 9) else it })
                state("a").progress shouldBe 0L
                (conflicts > 0) shouldBe true
            }
        }
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a shifted list position keeps progress and history across devices`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(null, name = "Nightfall", number = 25.0)))
            val local = export().values.single()
            val other = ReleaseInfo("r:0123456789abcdef0123456789abcdef")
            val before = Row(other, true, name = "Nightfall", number = 24.0)
            val history = ReleaseActivity(other.key, "c", 300, 50, label = ReleaseLabel(before.name, before.number))
            restore(emptyList(), listOf(history))
            restore(listOf(before))
            state() shouldBe RestoredChapterState(true, true, 4)
            activity().single().duration shouldBe 50L
            export().values.single().key shouldBe local.key
            conflicts shouldBe 0
        }

    /** The source counts by place, and lists more chapters now than when the backup was made. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a pre-key backup follows a repair past a shifted list position`(type: StoredType) = checkRestore(type) {
        restore(listOf(Row(ReleaseInfo("release"), name = "Nightfall", number = 25.0)))
        val ledger = ReleaseLedger(device.database)
        val _ = ledger.link(type, ledger.rows(type, 1L).single(), "now", null, "repair", 200, false, false, null)

        restore(listOf(Row(null, true, name = "Nightfall", number = 24.0)))

        state("now").read shouldBe true
        conflicts shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `one volume spelled two ways is no contradiction`(type: StoredType) = checkRestore(type) {
        restore(listOf(Row(ReleaseInfo("release", volume = "1", number = "5"), name = "Chapter 5", number = 5.0)))

        restore(
            listOf(Row(ReleaseInfo("release", volume = "01", number = "05"), true, name = "Chapter 5", number = 5.0)),
        )

        state().read shouldBe true
        conflicts shouldBe 0
    }

    /** One device kept whole links and the other links within the site, which reads as two sites without its address. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a whole link and one within the site pair by the series' own address`(type: StoredType) = checkRestore(type) {
        val series = "https://reader.test/book"
        val whole = Row(null, url = "https://reader.test/read/1", name = "Chapter 1: Dawn", number = 1.0)
        restore(listOf(whole), owner = series)

        restore(listOf(whole.copy(url = "/c/1", read = true)), owner = series)

        state(whole.url).read shouldBe true
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a credit and caption change at a stable link preserve progress`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(null, name = "Dusk", number = 24.0, credit = "Moon")))
            val local = export().values.single()
            val other = ReleaseInfo("r:0123456789abcdef0123456789abcdef")
            val before = Row(other, true, name = "Nightfall", number = 24.0, credit = "Moon")
            restore(listOf(before.copy(credit = "Sun")))
            state().read shouldBe true
            conflicts shouldBe 0
            restore(listOf(before))
            state() shouldBe RestoredChapterState(true, true, 4)
            export().values.single().key shouldBe local.key
            conflicts shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `unchanged empty labels and a later volume keep progress and history on repeat`(type: StoredType) {
        for ((phone, old) in listOf("" to "", "Vol. 2 Ch. 12" to "Ch. 12")) {
            checkRestore(type) {
                restore(listOf(Row(null, name = phone, number = 12.0)))
                val saved = Row(ReleaseInfo("backup"), true, name = old, number = 12.0)
                repeat(2) {
                    restore(listOf(saved), listOf(ReleaseActivity("backup", "c", 300, 50)))
                    state() shouldBe RestoredChapterState(true, true, 4)
                    activity().single().duration shouldBe 50L
                    conflicts shouldBe 0
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `the same caption can move from a guessed fractional position to a supplied number`(type: StoredType) {
        for ((phone, backup) in listOf(100.5 to 101.0, 101.0 to 100.5)) {
            checkRestore(type) {
                restore(listOf(Row(null, name = "Opening", number = phone)))
                val local = export().values.single()
                val other = ReleaseInfo("r:0123456789abcdef0123456789abcdef")
                repeat(2) {
                    restore(listOf(Row(other, true, name = "Opening", number = backup)))
                    state().read shouldBe true
                    export().values.single().key shouldBe local.key
                    conflicts shouldBe 0
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a clean restore finds a moved release's translation at the first address`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(null, read = true)))
            val ledger = ReleaseLedger(device.database)
            val old = ledger.rows(type, 1L).single()
            val _ = ledger.atomic { ledger.link(type, old, "/changed", null, "refresh", 10, false, false, null) }
            TranslationFileBindings(device.database).activeLinks(type, 1L) shouldBe mapOf("c" to "/changed")

            val backup = backupChapters()
            MangaRestoreHarness.create().use { second ->
                val copy = Device(type, second, scope)
                val files = TranslationFileBindings(second.database)
                repeat(2) {
                    copy.restore(backup)
                    copy.state("/changed") shouldBe RestoredChapterState(true, true, 4)
                    files.activeLinks(type, 1L) shouldBe mapOf("c" to "/changed")
                    copy.conflicts shouldBe 0
                }
            }
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a series added before restore can recover a moved translation`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(null, url = "/changed")))
            val moved = current.copy(aliases = listOf("c"), fileAddress = "c")
            repeat(2) {
                restore(listOf(Row(moved, url = "/changed")))
                TranslationFileBindings(device.database).activeLinks(type, 1L) shouldBe mapOf("c" to "/changed")
                conflicts shouldBe 0
            }
        }

    /** The backup says its files stand under another link, but this device's folder already has some under this one. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a translation in the folder keeps its chapter when a backup names another address`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(null, url = "/changed")))
            translations = translationBackup(
                FakeGlossaryRepository(),
                FakeEntryTranslationSettings(),
                object : TranslationFiles by FakeEpochFiles() {
                    override suspend fun untranslatedAddresses(series: TranslatedSeries, urls: Set<String>) =
                        emptySet<String>()
                },
            )
            restore(listOf(Row(current.copy(aliases = listOf("c"), fileAddress = "c"), url = "/changed")))
            TranslationFileBindings(device.database).activeLinks(type, 1L) shouldBe emptyMap()
            conflicts shouldBe 1
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a local receipt or cached translation keeps its own address on restore`(type: StoredType) =
        checkRestore(type) {
            val rows = listOf(Row(null, url = "/paid"), Row(null, url = "/cached"))
            restore(rows)
            val cache = TranslationCacheRepositoryImpl(device.database)
            cache.renew(listOf(RenewedChapter(type, 1, "/paid", "en")), 5)
            val id = ReleaseLedger(device.database).rows(type, 1).single { it.url == "/cached" }.id
            cache.put(mapOf("unit" to "local"), CachedChapter(type, 1, id))
            restore(
                rows.map { row ->
                    val old = "/old" + row.url
                    row.copy(info = ReleaseInfo(row.url, aliases = listOf(old), fileAddress = old))
                },
            )
            TranslationFileBindings(device.database).addresses() shouldBe emptyMap()
            conflicts shouldBe 2
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a translation cannot be claimed by an unrelated or repeated backup`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(current)))
            val files = TranslationFileBindings(device.database)
            val bad = listOf(
                Row(current.copy(fileAddress = "/changed", aliases = listOf("/changed"))),
                Row(ReleaseInfo("other", fileAddress = "c", aliases = listOf("c")), url = "/changed"),
                Row(ReleaseInfo("foreign", fileAddress = "/unrelated"), url = "/third"),
            )
            repeat(2) {
                restore(bad)
                files.addresses() shouldBe emptyMap()
            }
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a different translation address is reported without changing the local binding`(type: StoredType) =
        checkRestore(type) {
            val local = current.copy(aliases = listOf("old"), fileAddress = "old")
            restore(listOf(Row(local)))
            repeat(2) {
                val before = conflicts
                restore(listOf(Row(local.copy(aliases = listOf("other"), fileAddress = "other"))))
                TranslationFileBindings(device.database).activeLinks(type, 1L) shouldBe mapOf("old" to "c")
                conflicts shouldBe before + 1
            }
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `restore keeps both translations when a new upload reuses the old link`(type: StoredType) {
        for (existing in listOf(false, true)) {
            checkRestore(type) {
                if (existing) restore(listOf(Row(null, url = "/changed")))
                val files = TranslationFileBindings(device.database)
                val separate = "r:0123456789abcdef0123456789abcdef"
                val moved = current.copy(aliases = listOf("c"), fileAddress = "c")
                val new = ReleaseInfo("other", unsafe = true, fileAddress = separate)
                val both = listOf(Row(moved, url = "/changed"), Row(new))
                for (rows in listOf(both, both.reversed())) {
                    restore(rows)
                    files.activeLinks(type, 1L) shouldBe mapOf("c" to "/changed", separate to "c")
                    conflicts shouldBe 0
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a stable address keeps progress across caption and numbering changes`(type: StoredType) {
        for ((old, changed) in listOf(
            Row(null, name = "Rain", number = 11.0) to Row(null, name = "Chapter 12: Rain", number = 12.0),
            Row(null, name = "Opening", number = 100.5) to Row(null, name = "Opening act", number = 101.0),
            Row(null, name = "Chapter 44", number = 44.0) to Row(null, name = "Chapter 45", number = 45.0),
        )) {
            for ((phone, backup) in listOf(old to changed, changed to old)) {
                checkRestore(type) {
                    val last = Row(null, url = "end", number = 46.0, name = "Chapter 46")
                    restore(listOf(phone, last))
                    val local = export().values.map { it.key }.toSet()
                    val other = ReleaseInfo("r:0123456789abcdef0123456789abcdef")
                    repeat(2) {
                        restore(
                            listOf(backup.copy(info = other, read = true, progress = 4), last),
                            listOf(ReleaseActivity(other.key, "c", 300, 50)),
                        )
                        state() shouldBe RestoredChapterState(true, true, 4)
                        activity().single().duration shouldBe 50L
                        export().values.map { it.key }.toSet() shouldBe local
                        conflicts shouldBe 0
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a shared latest link restores progress in either numbering direction`(type: StoredType) {
        for ((phone, backup) in listOf(44 to 45, 45 to 44)) {
            checkRestore(type) {
                restore(listOf(Row(null, name = "Chapter $phone", number = phone.toDouble())))
                val _ = export()
                val other = ReleaseInfo("r:0123456789abcdef0123456789abcdef")
                restore(listOf(Row(other, true, name = "Chapter $backup", number = backup.toDouble())))
                state().read shouldBe true
                conflicts shouldBe 0
            }
        }
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a subtitle change at an undisputed address keeps progress and history`(type: StoredType) =
        checkRestore(type) {
            restore(listOf(Row(null, name = "Chapter 1.5: Morning")))
            val renamed = Row(current, true, name = "Chapter 1.5: Dawn")
            restore(listOf(renamed), listOf(ReleaseActivity(current.key, "c", 300, 50)))

            state() shouldBe RestoredChapterState(true, true, 4)
            activity().single().duration shouldBe 50L
            conflicts shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an unavailable chapter does not prevent restoring a subtitle change at another link`(type: StoredType) =
        checkRestore(type) {
            val gone = Row(prior, url = "gone")
            val original = Row(null, name = "Chapter 1.5: Morning")
            restore(listOf(gone, original))
            restore(listOf(original.copy(name = "Chapter 1.5: Dawn", read = true, progress = 4)))

            state() shouldBe RestoredChapterState(true, true, 4)
            export().values.single { it.key == prior.key }.unavailableAt shouldBe prior.unavailableAt
            conflicts shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `two different legacy addresses cannot both claim one repaired release`(type: StoredType) =
        checkRestore(type) {
            val name = "Chapter 1.5"
            restore(listOf(Row(ReleaseInfo("release"), name = name)))
            val ledger = ReleaseLedger(device.database)
            for (address in listOf("middle", "now")) {
                val current = ledger.rows(type, 1L).single()
                val _ = ledger.link(type, current, address, null, address, 200, false, false, null)
            }
            val claims = listOf(Row(null, true, name = name), Row(null, false, url = "middle", name = name))
            for (rows in listOf(claims, claims.reversed())) {
                restore(rows, legacyHistory = true)
                state("now").read shouldBe false
                activity().isEmpty() shouldBe true
            }
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a pre-key backup follows a verified repair but not a portable alias`(type: StoredType) =
        checkRestore(type) {
            val name = "Chapter 1.5"
            val original = Row(ReleaseInfo("release", aliases = listOf("copied")), name = name)
            restore(listOf(original))
            val ledger = ReleaseLedger(device.database)
            val row = ledger.rows(type, 1L).single()
            val _ = ledger.link(type, row, "middle", null, "repair", 200, false, false, null)
            val middle = ledger.rows(type, 1L).single()
            val _ = ledger.link(type, middle, "now", null, "again", 300, false, false, null)
            val old = Row(null, true, name = name)
            restore(listOf(old.copy(url = "copied")))
            restore(listOf(old.copy(name = "Chapter 1.5b")))
            state("now").read shouldBe false
            repeat(2) { restore(listOf(old), legacyHistory = true) }
            state("now") shouldBe RestoredChapterState(true, true, 4)
            activity().single().url shouldBe "now"
            activity().single().duration shouldBe 50L
            export().values.single().key shouldBe "release"
            conflicts shouldBe 2
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `only the former address of a repaired release stays reserved`(type: StoredType) =
        checkRestore(type) {
            val moved = current.copy(key = "r:0123456789abcdef0123456789abcdef", aliases = listOf("before"))
            restore(listOf(Row(moved)), listOf(ReleaseActivity(moved.key, "c", 300, 50)))
            val backup = backupChapters()
            backup.chapters.single().release shouldBe moved
            activity().single().unsafe shouldBe false
            store.reservedAddresses(type).map { it.second } shouldBe listOf("before")

            val other = moved.copy(key = "r:fedcba9876543210fedcba9876543210")
            restore(listOf(Row(other, true)))
            state() shouldBe RestoredChapterState(true, true, 4)
            conflicts shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a second edit from the same phone needs the same foreign release`(type: StoredType) =
        checkRestore(type) {
            val _ = device.driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
            restore(listOf(Row(null)))
            val local = export().values.single().key
            val key = "r:0123456789abcdef0123456789abcdef"
            val first = edited(true, 1).copy(key = key)
            val later = edited(false, 2).copy(key = key)
            restore(listOf(Row(first, true)))
            restore(listOf(Row(later.copy(key = "r:fedcba9876543210fedcba9876543210"))))
            state() shouldBe RestoredChapterState(true, true, 4)
            export().values.single().decisions.toSet() shouldBe first.decisions.toSet()
            conflicts shouldBe 4
            repeat(2) {
                restore(listOf(Row(later)))
                restore(listOf(Row(first, true)))
            }
            state() shouldBe RestoredChapterState(false, false, 0)
            val saved = export().values.single()
            saved.key shouldBe local
            saved.decisions.toSet() shouldBe later.decisions.toSet()
            saved.sourceNumber shouldBe null
            saved.copyMark shouldBe null
            conflicts shouldBe 4
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `keyless backups cannot consume a differently labelled missing file even before export`(type: StoredType) {
        for (exported in listOf(false, true)) {
            checkRestore(type) {
                val _ = device.driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
                val original = Row(null, name = "Chapter 1.5", progress = 2)
                restore(listOf(original), local = true)
                val id = if (exported) {
                    export().keys.single()
                } else {
                    ReleaseLedger(device.database).rows(type, 1).single().id
                }
                val _ = removeLocal(id)
                val backup = original.copy(progress = 9)
                rejectFormer { restore(listOf(backup.copy(name = "Chapter 1.5b")), legacyHistory = true, local = true) }
                restore(listOf(backup), legacyHistory = true, local = true)
                state().progress shouldBe 9L
                activity().single().duration shouldBe 50L
                conflicts shouldBe 2
            }
        }
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a returning file still recognizes a later edit from the same remote release`(type: StoredType) =
        checkRestore(type) {
            val _ = device.driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
            val original = Row(null, name = "Chapter 1.5")
            restore(listOf(original), local = true)
            val (id, local) = export().entries.single()
            val key = "r:0123456789abcdef0123456789abcdef"
            fun remote(set: Boolean, revision: Long) = original.copy(
                info = ReleaseInfo(key, decisions = edited(set, revision).decisions.take(2)),
                read = set,
            )
            restore(listOf(remote(true, 1)), local = true)
            state().read shouldBe true
            val _ = removeLocal(id)
            restore(listOf(original), local = true)
            export().values.single().key shouldBe local.key
            state().read shouldBe true
            restore(listOf(remote(false, 2)), local = true)
            state() shouldBe RestoredChapterState(false, false, 0)
            conflicts shouldBe 0
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a missing local file can accept progress only with its original label`(type: StoredType) =
        checkRestore(type) {
            val _ = device.driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
            val original = Row(null, name = "Chapter 1.5", progress = 2, credit = "Moon, Sun")
            restore(listOf(original), local = true)
            val (id, local) = export().entries.single()
            val _ = removeLocal(id)
            val remote = ReleaseInfo("r:0123456789abcdef0123456789abcdef")
            val update = original.copy(info = remote, progress = 9)
            rejectFormer { restore(listOf(update.copy(name = "Chapter 1.5b")), local = true) }
            rejectFormer { restore(listOf(update.copy(groups = listOf("Moon", "Sun"))), local = true) }
            repeat(2) { restore(listOf(update), local = true) }
            state() shouldBe RestoredChapterState(false, false, 9)
            export().values.single().key shouldBe local.key
            conflicts shouldBe 4
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `recreating a release restarts its decision revisions even for the same writer`(type: StoredType) =
        checkRestore(type) {
            val fresh = edited(true, 1).copy(key = "r:0123456789abcdef0123456789abcdef")
            val previous = edited(false, 9).copy(key = "r:fedcba9876543210fedcba9876543210")
            restore(listOf(Row(fresh, true)))
            restore(listOf(Row(previous)))

            state() shouldBe RestoredChapterState(true, true, 4)
            val saved = export().values.single()
            saved.decisions.toSet() shouldBe fresh.decisions.toSet()
            saved.copyMark shouldBe 0L
            saved.sourceNumber shouldBe 1.5
            conflicts shouldBe 4
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `repeating a restore before first export cannot lend its key to local edits`(type: StoredType) =
        checkRestore(type) {
            val fresh = edited(true, 1).copy(key = "")
            val previous = edited(false, 9)
            restore(listOf(Row(fresh, true)))
            repeat(2) { restore(listOf(Row(previous))) }

            state() shouldBe RestoredChapterState(true, true, 4)
            val saved = export().values.single()
            (saved.key == previous.key) shouldBe false
            saved.decisions.toSet() shouldBe fresh.decisions.toSet()
        }

    /** The file of a chapter whose correction and mark were cleared goes and returns, then an older backup still has both. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an older backup cannot bring back an edit cleared before its file went and returned`(type: StoredType) =
        checkRestore(type) {
            val _ = device.driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
            val older = Row(edited(true, 1).copy(key = RETURNING), true)
            val cleared = edited(false, 3).copy(key = RETURNING)
            restore(listOf(older), local = true)
            restore(listOf(Row(cleared)), local = true)

            for (input in listOf(older, older.copy(info = older.info?.copy(key = "")))) {
                val _ = removeLocal(export().keys.single())
                repeat(2) {
                    restore(listOf(input), local = true)
                    val (id, info) = export().entries.single()
                    number(id) shouldBe 1.5
                    info.sourceNumber shouldBe null
                    info.copyMark shouldBe null
                    info.decisions.toSet() shouldBe cleared.decisions.toSet()
                }
            }
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a newer backup's correction is taken after the file went and returned`(type: StoredType) =
        checkRestore(type) {
            val _ = device.driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
            restore(listOf(Row(edited(true, 2).copy(key = RETURNING), true)), local = true)
            val _ = removeLocal(export().keys.single())
            val newer = edited(true, 3).let { info ->
                info.copy(
                    key = RETURNING,
                    decisions = info.decisions.map { if (it.field == "number") it.copy(value = "7.0") else it },
                )
            }

            conflicts = 0
            restore(listOf(Row(newer, true, number = 7.0)), local = true)

            number(export().keys.single()) shouldBe 7.0
            conflicts shouldBe 0
        }

    /** As above from another phone, whose edits are only told apart by having been taken here before. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `another phone's newer correction is taken after the file went and returned`(type: StoredType) =
        checkRestore(type) {
            val _ = device.driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
            fun remote(set: Boolean, revision: Long) = edited(set, revision).let { info ->
                info.copy(
                    key = "r:fedcba9876543210fedcba9876543210",
                    decisions = info.decisions.filter { it.field == "number" || it.field == "copy" },
                )
            }
            restore(listOf(Row(current.copy(key = RETURNING))), local = true)
            restore(listOf(Row(remote(false, 3))), local = true)
            val _ = removeLocal(export().keys.single())

            conflicts = 0
            restore(listOf(Row(remote(true, 4))), local = true)

            number(export().keys.single()) shouldBe 5.0
            conflicts shouldBe 0
        }

    /** The removed file is in this backup too, so a fresh device knows the edit was cleared when the file comes. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a backup of a removed file carries when its edits were cleared`(type: StoredType) = checkRestore(type) {
        val _ = device.driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
        val other = Row(ReleaseInfo("r:fedcba9876543210fedcba9876543210"), url = "d", name = "Other", number = 2.0)
        restore(listOf(Row(edited(false, 3).copy(key = RETURNING)), other), local = true)
        val _ = removeLocal(export().entries.single { it.value.key == RETURNING }.key)
        val backup = backupChapters()
        MangaRestoreHarness.create().use { fresh ->
            with(Device(type, fresh, scope)) {
                restore(backup)
                restore(listOf(Row(edited(true, 1).copy(key = RETURNING), true)))
                val (id, info) = export().entries.single { it.value.key == RETURNING }
                number(id) shouldBe 1.5
                info.sourceNumber shouldBe null
            }
        }
    }

    /** Each phone gives a chapter a key of its own, so only how the chapter reads can tell they are one. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a removed file restored from a backup still takes another phone's reading`(type: StoredType) =
        checkRestore(type) {
            val _ = device.driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
            val other = Row(ReleaseInfo("r:fedcba9876543210fedcba9876543210"), url = "d", name = "Other", number = 2.0)
            restore(listOf(Row(current.copy(key = RETURNING)), other), local = true)
            val _ = removeLocal(export().entries.single { it.value.key == RETURNING }.key)
            val backup = backupChapters()
            val theirs = current.copy(key = "r:00000000000000000000000000000001")
            MangaRestoreHarness.create().use { fresh ->
                with(Device(type, fresh, scope)) {
                    // First as a backup from before labels had it
                    val file = when (backup) {
                        is BackupManga -> backup.chapterTombstones
                        is BackupNovel -> backup.chapterTombstones
                        else -> error("Unexpected backup type")
                    }.single()
                    val label = checkNotNull(file.label)
                    file.label = null
                    restore(backup)
                    file.label = label
                    restore(backup)
                    conflicts = 0
                    restore(listOf(Row(theirs, read = true)))

                    state().read shouldBe true
                    conflicts shouldBe 0
                }
            }
            MangaRestoreHarness.create().use { fresh ->
                with(Device(type, fresh, scope)) {
                    restore(backup)
                    conflicts = 0
                    restore(listOf(Row(theirs, read = true, name = "Another tale", number = 40.0)))

                    conflicts shouldBe 1
                }
            }
        }

    /** Nothing here contradicts it: the History part of a backup was restored where the series has no such chapter. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `history of a chapter this device lacks is no conflict`(type: StoredType) = checkRestore(type) {
        restore(listOf(Row(ReleaseInfo(RETURNING))))
        conflicts = 0

        fun history(label: ReleaseLabel?) =
            ReleaseActivity("r:fedcba9876543210fedcba9876543210", "elsewhere", 200L, 100L, label = label)
        restore(emptyList(), listOf(history(ReleaseLabel("Another tale", 40.0))))

        conflicts shouldBe 0
        activity() shouldBe emptyList()
        // The same chapter under another link, and one nothing is known about, are still told
        restore(emptyList(), listOf(history(ReleaseLabel("Chapter", 1.5))))
        restore(emptyList(), listOf(history(null)))
        conflicts shouldBe 2
    }

    /** The backup has no value for a removed file's correction, so its edit alone may not claim there is one. */
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a removed file's correction is not claimed where its number did not come along`(type: StoredType) =
        checkRestore(type) {
            val _ = device.driver.execute(null, "PRAGMA foreign_keys = ON", 0).await()
            val other = Row(ReleaseInfo("r:fedcba9876543210fedcba9876543210"), url = "d", name = "Other", number = 2.0)
            restore(listOf(Row(edited(true, 3).copy(key = RETURNING), true), other), local = true)
            val _ = removeLocal(export().entries.single { it.value.key == RETURNING }.key)
            val backup = backupChapters()
            MangaRestoreHarness.create().use { fresh ->
                with(Device(type, fresh, scope)) {
                    restore(backup)
                    restore(listOf(Row(current.copy(key = ""))))
                    val (id, info) = export().entries.single { it.value.key == RETURNING }
                    number(id) shouldBe 1.5
                    info.decisions.map { it.field }.toSet() shouldBe setOf("read", "bookmark")
                }
            }
        }

    /** What the source itself gave travels apart from the shown number, which can be guessed from its neighbours. */
    @ParameterizedTest
    @CsvSource("MANGA,,", "NOVELS,,", "MANGA,-1,-1", "NOVELS,-1,-1", "MANGA,1.5,1.5", "NOVELS,1.5,1.5")
    fun `a restored number counts as the source's only when the backup says so`(
        type: StoredType,
        saved: Double?,
        expected: Double?,
    ) = checkRestore(type) {
        restore(listOf(Row(ReleaseInfo(RETURNING, rawNumber = saved))))

        val (id, info) = export().entries.single()
        number(id) shouldBe 1.5
        info.rawNumber shouldBe expected
        // One the device knows is not replaced by another device's
        restore(listOf(Row(ReleaseInfo(RETURNING, rawNumber = 9.0))))
        export().values.single().rawNumber shouldBe (expected ?: 9.0)
    }

    private fun keyedRows() = List(1_003) { index ->
        Row(ReleaseInfo("r:" + index.toString(16).padStart(32, '0')), url = "chapter/$index")
    }

    private fun edited(set: Boolean, revision: Long, writer: String = "writer"): ReleaseInfo {
        val flag = if (set) "1" else "0"
        return current.copy(
            decisions = listOf(
                ReleaseDecision("read", false, flag, writer, revision),
                ReleaseDecision("bookmark", false, flag, writer, revision),
                ReleaseDecision("number", !set, if (set) "5.0" else null, writer, revision),
                ReleaseDecision("copy", !set, null, writer, revision),
            ),
            sourceNumber = if (set) 1.5 else null,
            copyMark = if (set) 0L else null,
        )
    }

    private data class Row(
        val info: ReleaseInfo?,
        val read: Boolean = false,
        val url: String = "c",
        val progress: Long = if (read) 4L else 0L,
        val number: Double = if (info?.sourceNumber != null) 5.0 else 1.5,
        val name: String = "Chapter",
        val credit: String? = null,
        val groups: List<String> = emptyList(),
    )

    private fun checkRestore(type: StoredType, body: suspend Device.() -> Unit) = runTest {
        MangaRestoreHarness.create().use {
            Device(type, it, backgroundScope).body()
        }
    }

    private class Device(
        val type: StoredType,
        val device: MangaRestoreHarness,
        val scope: CoroutineScope,
    ) {
        private val database = device.database
        val marks = ChapterCopyMarkRepositoryImpl(database, scope)
        val store = ReleaseBackupStore(database)
        var conflicts = 0
        var translations = noTranslationBackup()

        suspend fun backupChapters(): BackupReleaseFields<*, *> {
            val tombstones = ChapterTombstoneRepositoryImpl(database)
            return when (type) {
                StoredType.MANGA -> {
                    val entry = BackupManga(1L, "book")
                    val parts = ChapterBackupParts(
                        type,
                        { id: Long -> id },
                        store,
                        tombstones,
                        BackupManga::chapterTombstones,
                    ) { row, read, duration -> BackupHistory(row.url, read, duration) }
                    parts.chapters(listOf(1L to entry), withHistory = false) { ids, releases, placeholders ->
                        val chapters = device.chapters.getForBackup(ids).getValue(1L)
                        entry.writeReleases(chapters, releases.getValue(1L), { it.id }, placeholders) {
                            it.toBackupChapter()
                        }
                    }
                    entry
                }
                StoredType.NOVELS -> {
                    val entry = BackupNovel("src", "book")
                    val parts = ChapterBackupParts(
                        type,
                        { id: Long -> id },
                        store,
                        tombstones,
                        BackupNovel::chapterTombstones,
                    ) { row, read, duration -> BackupNovelHistory(row.url, read, duration, row.listened) }
                    parts.chapters(listOf(1L to entry), withHistory = false) { ids, releases, placeholders ->
                        val chapters = NovelChapterRepositoryImpl(database).getForBackup(ids).getValue(1L)
                        entry.writeReleases(chapters, releases.getValue(1L), { it.id }, placeholders) {
                            it.toBackupNovelChapter()
                        }
                    }
                    entry
                }
            }
        }

        suspend fun rewind() {
            val id = export().keys.single()
            when (type) {
                StoredType.MANGA -> device.chapters.update(
                    ChapterUpdate(id) {
                        read = false
                        lastPageRead = 0
                    },
                )
                StoredType.NOVELS -> NovelChapterRepositoryImpl(database).setReadBulk(listOf(id), false) shouldBe true
            }
        }

        suspend fun rejectFormer(attempt: suspend () -> Unit) {
            val tombstones = ChapterTombstoneRepositoryImpl(database)
            val before = tombstones.getByOwners(type, listOf(1L)).getValue(1L).single()
            repeat(2) {
                attempt()
                tombstones.getByOwners(type, listOf(1L)).getValue(1L).single() shouldBe before
                store.export(type, listOf(1L))[1L].orEmpty().isEmpty() shouldBe true
                activity() shouldBe emptyList()
            }
        }

        suspend fun removeLocal(id: Long): ChapterTombstoneRepositoryImpl {
            val tombstones = ChapterTombstoneRepositoryImpl(device.database)
            val _ = tombstones.capturing(type, 1, listOf(id), emptyList()) {
                when (type) {
                    StoredType.MANGA -> device.database.local_moveQueries.deleteMangaChapter(id)
                    StoredType.NOVELS -> device.database.local_moveQueries.deleteNovelChapter(id)
                }
            }
            return tombstones
        }

        suspend fun export() = store.export(type, listOf(1L)).getValue(1L)
        suspend fun activity() = store.activity(type, listOf(1L))[1L].orEmpty()
        suspend fun number(id: Long) = when (type) {
            StoredType.MANGA -> device.chapters.getChapterById(id)?.chapterNumber
            StoredType.NOVELS -> NovelChapterRepositoryImpl(database).getById(id)?.chapterNumber
        }

        suspend fun state(url: String = "c") = when (type) {
            StoredType.MANGA -> checkNotNull(device.chapters.getChapterByUrlAndMangaId(url, 1)).let {
                RestoredChapterState(it.read, it.bookmark, it.lastPageRead.toLong())
            }
            StoredType.NOVELS -> checkNotNull(NovelChapterRepositoryImpl(database).getByUrlAndNovelId(url, 1)).let {
                RestoredChapterState(it.read, it.bookmark, it.lastTextProgress)
            }
        }

        suspend fun restore(
            rows: List<Row>,
            activity: List<ReleaseActivity> = emptyList(),
            owner: String = "book",
            removed: List<BackupChapterTombstone> = emptyList(),
            legacyHistory: Boolean = false,
            lastRead: Long? = null,
            forceSeparate: Boolean = false,
            local: Boolean = false,
        ) {
            val (separate, plain) = rows.partition { forceSeparate || it.info?.unsafe == true }
            when (type) {
                StoredType.MANGA -> {
                    fun chapter(row: Row) = BackupChapter(
                        row.url,
                        row.name,
                        scanlator = row.credit,
                        scanlators = row.groups,
                        read = row.read,
                        bookmark = row.read,
                        lastPageRead = row.progress,
                        chapterNumber = row.number.toFloat(),
                        preciseChapterNumber = row.number,
                        release = row.info,
                    )
                    val entry = BackupManga(
                        if (local) 0L else 1L,
                        owner,
                        chapters = plain.map(::chapter),
                        separateChapters = separate.map(::chapter),
                        releaseActivity = activity,
                        chapterTombstones = removed,
                        history = if (legacyHistory) listOf(BackupHistory("c", 500, 50)) else emptyList(),
                    )
                    restore(entry)
                }
                StoredType.NOVELS -> {
                    fun chapter(row: Row) = BackupNovelChapter(
                        row.url,
                        row.name,
                        scanlator = row.credit,
                        scanlators = row.groups,
                        read = row.read,
                        bookmark = row.read,
                        lastTextProgress = row.progress,
                        chapterNumber = row.number,
                        release = row.info,
                    )
                    val entry = BackupNovel(
                        if (local) "local" else "src",
                        owner,
                        chapters = plain.map(::chapter),
                        separateChapters = separate.map(::chapter),
                        releaseActivity = activity,
                        chapterTombstones = removed,
                        lastReadAt = lastRead,
                        history = if (legacyHistory) listOf(BackupNovelHistory("c", 500, 50)) else emptyList(),
                    )
                    restore(entry)
                }
            }
        }

        suspend fun restore(entry: BackupReleaseFields<*, *>) {
            when (entry) {
                is BackupManga -> {
                    val wire = ProtoBuf.encodeToByteArray(BackupManga.serializer(), entry)
                    val decoded = ProtoBuf.decodeFromByteArray(BackupManga.serializer(), wire)
                    mangaRestorer(database, copyMarks = marks, translationBackup = translations)
                        .restore(listOf(decoded), emptyList(), reportConflicts = { conflicts += it })
                }
                is BackupNovel -> {
                    val wire = ProtoBuf.encodeToByteArray(BackupNovel.serializer(), entry)
                    val decoded = ProtoBuf.decodeFromByteArray(BackupNovel.serializer(), wire)
                    novelBackupRestorer(database, marks, translations)
                        .restore(decoded, emptyList(), reportConflicts = { conflicts += it })
                }
                else -> error("Unexpected backup type")
            }
        }
    }

    private companion object {
        const val RETURNING = "r:0123456789abcdef0123456789abcdef"
    }
}
