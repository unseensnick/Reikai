package reikai.novel.source

import eu.kanade.tachiyomi.network.HttpException
import kotlinx.coroutines.withContext
import reikai.domain.source.CatalogueEnd
import reikai.novel.host.SourceNovel
import reikai.util.runCatchingCancellable
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The last request that failed during one source call. A plugin or an IReader extension reads a server's
 * error page as it would a real one and answers with nothing, so the transport records the failure here,
 * where the call can report it as a manga source's `awaitSuccess` does.
 */
internal class FetchFailures : AbstractCoroutineContextElement(Key) {
    @Volatile
    var last: Throwable? = null
        private set

    var report: ((Throwable) -> Unit)? = null

    fun record(failure: Throwable) {
        last = failure
    }

    companion object Key : CoroutineContext.Key<FetchFailures>
}

/** The failure an HTTP status reports, as `awaitSuccess` reports it; null for an answer. */
internal fun httpFailure(code: Int): HttpException? = if (code >= 400) HttpException(code) else null

// Only an empty result reports the failure, so a request that fails inside a call that still found
// something (a probe for a missing page) leaves the result as it was.
private suspend fun <T> orFailedFetch(
    isEmpty: (T) -> Boolean,
    call: suspend () -> T,
    recover: (Throwable) -> T? = { null },
): T {
    val failures = FetchFailures()
    return runCatchingCancellable {
        val result = withContext(failures) { call() }
        if (isEmpty(result)) failures.last?.let { throw it }
        result
    }.getOrElse { error ->
        recover(error)?.let { return it }
        failures.report?.invoke(error)
        throw error
    }
}

/** Whether the site answered that the page does not exist, under whatever wrapped it. */
internal fun Throwable.saysNotFound(): Boolean =
    generateSequence(this) { it.cause }.any { it is HttpException && it.code == 404 }

// A 404 past the first page ends a listing, whether the plugin returned nothing or threw.
internal suspend fun listingOrFailedFetch(page: Int, call: suspend () -> NovelItemsPage): NovelItemsPage =
    orFailedFetch({ it.items.isEmpty() }, call) { error ->
        if (page != 1 && error is Exception && error.saysNotFound()) {
            NovelItemsPage(emptyList(), CatalogueEnd.Inferred)
        } else {
            null
        }
    }

// A paged plugin leaves the chapters to parsePage, so one with pages is found though it lists none yet.
internal suspend fun novelOrFailedFetch(call: suspend () -> SourceNovel): SourceNovel =
    orFailedFetch({ it.chapters.isNullOrEmpty() && it.totalPages <= 1 }, call)

internal suspend fun pageOrFailedFetch(call: suspend () -> SourceNovel?): SourceNovel? =
    orFailedFetch({ it?.chapters.isNullOrEmpty() }, call)

internal suspend fun chapterOrFailedFetch(call: suspend () -> String): String =
    orFailedFetch({ it.isBlank() }, call)
