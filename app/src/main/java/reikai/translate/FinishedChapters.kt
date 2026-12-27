package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import reikai.domain.translate.TranslationPreferences
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Which chapters of a list are translated whole into the reading language, for the details list of either type. */
@Inject
@SingleIn(AppScope::class)
class FinishedChapters(
    private val storage: TranslationStorage,
    private val preferences: TranslationPreferences,
    private val spellings: SeriesSpellings,
) {

    /**
     * Of [chapters] as they change, each translated whole into the target language, to its name translated (blank for
     * none); empty while translation is off. Read again as a chapter finishes or the target language changes. While
     * the record cannot be read the marks last shown in that language stay, and it is asked again, less often each
     * time; another language's are never shown.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun of(chapters: Flow<List<TranslatedChapter>>): Flow<Map<Long, String>> = flow {
        val target = preferences.changes().onStart { emit(Unit) }
            .map { preferences.targetOrDevice().takeIf { preferences.enabled().get() } }
            .distinctUntilChanged()
        // The language the marks shown were read in, so a switch while the record cannot be read shows none
        var shownIn: String? = null
        val marks = combine(chapters.distinctUntilChanged(), storage.finishedChanges.onStart { emit(Unit) }, target) {
                list,
                _,
                to,
            ->
            list to to
        }.transformLatest { (list, to) ->
            if (to == null || list.isEmpty()) {
                emit(emptyMap())
                return@transformLatest
            }
            var wait = RETRY_FIRST
            while (true) {
                val found = storage.finished(list, to)
                if (found != null) {
                    shownIn = to
                    emit(respelled(found, list, to))
                    return@transformLatest
                }
                if (shownIn != to) {
                    shownIn = to
                    emit(emptyMap())
                }
                delay(wait)
                wait = minOf(wait * 2, RETRY_MOST)
            }
        }
        emitAll(marks)
    }.distinctUntilChanged()

    // The record keeps each name as it was answered
    private suspend fun respelled(
        names: Map<Long, String>,
        of: List<TranslatedChapter>,
        to: String,
    ): Map<Long, String> {
        val spelled = spellings.of(of.mapTo(HashSet()) { it.series }, to).ifEmpty { return names }
        val chapters = of.associateBy { it.chapterId }
        return names.mapValues { (id, name) ->
            val chapter = chapters[id]
            spelled[chapter?.series]?.respell(name, chapter?.nameLine.orEmpty(), to) ?: name
        }
    }

    private companion object {
        val RETRY_FIRST = 5.seconds
        val RETRY_MOST = 5.minutes
    }
}
