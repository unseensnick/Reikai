package reikai.domain.recovery

class FakeRecoveryPurge : RecoveryPurge {
    var blocked = false

    // A copy can appear between prompting and acting. A negative UI hint must never skip the purge.
    override fun hasCopy() = false

    override suspend fun purge() = !blocked
}
