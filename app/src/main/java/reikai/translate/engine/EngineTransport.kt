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

/**
 * The requests a server answered and the tokens it reports they cost, counted by the [reikai.translate.PaidRequests]
 * call they are sent under, so one answered and then unreadable still counts.
 */
class Meter : AbstractCoroutineContextElement(Meter) {
    @Volatile var responses = 0
        private set

    @Volatile var prompt = 0L
        private set

    @Volatile var answer = 0L
        private set

    @Synchronized
    fun count(prompt: Long, answer: Long) {
        responses++
        this.prompt += prompt
        this.answer += answer
    }

    companion object Key : CoroutineContext.Key<Meter>
}

/** Counts an answered request and its [prompt] and [answer] tokens, where known, toward the request's [Meter]. */
suspend fun metered(prompt: Long?, answer: Long?) {
    currentCoroutineContext()[Meter]?.count(prompt ?: 0, answer ?: 0)
}
