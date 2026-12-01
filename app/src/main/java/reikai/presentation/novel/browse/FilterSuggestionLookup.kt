package reikai.presentation.novel.browse

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import reikai.novel.source.NovelFilterSuggestions
import reikai.util.runCatchingCancellable

/** The suggestions a filter shows for what is typed into it. */
@Immutable
data class FilterSuggestions(val filterKey: String, val values: List<String>)

/**
 * Asks a plugin for suggestions as the reader types into a filter, the way LNReader's useFilterSuggestions does:
 * a pause after the last keystroke, a cache, and a longer pause per filter after failures. One call runs at a time
 * and is never cancelled once started, since a cancelled plugin call rebuilds the plugin's engine; a query typed
 * meanwhile waits, and only the latest is asked. See browse-and-sources.md "Filter suggestions".
 */
class FilterSuggestionLookup(
    private val scope: CoroutineScope,
    private val source: NovelFilterSuggestions,
) {

    /** Only ever the suggestions for the latest query, or null while there are none to show. */
    val shown: StateFlow<FilterSuggestions?>
        field = MutableStateFlow<FilterSuggestions?>(null)

    private data class Request(val filterKey: String, val query: String)

    private var current: Request? = null
    private var queued: Request? = null
    private var timer: Job? = null
    private var calling: Job? = null
    private val failures = HashMap<String, Int>()
    private val cache = object : LinkedHashMap<Request, List<String>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Request, List<String>>) = size > CACHE_SIZE
    }

    fun ask(filterKey: String, text: String) {
        val query = text.trim()
        val request = Request(filterKey, query).takeIf { query.length >= MIN_QUERY_LENGTH }
        if (request == current) return
        current = request
        timer?.cancel()
        shown.value = request?.let { cached -> cache[cached]?.let { FilterSuggestions(filterKey, it) } }
        if (request == null || request in cache) return
        timer = scope.launch {
            delay(pauseFor(filterKey))
            send(request)
        }
    }

    // The call runs in its own job, so the timer a later keystroke cancels never reaches it.
    private fun send(request: Request) {
        if (calling?.isActive == true) {
            queued = request
            return
        }
        calling = scope.launch {
            var next: Request? = request
            while (next != null) {
                fetch(next)
                next = queued?.takeIf { it == current && it !in cache }
                queued = null
            }
        }
    }

    private suspend fun fetch(request: Request) {
        runCatchingCancellable { source.suggest(request.filterKey, request.query) }
            .onSuccess { values ->
                failures.remove(request.filterKey)
                cache[request] = values
                if (request == current) shown.value = FilterSuggestions(request.filterKey, values)
            }
            .onFailure {
                failures[request.filterKey] = (failures[request.filterKey] ?: 0) + 1
                // Forgotten as typed, so typing the same text again retries it.
                if (request == current) current = null
            }
    }

    private fun pauseFor(filterKey: String): Long =
        (PAUSE_MS shl (failures[filterKey] ?: 0).coerceAtMost(MAX_DOUBLINGS)).coerceAtMost(MAX_PAUSE_MS)

    private companion object {
        // The shared suggestion field shows its list from three characters, so a shorter query is never asked.
        const val MIN_QUERY_LENGTH = 3
        const val CACHE_SIZE = 200
        const val PAUSE_MS = 250L
        const val MAX_PAUSE_MS = 8_000L
        const val MAX_DOUBLINGS = 5
    }
}
