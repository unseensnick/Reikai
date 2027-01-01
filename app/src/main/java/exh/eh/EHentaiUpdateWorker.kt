package exh.eh

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkerParameters
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.library.LibraryUpdateNotifier
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.source.online.all.EHentai
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import exh.debug.DebugToggles
import exh.metadata.metadata.EHentaiSearchMetadata
import exh.source.ExhPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.app.di.appGraph
import mihon.core.metro.metroGraph
import mihon.core.migration.Migrator
import mihon.domain.source.interactor.UpdateMangaFromRemote
import reikai.data.library.addNewUpdates
import reikai.data.library.libraryUpdateGate
import reikai.data.library.libraryUpdatePeriodicRequest
import reikai.data.library.visibleArrivalCount
import reikai.data.updateerror.UpdateErrorEntry
import reikai.data.updateerror.UpdateErrorLog
import reikai.data.updateerror.UpdateErrorSection
import reikai.data.updateerror.updateFailureMessage
import reikai.domain.download.SourceContacts
import reikai.domain.library.LibraryHiddenRepository
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaMergeManager
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.source.SourceKey
import tachiyomi.core.common.preference.getAndSet
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetExhFavoriteMangaWithMetadata
import tachiyomi.domain.manga.interactor.GetFlatMetadataById
import tachiyomi.domain.manga.interactor.InsertFlatMetadata
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import kotlin.time.Duration.Companion.days

class EHentaiUpdateWorker(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val graph: AppGraph = context.metroGraph()

    init {
        graph.inject(this)
    }

    @Inject private lateinit var exhPreferences: ExhPreferences

    @Inject private lateinit var libraryPreferences: LibraryPreferences

    @Inject private lateinit var sourceManager: SourceManager

    @Inject private lateinit var updateHelper: EHentaiUpdateHelper

    @Inject private lateinit var updateMangaFromRemote: UpdateMangaFromRemote

    @Inject private lateinit var getChaptersByMangaId: GetChaptersByMangaId

    @Inject private lateinit var getFlatMetadataById: GetFlatMetadataById

    @Inject private lateinit var insertFlatMetadata: InsertFlatMetadata

    @Inject private lateinit var getExhFavoriteMangaWithMetadata: GetExhFavoriteMangaWithMetadata

    @Inject private lateinit var updateNotifier: EHentaiUpdateNotifier

    @Inject private lateinit var libraryUpdateNotifier: LibraryUpdateNotifier

    @Inject private lateinit var reconcileMergedChapters: ReconcileMergedChapters

    @Inject private lateinit var sourceContacts: SourceContacts

    @Inject private lateinit var hiddenEntries: LibraryHiddenRepository

    @Inject private lateinit var mangaMergeManager: MangaMergeManager

    @Inject private lateinit var mangaRepository: MangaRepository

    private val updateErrorLog = UpdateErrorLog(context)

    override suspend fun doWork(): Result {
        // A WorkManager start has no MainActivity to wait for the migrations first
        val _ = Migrator.await()
        return try {
            libraryUpdateGate(
                graph.reikaiLibraryPreferences.shownContent.get(),
                exhPreferences.exhAutoUpdateRequirements().get(),
                AUTO_TAG,
                MANUAL_TAG,
            ) ?: run {
                setForegroundSafely()
                startUpdating()
                Result.success()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "EHentai update job failed, retrying next run" }
            Result.success() // retry again later in next periodic run
        } finally {
            updateNotifier.cancelProgressNotification()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        return ForegroundInfo(
            Notifications.ID_EHENTAI_PROGRESS,
            updateNotifier.progressNotificationBuilder.build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private suspend fun startUpdating() {
        val startTime = System.currentTimeMillis()

        val metadataManga = getExhFavoriteMangaWithMetadata.await()

        val allMeta = metadataManga.mapNotNull { manga ->
            val meta = getFlatMetadataById.await(manga.id) ?: return@mapNotNull null
            val raisedMeta = meta.raise<EHentaiSearchMetadata>()

            if (isSkipped(raisedMeta, startTime, DebugToggles.RESTRICT_EXH_GALLERY_UPDATE_CHECK_FREQUENCY.enabled)) {
                return@mapNotNull null
            }

            UpdateEntry(manga, raisedMeta)
        }.sortedBy { it.meta.lastUpdateCheck }

        val mangaMetaToUpdateThisIter = allMeta.take(UPDATES_PER_ITERATION)

        var failuresThisIteration = 0
        var updatedThisIteration = 0
        val updatedManga = mutableListOf<Pair<Manga, Array<Chapter>>>()
        val failedUpdates = mutableListOf<UpdateErrorEntry>()
        val modifiedThisIteration = mutableSetOf<Long>()

        try {
            // A gallery grouped with other sources has a stored stitch, which new or moved chapters
            // leave stale until something rebuilds it, even when a later gallery fails the pass.
            reconcileMergedChapters.afterPass {
                for ((index, entry) in mangaMetaToUpdateThisIter.withIndex()) {
                    val manga = entry.manga
                    if (failuresThisIteration > MAX_UPDATE_FAILURES) {
                        logcat(LogPriority.WARN) { "Too many update failures, aborting EHentai update job" }
                        break
                    }

                    if (manga.id in modifiedThisIteration) {
                        // We already processed this manga this iteration!
                        updatedThisIteration++
                        continue
                    }

                    val (new, chapters) = try {
                        updateNotifier.showProgressNotification(
                            manga,
                            updatedThisIteration + failuresThisIteration,
                            mangaMetaToUpdateThisIter.size,
                        )
                        // So a download queued after waits out the delay.
                        sourceContacts.reaching(SourceKey.Manga(manga.source)) { updateEntryAndGetChapters(manga) }
                    } catch (e: GalleryNotUpdatedException) {
                        if (e.network) {
                            failuresThisIteration++
                            failedUpdates += UpdateErrorEntry(
                                title = manga.title,
                                sourceName = sourceManager.getOrStub(manga.source).toString(),
                                message = with(context) { (e.cause ?: e).updateFailureMessage() },
                            )
                            logcat(LogPriority.ERROR, e) { "Network error while updating EHentai gallery ${manga.id}" }
                        }
                        continue
                    }

                    if (chapters.isEmpty()) {
                        logcat(LogPriority.ERROR) { "No chapters found for EHentai gallery ${manga.id}" }
                        continue
                    }

                    // Find accepted root and discard others.
                    val (acceptedRoot, discardedRoots, exhNew) =
                        updateHelper.findAcceptedRootAndDiscardOthers(manga.source, chapters) ?: continue

                    if (new.isNotEmpty() && manga.id == acceptedRoot.manga.id) {
                        updatedManga += acceptedRoot.manga to new.toTypedArray()
                    } else if (exhNew.isNotEmpty() && updatedManga.none { it.first.id == acceptedRoot.manga.id }) {
                        updatedManga += acceptedRoot.manga to exhNew.toTypedArray()
                    }

                    modifiedThisIteration += acceptedRoot.manga.id
                    modifiedThisIteration += discardedRoots.map { it.manga.id }
                    updatedThisIteration++
                }
            }
        } finally {
            exhPreferences.exhAutoUpdateStats().set(
                Json.encodeToString(
                    EHentaiUpdaterStats(
                        startTime,
                        allMeta.size,
                        updatedThisIteration,
                    ),
                ),
            )

            updateNotifier.cancelProgressNotification()
            // A stopped run has written its chapters already, and they are never new again, so it still counts.
            val count = withContext(NonCancellable) {
                visibleArrivalCount(
                    updatedManga.map { (manga, new) -> manga.id to new.size },
                    hidden = { hiddenEntries.subscribe(StoredType.MANGA).first() },
                    memberships = { mangaMergeManager.memberships() },
                )
            }
            if (count > 0) libraryPreferences.addNewUpdates(count)
            if (updatedManga.isNotEmpty()) {
                // A gallery can be renamed by its own update, or by the one it was merged into
                val stored = withContext(NonCancellable) {
                    mangaRepository.getMangaByIds(updatedManga.map { it.first.id })
                }
                    .associateBy { it.id }
                libraryUpdateNotifier.showUpdateNotifications(
                    updatedManga.map { (manga, new) -> (stored[manga.id] ?: manga) to new },
                )
            }
            // Rewritten on every run, so a gallery that has since updated leaves the shared dump.
            val errorFile = updateErrorLog.write(UpdateErrorSection.GALLERIES, failedUpdates)
            if (failedUpdates.isNotEmpty()) {
                updateNotifier.showUpdateErrorNotification(failedUpdates.size, errorFile.getUriCompat(context))
            }
        }
    }

    private suspend fun updateEntryAndGetChapters(manga: Manga): Pair<List<Chapter>, List<Chapter>> {
        val source = sourceManager.get(manga.source) as? EHentai
            ?: throw GalleryNotUpdatedException(
                false,
                IllegalStateException("Missing EH-based source (${manga.source})!"),
            )

        try {
            val result = updateMangaFromRemote(
                source = source,
                manga = manga,
                fetchDetails = true,
                fetchChapters = true,
            ).getOrThrow()
            return result.newChapters to getChaptersByMangaId.await(manga.id)
        } catch (t: Throwable) {
            if (t is EHentai.GalleryNotFoundException) {
                val meta = getFlatMetadataById.await(manga.id)?.raise<EHentaiSearchMetadata>()
                if (meta != null) {
                    // Age dead galleries so they stop being rechecked.
                    meta.aged = true
                    insertFlatMetadata.await(meta)
                }
                throw GalleryNotUpdatedException(false, t)
            }
            throw networkFailure(t)
        }
    }

    companion object {
        /** What a failed gallery raises. Cancellation stays itself: a stopped run is not a failed gallery. */
        internal fun networkFailure(t: Throwable): Throwable =
            t as? CancellationException ?: GalleryNotUpdatedException(true, t)

        private const val MAX_UPDATE_FAILURES = 5
        private const val UPDATES_PER_ITERATION = 50

        private val MIN_BACKGROUND_UPDATE_FREQ = 1.days.inWholeMilliseconds

        private const val TAG = "EHBackgroundUpdater"
        internal const val AUTO_TAG = "EHBackgroundUpdaterAuto"
        private const val MANUAL_TAG = "EHBackgroundUpdaterManual"

        /** A dead gallery is never checked, and one checked within a day waits unless the debug menu lifts that. */
        internal fun isSkipped(meta: EHentaiSearchMetadata, now: Long, restrictFrequency: Boolean): Boolean =
            meta.aged || (restrictFrequency && now - meta.lastUpdateCheck < MIN_BACKGROUND_UPDATE_FREQ)

        fun launchBackgroundTest(context: Context) {
            context.workManager.enqueue(
                OneTimeWorkRequestBuilder<EHentaiUpdateWorker>()
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .addTag(TAG)
                    .addTag(MANUAL_TAG)
                    .build(),
            )
        }

        fun setupTask(context: Context, prefInterval: Int? = null) {
            val exhPreferences = context.appGraph.exhPreferences
            val interval = prefInterval ?: exhPreferences.exhAutoUpdateFrequency().get()
            if (interval > 0) {
                val restrictions = exhPreferences.exhAutoUpdateRequirements().get()
                val request = updateRequest(interval, restrictions)
                context.workManager.enqueueUniquePeriodicWork(TAG, ExistingPeriodicWorkPolicy.UPDATE, request)
            } else {
                cancelBackground(context)
            }
        }

        /** Tagged [AUTO_TAG] too, which is what lets only the scheduled run wait for Wi-Fi. */
        internal fun updateRequest(interval: Int, restrictions: Set<String>): PeriodicWorkRequest =
            libraryUpdatePeriodicRequest<EHentaiUpdateWorker>(interval, restrictions, TAG, AUTO_TAG)

        fun cancelBackground(context: Context) {
            context.workManager.cancelAllWorkByTag(TAG)
        }
    }
}

private data class UpdateEntry(val manga: Manga, val meta: EHentaiSearchMetadata)
