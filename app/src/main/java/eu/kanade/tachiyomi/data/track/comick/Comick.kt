package eu.kanade.tachiyomi.data.track.comick

import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.DeletableTracker
import eu.kanade.tachiyomi.data.track.TrackerDependencies
import eu.kanade.tachiyomi.data.track.comick.dto.ComickOAuth
import eu.kanade.tachiyomi.data.track.model.TrackMangaMetadata
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import kotlinx.serialization.json.Json
import reikai.data.track.TrackerEntryMissingException
import reikai.data.track.exchangeLoginCode
import reikai.data.track.isLoginState
import reikai.domain.track.ChapterFormat
import reikai.domain.track.ChapterReporting
import reikai.util.runCatchingCancellable
import tachiyomi.i18n.MR
import kotlin.time.Clock
import tachiyomi.domain.track.model.Track as DomainTrack

@Inject
@SingleIn(AppScope::class)
class Comick(
    dependencies: TrackerDependencies,
    private val json: Json,
) : BaseTracker(12L, "Comick", dependencies),
    DeletableTracker,
    ChapterReporting { // RK

    override fun chapterFormat(remoteUrl: String) = ChapterFormat.HUNDREDTHS // RK

    private val interceptor by lazy { ComickInterceptor(this, json) }
    private val api by lazy { ComickApi(id, client, interceptor, json) }

    override fun getLogo() = R.drawable.brand_comick

    override fun getStatusList(): List<Long> {
        return listOf(READING, COMPLETED, ON_HOLD, DROPPED, PLAN_TO_READ)
    }

    override fun getStatus(status: Long): StringResource? = when (status) {
        READING -> MR.strings.reading
        COMPLETED -> MR.strings.completed
        ON_HOLD -> MR.strings.on_hold
        DROPPED -> MR.strings.dropped
        PLAN_TO_READ -> MR.strings.plan_to_read
        else -> null
    }

    override fun getReadingStatus(): Long = READING

    override fun getRereadingStatus(): Long = -1L

    override fun getCompletionStatus(): Long = COMPLETED

    override fun getScoreList(): List<String> = IntRange(0, 10).map(Int::toString).toList()

    override fun displayScore(track: DomainTrack): String = track.score.toString().removeSuffix(".0") // RK

    override suspend fun update(
        track: Track,
        didReadChapter: Boolean,
    ): Track {
        if (track.status != COMPLETED && track.status != READING && didReadChapter) {
            track.status = READING
            if (track.last_chapter_read == 1.0) {
                track.started_reading_date = Clock.System.now().toEpochMilliseconds()
            }
        }

        return api.updateLibManga(track)
    }

    override suspend fun bind(
        track: Track,
        hasReadChapters: Boolean,
    ): Track {
        val remoteTrack = api.findLibManga(track)
        return if (remoteTrack != null) {
            track.copyPersonalFrom(remoteTrack)

            update(track)
        } else {
            track.status = if (hasReadChapters) READING else PLAN_TO_READ
            track.score = 0.0

            api.addLibManga(track)
        }
    }

    // RK: manga only, so supportsNovels keeps BaseTracker's false: search pins media_type=manga and
    // the ids are comic ids, so a novel bound here would sync against the wrong work
    override suspend fun search(query: String): List<TrackSearch> {
        // RK: the id: parse is BaseTracker's trackerSearchId, shared by every tracker
        query.trackerSearchId { it }?.let { hid ->
            return api.getMangaDetails(hid)?.let { listOf(it) } ?: emptyList()
        }

        return api.search(query)
    }

    // RK --> autofill entry metadata (Fill from tracker) from the title lookup the id: search uses
    override suspend fun getMangaMetadata(track: DomainTrack): TrackMangaMetadata {
        val hid = track.remoteId.toHid()
        val item = api.getMangaDetails(hid) ?: throw TrackerEntryMissingException(name)
        // The creators come from a second, public page; losing it keeps the rest of the fill.
        val creators = runCatchingCancellable { api.getComicDetails(hid) }.getOrNull()
        return TrackMangaMetadata(
            remoteId = track.remoteId,
            title = item.title,
            thumbnailUrl = item.cover_url.ifBlank { null },
            description = item.summary.ifBlank { null },
            authors = creators?.authorNames(),
            artists = creators?.artistNames(),
        )
    }
    // RK <--

    override suspend fun refresh(track: Track): Track {
        val remoteTrack = api.findLibManga(track) ?: throw Exception("Could not find manga")
        track.copyPersonalFrom(remoteTrack)
        return track
    }

    override suspend fun login(username: String, password: String) = login(password)

    suspend fun login(code: String) {
        // RK --> the exchange sends the stored verifier; no pending login sends nothing and keeps the session,
        // and a cancelled token call rethrows here rather than reaching the catch below, which signs out.
        // A cancel during the user lookup still signs out: the code is spent by then and cannot be retried.
        val exchange = trackPreferences.exchangeLoginCode(this) { api.getAccessToken(code, it) } ?: return
        // RK <--
        try {
            val oauth = exchange.getOrThrow() // RK
            interceptor.setAuth(oauth)
            val currentUser = api.getCurrentUser()
            saveDisplayUsername(currentUser.username ?: currentUser.id)
            saveCredentials("user", oauth.accessToken)
        } catch (e: Exception) {
            logout()
            // gets shown by [TrackLoginActivity]
            if (e is ComickMissingScopesException) throw e
        }
    }

    override suspend fun updateUserConfig() {
        val currentUser = api.getCurrentUser()
        saveDisplayUsername(currentUser.username ?: currentUser.id)
    }

    fun saveToken(oauth: ComickOAuth?) {
        trackPreferences.trackToken(this).set(json.encodeToString(oauth))
    }

    fun restoreToken(): ComickOAuth? {
        return try {
            json.decodeFromString(trackPreferences.trackToken(this).get())
        } catch (_: Exception) {
            null
        }
    }

    fun verifyOAuthState(state: String): Boolean = trackPreferences.isLoginState(this, state) // RK: stored state

    override fun logout() {
        super.logout()
        trackPreferences.trackToken(this).delete()
        interceptor.setAuth(null)
    }

    override suspend fun delete(track: DomainTrack) {
        api.deleteLibManga(track)
    }

    companion object {
        const val READING = 1L
        const val COMPLETED = 2L
        const val ON_HOLD = 3L
        const val DROPPED = 4L
        const val PLAN_TO_READ = 5L

        // RK: SEARCH_ID_PREFIX moved into BaseTracker's trackerSearchId, which every tracker shares
    }
}
