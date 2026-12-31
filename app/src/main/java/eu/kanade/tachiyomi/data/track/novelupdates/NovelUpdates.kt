package eu.kanade.tachiyomi.data.track.novelupdates

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.CookieLoginTracker
import eu.kanade.tachiyomi.data.track.DeletableTracker
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerDependencies
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.model.TrackMangaMetadata
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import kotlinx.serialization.json.Json
import logcat.LogPriority
import reikai.data.track.MetadataAccess
import reikai.data.track.NovelStatusTracker
import reikai.data.track.NovelTrackerStatuses
import reikai.data.track.TrackerSignedOutException
import reikai.domain.chapter.ChapterIdentity
import reikai.domain.chapter.partIndex
import reikai.domain.novel.interactor.GetNovelTracks
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.track.UnreadPushTracker
import reikai.domain.track.RereadPushTracker
import reikai.domain.track.TrackedChapterNumber
import reikai.domain.track.autobind.AutoBindEntry
import reikai.domain.track.autobind.AutoBindTracker
import reikai.domain.track.canReportChapter
import reikai.domain.track.highestStillRead
import reikai.domain.track.site.OwnedSites
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.system.logcat
import java.io.IOException
import kotlin.math.floor
import tachiyomi.domain.track.model.Track as DomainTrack

/**
 * NovelUpdates (novelupdates.com), scraped because it publishes no API.
 *
 * It stores no reading position, so progress lives in the user's own note and every update is a
 * read-modify-write over their text. It has no score and no reading dates either, so both rows stay
 * hidden rather than doing nothing.
 */
@Inject
@SingleIn(AppScope::class)
class NovelUpdates(
    dependencies: TrackerDependencies,
    private val json: Json,
    private val getNovelTracks: Lazy<GetNovelTracks>,
    private val trackedNumbers: Lazy<TrackedChapterNumber>,
) : BaseTracker(TrackerManager.NOVELUPDATES, NovelUpdatesApi.NAME, dependencies),
    DeletableTracker,
    CookieLoginTracker,
    AutoBindTracker,
    UnreadPushTracker,
    RereadPushTracker,
    NovelStatusTracker {

    companion object {
        const val READING = NovelTrackerStatuses.READING
        const val COMPLETED = NovelTrackerStatuses.COMPLETED
        const val ON_HOLD = NovelTrackerStatuses.ON_HOLD
        const val DROPPED = NovelTrackerStatuses.DROPPED
        const val PLAN_TO_READ = NovelTrackerStatuses.PLAN_TO_READ

        /**
         * On a list of the user's own that the list mapping does not cover. Not offered as a choice:
         * pushes leave the series on that list and write only progress, until the user picks one of
         * [STATUSES], which moves it.
         */
        const val OTHER_LIST = 0L

        val STATUSES = NovelTrackerStatuses.ALL

        const val SESSION_COOKIE_PREFIX = "wordpress_logged_in"

        private val SESSION_COOKIE = Regex("(wordpress_logged_in_[^=]+=[^;]+)")
    }

    private val api by lazy { NovelUpdatesApi(client, json) }

    private val releases = HeldReleases { api.releases(it) }

    override fun getLogo(): Int = R.drawable.brand_novelupdates

    override val supportsNovels = true

    // Metadata comes from the public catalogue, no login needed.
    override val metadataAccess = MetadataAccess.Public

    // Their catalogue is web novels only; a manga has nothing here to bind to.
    override val supportsManga = false

    // No route accepts a score or a reading date. An empty score list hides the score row rather
    // than showing one that silently goes nowhere, which is what the reference fork does.
    override val supportsReadingDates = false

    override fun getScoreList(): List<String> = emptyList()

    override fun indexToScore(index: Int): Double = 0.0

    override fun displayScore(track: DomainTrack): String = ""

    override suspend fun search(query: String): List<TrackSearch> = searchNovel(query)

    override suspend fun searchNovel(query: String): List<TrackSearch> =
        api.search(query).map { it.toTrackSearch() }

    override suspend fun bind(track: Track, hasReadChapters: Boolean): Track {
        // A search row does not always carry the numeric id, so it is resolved from the series page
        // before the first write rather than fabricated from the slug as the reference fork does.
        if (track.remote_id <= 0L) {
            val resolved = api.findNovelId(track.tracking_url)
                ?: throw IOException("Could not find this novel's id on NovelUpdates")
            track.remote_id = resolved.toLongOrNull()
                ?: throw IOException("NovelUpdates returned an unusable id")
        }
        val novelId = track.remote_id.toString()
        val siteStatus = api.findListId(novelId)?.let { mapping().statusFor(it) }
        when (val plan = bindOnSite(siteStatus, hasReadChapters)) {
            is BindOnSite.File -> {
                track.status = plan.status
                push(track)
            }
            is BindOnSite.Keep -> {
                // The bind's backfill still moves the progress forward when the app has read further.
                siteStatus?.let { track.status = it }
                api.readNotes(novelId)?.let { progressFrom(it.notes) }?.let { track.last_chapter_read = it.toDouble() }
                plan.moveTo?.let {
                    track.status = it
                    moveToList(novelId, it)
                }
            }
        }
        return track
    }

    override val followsRereads: Boolean get() = !trackPreferences.novelUpdatesNeverBackwards.get()

    override suspend fun update(track: Track, didReadChapter: Boolean): Track {
        if (didReadChapter) {
            track.status = statusAfterRead(track.status)
        }
        push(track, readChapter = didReadChapter)
        return track
    }

    override suspend fun pushUnread(track: Track, unread: List<NovelChapter>): Track? {
        if (!trackPreferences.novelUpdatesUnreadPush.get()) return null
        val novelId = track.remote_id.toString()
        // Read as push reads it, so a note that does not parse fails before the bookmark moves.
        val onSite = progressFrom((api.readNotes(novelId) ?: unrecognisedPage()).notes)
        // Called after the unread is written, so this is what is still read.
        val chapters = groupReads(track.manga_id)
        val stillRead = highestStillRead(chapters, { canReportChapter(it.second) }, { it.second })?.second
        val previous = trackedNumbers.value.ofNovels(unread, beforeUnread = true)
        val progress = progressAfterUnread(previous.filter(::canReportChapter), stillRead, onSite) ?: return null
        // With nothing still read the bookmark stays: the site has no way to move it to "none".
        if (progress > 0) bookmarkRelease(track, novelId, progress, readReleaseIds(chapters, progress))
        track.last_chapter_read = progress
        push(track)
        return track
    }

    override val tracker: Tracker get() = this

    // Any novel can be searched for here; only the site's own sources skip the search.
    override val offeredOnlyWhenAccepted = false

    // The site's own sources: its extension, and the LNReader plugin reading the same pages.
    override fun accepts(entry: AutoBindEntry): Boolean =
        entry is AutoBindEntry.Novel && OwnedSites.ownerOf(entry.source)?.trackerId == id

    override suspend fun match(entry: AutoBindEntry): TrackSearch? {
        val novel = entry as? AutoBindEntry.Novel ?: return null
        val link = novel.source.resolveUrl(novel.novel.url, isNovel = true) ?: novel.novel.url
        val seriesUrl = NovelUpdatesApi.seriesUrl(seriesSlugOf(link) ?: return null)
        val details = api.details(seriesUrl)
        // The post id is left for bind, which resolves it from the series page.
        return TrackSearch.create(id).also {
            it.tracking_url = seriesUrl
            it.title = details.title ?: novel.novel.title
            it.cover_url = details.coverUrl.orEmpty()
            it.summary = details.description.orEmpty()
        }
    }

    override suspend fun refresh(track: Track): Track {
        val novelId = track.remote_id.toString()
        api.findListId(novelId)?.let { track.status = mapping().statusFor(it) }
        api.readNotes(novelId)
            ?.let { progressFrom(it.notes) }
            ?.let { track.last_chapter_read = it.toDouble() }
        return track
    }

    override suspend fun delete(track: DomainTrack) = api.removeFromList(track.remoteId.toString())

    /**
     * Genres only, not the sibling tag list: a popular series carries eighty or more tags against a
     * handful of genres, and they share one field, so tags would bury what describes the work.
     */
    override suspend fun getMangaMetadata(track: DomainTrack): TrackMangaMetadata {
        val details = api.details(track.remoteUrl)
        return TrackMangaMetadata(
            remoteId = track.remoteId,
            title = details.title,
            thumbnailUrl = details.coverUrl,
            description = details.description,
            authors = details.authors.joinToString().ifBlank { null },
            artists = details.artists.joinToString().ifBlank { null },
            genres = details.genres.takeIf { it.isNotEmpty() },
        )
    }

    override suspend fun login(username: String, password: String) = storeCredential(password.trim())

    override val cookieLoginUrl: String = "${NovelUpdatesApi.BASE_URL}/login/"

    override val cookieDomain: String = NovelUpdatesApi.BASE_URL

    /**
     * The session cookie's name carries a per-install hash suffix, so it is matched by prefix. Only
     * the logged-in cookie is kept; the request itself is authenticated by the shared cookie jar,
     * which is the same store the sign-in window wrote to, so this is proof of sign-in rather than
     * something resent by hand.
     */
    override fun credentialFromCookies(cookies: String): String? =
        SESSION_COOKIE.find(cookies)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }

    override suspend fun loginWithCookie(credential: String) = storeCredential(credential)

    /**
     * Reading the account page proves the session works before the credential is stored, and gives
     * the name for the tracker row. Falling back to the service name would put a label there that is
     * not the user's, which reads worse than the blank the widget leaves when the name is missing.
     */
    private suspend fun storeCredential(credential: String) {
        val username = signedInAccount().username.orEmpty()
        saveDisplayUsername(username)
        saveCredentials(username.ifBlank { name }, credential)
    }

    override suspend fun updateUserConfig() {
        saveDisplayUsername(signedInAccount().username.orEmpty())
    }

    // A logged-out page still loads, so an account page with no reading lists is what a dead session shows.
    private suspend fun signedInAccount(): NovelUpdatesAccount {
        val account = api.account()
        if (account.lists.isEmpty()) {
            throw TrackerSignedOutException(name)
        }
        return account
    }

    /**
     * Status moves the entry between lists; progress is written into the note. The note is read before
     * anything is written, so a refused read leaves the site untouched rather than moved under a bind
     * the app never saves, and a note that does not parse fails the push with the list and note untouched.
     * Nothing here catches: a failed write must reach the caller rather than read as success. A
     * [readChapter] also moves the site's bookmark to its release. Whether a read may move the site back
     * is decided before this, by the shared forward-only push ([followsRereads]).
     */
    private suspend fun push(track: Track, readChapter: Boolean = false) {
        val novelId = track.remote_id.toString()
        val existing = api.readNotes(novelId) ?: unrecognisedPage()
        moveToList(novelId, track.status)

        if (readChapter) {
            val readIds = readReleaseIds(groupReads(track.manga_id), track.last_chapter_read)
            bookmarkRelease(track, novelId, track.last_chapter_read, readIds)
        }
        val updated = notesWithProgress(existing.notes, track.last_chapter_read.toInt())
        if (updated != existing.notes) {
            api.writeNotes(novelId, updated, existing.tags)
        }
    }

    // A series on a list of the user's own has no list to move to, so it stays there.
    private suspend fun moveToList(novelId: String, status: Long) {
        mapping().listIdFor(status)?.let { api.moveToList(novelId, it) }
    }

    /**
     * Moves the site's bookmark to the release for chapter [number]. One that cannot be resolved or
     * written is skipped rather than failing the push, since the note still carries the progress.
     */
    private suspend fun bookmarkRelease(
        track: Track,
        novelId: String,
        number: Double,
        readIds: Set<String>,
    ) {
        runCatchingCancellable {
            val releaseId = pickRelease(number, readIds, { releases.matching(novelId, it) }) {
                releaseNumberOf(track.title, it)
            } ?: return
            api.bookmarkRelease(novelId, releaseId)
        }.onFailure { logcat(LogPriority.WARN, it) { "Could not mark a NovelUpdates release" } }
    }

    /** The site release ids of the read chapters numbered [number], a chapter's last part standing for all of them. */
    private fun readReleaseIds(chapters: List<Pair<NovelChapter, Double>>, number: Double): Set<String> =
        chapters.filter { it.second == number }.map { it.first }.groupBy { it.novelId }.values
            .flatMap { lastPartOf(it) }
            .mapNotNullTo(HashSet()) { releaseIdOf(it.url) }

    // A part of the next chapter reports this one's number too, and is no release of it. Two uploads of one part
    // are two groups' and stay two, as of a whole chapter
    private fun lastPartOf(rows: List<NovelChapter>): List<NovelChapter> {
        if (rows.size < 2) return rows
        val first = rows.minOf { floor(it.chapterNumber) }
        val own = rows.filter { floor(it.chapterNumber) == first }
        val parts = own.groupBy { ChapterIdentity(it.name, it.chapterNumber, it.match).partIndex() }
        return if (null in parts) own else parts.maxBy { checkNotNull(it.key) }.value
    }

    /** Progress and the site's bookmark have to agree on the same completed release. */
    private suspend fun groupReads(novelId: Long) =
        trackedNumbers.value.readNovels(getNovelTracks.value.groupIds(novelId))

    private fun mapping(): NovelUpdatesListMapping =
        if (trackPreferences.novelUpdatesUseCustomListMapping.get()) {
            NovelUpdatesListMapping.from(trackPreferences.novelUpdatesCustomListMapping.get(), json)
        } else {
            NovelUpdatesListMapping.Default
        }

    suspend fun readingLists(): List<Pair<String, String>> = signedInAccount().lists

    internal fun NovelUpdatesSeries.toTrackSearch(): TrackSearch = TrackSearch.create(this@NovelUpdates.id).also {
        // The search tells its rows apart by this alone, so one without an id gets its own below zero, which
        // bind resolves as it does a zero
        it.remote_id = id?.toLongOrNull() ?: (-1L - (seriesUrl.hashCode().toLong() and Int.MAX_VALUE.toLong()))
        it.title = title
        it.cover_url = coverUrl
        it.summary = summary
        it.tracking_url = seriesUrl
        it.publishing_status = publishingStatus
    }
}
