package exh.md

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.zacsweers.metro.Inject
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.util.system.isRunning
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notificationManager
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.system.workManager
import exh.md.utils.FollowStatus
import exh.md.utils.MdUtil
import exh.source.MANGADEX_IDS
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.core.metro.metroGraph
import mihon.core.migration.Migrator
import mihon.domain.manga.model.toDomainManga
import mihon.domain.source.interactor.UpdateMangaFromRemote
import reikai.data.notification.hiddenEntryIds
import reikai.data.notification.mainActivityPendingIntent
import reikai.domain.download.SourceContacts
import reikai.domain.manga.AdultContentChecker
import reikai.domain.manga.GetTracksInGroup
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.source.ReikaiSourcePreferences
import reikai.domain.source.SourceKey
import reikai.domain.track.TrackRowLock
import reikai.presentation.browse.MangaLibraryAdder
import reikai.util.endsCaller
import reikai.util.notificationIcon
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.interactor.UpsertTrack
import tachiyomi.domain.track.model.Track
import tachiyomi.i18n.MR
import mihon.icons.materialsymbols.R as MaterialSymbolsR

/**
 * Two-way MangaDex sync worker: imports the account's follows into the library, or pushes library
 * favorites back as READING follows. One-shot, driven from the MangaDex settings screen. Re-typed
 * from Komikku's LibraryUpdateWorker.syncFollows / pushFavorites.
 */
class MangaDexSyncWorker(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val graph: AppGraph = context.metroGraph()

    init {
        graph.inject(this)
    }

    @Inject private lateinit var getManga: GetManga

    @Inject private lateinit var networkToLocalManga: NetworkToLocalManga

    @Inject private lateinit var updateMangaFromRemote: UpdateMangaFromRemote

    @Inject private lateinit var libraryAdder: MangaLibraryAdder

    @Inject private lateinit var getLibraryManga: GetLibraryManga

    @Inject private lateinit var getTracksInGroup: GetTracksInGroup

    @Inject private lateinit var upsertTrack: UpsertTrack

    @Inject private lateinit var sourceContacts: SourceContacts

    @Inject private lateinit var trackerManager: TrackerManager

    @Inject private lateinit var reikaiSourcePreferences: ReikaiSourcePreferences

    @Inject private lateinit var securityPreferences: SecurityPreferences

    @Inject private lateinit var adultContentChecker: AdultContentChecker

    @Inject private lateinit var reconcileMergedChapters: ReconcileMergedChapters
    enum class Target { SYNC_FOLLOWS, PUSH_FAVORITES }

    private val progressNotificationBuilder by lazy {
        context.notificationBuilder(Notifications.CHANNEL_MANGADEX) {
            setContentTitle(context.stringResource(MR.strings.app_name))
            setSmallIcon(MaterialSymbolsR.drawable.rounded_refresh)
            setOngoing(true)
            setOnlyAlertOnce(true)
        }
    }

    override suspend fun doWork(): Result {
        // A WorkManager start has no MainActivity to wait for the migrations first
        val _ = Migrator.await()
        val target = inputData.getString(KEY_TARGET)?.let { Target.valueOf(it) } ?: return Result.failure()
        return try {
            setForegroundSafely()
            val result = when (target) {
                Target.SYNC_FOLLOWS -> syncFollows()
                Target.PUSH_FAVORITES -> pushFavorites()
            }
            showComplete(target, result)
            // Toast for immediate confirmation while the app is open; the notification carries the
            // detail (which titles were skipped/failed) in its expanded view.
            withUIContext { context.toast("${syncTitle(target)} (${buildSummary(target, result)})") }
            Result.success()
        } catch (e: Exception) {
            if (e.endsCaller()) throw e
            logcat(LogPriority.ERROR, e) { "MangaDex sync job failed ($target)" }
            Result.failure()
        } finally {
            context.notificationManager.cancel(Notifications.ID_MANGADEX_PROGRESS)
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        return ForegroundInfo(
            Notifications.ID_MANGADEX_PROGRESS,
            progressNotificationBuilder.build(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    /** [name] is null while the series may not be named. The builder is reused, so the style is reset. */
    private fun showProgress(name: String?, current: Int, total: Int) {
        context.notificationManager.notify(
            Notifications.ID_MANGADEX_PROGRESS,
            progressNotificationBuilder
                .setContentText(name)
                .setStyle(name?.let { NotificationCompat.BigTextStyle().bigText(it) })
                .setProgress(total, current, false)
                .build(),
        )
    }

    /** The name a notification may show for [manga], through the rule every notifier follows. */
    private suspend fun shownName(manga: Manga): String? {
        val hidden = hiddenEntryIds(
            listOf(manga),
            securityPreferences.hideNotificationContent.get(),
            securityPreferences.hideAdultNotificationContent.get(),
            Manga::id,
            adultContentChecker::adultIdsAmong,
        )
        return manga.title.takeIf { hidden.isEmpty() }
    }

    // A persistent, expandable completion notification, styled like the library-update one: the action
    // as the title, the count summary as the content, and the skipped/failed title lists in the
    // expanded (big text) view so the user can see what did not sync. Tapping it opens the app.
    private fun showComplete(target: Target, result: SyncResult) {
        val summary = buildSummary(target, result)
        val detail = syncDetail(
            summary,
            listOf(
                context.stringResource(MR.strings.pref_mangadex_skipped_header) to result.skipped,
                context.stringResource(MR.strings.pref_mangadex_failed_header) to result.failed,
            ),
        )
        context.notificationManager.notify(
            Notifications.ID_MANGADEX_COMPLETE,
            context.notificationBuilder(Notifications.CHANNEL_MANGADEX) {
                setContentTitle(syncTitle(target))
                setContentText(summary)
                setStyle(NotificationCompat.BigTextStyle().bigText(detail))
                setSmallIcon(context.notificationIcon)
                setContentIntent(mainActivityPendingIntent(context, action = null))
                setAutoCancel(true)
            }.build(),
        )
    }

    // done = imported/updated; skipped = benign (no chapters in the chosen language); failed = errors.
    // A null name is a series the notification may not name, still counted.
    private data class SyncResult(
        val done: Int,
        val skipped: List<String?> = emptyList(),
        val failed: List<String?> = emptyList(),
    )

    // The notification/toast title, e.g. "Follows synced to your library".
    private fun syncTitle(target: Target): String = when (target) {
        Target.SYNC_FOLLOWS -> context.stringResource(MR.strings.pref_mangadex_sync_follows_result)
        Target.PUSH_FAVORITES -> context.stringResource(MR.strings.pref_mangadex_push_favorites_result)
    }

    // The count summary, e.g. "14 added, 1 skipped".
    private fun buildSummary(target: Target, result: SyncResult): String = buildList {
        add(
            when (target) {
                Target.SYNC_FOLLOWS -> context.stringResource(MR.strings.pref_mangadex_count_added, result.done)
                Target.PUSH_FAVORITES -> context.stringResource(MR.strings.pref_mangadex_count_updated, result.done)
            },
        )
        if (result.skipped.isNotEmpty()) {
            add(context.stringResource(MR.strings.pref_mangadex_count_skipped, result.skipped.size))
        }
        if (result.failed.isNotEmpty()) {
            add(context.stringResource(MR.strings.pref_mangadex_count_failed, result.failed.size))
        }
    }.joinToString(", ")

    // Import the account's follows whose status is selected, adding each to the library as a favorite.
    private suspend fun syncFollows(): SyncResult {
        val mangaDex = MdUtil.getEnabledMangaDex(graph.sourcePreferences, reikaiSourcePreferences, graph.sourceManager)
            ?: return SyncResult(0)
        val statuses = reikaiSourcePreferences.mangadexSyncToLibraryIndexes.get()
            .mapNotNull { it.toIntOrNull() }
            .toSet()
        val follows = mangaDex.fetchAllFollows().filter { (_, meta) -> meta.followStatus in statuses }

        var imported = 0
        val skipped = mutableListOf<String?>()
        val failed = mutableListOf<String?>()
        // A follow already grouped with another source has a stored stitch its new chapters leave stale.
        reconcileMergedChapters.afterPass {
            follows.forEachIndexed { i, (sManga, _) ->
                currentCoroutineContext().ensureActive()
                val name = shownName(sManga.toDomainManga(mangaDex.id))
                showProgress(name, i, follows.size)
                try {
                    var local = getManga.await(sManga.url, mangaDex.id)
                        ?: networkToLocalManga(sManga.toDomainManga(mangaDex.id))
                    // UpdateMangaFromRemote runs the enhanced metadata round-trip, so it persists the rich
                    // flat metadata (rating, tags). Do NOT insert the follows-list metadata afterwards: it
                    // only carries followStatus and would blank the rating until a manual refresh.
                    // Recorded so a download queued after the sync waits out the source's delay.
                    local = sourceContacts.reaching(SourceKey.Manga(mangaDex.id)) {
                        updateMangaFromRemote(local, fetchDetails = true, fetchChapters = true)
                    }.getOrThrow().manga
                    // A refused favorite write leaves the follow out of the library, so it reports as failed.
                    // One here already is left as it is, and not counted as added
                    val held = libraryAdder.isInLibrary(local.id)
                    if (libraryAdder.addWithoutAsking(local.id) == null) {
                        failed += name
                    } else if (!held) {
                        imported++
                    }
                } catch (e: NoChaptersException) {
                    // Benign: nothing to read in the chosen language, so there is nothing to import.
                    skipped += name
                    logcat(LogPriority.DEBUG) { "MangaDex follows sync: skipped a series with no chapters" }
                } catch (e: Exception) {
                    if (e.endsCaller()) throw e
                    failed += name
                    logcat(LogPriority.WARN, e) { "MangaDex follows sync: a series failed" }
                }
            }
        }
        return SyncResult(imported, skipped, failed)
    }

    // Push each library MangaDex favorite that is UNFOLLOWED on the account up as a follow (followToPush).
    private suspend fun pushFavorites(): SyncResult {
        if (!trackerManager.mdList.isLoggedIn) return SyncResult(0)
        val favourites = getLibraryManga.await()
            .map { it.manga }
            .filter { it.source in MANGADEX_IDS }
            .distinctBy { it.id }

        var pushed = 0
        val failed = mutableListOf<String?>()
        favourites.forEachIndexed { i, manga ->
            currentCoroutineContext().ensureActive()
            val name = shownName(manga)
            showProgress(name, i, favourites.size)
            runCatchingCancellable {
                // A binding on another member of the series counts, so a merged entry is not bound twice.
                val known = getTracksInGroup.await(manga.id).firstOrNull { it.trackerId == TrackerManager.MDLIST }
                    ?.toDbTrack() ?: trackerManager.mdList.createInitialTracker(manga)
                val _ = TrackRowLock.onStoredRow(
                    known,
                    reread = { getTracksInGroup.awaitOne(it)?.toDbTrack() },
                ) { row ->
                    val bound = row.toDomainTrack(idRequired = false)!!
                    // Read only: a refreshed row carries the account's dates and no progress, so it is never saved.
                    val account = trackerManager.mdList.refresh(bound.toDbTrack())
                    val pushing = followToPush(bound, account.status, account.score)
                    if (pushing != null) {
                        val updated = trackerManager.mdList.update(pushing.toDbTrack())
                        upsertTrack.await(updated.toDomainTrack(idRequired = false)!!)
                        pushed++
                    }
                }
            }.onFailure {
                failed += name
                logcat(LogPriority.WARN, it) { "MangaDex library sync: failed manga ${manga.id}" }
            }
        }
        return SyncResult(pushed, failed = failed)
    }

    companion object {
        private const val TAG = "MangaDexSync"
        private const val KEY_TARGET = "target"

        /**
         * Starts a sync, or returns false when one is already running. Both targets write the same
         * favorites and follows, so a second never runs beside the first or cancels it.
         */
        suspend fun startNow(context: Context, target: Target): Boolean {
            if (context.workManager.isRunning(TAG)) return false
            val request = OneTimeWorkRequestBuilder<MangaDexSyncWorker>()
                .addTag(TAG)
                .setInputData(workDataOf(KEY_TARGET to target.name))
                .build()
            context.workManager.enqueueUniqueWork(TAG, ExistingWorkPolicy.KEEP, request)
            return true
        }
    }
}

/**
 * The completion notification's expanded text: [summary], then each non-empty section's header and the
 * names in it. A null name is a series the notification may not name, which only the counts carry.
 */
internal fun syncDetail(summary: String, sections: List<Pair<String, List<String?>>>): String = buildString {
    append(summary)
    for ((header, names) in sections) {
        val shown = names.filterNotNull()
        if (shown.isEmpty()) continue
        append("\n\n")
        append(header)
        append("\n")
        append(shown.joinToString("\n"))
    }
}

/**
 * The follow Push favorites sends for [bound], or null when the account already follows the title, so a
 * follow set on the site is never reset. A bound row keeps its own status and rating; a fresh one follows
 * as Reading and takes the account's rating, which the push would otherwise delete.
 */
internal fun followToPush(bound: Track, accountStatus: Long, accountScore: Double): Track? {
    if (accountStatus != FollowStatus.UNFOLLOWED.long) return null
    return bound.copy(
        status = bound.status.takeUnless { it == FollowStatus.UNFOLLOWED.long } ?: FollowStatus.READING.long,
        score = bound.score.takeUnless { it == 0.0 } ?: accountScore,
    )
}
