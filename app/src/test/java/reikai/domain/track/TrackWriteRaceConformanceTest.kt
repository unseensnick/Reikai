package reikai.domain.track

import android.content.Context
import eu.kanade.domain.track.interactor.RefreshTracks
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.TrackerDependencies
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.track.trackerTestDependencies
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.manga.GetTracksInGroup
import reikai.domain.manga.MangaMergeManager
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelTrackRepository
import reikai.domain.novel.interactor.GetNovelTracks
import reikai.domain.novel.interactor.RefreshNovelTracks
import reikai.domain.novel.interactor.UpsertNovelTrack
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelTrack
import reikai.domain.novel.track.NovelDelayedTrackingStore
import reikai.domain.novel.track.NovelTrackUpdater
import reikai.domain.novel.track.PushNovelUnread
import reikai.domain.novel.track.TrackNovelChapter
import reikai.domain.novel.track.UnreadPushTracker
import reikai.domain.novel.track.toDbTrack
import reikai.novel.download.FakeSharedPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.resetVirtualDispatchers
import reikai.util.restubDefaultDispatcher
import reikai.util.virtualDispatchers
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.UpsertTrack
import tachiyomi.domain.track.model.Track
import tachiyomi.domain.track.repository.TrackRepository
import kotlin.time.Instant
import eu.kanade.tachiyomi.data.database.models.Track as DbTrack

/**
 * Everything that writes a tracker row works from the row as the write before it left it: a push, a queued
 * retry, a refresh, an edit in the tracking sheet, a removal and a novel's unread, over rows that keep what is
 * saved and a service that can be slow.
 */
class TrackWriteRaceConformanceTest {

    enum class Type(val world: (TestScope) -> World) {
        MANGA(::MangaWorld),
        NOVEL(::NovelWorld),
    }

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an edit made while a refresh is out is not undone by it`(type: Type) = racing(type) {
        put(LOW, progress = 0.0)
        service.progress = 0.0
        val answer = service.holdRefresh()

        start { refresh(LOW) }
        start { editChapter(LOW, 1) }
        answer.complete(Unit)
        settle()

        progress(LOW) shouldBe 1.0
        service.progress shouldBe 1.0
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an edit made while a refresh is out keeps the progress it brought`(type: Type) = racing(type) {
        put(LOW, progress = 5.0)
        service.progress = 8.0
        val answer = service.holdRefresh()

        start { refresh(LOW) }
        start { editStartDate(LOW) }
        answer.complete(Unit)
        settle()

        progress(LOW) shouldBe 8.0
        service.progress shouldBe 8.0
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a refresh made while an edit is out stores the edit`(type: Type) = racing(type) {
        put(LOW, progress = 0.0)
        service.progress = 0.0
        val landed = service.holdUpdate()

        start { editChapter(LOW, 1) }
        start { refresh(LOW) }
        landed.complete(Unit)
        settle()

        progress(LOW) shouldBe 1.0
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push that lands keeps a higher chapter waiting`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        queue.add(rowId(LOW), 12.0)

        push(LOW, 10.0)

        waiting(LOW) shouldBe 12f
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push that lands takes the lower chapter waiting with it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        queue.add(rowId(LOW), 10.1)

        push(LOW, 10.1)

        waiting(LOW) shouldBe null
    }

    /** The service then shows the last chapter read, which is the one just pushed. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push where rereads are followed replaces a higher chapter waiting`(type: Type) = racing(type) {
        followRereads()
        put(LOW, progress = 8.0)
        queue.add(rowId(LOW), 12.0)

        push(LOW, 10.0)

        waiting(LOW) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a queued retry sends nothing once a push made meanwhile passed it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        queue.add(rowId(LOW), 10.0)
        followRereads()
        val landed = service.holdUpdate()

        start { push(LOW, 12.0) }
        start { retry(LOW) }
        landed.complete(Unit)
        settle()

        service.updates shouldBe listOf(12.0)
        waiting(LOW) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a queued chapter the row has caught up with leaves the queue unsent`(type: Type) = racing(type) {
        put(LOW, progress = 12.0)
        queue.add(rowId(LOW), 10.0)

        retry(LOW)

        waiting(LOW) shouldBe null
        service.updates shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push after sharing is turned off is not undone by the refresh before it`(type: Type) = racing(type) {
        put(HIGH, progress = 5.0)
        service.progress = 5.0
        val answer = service.holdRefresh()

        start { refresh(LOW) }
        preferences.syncTrackerLinksGrouped.set(false)
        start { push(HIGH, 12.0) }
        answer.complete(Unit)
        settle()

        progress(HIGH) shouldBe 12.0
    }

    /** Whichever member each starts from, and whichever holds the row. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push and a refresh from two sources of a series take turns`(type: Type) = runTest {
        listOf(LOW to HIGH, HIGH to LOW).forEach { (pushedFrom, refreshedFrom) ->
            listOf(LOW, HIGH).forEach { holder ->
                with(type.world(this@runTest)) {
                    restubDefaultDispatcher()
                    put(holder, progress = 5.0)
                    service.progress = 5.0
                    val answer = service.holdRefresh()

                    start { refresh(refreshedFrom) }
                    start { push(pushedFrom, 12.0) }
                    answer.complete(Unit)
                    settle()

                    progress(holder) shouldBe 12.0
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a tracker removed while a refresh is out stays removed`(type: Type) = racing(type) {
        put(LOW, progress = 5.0)
        val answer = service.holdRefresh()

        start { refresh(LOW) }
        remove(LOW)
        settle()
        answer.complete(Unit)
        settle()

        progress(LOW) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a refresh waiting on a removal does not bind the tracker again`(type: Type) = racing(type) {
        put(LOW, progress = 5.0)
        val answer = service.holdRefresh()

        start { refresh(LOW) }
        remove(LOW)
        start { refresh(LOW) }
        answer.complete(Unit)
        settle()

        service.refreshes shouldBe 1
        progress(LOW) shouldBe null
    }

    /** Only novels have a tracker that moves back on unread. */
    @Test
    fun `a novel's unread made while a refresh is out is not undone by it`() = runTest {
        with(NovelWorld(this)) {
            restubDefaultDispatcher()
            put(LOW, progress = 5.0)
            service.progress = 5.0
            val answer = service.holdRefresh()

            start { refresh(LOW) }
            unread(LOW)
            settle()
            answer.complete(Unit)
            settle()

            progress(LOW) shouldBe 3.0
        }
    }

    private fun racing(type: Type, case: suspend World.() -> Unit) = runTest {
        val world = type.world(this)
        restubDefaultDispatcher()
        world.case()
        TrackRowLock.held shouldBe 0
    }

    /** The tracker's own side: what it holds, and answers that can be held back. */
    class Service {
        var progress = 5.0
        val updates = mutableListOf<Double>()
        var refreshes = 0
        private var refreshGate: CompletableDeferred<Unit>? = null
        private var updateGate: CompletableDeferred<Unit>? = null

        /** Holds back the next answer alone. */
        fun holdRefresh() = CompletableDeferred<Unit>().also { refreshGate = it }
        fun holdUpdate() = CompletableDeferred<Unit>().also { updateGate = it }

        suspend fun refresh(track: DbTrack): DbTrack {
            refreshes++
            val read = progress
            refreshGate.also { refreshGate = null }?.await()
            return track.apply { last_chapter_read = read }
        }

        suspend fun update(track: DbTrack): DbTrack {
            updateGate.also { updateGate = null }?.await()
            progress = track.last_chapter_read
            updates += progress
            return track
        }
    }

    /** A tracker over [service] that can follow rereads and move back on unread, as NovelUpdates does. */
    class SlowTracker(private val service: Service, dependencies: TrackerDependencies) :
        BaseTracker(1L, "Tracker", dependencies),
        RereadPushTracker,
        UnreadPushTracker {
        override var followsRereads = false
        override val isLoggedIn = true
        override suspend fun refresh(track: DbTrack) = service.refresh(track)
        override suspend fun update(track: DbTrack, didReadChapter: Boolean) = service.update(track)
        override suspend fun pushUnread(track: DbTrack, unread: List<NovelChapter>) =
            track.apply { last_chapter_read = 3.0 }

        override fun getLogo() = 0
        override fun getStatusList() = listOf(READING, COMPLETED, REREADING)
        override fun getStatus(status: Long) = null
        override fun getReadingStatus() = READING
        override fun getRereadingStatus() = REREADING
        override fun getCompletionStatus() = COMPLETED
        override fun getScoreList() = emptyList<String>()
        override fun displayScore(track: Track) = ""
        override suspend fun bind(track: DbTrack, hasReadChapters: Boolean) = track
        override suspend fun search(query: String) = emptyList<TrackSearch>()
        override suspend fun login(username: String, password: String) = Unit
        override suspend fun updateUserConfig() = Unit
    }

    abstract class World(private val scope: TestScope) {
        val service = Service()
        val preferences = ReikaiLibraryPreferences(EmittingPreferenceStore())
        protected val context: Context = mockk(relaxed = true) {
            every { getSharedPreferences(any(), any()) } returns FakeSharedPreferences()
        }
        abstract val queue: DelayedTrackingStore
        protected abstract val writer: TrackWriter

        protected val getTracks: GetTracks by lazy { GetTracks(mangaRows) }
        protected val upsertTrack: UpsertTrack by lazy { UpsertTrack(mangaRows) }
        protected open val mangaRows: TrackRepository = mockk(relaxed = true)

        val tracker by lazy {
            SlowTracker(service, trackerTestDependencies(getTracks = getTracks, upsertTrack = upsertTrack))
        }
        protected val trackerManager = mockk<TrackerManager> { every { this@mockk.get(any()) } answers { tracker } }

        fun followRereads() {
            tracker.followsRereads = true
        }

        fun rowId(entry: Long) = entry * 10
        fun waiting(entry: Long): Float? = queue.getItems().find { it.trackId == rowId(entry) }?.lastChapterRead
        fun progress(entry: Long): Double? = row(entry)?.last_chapter_read

        abstract fun put(entry: Long, progress: Double)
        protected abstract fun row(entry: Long): DbTrack?
        abstract fun forget(entry: Long)
        abstract suspend fun push(entry: Long, chapter: Double)
        abstract suspend fun retry(entry: Long)
        abstract suspend fun refresh(entry: Long)

        suspend fun editChapter(entry: Long, chapter: Int) =
            writer.setRemoteLastChapterRead(tracker, row(entry)!!, chapter)

        suspend fun editStartDate(entry: Long) = writer.setRemoteStartDate(tracker, row(entry)!!, 1_000L)

        /** The tracking sheet's removal, from this app alone. */
        fun remove(entry: Long) {
            val port = mockk<EntryTrackPort> { coEvery { unbindInGroup(any()) } answers { forget(entry) } }
            port.removeTrack(RemoteFirstRemoval(context, scope), tracker, sheetRow(entry), alsoFromService = false)
        }

        private fun sheetRow(entry: Long) = mangaRow(entry, row(entry)!!.last_chapter_read)

        fun settle() = scope.advanceUntilIdle()

        /** Starts [write] and runs everything up to where it waits. */
        fun start(write: suspend () -> Unit) {
            scope.launch { write() }
            settle()
        }
    }

    class MangaWorld(scope: TestScope) : World(scope) {
        private val rows = mutableMapOf<Long, Track>()
        override val mangaRows = mockk<TrackRepository> {
            coEvery { getTrackById(any()) } answers { rows.values.find { it.id == firstArg<Long>() } }
            coEvery { getTracksByMangaId(any()) } answers { listOfNotNull(rows[firstArg()]) }
            coEvery { upsert(any()) } answers { firstArg<Track>().let { rows[it.mangaId] = it } }
        }
        override val queue = DelayedTrackingStore(context)
        override val writer = MangaTrackWriter

        private val inGroup = GetTracksInGroup(
            preferences = preferences,
            getTracks = getTracks,
            mergeManager = mockk<MangaMergeManager> {
                every { relatedIdsChanges() } returns flowOf(Unit)
                coEvery { relatedIdsList(any()) } returns listOf(LOW, HIGH)
            },
        )
        private val trackChapter by lazy { TrackChapter(inGroup, trackerManager, upsertTrack, queue) }
        private val refreshTracks by lazy {
            RefreshTracks(inGroup, trackerManager, upsertTrack, mockk(relaxed = true))
        }

        override fun put(entry: Long, progress: Double) {
            rows[entry] = mangaRow(entry, progress)
        }

        override fun row(entry: Long) = rows[entry]?.toDbTrack()
        override fun forget(entry: Long) {
            rows.remove(entry)
        }

        override suspend fun push(entry: Long, chapter: Double) {
            val _ = trackChapter.await(context, entry, chapter, setupJobOnFailure = false)
        }

        override suspend fun retry(entry: Long) {
            val _ = trackChapter.retry(rows.getValue(entry))
        }

        override suspend fun refresh(entry: Long) {
            val _ = refreshTracks.await(entry)
        }
    }

    class NovelWorld(scope: TestScope) : World(scope) {
        private val rows = mutableMapOf<Long, NovelTrack>()
        private val repository = mockk<NovelTrackRepository> {
            coEvery { getTrackById(any()) } answers { rows.values.find { it.id == firstArg<Long>() } }
            coEvery { getTracksByNovelId(any()) } answers { listOfNotNull(rows[firstArg()]) }
            coEvery { upsert(any()) } answers {
                firstArg<NovelTrack>().let { rows[it.novelId] = it }
                true
            }
        }
        private val upsertNovelTrack = UpsertNovelTrack(repository)
        private val getNovelTracks = GetNovelTracks(
            repository = repository,
            mergeManager = mockk<NovelMergeManager> {
                every { relatedIdsChanges() } returns flowOf(Unit)
                coEvery { relatedIdsList(any()) } returns listOf(LOW, HIGH)
            },
            preferences = preferences,
        )
        override val queue = NovelDelayedTrackingStore(context)
        override val writer = NovelTrackUpdater(upsertNovelTrack, getNovelTracks, context)

        private val trackChapter by lazy { TrackNovelChapter(getNovelTracks, trackerManager, upsertNovelTrack, queue) }
        private val refreshTracks by lazy { RefreshNovelTracks(getNovelTracks, trackerManager, upsertNovelTrack) }
        private val pushUnread by lazy { PushNovelUnread(scope, getNovelTracks, trackerManager, upsertNovelTrack) }

        override fun put(entry: Long, progress: Double) {
            rows[entry] = novelRow(entry, progress)
        }

        override fun row(entry: Long) = rows[entry]?.toDbTrack()
        override fun forget(entry: Long) {
            rows.remove(entry)
        }

        override suspend fun push(entry: Long, chapter: Double) {
            val _ = trackChapter.await(context, entry, chapter, setupJobOnFailure = false)
        }

        override suspend fun retry(entry: Long) {
            val _ = trackChapter.retry(rows.getValue(entry))
        }

        override suspend fun refresh(entry: Long) {
            val _ = refreshTracks.await(entry)
        }

        fun unread(entry: Long) = pushUnread.launch(
            listOf(
                NovelChapter(
                    id = 1L, novelId = entry, url = "", name = "", read = true, bookmark = false,
                    lastTextProgress = 0L, chapterNumber = 4.0, sourceOrder = 1L,
                    dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null, page = "",
                ),
            ),
        )
    }

    private companion object {
        const val LOW = 7L
        const val HIGH = 8L
        const val READING = 1L
        const val COMPLETED = 2L
        const val REREADING = 3L

        fun mangaRow(entry: Long, progress: Double) = Track(
            id = entry * 10, mangaId = entry, trackerId = 1L, remoteId = 9L, libraryId = null, title = "title",
            lastChapterRead = progress, totalChapters = 0L, status = 1L, score = 0.0, remoteUrl = "",
            startDate = null, finishDate = null, private = false,
        )

        fun novelRow(entry: Long, progress: Double) = NovelTrack(
            id = entry * 10, novelId = entry, trackerId = 1L, remoteId = 9L, libraryId = null, title = "title",
            lastChapterRead = progress, totalChapters = 0L, status = 1L, score = 0.0, remoteUrl = "",
            startDate = null, finishDate = null, private = false,
        )
    }
}
