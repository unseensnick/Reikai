package eu.kanade.tachiyomi.data.backup

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupChapterTombstone
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelChapter
import eu.kanade.tachiyomi.data.backup.models.BackupNovelHistory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.backup.ReleaseBackupStore
import reikai.data.chapter.ChapterCopyMarkRepositoryImpl
import reikai.data.chapter.ChapterTombstoneRepositoryImpl
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.domain.backup.ReleaseActivity
import reikai.domain.backup.ReleaseDecision
import reikai.domain.backup.ReleaseInfo
import reikai.domain.backup.ReleaseLabel
import reikai.domain.backup.ReleaseSession
import reikai.domain.backup.RestoredChapterState
import reikai.domain.chapter.ChapterCoverage
import reikai.domain.library.StoredType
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
            initial.values.single { it.key == "old" } shouldBe prior
            activity() shouldBe listOf(oldTime)
            state() shouldBe RestoredChapterState(false, false, 0)
            restore(listOf(Row(null, true)))
            conflicts shouldBe 1
            state() shouldBe RestoredChapterState(false, false, 0)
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
            val tombstones = ChapterTombstoneRepositoryImpl(device.database)
            tombstones.capturing(type, 1, listOf(id), emptyList()) {
                when (type) {
                    StoredType.MANGA -> device.database.local_moveQueries.deleteMangaChapter(id)
                    StoredType.NOVELS -> device.database.local_moveQueries.deleteNovelChapter(id)
                }
            }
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
            restore(emptyList(), listOf(next.copy(label = label.copy(name = "Other"))))
            restore(emptyList(), listOf(next.copy(label = label.copy(sourceNumber = 2.0))))
            activity().single().duration shouldBe 50L
            conflicts shouldBe 2
            repeat(2) { restore(emptyList(), later) }
            activity().single().duration shouldBe 100L
            export().values.single().key shouldBe local.key
            conflicts shouldBe 2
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
                        "Chapter",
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
                    val wire = ProtoBuf.encodeToByteArray(BackupManga.serializer(), entry)
                    val decoded = ProtoBuf.decodeFromByteArray(BackupManga.serializer(), wire)
                    mangaRestorer(database, copyMarks = marks).restore(listOf(decoded), emptyList()) { conflicts += it }
                }
                StoredType.NOVELS -> {
                    fun chapter(row: Row) = BackupNovelChapter(
                        row.url,
                        "Chapter",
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
                    val wire = ProtoBuf.encodeToByteArray(BackupNovel.serializer(), entry)
                    val decoded = ProtoBuf.decodeFromByteArray(BackupNovel.serializer(), wire)
                    novelBackupRestorer(database, marks).restore(decoded, emptyList()) { conflicts += it }
                }
            }
        }
    }
}
