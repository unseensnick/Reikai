package eu.kanade.tachiyomi.data.library

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.nHentaiDelegatedSourceIds
import eu.kanade.tachiyomi.source.online.MetadataSource
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.isRunning
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import exh.source.LIBRARY_UPDATE_EXCLUDED_SOURCES
import exh.source.getMainSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.toLocalDateTime
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.app.di.appGraph
import mihon.core.metro.metroGraph
import mihon.core.migration.Migrator
import mihon.domain.chapter.interactor.FilterChaptersForDownload
import mihon.domain.source.interactor.UpdateMangaFromRemote
import reikai.data.library.EntryCheck
import reikai.data.library.LibraryUpdateRun
import reikai.data.library.UpdateRunLedger
import reikai.data.library.checkUpdateEntry
import reikai.data.library.libraryUpdateGate
import reikai.data.library.libraryUpdateManualRequest
import reikai.data.library.libraryUpdatePeriodicRequest
import reikai.data.library.stopLibraryUpdate
import reikai.data.library.updateBySource
import reikai.data.updateerror.UpdateErrorEntry
import reikai.data.updateerror.UpdateErrorLog
import reikai.data.updateerror.UpdateErrorSection
import reikai.data.updateerror.updateFailureMessage
import reikai.domain.category.isUpdateScope
import reikai.domain.download.SourceContacts
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.library.StoredType
import reikai.domain.library.smartUpdateFacts
import reikai.domain.library.smartUpdateSkip
import reikai.domain.library.updateerror.DeleteLibraryUpdateErrors
import reikai.domain.library.updateerror.UpsertLibraryUpdateError
import reikai.domain.source.SourceKey
import reikai.util.workRunningFlow
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.isLocal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.plusAssign
import kotlin.time.Clock
import kotlin.time.Instant

@OptIn(ExperimentalAtomicApi::class)
class LibraryUpdateWorker(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val graph: AppGraph = context.metroGraph()

    // RK: injected in init rather than at the top of doWork, since WorkManager may call getForegroundInfo first.
    init {
        graph.inject(this)
    }

    @Inject private lateinit var sourceManager: SourceManager

    @Inject private lateinit var libraryPreferences: LibraryPreferences

    @Inject private lateinit var downloadManager: DownloadManager

    @Inject private lateinit var getLibraryManga: GetLibraryManga

    @Inject private lateinit var getManga: GetManga

    @Inject private lateinit var fetchInterval: FetchInterval

    @Inject private lateinit var filterChaptersForDownload: FilterChaptersForDownload

    @Inject private lateinit var updateMangaFromRemote: UpdateMangaFromRemote

    // RK: persistence of per-manga update failures (the Update errors screen), plus the dump file
    //     both content types share when that persistence is off
    @Inject private lateinit var reikaiLibraryPreferences: ReikaiLibraryPreferences

    @Inject private lateinit var upsertLibraryUpdateError: UpsertLibraryUpdateError

    @Inject private lateinit var deleteLibraryUpdateErrors: DeleteLibraryUpdateErrors
    private val updateErrorLog = UpdateErrorLog(context)

    // RK: reconciles the merged stitch after the run and collapses its arrivals, shared with novels
    @Inject private lateinit var libraryUpdateRun: LibraryUpdateRun

    @Inject private lateinit var sourceContacts: SourceContacts // RK

    @Inject private lateinit var notifier: LibraryUpdateNotifier

    private var mangaToUpdate: List<LibraryManga> = mutableListOf()

    override suspend fun doWork(): Result {
        val _ = Migrator.await() // RK: a WorkManager start has no MainActivity to wait for the migrations first
        // RK: graph.inject moved to init
        // RK: the run gate is shared with the novel and gallery updaters, in LibraryUpdateSchedule.kt
        val restrictions = libraryPreferences.autoUpdateDeviceRestrictions.get()
        val shown = reikaiLibraryPreferences.shownContent.get() // RK
        libraryUpdateGate(shown, restrictions, WORK_NAME_AUTO, WORK_NAME_MANUAL)?.let {
            return it
        }

        setForegroundSafely()

        libraryPreferences.lastUpdatedTimestamp.set(Clock.System.now().toEpochMilliseconds())

        val categoryId = inputData.getLong(KEY_CATEGORY, -1L)
        addMangaToQueue(categoryId)

        return withIOContext {
            try {
                updateChapterList()
                Result.success()
            } catch (e: Exception) {
                if (e is CancellationException) {
                    // Assume success although cancelled
                    Result.success()
                } else {
                    logcat(LogPriority.ERROR, e)
                    Result.failure()
                }
            } finally {
                notifier.cancelProgressNotification()
            }
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        return ForegroundInfo(
            Notifications.ID_LIBRARY_PROGRESS,
            notifier.progressNotificationBuilder.build(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    /**
     * Adds list of manga to be updated.
     *
     * @param categoryId the ID of the category to update, or -1 if no category specified.
     */
    private suspend fun addMangaToQueue(categoryId: Long) {
        val libraryManga = getLibraryManga.await()

        // RK --> the scope rule is a kernel the novel update job calls too
        val includedCategories = libraryPreferences.updateCategories.get().mapTo(mutableSetOf()) { it.toLong() }
        val excludedCategories = libraryPreferences.updateCategoriesExclude.get().mapTo(mutableSetOf()) { it.toLong() }
        val listToUpdate = libraryManga.filter {
            isUpdateScope(it.categories, categoryId, includedCategories, excludedCategories)
        }
        // RK <--

        val restrictions = libraryPreferences.autoUpdateMangaRestrictions.get()
        val skippedUpdates = mutableListOf<Pair<Manga, String?>>()
        val timeZone = TimeZoneContext.System.currentTimeZone()
        val fetchWindowUpperBound = fetchInterval.getWindow(
            Clock.System.now().toLocalDateTime(timeZone).date,
        ).endInclusive

        // RK: the delegated nHentai ids are set when the extension scan lands, so a fresh process waits for it.
        val _ = sourceManager.getAll()
        mangaToUpdate = listToUpdate
            // RK -->
            // Adult galleries (E-Hentai / ExHentai / Pururin, plus delegated nHentai) are skipped
            // here: they never gain chapters the usual way and E-Hentai has its own version checker
            // (EHentaiUpdateWorker), so re-fetching whole galleries every update only burns requests
            // and risks rate-limits. nHentai's id varies by extension version, so it is resolved at
            // runtime (nHentaiDelegatedSourceIds) rather than baked into the static list.
            .filterNot {
                it.manga.source in LIBRARY_UPDATE_EXCLUDED_SOURCES ||
                    it.manga.source in nHentaiDelegatedSourceIds
            }
            // RK <--
            .filter {
                // RK --> the rules live in a kernel the novel update job calls too
                val skip = smartUpdateSkip(it.smartUpdateFacts(), restrictions, fetchWindowUpperBound)
                if (skip != null) skippedUpdates.add(it.manga to context.stringResource(skip.reason))
                skip == null
                // RK <--
            }
            .sortedBy { it.manga.title }

        notifier.showQueueSizeWarningNotificationIfNeeded(mangaToUpdate)

        if (skippedUpdates.isNotEmpty()) {
            // TODO: surface skipped reasons to user?
            logcat {
                skippedUpdates
                    .groupBy { it.second }
                    .map { (reason, entries) -> "$reason: [${entries.map { it.first.title }.sorted().joinToString()}]" }
                    .joinToString()
            }
        }
    }

    /**
     * Method that updates manga in [mangaToUpdate]. It's called in a background thread, so it's safe
     * to do heavy operations or network calls here.
     * For each manga it calls [updateManga] and updates the notification showing the current
     * progress.
     *
     * @return an observable delivering the progress of each update.
     */
    // RK --> the run's bookkeeping is shared with the novel update job, in LibraryUpdateRun.kt
    private suspend fun updateChapterList() = libraryUpdateRun<Manga, Chapter>(
        StoredType.MANGA,
        entryId = { it.id },
        chapterId = { it.id },
        announce = { updates ->
            notifier.showUpdateNotifications(updates.map { (manga, chapters) -> manga to chapters.toTypedArray() })
        },
        queueDownloads = { downloads ->
            // Queued five wide, as they were when each entry queued its own inside the run.
            coroutineScope {
                downloads.map { (manga, chapters) -> async { downloadChapters(manga, chapters) } }.awaitAll()
            }
            downloadManager.startDownloads()
        },
    ) { runUpdate(it) }

    private suspend fun runUpdate(ledger: UpdateRunLedger<Manga, Chapter>) {
        val progressCount = AtomicInt(0)
        val currentlyUpdatingManga = CopyOnWriteArrayList<Manga>()
        val failedUpdates = CopyOnWriteArrayList<Pair<Manga, String>>() // RK: the message is never null now
        val trackErrors = reikaiLibraryPreferences.trackUpdateErrors.get() // RK: read once per run
        val updateDetails = libraryPreferences.autoUpdateMetadata.get()
        // RK: a 1.4 source makes an independent details request that can fail a working chapter list.
        val legacySources = if (updateDetails) {
            emptySet()
        } else {
            context.appGraph.extensionManager
                .getLoadedExtensions().legacySourceIds()
        }
        val timeZone = TimeZoneContext.System.currentTimeZone()
        val fetchWindow = fetchInterval.getWindow(Clock.System.now().toLocalDateTime(timeZone).date)

        // The sources at once and the one-at-a-time within each are one rule, and the skip, the progress
        // and the error bookkeeping are one step, both shared with the novel update job
        updateBySource(mangaToUpdate, sourceOf = { SourceKey.Manga(it.manga.source) }, sourceContacts) { libraryManga ->
            val manga = libraryManga.manga
            val outcome = checkUpdateEntry(
                stillInLibrary = { getManga.await(manga.id)?.favorite == true },
                progress = { withUpdateNotification(currentlyUpdatingManga, progressCount, manga, ledger, it) },
                trackErrors = trackErrors,
                clearError = { deleteLibraryUpdateErrors.byMangaIds(listOf(manga.id)) },
                recordError = { upsertLibraryUpdateError.await(manga.id, it) },
                failureMessage = { with(context) { it.updateFailureMessage() } },
            ) {
                val newChapters = updateManga(manga, legacySources, updateDetails, fetchWindow)
                    .sortedByDescending { it.sourceOrder }

                if (newChapters.isNotEmpty()) {
                    // Queued after the run rather than here, so a merge group's sources cannot each
                    // fetch the same chapter. Nothing starts downloading mid-run either way.
                    val chaptersToDownload = filterChaptersForDownload.await(manga, newChapters)
                    ledger.arrived(manga, newChapters, chaptersToDownload)
                }
            }
            if (outcome is EntryCheck.Failed) failedUpdates.add(manga to outcome.message)
        }
        // RK <--

        notifier.cancelProgressNotification()

        // RK --> the dump is one file shared with the other updaters, rewritten on every run so an
        //        entry that has since updated stops appearing in it.
        val errorFile = updateErrorLog.write(
            UpdateErrorSection.MANGA,
            failedUpdates.map { (manga, message) ->
                UpdateErrorEntry(
                    title = manga.title,
                    sourceName = sourceManager.getOrStub(manga.source).toString(),
                    message = message,
                )
            },
        )
        if (failedUpdates.isNotEmpty()) {
            notifier.showUpdateErrorNotification(
                failedUpdates.size,
                errorFile.getUriCompat(context),
                trackErrors,
            )
        }
        // RK <--
    }

    private suspend fun downloadChapters(manga: Manga, chapters: List<Chapter>) {
        // We don't want to start downloading while the library is updating, because websites
        // may don't like it and they could ban the user.
        downloadManager.downloadChapters(manga, chapters, false)
    }

    /**
     * Updates the chapters for the given manga and adds them to the database.
     *
     * @param manga the manga to update.
     * @return a pair of the inserted and removed chapters.
     */
    private suspend fun updateManga(
        manga: Manga,
        legacySources: Set<Long>, // RK
        updateDetails: Boolean,
        fetchWindow: ClosedRange<LocalDate>,
    ): List<Chapter> {
        val source = sourceManager.getOrStub(manga.source)

        val update = updateMangaFromRemote(
            source = source,
            manga = manga,
            fetchDetails = updateDetails || source.canFetchDetailsForChapters(legacySources), // RK
            updateDetails = updateDetails,
            fetchChapters = true,
            fetchWindow = fetchWindow,
        )
            .getOrThrow()

        return if (update.manga.favorite) update.newChapters else emptyList()
    }

    private suspend fun withUpdateNotification(
        updatingManga: CopyOnWriteArrayList<Manga>,
        completed: AtomicInt,
        manga: Manga,
        ledger: UpdateRunLedger<Manga, Chapter>, // RK: the app-state banner's percent
        block: suspend () -> Unit,
    ) = coroutineScope {
        ensureActive()

        updatingManga.add(manga)
        notifier.showProgressNotification(
            updatingManga,
            completed.load(),
            mangaToUpdate.size,
        )
        ledger.progressed(completed.load(), mangaToUpdate.size) // RK

        block()

        ensureActive()

        updatingManga.remove(manga)
        completed += 1
        notifier.showProgressNotification(
            updatingManga,
            completed.load(),
            mangaToUpdate.size,
        )
        ledger.progressed(completed.load(), mangaToUpdate.size) // RK
    }

    // RK: writeErrorFile moved to reikai.data.updateerror.UpdateErrorLog, which every update job writes

    companion object {
        private const val TAG = "LibraryUpdate"
        private const val WORK_NAME_AUTO = "LibraryUpdate-auto"
        private const val WORK_NAME_MANUAL = "LibraryUpdate-manual"

        // RK --> the recents surface shows a refreshing state that ends when the job does, and the tag
        //        it needs is private here.
        fun isRunningFlow(context: Context): Flow<Boolean> = context.workRunningFlow(TAG)
        // RK <--

        private const val MANGA_PER_SOURCE_QUEUE_WARNING_THRESHOLD = 60

        /**
         * Key for category to update.
         */
        private const val KEY_CATEGORY = "category"

        fun setupTask(
            context: Context,
            prefInterval: Int? = null,
        ) {
            val preferences = context.appGraph.libraryPreferences
            val interval = prefInterval ?: preferences.autoUpdateInterval.get()
            if (interval > 0) {
                val restrictions = preferences.autoUpdateDeviceRestrictions.get()
                // RK: built in LibraryUpdateSchedule.kt, which the novel updater shares
                val request =
                    libraryUpdatePeriodicRequest<LibraryUpdateWorker>(interval, restrictions, TAG, WORK_NAME_AUTO)

                context.workManager.enqueueUniquePeriodicWork(
                    WORK_NAME_AUTO,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    request,
                )
            } else {
                context.workManager.cancelUniqueWork(WORK_NAME_AUTO)
            }
        }

        suspend fun startNow(
            workManager: WorkManager,
            category: Category? = null,
        ): Boolean {
            if (workManager.isRunning(TAG)) {
                // Already running either as a scheduled or manual job
                return false
            }

            val inputData = workDataOf(
                KEY_CATEGORY to category?.id,
            )
            // RK: built in LibraryUpdateSchedule.kt, which the novel updater shares
            val request = libraryUpdateManualRequest<LibraryUpdateWorker>(TAG, WORK_NAME_MANUAL, inputData)
            workManager.enqueueUniqueWork(WORK_NAME_MANUAL, ExistingWorkPolicy.KEEP, request)

            return true
        }

        // RK -->

        /**
         * Debug builds only. Enqueues the same manual update [startNow] does, after [delaySeconds], so the app
         * can be killed in between: the job then starts a process with no activity ever created, the only way to
         * reach the solver's no-window path on a real trigger. A normal run's foreground service makes the
         * process unkillable, and force-stopping cancels every scheduled job.
         */
        fun startDelayed(workManager: WorkManager, delaySeconds: Long) {
            val request = OneTimeWorkRequestBuilder<LibraryUpdateWorker>()
                .addTag(TAG)
                .addTag(WORK_NAME_MANUAL)
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .build()
            workManager.enqueueUniqueWork(WORK_NAME_MANUAL, ExistingWorkPolicy.REPLACE, request)
        }
        // RK <--

        // RK: the rule lives in LibraryUpdateSchedule.kt, which the novel updater shares
        suspend fun stop(
            context: Context,
        ) = stopLibraryUpdate(context.workManager, TAG, WORK_NAME_AUTO) { setupTask(context) }
    }
}

// RK --> local and enhanced sources write details themselves before the worker can discard them
internal fun Source.canFetchDetailsForChapters(legacySources: Set<Long>): Boolean =
    !isLocal() && id !in legacySources && getMainSource<MetadataSource<*, *>>() == null

// Snapshot once per run, not once per library row
internal fun List<Extension.Loaded>.legacySourceIds(): Set<Long> = buildSet {
    for (extension in this@legacySourceIds) {
        if (extension.libVersion == 1.4) extension.sources.mapTo(this) { it.id }
    }
}
// RK <--
