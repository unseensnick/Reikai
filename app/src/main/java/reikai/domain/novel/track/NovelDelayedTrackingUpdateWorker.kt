package reikai.domain.novel.track

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.zacsweers.metro.Inject
import mihon.app.di.AppGraph
import mihon.core.metro.metroGraph
import reikai.domain.novel.interactor.GetNovelTracks
import reikai.domain.track.drainDelayedTracking
import reikai.domain.track.enqueueDelayedTracking
import reikai.domain.track.resumeDelayedTracking

/**
 * Drains the novel tracking queue through the same kernel as Mihon's manga job. A class of its own
 * because WorkManager keys unique work by tag, and the two queues retry independently.
 */
class NovelDelayedTrackingUpdateWorker(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    @Inject private lateinit var getNovelTracks: GetNovelTracks

    @Inject private lateinit var trackNovelChapter: TrackNovelChapter

    @Inject private lateinit var delayedTrackingStore: NovelDelayedTrackingStore

    private val graph: AppGraph = context.metroGraph()

    init {
        graph.inject(this)
    }

    override suspend fun doWork(): Result = drainDelayedTracking(
        runAttemptCount = runAttemptCount,
        queue = delayedTrackingStore,
        trackOf = { getNovelTracks.awaitOne(it) },
        push = { val _ = trackNovelChapter.retry(it) },
    )

    companion object {
        private const val TAG = "NovelDelayedTrackingUpdate"

        fun setupTask(context: Context) {
            enqueueDelayedTracking<NovelDelayedTrackingUpdateWorker>(context, TAG)
        }

        fun resumeTask(context: Context, queue: NovelDelayedTrackingStore) {
            resumeDelayedTracking<NovelDelayedTrackingUpdateWorker>(context, TAG, queue)
        }
    }
}
