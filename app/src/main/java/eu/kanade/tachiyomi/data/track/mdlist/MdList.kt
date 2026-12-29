package eu.kanade.tachiyomi.data.track.mdlist

import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.TrackerDependencies
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.model.TrackMangaMetadata
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import exh.md.network.MangaDexAuthInterceptor
import exh.md.utils.FollowStatus
import exh.md.utils.MdUtil
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import reikai.data.track.MetadataAccess
import reikai.domain.source.ReikaiSourcePreferences
import reikai.domain.track.ChapterFormat
import reikai.domain.track.ChapterReporting
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.domain.track.model.Track as DomainTrack

@Inject
@SingleIn(AppScope::class)
class MdList(
    dependencies: TrackerDependencies,
    private val sourcePreferences: Lazy<SourcePreferences>,
    private val reikaiSourcePreferences: Lazy<ReikaiSourcePreferences>,
    private val sourceManager: Lazy<SourceManager>,
) : BaseTracker(TrackerManager.MDLIST, "MDList", dependencies),
    ChapterReporting {

    override fun chapterFormat(remoteUrl: String) = ChapterFormat.NONE

    companion object {
        private val SCORE_LIST = IntRange(0, 10)
            .map(Int::toString)
            .toImmutableList()
    }

    // Filled through the MangaDex source, which needs the source enabled rather than a login.
    override val metadataAccess = MetadataAccess.Public

    // Resolved on every call rather than cached, so a change of preferred MangaDex source reaches
    // the tracker at once, as it does login.
    private suspend fun mdex() = MdUtil.getEnabledMangaDex(
        sourcePreferences.value,
        reikaiSourcePreferences.value,
        sourceManager.value,
    )

    val interceptor = MangaDexAuthInterceptor(trackPreferences, this)

    override fun getLogo() = R.drawable.brand_mangadex

    override fun getStatusList(): List<Long> {
        return FollowStatus.entries.map { it.long }
    }

    override fun getStatus(status: Long): StringResource? = when (status) {
        0L -> MR.strings.md_follows_unfollowed
        1L -> MR.strings.reading
        2L -> MR.strings.completed
        3L -> MR.strings.on_hold
        4L -> MR.strings.plan_to_read
        5L -> MR.strings.dropped
        6L -> MR.strings.repeating
        else -> null
    }

    override fun getScoreList() = SCORE_LIST

    override fun displayScore(track: DomainTrack) = track.score.toInt().toString()

    override suspend fun updateUserConfig() = Unit

    override suspend fun update(track: Track, didReadChapter: Boolean): Track {
        return withIOContext {
            val mdex = mdex() ?: throw MangaDexNotFoundException()

            val remoteTrack = mdex.fetchTrackingInfo(track.tracking_url)
            val followStatus = FollowStatus.fromLong(track.status)

            // allow follow status to update
            if (remoteTrack.status != followStatus.long) {
                if (mdex.updateFollowStatus(MdUtil.getMangaId(track.tracking_url), followStatus)) {
                    remoteTrack.status = followStatus.long
                } else {
                    track.status = remoteTrack.status
                }
            }

            if (remoteTrack.score != track.score) {
                val _ = mdex.updateRating(track)
            }

            track
        }
    }

    override fun getCompletionStatus(): Long = FollowStatus.COMPLETED.long

    override fun getReadingStatus(): Long = FollowStatus.READING.long

    override fun getRereadingStatus(): Long = FollowStatus.RE_READING.long

    override suspend fun bind(track: Track, hasReadChapters: Boolean): Track = update(
        refresh(track).also {
            if (it.status == FollowStatus.UNFOLLOWED.long) {
                it.status = if (hasReadChapters) {
                    FollowStatus.READING.long
                } else {
                    FollowStatus.PLAN_TO_READ.long
                }
            }
        },
    )

    override suspend fun refresh(track: Track): Track {
        return withIOContext {
            val mdex = mdex() ?: throw MangaDexNotFoundException()
            val remoteTrack = mdex.fetchTrackingInfo(track.tracking_url)
            track.copyPersonalFrom(remoteTrack)
            track
        }
    }

    override suspend fun search(query: String): List<TrackSearch> {
        return withIOContext {
            val mdex = mdex() ?: throw MangaDexNotFoundException()
            mdex.searchTracker(query)
        }
    }

    // Autofill entry metadata (Fill from tracker); delegates to the MangaDex source parse.
    override suspend fun getMangaMetadata(track: DomainTrack): TrackMangaMetadata {
        return withIOContext {
            val mdex = mdex() ?: throw MangaDexNotFoundException()
            val manga = mdex.getMangaMetadata(track.remoteUrl)
            TrackMangaMetadata(
                remoteId = track.remoteId,
                title = manga.title,
                thumbnailUrl = manga.thumbnail_url,
                description = manga.description,
                authors = manga.author,
                artists = manga.artist,
                genres = manga.genre?.split(",")?.map {
                    it.trim()
                }?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() },
            )
        }
    }

    // Seeds an UNFOLLOWED tracker for a library manga so pushFavorites can flip it to READING and
    // create the MDList follow. mdManga supplies the display title/url when it differs from the local row.
    fun createInitialTracker(dbManga: Manga, mdManga: Manga = dbManga): Track {
        return Track.create(TrackerManager.MDLIST).apply {
            manga_id = dbManga.id
            status = FollowStatus.UNFOLLOWED.long
            tracking_url = MdUtil.BASE_URL + mdManga.url
            title = mdManga.title
        }
    }

    override suspend fun login(username: String, password: String): Unit = throw Exception("not used")

    override fun logout() {
        super.logout()
        trackPreferences.trackToken(this).delete()
    }

    override val isLoggedIn: Boolean
        get() = trackPreferences.trackToken(this).get().isNotEmpty()

    override val isLoggedInFlow: Flow<Boolean> by lazy {
        trackPreferences.trackToken(this).changes().map { it.isNotEmpty() }
    }

    class MangaDexNotFoundException : Exception("Mangadex not enabled")
}
