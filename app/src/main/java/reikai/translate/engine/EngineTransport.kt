package reikai.translate.engine

import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * An engine's own request: one batch out and its answer back, nothing looked up, claimed, judged, kept or asked again.
 * Only [reikai.translate.PaidRequests] sends one, so a caller cannot reach an engine past those steps without opting in
 * by name, which `PaidRequestsGuardTest` holds to the files allowed to.
 */
@RequiresOptIn(
    message = "An engine request skips the cache, the claims, the judge and the spend record: ask through PaidRequests",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION)
annotation class EngineTransport

/** The tokens engines report their requests cost, counted by the [reikai.translate.PaidRequests] call they are sent under. */
class Meter : AbstractCoroutineContextElement(Meter) {
    @Volatile var prompt = 0L
        private set

    @Volatile var answer = 0L
        private set

    @Synchronized
    fun count(prompt: Long, answer: Long) {
        this.prompt += prompt
        this.answer += answer
    }

    companion object Key : CoroutineContext.Key<Meter>
}

/** Counts [prompt] and [answer] tokens toward the request's [Meter], where it is sent under one. */
suspend fun metered(prompt: Long?, answer: Long?) {
    if (prompt != null || answer != null) currentCoroutineContext()[Meter]?.count(prompt ?: 0, answer ?: 0)
}
