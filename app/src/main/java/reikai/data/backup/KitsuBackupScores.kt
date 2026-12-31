package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import reikai.domain.backup.BackupWriterFields
import reikai.domain.backup.KitsuBackupScoreScale

// An entry with only its address and tracks decoded, so a pass that reads just those, the restore's
// Kitsu scores and the pre-restore check, skips the chapters. The numbers are BackupManga's and
// BackupNovel's, pinned by KitsuScoreRestoreConformanceTest and BackupFileValidatorTest; 106 is the
// sync scaffold Reikai's BackupManga no longer declares, read only to date the backup's writer.
@Serializable
private class BackupMangaTracks(
    @ProtoNumber(1) val source: Long = 0,
    @ProtoNumber(2) val url: String = "",
    @ProtoNumber(18) val tracking: List<ScannedTrack> = emptyList(),
    @ProtoNumber(106) val lastModifiedAt: Long = 0,
    @ProtoNumber(111) val initialized: Boolean = false,
    @ProtoNumber(113) val nextUpdateTime: Long = 0,
    @ProtoNumber(128) val nextUpdate: String = "",
)

// Without the dates, whose text is parsed as it is read: a damaged one would refuse the whole file here, where the
// restore skips its entry.
@Serializable
private class ScannedTrack(@ProtoNumber(1) val syncId: Int = 0, @ProtoNumber(8) val score: Float = 0F)

@Serializable
private class ScannedNovelTrack(@ProtoNumber(1) val trackerId: Long = 0, @ProtoNumber(8) val score: Double = 0.0)

@Serializable
private class BackupNovelTracks(
    @ProtoNumber(1) val source: String = "",
    @ProtoNumber(2) val url: String = "",
    @ProtoNumber(22) val tracking: List<ScannedNovelTrack> = emptyList(),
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

/** What the encoded manga entry [data] tells about its backup's Kitsu scale. */
class MangaScaleEvidence(val trackScores: List<Pair<Long, Double>>, val writer: BackupWriterFields)

fun ProtoBuf.mangaScaleEvidence(data: ByteArray): MangaScaleEvidence =
    decodeFromByteArray(BackupMangaTracks.serializer(), data).let { manga ->
        MangaScaleEvidence(
            trackScores = manga.tracking.map { it.syncId.toLong() to it.score.toDouble() },
            writer = BackupWriterFields(
                nextUpdate = manga.nextUpdateTime != 0L || manga.nextUpdate.isNotEmpty(),
                syncScaffold = manga.lastModifiedAt != 0L,
                initialized = manga.initialized,
            ),
        )
    }

/** Each (tracker id, score) of the encoded novel entry [data]. */
fun ProtoBuf.novelTrackScores(data: ByteArray): List<Pair<Long, Double>> =
    decodeFromByteArray(BackupNovelTracks.serializer(), data).tracking.map { it.trackerId to it.score }

fun BackupManga.rescaleKitsu(scale: KitsuBackupScoreScale): BackupManga = apply {
    tracking.forEach { it.score = scale.restore(it.syncId.toLong(), it.score.toDouble()).toFloat() }
}

fun BackupNovel.rescaleKitsu(scale: KitsuBackupScoreScale): BackupNovel = apply {
    tracking.forEach { it.score = scale.restore(it.trackerId, it.score) }
}
