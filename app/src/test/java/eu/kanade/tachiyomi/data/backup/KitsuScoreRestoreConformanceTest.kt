package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.create.BackupProtoWriter
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupFields
import eu.kanade.tachiyomi.data.backup.models.BackupKitsuNativeScale
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupMergeGroupsStored
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelTracking
import eu.kanade.tachiyomi.data.backup.models.BackupSortOverridesStored
import eu.kanade.tachiyomi.data.backup.models.BackupTracking
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.ByteArrayOutputStream

/**
 * The Kitsu score each type's restorer receives from an encoded backup: doubled from a backup written
 * before the 2-20 scale, kept from one marked as on it or whose manga entries date it to an app on that
 * scale. Runs the real BackupRestorer, so the decision is made once over both types' tracks.
 */
class KitsuScoreRestoreConformanceTest {

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an old backup's Kitsu score is doubled`(type: Type) = runTest {
        restoredKitsuScore(type, Backup(backupManga = emptyList()).with(type, 7.5)) shouldBe 15.0
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a backup marked as on Kitsu's scale keeps its Kitsu score`(type: Type) = runTest {
        val backup = Backup(backupManga = emptyList(), backupKitsuNativeScale = BackupKitsuNativeScale())
        restoredKitsuScore(type, backup.with(type, 7.5)) shouldBe 7.5
    }

    // 38.sqm moved Kitsu to the native scale before either marker was first written.
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a backup with the sort-override marker keeps its Kitsu score`(type: Type) = runTest {
        val backup = Backup(backupManga = emptyList(), backupSortOverridesStored = BackupSortOverridesStored())
        restoredKitsuScore(type, backup.with(type, 7.5)) shouldBe 7.5
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a backup with the stored-groups marker keeps its Kitsu score`(type: Type) = runTest {
        val backup = Backup(backupManga = emptyList(), backupMergeGroupsStored = BackupMergeGroupsStored())
        restoredKitsuScore(type, backup.with(type, 7.5)) shouldBe 7.5
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `the other type's Kitsu score above 10 keeps this type's score`(type: Type) = runTest {
        val other = Type.entries.single { it != type }
        restoredKitsuScore(type, Backup(backupManga = emptyList()).with(type, 7.5).with(other, 16.0)) shouldBe 7.5
    }

    // Whole scores up to 10 fit both scales, so the fields each app writes on a manga entry date the backup.
    @ParameterizedTest
    @EnumSource(Writer::class)
    fun `an unmarked backup's whole Kitsu score follows the app that wrote it`(writer: Writer) = runTest {
        val kitsu = listOf(BackupTracking(syncId = KITSU, libraryId = 1, score = 4f))
        val entry = ProtoBuf.encodeToByteArray(WriterManga.serializer(), writer.entry(kitsu))
        val file = ByteArrayOutputStream().also { BackupProtoWriter.writeField(it, BackupFields.MANGA, entry) }

        restoredKitsuScore(Type.MANGA) { options, manga, novels ->
            restoreFile(file.toByteArray(), options, mangaRestorer = manga, novelRestorer = novels)
        } shouldBe writer.restored
    }

    // The fields each app writes on a library entry, numbered as its refs/ clone's BackupManga declares them.
    @Serializable
    class WriterManga(
        @ProtoNumber(1) val source: Long,
        @ProtoNumber(2) val url: String,
        @ProtoNumber(18) val tracking: List<BackupTracking>,
        @ProtoNumber(106) val lastModifiedAt: Long = 0,
        @ProtoNumber(111) val initialized: Boolean = false,
        @ProtoNumber(113) val nextUpdate: Long = 0,
        @ProtoNumber(128) val nextUpdateDay: String = "",
    )

    enum class Writer(val restored: Double, val entry: (List<BackupTracking>) -> WriterManga) {
        MIHON_CURRENT(4.0, { WriterManga(1, "a", it, initialized = true, nextUpdate = STAMP) }),
        MIHON_021(4.0, { WriterManga(1, "a", it, initialized = true) }),
        TACHIYOMI_SY(4.0, { WriterManga(1, "a", it, STAMP, initialized = true, nextUpdate = STAMP) }),
        TACHIYOMI_SY_DAYS(4.0, { WriterManga(1, "a", it, STAMP, initialized = true, nextUpdateDay = "2026-12-31") }),
        KOMIKKU(8.0, { WriterManga(1, "a", it, lastModifiedAt = STAMP, initialized = true) }),
        YOKAI(8.0, { WriterManga(1, "a", it) }),
    }

    private suspend fun restoredKitsuScore(type: Type, backup: Backup): Double =
        restoredKitsuScore(type) { options, manga, novels ->
            restoreEncoded(backup, options, mangaRestorer = manga, novelRestorer = novels)
        }

    private suspend fun restoredKitsuScore(
        type: Type,
        restore: suspend (RestoreOptions, MangaRestorer, NovelRestorer) -> Unit,
    ): Double {
        val manga = mutableListOf<BackupManga>()
        val novels = mutableListOf<BackupNovel>()
        restore(
            RestoreOptions(libraryEntries = true, categories = false, appSettings = false),
            mockk<MangaRestorer>(relaxed = true) {
                coEvery { restore(any(), any(), reportConflicts = any(), chapterLinks = any()) } coAnswers
                    { manga += firstArg<List<BackupManga>>() }
            },
            mockk<NovelRestorer>(relaxed = true) {
                coEvery { restore(any(), any(), reportConflicts = any(), chapterLinks = any()) } coAnswers
                    { novels += firstArg<BackupNovel>() }
            },
        )
        return when (type) {
            Type.MANGA -> manga.single().tracking.single().score.toDouble()
            Type.NOVELS -> novels.single().tracking.single().score
        }
    }

    private fun Backup.with(type: Type, kitsuScore: Double): Backup = when (type) {
        Type.MANGA -> copy(
            backupManga = listOf(
                BackupManga(
                    source = 1,
                    url = "a",
                    tracking = listOf(BackupTracking(syncId = KITSU, libraryId = 1, score = kitsuScore.toFloat())),
                ),
            ),
        )
        Type.NOVELS -> copy(
            backupNovels = listOf(
                BackupNovel(
                    source = "s",
                    url = "a",
                    tracking = listOf(BackupNovelTracking(trackerId = KITSU.toLong(), score = kitsuScore)),
                ),
            ),
        )
    }

    enum class Type { MANGA, NOVELS }

    private companion object {
        const val KITSU = 3
        const val STAMP = 1_690_000_000_000
    }
}
