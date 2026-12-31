package reikai.domain.recovery

/** Protects explicit deletions from being undone by a private recovery copy. */
interface RecoveryPurge {
    /** In-memory hint for the confirmation only. Always call [purge] before deletion. */
    fun hasCopy(): Boolean

    /** False if recovery could still expose the deleted data. Leave the live data untouched in that case. */
    suspend fun purge(): Boolean
}
