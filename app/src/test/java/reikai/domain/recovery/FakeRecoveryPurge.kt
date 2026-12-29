package reikai.domain.recovery

class FakeRecoveryPurge : RecoveryPurge {
    var blocked = false

    // A copy can appear between prompting and acting. A negative UI hint must never skip the purge.
    var copyPresent = false
    override fun hasCopy() = copyPresent

    override suspend fun purge() = !blocked
}
