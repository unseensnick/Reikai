package eu.kanade.tachiyomi.data.track

import android.content.Context
import androidx.annotation.CallSuper
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.model.TrackMangaMetadata
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.lang.toLocalDate
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.datetime.TimeZoneContext
import logcat.LogPriority
import okhttp3.OkHttpClient
import reikai.data.track.MetadataAccess
import reikai.domain.track.TrackFieldMutations
import reikai.domain.track.pushTrackEdit
import reikai.presentation.track.trackerErrorMessage
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.UpsertTrack
import tachiyomi.domain.track.model.TrackDate
import kotlin.time.Clock
import kotlin.time.Instant
import tachiyomi.domain.track.model.Track as DomainTrack

abstract class BaseTracker(
    override val id: Long,
    override val name: String,
    dependencies: TrackerDependencies,
) : Tracker {

    val trackPreferences: TrackPreferences = dependencies.trackPreferences
    val networkService: NetworkHelper by dependencies.networkHelper

    private val context: Context = dependencies.context
    private val addTracks: AddTracks by dependencies.addTracks
    private val upsertTrack: UpsertTrack by dependencies.upsertTrack
    private val getTracks: GetTracks by dependencies.getTracks // RK
    private val delayedTrackingStore: DelayedTrackingStore by dependencies.delayedTrackingStore // RK

    override val client: OkHttpClient
        get() = networkService.client

    // Application and remote support for reading dates
    override val supportsReadingDates: Boolean = false

    override val keepsTimeOfReadingDates: Boolean = false

    override val supportsPrivateTracking: Boolean = false

    // RK --> per-type capability. Manga defaults true because every service inherited from upstream
    // catalogues manga; a light-novel service whose catalogue holds none overrides it false.
    override val supportsNovels: Boolean = false

    override val supportsManga: Boolean = true

    // A tracker is assumed to fetch metadata on its login, which is how every OAuth one does; the few
    // with a public catalogue override it, so a new tracker cannot fill while signed out by accident.
    override val metadataAccess: MetadataAccess = MetadataAccess.SignedIn
    // RK <--

    // RK --> one id: parse for every tracker, which upstream writes out per tracker

    /**
     * The `id:` search prefix, defined once so a tracker's manga and novel searches cannot answer it
     * differently. [parse] turns the rest of the query into that service's own id; returning null
     * falls through to an ordinary title search, which is what an unparseable id does.
     */
    protected fun <T : Any> String.trackerSearchId(parse: (String) -> T?): T? =
        takeIf { it.startsWith(SEARCH_ID_PREFIX) }
            ?.substringAfter(SEARCH_ID_PREFIX)
            ?.trim()
            ?.let(parse)
    // RK <--

    override fun toTrackDate(instant: Instant): TrackDate {
        return if (keepsTimeOfReadingDates) {
            // Trackers don't keep more than milliseconds
            TrackDate.Moment(Instant.fromEpochMilliseconds(instant.toEpochMilliseconds()))
        } else {
            TrackDate.Day(instant.toLocalDate(TimeZoneContext.System.currentTimeZone()))
        }
    }

    // TODO: Store all scores as 10 point in the future maybe?
    override fun get10PointScore(track: DomainTrack): Double {
        return track.score
    }

    override fun indexToScore(index: Int): Double {
        return index.toDouble()
    }

    @CallSuper
    override fun logout() {
        trackPreferences.setCredentials(this, "", "")
        (this as? CookieLoginTracker)?.clearSiteCookies(networkService.cookieJar) // RK
    }

    override val isLoggedIn: Boolean
        get() = getUsername().isNotEmpty() &&
            getPassword().isNotEmpty()

    override val isLoggedInFlow: Flow<Boolean> by lazy {
        combine(
            trackPreferences.trackUsername(this).changes(),
            trackPreferences.trackPassword(this).changes(),
        ) { username, password ->
            username.isNotEmpty() && password.isNotEmpty()
        }
    }

    final override val isRefreshingFlow: StateFlow<Boolean>
        field: MutableStateFlow<Boolean> = MutableStateFlow(false)

    final override val refreshResultFlow: SharedFlow<RefreshResult>
        field: MutableSharedFlow<RefreshResult> = MutableSharedFlow(extraBufferCapacity = 1)

    final override suspend fun refreshUser() {
        isRefreshingFlow.value = true
        try {
            updateUserConfig()
            refreshResultFlow.emit(RefreshResult.Success)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logcat(LogPriority.ERROR, e) { "Failed to update user config id=$id" }
            refreshResultFlow.emit(RefreshResult.Error(e.message ?: "Failed with unknown error"))
        } finally {
            isRefreshingFlow.value = false
        }
    }

    // does the actual remote calls shielded from outside access to guarantee proper refresh flow setting
    protected abstract suspend fun updateUserConfig()

    override fun getUsername() = trackPreferences.trackUsername(this).get()

    override fun getDisplayUsername(): String = trackPreferences.trackDisplayUsername(this).get()

    override fun saveDisplayUsername(displayName: String) = trackPreferences.trackDisplayUsername(this).set(displayName)

    override fun getPassword() = trackPreferences.trackPassword(this).get()

    override fun saveCredentials(username: String, password: String) {
        trackPreferences.setCredentials(this, username, password)
    }

    override suspend fun register(item: Track, mangaId: Long) {
        item.manga_id = mangaId
        try {
            addTracks.bind(this, item, mangaId)
        } catch (e: Throwable) {
            // RK --> the tracker-worded message both content types' binds share
            withUIContext { context.toast(context.trackerErrorMessage(name, e)) }
            // RK <--
        }
    }

    override suspend fun setRemoteStatus(track: Track, status: Long) {
        // RK: field transition shared with the novel writer, so novels inherit upstream changes
        updateRemote(track) { TrackFieldMutations.applyStatus(this, it, status) }
    }

    // RK --> replacesWaiting; the field transition is shared with the novel writer, so novels inherit upstream changes
    override suspend fun setRemoteLastChapterRead(track: Track, chapterNumber: Int, replacesWaiting: Boolean) {
        updateRemote(track, replacesWaiting) {
            TrackFieldMutations.applyLastChapterRead(this, it, chapterNumber)
        }
    }
    // RK <--

    override suspend fun setRemoteScore(track: Track, scoreString: String) {
        // RK: field transition shared with the novel writer, so novels inherit upstream changes
        updateRemote(track) { TrackFieldMutations.applyScore(this, it, scoreString) }
    }

    override suspend fun setRemoteStartDate(track: Track, date: TrackDate?) {
        updateRemote(track) { it.started_reading_date = date } // RK
    }

    override suspend fun setRemoteFinishDate(track: Track, date: TrackDate?) {
        updateRemote(track) { it.finished_reading_date = date } // RK
    }

    override suspend fun setRemotePrivate(track: Track, private: Boolean) {
        updateRemote(track) { it.private = private } // RK
    }

    // RK --> throwing default; supported trackers override to autofill entry metadata.
    override suspend fun getMangaMetadata(track: DomainTrack): TrackMangaMetadata {
        throw NotImplementedError("Not implemented.")
    }
    // RK <--

    // RK --> the push both content types' edits share (pushTrackEdit): it keeps a server binding nobody has
    // started from its 0 and toasts a failure in the tracker's words; this side reads and persists manga_track
    private suspend fun updateRemote(
        track: Track,
        replacesWaiting: Boolean = false,
        edit: (Track) -> Unit,
    ) = pushTrackEdit(
        context,
        track,
        reread = { getTracks.awaitOne(it)?.toDbTrack() },
        persist = { pushed -> pushed.toDomainTrack(idRequired = false)?.let { upsertTrack.await(it) } },
        queue = delayedTrackingStore,
        replacesWaiting = replacesWaiting,
        edit = edit,
    )
    // RK <--
}

// RK: the prefix every tracker's id search is spelled with.
private const val SEARCH_ID_PREFIX = "id:"

sealed interface RefreshResult {
    data object Success : RefreshResult
    data class Error(val msg: String) : RefreshResult
}
