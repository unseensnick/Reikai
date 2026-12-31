package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelChapter
import eu.kanade.tachiyomi.data.backup.models.BackupNovelHistory
import eu.kanade.tachiyomi.data.backup.models.BackupReleaseFields
import eu.kanade.tachiyomi.data.backup.models.toBackupChapter
import io.kotest.matchers.shouldBe
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.backup.ReleaseActivity
import reikai.domain.backup.ReleaseDecision
import reikai.domain.backup.ReleaseInfo
import reikai.domain.backup.ReleaseSession
import reikai.domain.library.StoredType
import tachiyomi.domain.chapter.model.Chapter

class ReleaseExportTest {

    private val releases = mapOf(
        1L to ReleaseInfo("old", unavailableAt = 55, unsafe = true),
        2L to ReleaseInfo("replacement", unsafe = true),
        3L to ReleaseInfo("moved", aliases = listOf("previous"), unsafe = true),
        4L to ReleaseInfo(
            "safe",
            volume = "2",
            number = "1.5a",
            language = "en",
            sourceNumber = 1.5,
            copyMark = 0,
            decisions = listOf(
                ReleaseDecision("copy", cleared = false, origin = "device", revision = 1),
                ReleaseDecision("number", cleared = true, origin = "device", revision = 2),
            ),
        ),
    )
    private val urls = mapOf(1L to "reused", 2L to "reused", 3L to "moved", 4L to "safe")
    private val activity = listOf(
        ReleaseActivity("old", "reused", 9, 2, sessions = listOf(ReleaseSession(9, 2)), unsafe = true),
        ReleaseActivity("replacement", "reused", 20, 3, unsafe = true),
        ReleaseActivity("moved", "moved", 30, 4, unsafe = true),
        ReleaseActivity("safe", "safe", readAt = null, duration = 0),
        ReleaseActivity("session", "session", sessions = listOf(ReleaseSession(40, 5))),
    )

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `older readers see only safe addresses and never turn a session into a history reset`(type: StoredType) {
        val (legacy, current) = exported(type)

        legacy.chapters.map { it.url } shouldBe listOf("safe")
        legacy.history shouldBe listOf(LegacyTime("safe", 0, 0))
        legacy.sessions shouldBe listOf(LegacyTime("session", 40, 5))
        current.chapters.single().release shouldBe releases.getValue(4L)
        current.chapters.single().copyMark shouldBe 0L
        current.separateChapters.map { it.release } shouldBe releases.values.take(3)
        current.releaseActivity shouldBe activity
    }

    @Test
    fun `Mihon reads the labels while Reikai preserves precision beyond the old float`() {
        val number = 1.50000001
        val chapter = Chapter.create().copy(url = "c", name = "n", chapterNumber = number)
        val backup = BackupManga(1L, "m")
        backup.writeReleases(listOf(chapter), releases, { 4L }) { it.toBackupChapter() }
        val bytes = ProtoBuf.encodeToByteArray(BackupChapter.serializer(), backup.chapters.single())

        val other = ProtoBuf.decodeFromByteArray(MihonChapter.serializer(), bytes)
        other.chapterNumber shouldBe 1.5f
        other.volume shouldBe "2"
        other.number shouldBe "1.5a"
        other.language shouldBe "en"
        ProtoBuf.decodeFromByteArray(BackupChapter.serializer(), bytes).toChapterImpl().chapterNumber shouldBe number
    }

    @Test
    fun `a Mihon chapter retains the literal labels without inventing a release key`() {
        val other = MihonChapter("c", "n", 19.1f, "2", "19a", "ja")
        val bytes = ProtoBuf.encodeToByteArray(MihonChapter.serializer(), other)

        val chapter = ProtoBuf.decodeFromByteArray(BackupChapter.serializer(), bytes)
        chapter.number shouldBe "19a"
        chapter.volume shouldBe "2"
        chapter.language shouldBe "ja"
        chapter.toChapterImpl().chapterNumber shouldBe 19.1f.toDouble()
        chapter.release shouldBe null
    }

    @Test
    fun `a pre-release-key novel's Never skip field stays distinct from the new volume`() {
        val old = OldNovelChapter("c", "n", copyMark = 0)
        val bytes = ProtoBuf.encodeToByteArray(OldNovelChapter.serializer(), old)

        val chapter = ProtoBuf.decodeFromByteArray(BackupNovelChapter.serializer(), bytes)
        chapter.copyMark shouldBe 0L
        chapter.volume shouldBe null
        chapter.release shouldBe null
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `the device only undo placeholder does not travel with a release`(type: StoredType) {
        val (_, backup) = exported(type, setOf(1L))
        backup.separateChapters.map { it.release } shouldBe listOf(releases.getValue(2L), releases.getValue(3L))
        backup.chapters.single().release shouldBe releases.getValue(4L)
    }

    private fun exported(
        type: StoredType,
        placeholders: Set<Long> = emptySet(),
    ): Pair<LegacyEntry, BackupReleaseFields<*, *>> {
        val rows = urls.entries.toList()
        return when (type) {
            StoredType.MANGA -> {
                val backup = BackupManga(1L, "m")
                backup.writeReleases(rows, releases, { it.key }, placeholders) { BackupChapter(it.value, "n") }
                backup.writeReleaseActivity(activity) { row, read, duration -> BackupHistory(row.url, read, duration) }
                val bytes = ProtoBuf.encodeToByteArray(BackupManga.serializer(), backup)
                ProtoBuf.decodeFromByteArray(OldManga.serializer(), bytes) to
                    ProtoBuf.decodeFromByteArray(BackupManga.serializer(), bytes)
            }
            StoredType.NOVELS -> {
                val backup = BackupNovel("src", "n")
                backup.writeReleases(rows, releases, { it.key }, placeholders) { BackupNovelChapter(it.value, "n") }
                backup.writeReleaseActivity(activity) { row, read, duration ->
                    BackupNovelHistory(row.url, read, duration, row.listened)
                }
                val bytes = ProtoBuf.encodeToByteArray(BackupNovel.serializer(), backup)
                ProtoBuf.decodeFromByteArray(OldNovel.serializer(), bytes) to
                    ProtoBuf.decodeFromByteArray(BackupNovel.serializer(), bytes)
            }
        }
    }

    // Read only the fields a URL-based reader uses. History and sessions have the same first three tags.
    private interface LegacyEntry {
        val chapters: List<Address>
        val history: List<LegacyTime>
        val sessions: List<LegacyTime>
    }

    @Serializable
    private class OldManga(
        @ProtoNumber(16) override val chapters: List<Address>,
        @ProtoNumber(104) override val history: List<LegacyTime>,
        @ProtoNumber(701) override val sessions: List<LegacyTime>,
    ) : LegacyEntry

    @Serializable
    private class OldNovel(
        @ProtoNumber(20) override val chapters: List<Address>,
        @ProtoNumber(23) override val history: List<LegacyTime>,
        @ProtoNumber(28) override val sessions: List<LegacyTime>,
    ) : LegacyEntry

    @Serializable
    private class Address(@ProtoNumber(1) val url: String)

    @Serializable
    private data class LegacyTime(
        @ProtoNumber(1) val url: String,
        @ProtoNumber(2) val time: Long = 0,
        @ProtoNumber(3) val duration: Long = 0,
    )

    @Serializable
    private class MihonChapter(
        @ProtoNumber(1) val url: String,
        @ProtoNumber(2) val name: String,
        @ProtoNumber(9) val chapterNumber: Float,
        @ProtoNumber(14) val volume: String?,
        @ProtoNumber(15) val number: String?,
        @ProtoNumber(17) val language: String?,
    )

    @Serializable
    private class OldNovelChapter(
        @ProtoNumber(1) val url: String,
        @ProtoNumber(2) val name: String,
        @ProtoNumber(14) val copyMark: Long? = null,
    )
}
