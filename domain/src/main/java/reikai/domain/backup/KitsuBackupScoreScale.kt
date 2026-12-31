package reikai.domain.backup

/** TrackerManager's Kitsu id; 38.sqm keys the device-side rescale on the same number. */
private const val KITSU_TRACKER_ID = 3L

/**
 * How one backup's Kitsu scores restore, decided once for the whole file. Kitsu scores were stored out of
 * 10 before moving to Kitsu's native 2-20 scale, and a restore runs no migration, so an old backup's are
 * doubled here as 38.sqm doubles the device's. The native-scale marker, or a Kitsu score above 10, means the
 * native scale and a half step means the old one; whole scores up to 10 fit both, so the fields its writer
 * left on the manga entries decide ([BackupWriterFields]; the per-app table is in data-and-backup.md).
 */
@JvmInline
value class KitsuBackupScoreScale private constructor(private val factor: Double) {

    /** [score] as a track of [trackerId] restores it; only Kitsu's are rescaled. */
    fun restore(trackerId: Long, score: Double): Double =
        if (trackerId == KITSU_TRACKER_ID) score * factor else score

    companion object {
        private val NATIVE = KitsuBackupScoreScale(1.0)
        private val OLD = KitsuBackupScoreScale(2.0)

        /** [tracks] is every (tracker id, score) pair in the backup, manga and novels together. */
        fun of(
            nativeScaleMarked: Boolean,
            tracks: Iterable<Pair<Long, Double>>,
            writer: BackupWriterFields,
        ): KitsuBackupScoreScale {
            if (nativeScaleMarked) return NATIVE
            val kitsuScores = tracks.filter { (trackerId, _) -> trackerId == KITSU_TRACKER_ID }.map { it.second }
            return when {
                kitsuScores.any { it > 10.0 } -> NATIVE
                kitsuScores.any { it % 1.0 == 0.5 } -> OLD
                writer.nextUpdate -> NATIVE
                writer.syncScaffold -> OLD
                writer.initialized -> NATIVE
                else -> OLD
            }
        }
    }
}

/**
 * Which of the fields that date a backup's writer any of its manga entries carried. [nextUpdate] (113, later 128) is
 * written only by Mihon 0.21 and TachiyomiSY preview-203 on, both native scale. [syncScaffold] (106, which a
 * trigger stamps on every update) is the sync scaffold Mihon dropped in 0.21 and Komikku and the other
 * old-scale forks keep. [initialized] (111) is never written by Yokai or by Mihon before 0.19.
 */
data class BackupWriterFields(
    val nextUpdate: Boolean = false,
    val syncScaffold: Boolean = false,
    val initialized: Boolean = false,
) {
    operator fun plus(other: BackupWriterFields) = BackupWriterFields(
        nextUpdate = nextUpdate || other.nextUpdate,
        syncScaffold = syncScaffold || other.syncScaffold,
        initialized = initialized || other.initialized,
    )
}
