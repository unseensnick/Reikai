package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import mihon.core.metro.AppCoroutineScope
import reikai.domain.download.ChapterSaved
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.translate.TranslationPreferences

/**
 * Pre-translation on download, both types: a chapter saved for a series set to translate joins the background queue,
 * so it opens translated with no engine call. Outside the download's own lane, so a translation never slows or fails
 * a download.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class PretranslateDownloads(
    private val preferences: TranslationPreferences,
    private val planning: TranslationPlanning,
    private val queue: TranslationQueue,
    subjects: List<QueueSubject>,
    @AppCoroutineScope private val scope: CoroutineScope,
) : ChapterSaved {

    private val subjects = subjects.associateBy { it.type }

    override suspend fun saved(series: EntryId, chapterId: Long, sourceOrder: Long) {
        // The download goes on to its next chapter while this one is looked up and queued
        scope.launch {
            if (pretranslates(series)) {
                val _ = queue.enqueue(series, listOf(chapterId to sourceOrder))
            }
        }
    }

    // The series' switch is read now, never from the download's copy, which is as old as its queuing; an engine that
    // charges per use spends only on a tap, never on a download
    internal suspend fun pretranslates(series: EntryId): Boolean {
        val subject = subjects[series.storedType] ?: return false
        val global = planning.global()
        return global.isOn && preferences.translateDownloads().get() && global.billing(subject.roles) == null &&
            subject.translates(series.rawId)
    }
}
