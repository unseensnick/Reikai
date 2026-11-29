package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelTracking
import eu.kanade.tachiyomi.data.backup.models.BackupTracking
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import reikai.domain.backup.KitsuBackupScoreScale

// An entry with only its address and tracks decoded, so a pass that reads just those, the restore's
// Kitsu scores and the pre-restore check, skips the chapters. The numbers are BackupManga's and
// BackupNovel's, pinned by KitsuScoreRestoreConformanceTest and BackupFileValidatorTest.
@Serializable
private class BackupMangaTracks(
    @ProtoNumber(1) val source: Long = 0,
    @ProtoNumber(2) val url: String = "",
    @ProtoNumber(18) val tracking: List<BackupTracking> = emptyList(),
)

@Serializable
private class BackupNovelTracks(
    @ProtoNumber(1) val source: String = "",
    @ProtoNumber(2) val url: String = "",
    @ProtoNumber(22) val tracking: List<BackupNovelTracking> = emptyList(),
)

/** An encoded entry's source, address and tracker ids, as the pre-restore check reads them. */
class ScannedEntry<S>(val source: S, val url: String, val trackerIds: List<Long>)

fun ProtoBuf.scannedManga(data: ByteArray): ScannedEntry<Long> =
    decodeFromByteArray(BackupMangaTracks.serializer(), data).let { manga ->
        ScannedEntry(manga.source, manga.url, manga.tracking.map { it.syncId.toLong() })
    }

fun ProtoBuf.scannedNovel(data: ByteArray): ScannedEntry<String> =
    decodeFromByteArray(BackupNovelTracks.serializer(), data).let { novel ->
        ScannedEntry(novel.source, novel.url, novel.tracking.map { it.trackerId })
    }

/** Each (tracker id, score) of the encoded manga entry [data]. */
fun ProtoBuf.mangaTrackScores(data: ByteArray): List<Pair<Long, Double>> =
    decodeFromByteArray(BackupMangaTracks.serializer(), data).tracking.map { it.syncId.toLong() to it.score.toDouble() }

/** Each (tracker id, score) of the encoded novel entry [data]. */
fun ProtoBuf.novelTrackScores(data: ByteArray): List<Pair<Long, Double>> =
    decodeFromByteArray(BackupNovelTracks.serializer(), data).tracking.map { it.trackerId to it.score }

fun BackupManga.rescaleKitsu(scale: KitsuBackupScoreScale): BackupManga = apply {
    tracking.forEach { it.score = scale.restore(it.syncId.toLong(), it.score.toDouble()).toFloat() }
}

fun BackupNovel.rescaleKitsu(scale: KitsuBackupScoreScale): BackupNovel = apply {
    tracking.forEach { it.score = scale.restore(it.trackerId, it.score) }
}
