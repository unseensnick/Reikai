package reikai.novel.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import reikai.domain.translate.TranslationPreferences

/** Which chapters of a list are translated whole into the reading language, for the details list of either type. */
@Inject
@SingleIn(AppScope::class)
class FinishedChapters(
    private val storage: TranslationStorage,
    private val preferences: TranslationPreferences,
) {

    /**
     * Of [chapters] as they change, each translated whole into the target language, to its name translated (blank for
     * none); empty while translation is off. Read again as a chapter finishes or the target language changes.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun of(chapters: Flow<List<TranslatedChapter>>): Flow<Map<Long, String>> {
        val target = preferences.changes().onStart { emit(Unit) }
            .map { preferences.targetOrDevice().takeIf { preferences.enabled().get() } }
            .distinctUntilChanged()
        return combine(chapters.distinctUntilChanged(), storage.finishedChanges.onStart { emit(Unit) }, target) {
                list,
                _,
                to,
            ->
            list to to
        }
            .mapLatest { (list, to) -> if (to == null || list.isEmpty()) emptyMap() else storage.finished(list, to) }
            .distinctUntilChanged()
    }
}
