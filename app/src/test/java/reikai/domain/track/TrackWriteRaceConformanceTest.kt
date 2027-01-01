package reikai.domain.track

import android.content.Context
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.domain.track.interactor.RefreshTracks
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.model.toDbTrack
import eu.kanade.domain.track.model.toDomainTrack
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.DeletableTracker
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.TrackerDependencies
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.util.system.toast
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.track.trackerTestDependencies
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.manga.DropUnreadProgress
import reikai.domain.manga.GetTracksInGroup
import reikai.domain.manga.MangaMergeManager
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelTrackRepository
import reikai.domain.novel.interactor.AddNovelTrack
import reikai.domain.novel.interactor.GetNovelTracks
import reikai.domain.novel.interactor.RefreshNovelTracks
import reikai.domain.novel.interactor.UpsertNovelTrack
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.NovelHistory
import reikai.domain.novel.model.NovelTrack
import reikai.domain.novel.track.NovelDelayedTrackingStore
import reikai.domain.novel.track.NovelTrackUpdater
import reikai.domain.novel.track.PushNovelUnread
import reikai.domain.novel.track.TrackNovelChapter
import reikai.domain.novel.track.UnreadPushTracker
import reikai.domain.novel.track.toDbTrack
import reikai.novel.download.FakeSharedPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.presentation.track.trackerErrorMessage
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.history.model.History
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.UpsertTrack
import tachiyomi.domain.track.model.Track
import tachiyomi.domain.track.model.TrackDate
import tachiyomi.domain.track.repository.TrackRepository
import java.io.IOException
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
        service.refreshes shouldBe 0
        landed.complete(Unit)
        settle()

        progress(LOW) shouldBe 1.0
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push sends the higher chapter that was waiting`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        wait(LOW, 12.0)

        push(LOW, 10.0)

        service.updates shouldBe listOf(12.0)
        waiting(LOW) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push that lands takes the lower chapter waiting with it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        wait(LOW, 10.1)

        push(LOW, 10.1)

        waiting(LOW) shouldBe null
    }

    /** MyAnimeList and Hikka count whole chapters, so the row they answer with is behind the chapter sent. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a half chapter cannot become a whole chapter on retry`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.wholeChapters = true
        wait(LOW, 10.5)

        retry(LOW)

        waiting(LOW) shouldBe null
        service.updates shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a queued number no longer mapped to a completed chapter is never sent`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        wait(LOW, 12.0)
        service.onRefreshed = { unmapped = 12.0 }

        retry(LOW)

        service.updates shouldBe emptyList()
        waiting(LOW) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a stale queued 46 cannot swallow a fresh 45 while offline`(type: Type) = racing(type) {
        put(LOW, progress = 44.0)
        service.progress = 44.0
        wait(LOW, 46.0)
        unmapped = 46.0
        service.offline = true

        push(LOW, 45.0)
        waiting(LOW) shouldBe 45f

        service.offline = false
        retry(LOW)
        service.updates shouldBe listOf(45.0)
        waiting(LOW) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a mapping changed during refresh leaves the newer valid read to send`(type: Type) = racing(type) {
        put(LOW, progress = 44.0)
        service.progress = 44.0
        wait(LOW, 46.0)
        service.onRefreshed = { unmapped = 46.0 }

        push(LOW, 45.0)

        service.updates shouldBe listOf(45.0)
        waiting(LOW) shouldBe null
    }

    /** What turning off "Never move progress back" is for. */
    @Test
    fun `a chapter read again below the row is sent where rereads are followed`() = novels {
        followRereads()
        put(LOW, progress = 8.0)
        service.progress = 8.0

        finish(LOW, 3.0)

        service.updates shouldBe listOf(3.0)
        waiting(LOW) shouldBe null
    }

    @Test
    fun `a chapter read again is not sent where rereads are not followed`() = novels {
        put(LOW, progress = 8.0)
        service.progress = 8.0

        finish(LOW, 3.0)

        service.updates shouldBe emptyList()
        waiting(LOW) shouldBe null
    }

    @Test
    fun `a chapter read again offline is sent by the retry`() = novels {
        followRereads()
        put(LOW, progress = 8.0)
        service.progress = 8.0
        service.offline = true
        finish(LOW, 3.0)
        service.offline = false

        retry(LOW)

        service.updates shouldBe listOf(3.0)
        waiting(LOW) shouldBe null
    }

    /** The chapter marked would be dropped as already reached, and the reread with it. */
    @Test
    fun `a chapter marked by hand leaves a reread waiting to be sent`() = novels {
        followRereads()
        put(LOW, progress = 8.0)
        service.progress = 8.0
        service.offline = true
        finish(LOW, 3.0)
        push(LOW, 5.0)
        service.offline = false

        retry(LOW)

        service.updates shouldBe listOf(3.0)
    }

    /** Both are below the row until the first has landed, and the second is the last chapter read. */
    @Test
    fun `a second chapter read again while the first is sent goes out too`() = novels {
        followRereads()
        put(LOW, progress = 8.0)
        service.progress = 8.0
        val landed = service.holdUpdate()

        start { finish(LOW, 3.0) }
        start { finish(LOW, 2.0) }
        landed.complete(Unit)
        settle()

        service.updates shouldBe listOf(3.0, 2.0)
        waiting(LOW) shouldBe null
    }

    /** Filling in an older chapter from the details page is no reread. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter marked read by hand below the row is not sent where rereads are followed`(type: Type) =
        racing(type) {
            followRereads()
            put(LOW, progress = 8.0)
            service.progress = 8.0

            push(LOW, 3.0)

            service.updates shouldBe emptyList()
            waiting(LOW) shouldBe null
        }

    /** The service then shows the last chapter read, which is the one just pushed. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push where rereads are followed replaces a higher chapter waiting`(type: Type) = racing(type) {
        followRereads()
        put(LOW, progress = 8.0)
        wait(LOW, 12.0)

        push(LOW, 10.0)

        service.updates shouldBe listOf(10.0)
        waiting(LOW) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a queued retry sends nothing once a push made meanwhile passed it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        wait(LOW, 10.0)
        followRereads()
        val landed = service.holdUpdate()

        start { push(LOW, 12.0) }
        start { retry(LOW) }
        landed.complete(Unit)
        settle()

        service.updates shouldBe listOf(12.0)
        waiting(LOW) shouldBe null
    }

    /** The queue keeps single precision, where 10.1 reads back a little above the row's own. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a queued chapter with a fraction counts as reached by the same one`(type: Type) = racing(type) {
        put(LOW, progress = 10.1)
        wait(LOW, 10.1)

        retry(LOW)

        waiting(LOW) shouldBe null
        service.updates shouldBe emptyList()
    }

    /** Where rereads are followed the push made meanwhile replaces the chapter waiting, so none is left to send. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a queued retry reads what waits only at its turn`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        wait(LOW, 12.0)
        followRereads()
        val landed = service.holdUpdate()

        start { push(LOW, 10.0) }
        start { retry(LOW) }
        landed.complete(Unit)
        settle()

        service.updates shouldBe listOf(10.0)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a queued chapter the row has caught up with leaves the queue unsent`(type: Type) = racing(type) {
        put(LOW, progress = 12.0)
        wait(LOW, 10.0)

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

    /** A refresh finding the entry gone adds it again on some services, so the delete there waits as well. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a removal from the service too waits for the refresh under way`(type: Type) = racing(type) {
        put(LOW, progress = 5.0)
        val answer = service.holdRefresh()

        start { refresh(LOW) }
        remove(LOW, alsoFromService = true)
        settle()
        service.deleted shouldBe null
        answer.complete(Unit)
        settle()

        service.deleted shouldBe 9L
        progress(LOW) shouldBe null
    }

    /** MangaBaka answers a merged series with the id it was merged into. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a removal from the service names the entry the refresh before it moved to`(type: Type) = racing(type) {
        put(LOW, progress = 5.0)
        val answer = service.holdRefresh()
        service.movedTo = 12L

        start { refresh(LOW) }
        remove(LOW, alsoFromService = true)
        answer.complete(Unit)
        settle()

        service.deleted shouldBe 12L
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `another title bound while a refresh is out is not undone by it`(type: Type) = racing(type) {
        put(LOW, progress = 5.0)
        val answer = service.holdRefresh()

        start { refresh(LOW) }
        start { bind(LOW, picked(remoteId = 11L)) }
        answer.complete(Unit)
        settle()

        stored(LOW)?.remote_id shouldBe 11L
    }

    /** The read chapter completes the entry, and the start date is sent after it. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `binding a series read to its end leaves it completed`(type: Type) = racing(type) {
        bind(LOW, picked(remoteId = 9L).apply { total_chapters = 5L })

        stored(LOW)?.status shouldBe COMPLETED
        // Both from the one read in its history, not the day it was bound
        val readOn = tracker.toTrackDate(Instant.fromEpochMilliseconds(FIRST_READ_AT))
        stored(LOW)?.started_reading_date shouldBe readOn
        stored(LOW)?.finished_reading_date shouldBe readOn
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a lower chapter set by hand drops the higher one waiting`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        wait(LOW, 12.0)

        editChapter(LOW, 5)

        waiting(LOW) shouldBe null
        progress(LOW) shouldBe 5.0
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter set by hand that the service refuses keeps the one waiting`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        wait(LOW, 12.0)
        service.refuses = true

        mockkStatic(TOAST, TRACKER_ERROR) {
            every { any<Context>().trackerErrorMessage(any(), any()) } returns "refused"
            every { any<Context>().toast(any<String>(), any(), any()) } returns mockk(relaxed = true)
            editChapter(LOW, 5)
        }

        waiting(LOW) shouldBe 12f
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an edit of anything but the chapter keeps the one waiting`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        wait(LOW, 12.0)

        editStartDate(LOW)

        waiting(LOW) shouldBe 12f
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread that takes back the chapter waiting lowers it to the highest still read`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        wait(LOW, 12.0)

        unread(LOW, listOf(10.0, 11.0, 12.0), stillRead = listOf(9.0))
        settle()

        waiting(LOW) shouldBe 9f
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread that leaves nothing read drops the chapter waiting`(type: Type) = racing(type) {
        put(LOW, progress = 0.0)
        wait(LOW, 2.0)

        unread(LOW, listOf(1.0, 2.0), stillRead = emptyList())
        settle()

        waiting(LOW) shouldBe null
    }

    /** Chapter 15 is read, so the 12 waiting says no more than is true. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread that leaves a later chapter read keeps the one waiting`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        wait(LOW, 12.0)

        unread(LOW, listOf(12.0, 20.0), stillRead = listOf(15.0))
        settle()

        waiting(LOW) shouldBe 12f
    }

    /** The reading the waiting chapter stands for is still there, so dropping it would lose progress. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread below a chapter still read keeps that one waiting`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        wait(LOW, 12.0)

        unread(LOW, listOf(3.0), stillRead = listOf(12.0))
        settle()

        waiting(LOW) shouldBe 12f
    }

    /** The row is on one source and the chapters read are on the other. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread on a merged source lowers what waits on the series' tracker`(type: Type) = racing(type) {
        put(HIGH, progress = 8.0)
        wait(HIGH, 12.0)

        unread(LOW, listOf(12.0), stillRead = listOf(9.0))
        settle()

        waiting(HIGH) shouldBe 9f
    }

    /** What waits is in the main source's numbers, where the source read on counts a hundred ahead. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread on a source numbered apart lowers the chapter it sent`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        wait(LOW, 12.0)
        countedAhead = 100.0

        unread(LOW, listOf(112.0), stillRead = listOf(109.0))
        settle()

        waiting(LOW) shouldBe 9f
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread whose chapters cannot be read keeps what waits`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        wait(LOW, 12.0)
        chaptersReadable = false

        unread(LOW, listOf(12.0), stillRead = emptyList())
        settle()

        waiting(LOW) shouldBe 12f
    }

    /** A bind sends the end of one source's unbroken read run, which is no chapter the user picked. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `binding a tracker again keeps a higher chapter waiting`(type: Type) = racing(type) {
        put(LOW, progress = 0.0)
        wait(LOW, 12.0)

        bind(LOW, picked(remoteId = 9L))

        progress(LOW) shouldBe 5.0
        waiting(LOW) shouldBe 12f
    }

    /** A push that fails queues its chapter, and an unread made meanwhile takes that one back too. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread made while a push is failing lowers what the push queued`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        service.refuses = true
        val landed = service.holdUpdate()

        start { push(LOW, 12.0) }
        unread(LOW, listOf(12.0), stillRead = listOf(9.0))
        settle()
        landed.complete(Unit)
        settle()

        waiting(LOW) shouldBe 9f
    }

    /** The bind itself sends chapter 5, the end of the read run. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `what waits for one title is not sent to another bound in its place`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        wait(LOW, 12.0)

        bind(LOW, picked(remoteId = 11L))
        retry(LOW)

        service.refreshes shouldBe 0
        service.updates.filter { it > 5.0 } shouldBe emptyList()
        waiting(LOW) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `what waits still goes out after the same title is bound again`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        wait(LOW, 12.0)

        bind(LOW, picked(remoteId = 9L))
        retry(LOW)

        service.progress shouldBe 12.0
        waiting(LOW) shouldBe null
    }

    /** SQLite gives the id of the last row deleted to the next one stored. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `what waits for a removed tracker is not sent to the next one given its row id`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        wait(LOW, 12.0)

        forget(LOW)
        bind(LOW, picked(remoteId = 11L))
        retry(LOW)

        service.updates.filter { it > 5.0 } shouldBe emptyList()
        waiting(LOW) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push waiting its turn is not sent to another title bound before it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        val answer = service.holdRefresh()

        start { refresh(LOW) }
        start { bind(LOW, picked(remoteId = 11L)) }
        start { push(LOW, 12.0) }
        answer.complete(Unit)
        settle()

        stored(LOW)?.remote_id shouldBe 11L
        service.updates.filter { it > 5.0 } shouldBe emptyList()
        waiting(LOW) shouldBe null
    }

    /** Its own push was for the title before, so the catch-up of the bind has to count it. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter read while another title is being bound reaches that title`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        val answer = service.holdRefresh()

        start { refresh(LOW) }
        start { bind(LOW, picked(remoteId = 11L)) }
        readRun = 6.0
        start { push(LOW, 6.0) }
        answer.complete(Unit)
        settle()

        progress(LOW) shouldBe 6.0
    }

    /** MangaBaka answers a merged series with the id it was merged into. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `what waits follows a title its service renumbered`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        wait(LOW, 12.0)
        service.movedTo = 12L

        refresh(LOW)
        retry(LOW)

        service.updates shouldBe listOf(12.0)
        waiting(LOW) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push refused after its title was renumbered is still sent later`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        service.movedTo = 12L
        service.refuses = true
        push(LOW, 12.0)

        service.refuses = false
        retry(LOW)

        service.updates shouldBe listOf(12.0)
        waiting(LOW) shouldBe null
    }

    /** Kitsu can put a row right on any write, not on a refresh alone. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an edit of a renumbered title keeps what waits for it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        wait(LOW, 12.0)
        service.editMovesTo = 12L

        editStartDate(LOW)
        retry(LOW)

        service.progress shouldBe 12.0
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread made while its push reads the service stops it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        val answer = service.holdRefresh()

        start { push(LOW, 12.0) }
        unread(LOW, listOf(12.0), stillRead = listOf(8.0))
        settle()
        answer.complete(Unit)
        settle()

        service.updates shouldBe emptyList()
        waiting(LOW) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread made before a push gets its turn lowers it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        val answer = service.holdRefresh()

        start { refresh(LOW) }
        start { push(LOW, 12.0) }
        unread(LOW, listOf(11.0, 12.0), stillRead = listOf(10.0))
        settle()
        answer.complete(Unit)
        settle()

        service.updates shouldBe listOf(10.0)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread made while a retry reads the service stops it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        wait(LOW, 12.0)
        val answer = service.holdRefresh()

        start { retry(LOW) }
        unread(LOW, listOf(12.0), stillRead = listOf(8.0))
        settle()
        answer.complete(Unit)
        settle()

        service.updates shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push that fails after an unread queues only what is still read`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        service.refuses = true
        val answer = service.holdRefresh()

        start { refresh(LOW) }
        start { push(LOW, 12.0) }
        unread(LOW, listOf(12.0), stillRead = listOf(9.0))
        settle()
        answer.complete(Unit)
        settle()

        waiting(LOW) shouldBe 9f
    }

    /** The last was unread while the trackers were being refreshed, before the push began. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `chapters marked at once send the highest still read`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        chapters(LOW, read = listOf(9.0, 10.0, 11.0), unread = listOf(12.0))

        push(LOW, 9.0, 10.0, 11.0, 12.0)

        service.updates shouldBe listOf(11.0)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter unread before its push begins is not sent`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        chapters(LOW, read = listOf(8.0), unread = listOf(12.0))

        push(LOW, 12.0)

        service.updates shouldBe emptyList()
        waiting(LOW) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread on a merged source stops the push from the other`(type: Type) = racing(type) {
        put(HIGH, progress = 8.0)
        service.progress = 8.0
        val answer = service.holdRefresh()

        start { push(HIGH, 12.0) }
        unread(LOW, listOf(12.0), stillRead = listOf(8.0))
        settle()
        answer.complete(Unit)
        settle()

        service.updates shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter read while an edit is out is sent after it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        wait(LOW, 12.0)
        val landed = service.holdUpdate()

        start { editChapter(LOW, 5) }
        start { push(LOW, 13.0) }
        landed.complete(Unit)
        settle()

        service.updates shouldBe listOf(5.0, 13.0)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter set by hand replaces the push waiting behind it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        val answer = service.holdRefresh()

        start { refresh(LOW) }
        start { push(LOW, 12.0) }
        start { editChapter(LOW, 5) }
        answer.complete(Unit)
        settle()

        progress(LOW) shouldBe 5.0
        waiting(LOW) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter read again while its unread is being worked out is still sent`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        wait(LOW, 12.0)
        val answer = holdChapters()

        unread(LOW, listOf(12.0), stillRead = listOf(8.0))
        settle()
        chapters(LOW, read = listOf(8.0, 12.0), unread = emptyList())
        service.refuses = true
        start { push(LOW, 12.0) }
        answer.complete(Unit)
        settle()

        waiting(LOW) shouldBe 12f
    }

    /** Kitsu puts every copy of a bad id right during the refresh, what waits for them included. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a title put right during its push is still sent the chapter`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        service.movedTo = 12L
        service.onRefreshed = { queue.retitle(rowId(LOW), titleKey(1L, 9L), titleKey(1L, 12L)) }

        push(LOW, 12.0)

        service.updates shouldBe listOf(12.0)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter read while a push renumbers its title is sent after it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        service.movedTo = 12L
        val landed = service.holdUpdate()

        start { push(LOW, 12.0) }
        start { push(LOW, 13.0) }
        landed.complete(Unit)
        settle()

        service.updates shouldBe listOf(12.0, 13.0)
    }

    /** Such a tracker is sent lower chapters too, but an unread is no chapter read. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread below the row sends nothing where rereads are followed`(type: Type) = racing(type) {
        followRereads()
        put(LOW, progress = 8.0)
        service.progress = 8.0
        val answer = service.holdRefresh()

        start { push(LOW, 12.0) }
        unread(LOW, listOf(6.0, 7.0, 8.0, 12.0), stillRead = listOf(5.0))
        runCurrent()
        waiting(LOW) shouldBe 5f
        answer.complete(Unit)
        settle()

        service.updates.filter { it == 5.0 } shouldBe emptyList()
    }

    /** It is never sent itself, so it takes nothing away. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter below the row keeps the higher one waiting where rereads are followed`(type: Type) = racing(type) {
        followRereads()
        put(LOW, progress = 11.0)
        service.progress = 11.0
        wait(LOW, 12.0)

        push(LOW, 10.0)

        service.updates shouldBe listOf(12.0)
    }

    /** The one that waited before the edit is what it replaces, however high. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter read below the one waiting while an edit is out is sent after it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        wait(LOW, 12.0)
        val landed = service.holdUpdate()

        start { editChapter(LOW, 5) }
        start { push(LOW, 6.0) }
        landed.complete(Unit)
        settle()

        service.updates shouldBe listOf(5.0, 6.0)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread made while an edit is out does not undo it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        wait(LOW, 12.0)
        val landed = service.holdUpdate()

        start { editChapter(LOW, 5) }
        unread(LOW, listOf(12.0), stillRead = listOf(11.0))
        settle()
        landed.complete(Unit)
        settle()

        service.updates shouldBe listOf(5.0)
        waiting(LOW) shouldBe null
    }

    /** Its chapters are slow to read, so the push gets there before it knows what to lower to. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push waits for an unread still being worked out`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        val answer = service.holdRefresh()
        start { push(LOW, 12.0) }
        val chaptersRead = holdChapters()

        unread(LOW, listOf(12.0), stillRead = listOf(9.0))
        settle()
        answer.complete(Unit)
        settle()
        chaptersRead.complete(Unit)
        settle()

        service.updates shouldBe listOf(9.0)
    }

    /** The earlier push would otherwise find it queued before its own push has looked at it again. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter unread before its push is not sent by the push before it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        chapters(LOW, read = listOf(9.0), unread = listOf(10.0))
        val answer = service.holdRefresh()
        start { push(LOW, 9.0) }
        val chaptersRead = holdChapters()

        start { push(LOW, 10.0) }
        answer.complete(Unit)
        settle()
        chaptersRead.complete(Unit)
        settle()

        service.updates shouldBe listOf(9.0)
    }

    /** As by its screen closing while an unread of another chapter is being worked out. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push cut off while it waits to be queued still leaves its chapter waiting`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        wait(LOW, 9.0)
        val chaptersRead = holdChapters()
        unread(LOW, listOf(9.0), stillRead = listOf(8.0))
        settle()
        chapters(LOW, read = listOf(8.0, 12.0), unread = listOf(9.0))

        startThenCancel { push(LOW, 12.0) }
        chaptersRead.complete(Unit)
        settle()

        waiting(LOW) shouldBe 12f
    }

    /** A push that finds the new row would otherwise take what waits for another title's. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push made while a renumbered title is being stored still sends what waits`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        wait(LOW, 12.0)
        service.movedTo = 12L
        val stored = holdSave()

        start { refresh(LOW) }
        start { retry(LOW) }
        stored.complete(Unit)
        settle()

        service.updates shouldBe listOf(12.0)
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a push made while an edit stores a renumbered title still sends what waits`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        wait(LOW, 12.0)
        service.editMovesTo = 12L
        val stored = holdSave()

        start { editStartDate(LOW) }
        service.editMovesTo = null
        start { retry(LOW) }
        stored.complete(Unit)
        settle()

        service.updates.last() shouldBe 12.0
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter read while a renumbered title is being stored is sent`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        service.progress = 8.0
        service.movedTo = 12L
        val stored = holdSave(before = true)

        start { refresh(LOW) }
        start { push(LOW, 12.0) }
        stored.complete(Unit)
        settle()

        service.updates shouldBe listOf(12.0)
    }

    /** Two sources tracked apart and merged since keep a row each. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread lowers what waits on another row of the same title`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        put(HIGH, progress = 9.0)
        wait(LOW, 12.0)

        unread(HIGH, listOf(12.0), stillRead = listOf(10.0))
        settle()

        waiting(LOW) shouldBe 10f
    }

    /** A migration that replaces a series leaves it its row and its read chapters. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread lowers what waits on the series a migration replaced`(type: Type) = racing(type) {
        merged = false
        inLibrary -= LOW
        put(LOW, progress = 8.0)
        put(HIGH, progress = 8.0)
        chapters(LOW, read = listOf(12.0), unread = emptyList())
        wait(LOW, 12.0)

        unread(HIGH, listOf(12.0), stillRead = listOf(10.0))
        settle()

        waiting(LOW) shouldBe 10f
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an unread keeps what waits on a separate copy that still has it read`(type: Type) = racing(type) {
        merged = false
        put(LOW, progress = 8.0)
        put(HIGH, progress = 8.0)
        chapters(LOW, read = listOf(20.0), unread = emptyList())
        wait(LOW, 20.0)

        unread(HIGH, listOf(5.0), stillRead = listOf(4.0))
        settle()

        waiting(LOW) shouldBe 20f
    }

    /** Kitsu puts every copy of a bad id right while the edit is out, what waits for them included. */
    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter set by hand replaces what waits on a copy renumbered by it`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        put(HIGH, progress = 9.0)
        wait(LOW, 12.0)
        val landed = service.holdUpdate()
        service.editMovesTo = 12L

        start { editChapter(HIGH, 5) }
        queue.retitle(rowId(LOW), titleKey(1L, 9L), titleKey(1L, 12L))
        landed.complete(Unit)
        settle()

        waiting(LOW) shouldBe null
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a chapter set by hand replaces what waits on another row of the same title`(type: Type) = racing(type) {
        put(LOW, progress = 8.0)
        put(HIGH, progress = 9.0)
        wait(LOW, 12.0)

        start { editChapter(HIGH, 5) }

        waiting(LOW) shouldBe null
    }

    /** Its chapter numbers belong to the source it serves, so only manga has such a row. */
    @Test
    fun `an unread on a merged source leaves what waits on a server tracker`() = runTest {
        with(MangaWorld(this, onServer = true)) {
            put(HIGH, progress = 8.0)
            wait(HIGH, 12.0)

            unread(LOW, listOf(12.0), stillRead = listOf(9.0))
            settle()

            waiting(HIGH) shouldBe 12f
        }
    }

    /** Only novels have a tracker that moves back on unread. */
    @Test
    fun `a novel's unread made while a refresh is out is not undone by it`() = runTest {
        with(NovelWorld(this)) {
            put(LOW, progress = 5.0)
            service.progress = 5.0
            val answer = service.holdRefresh()

            start { refresh(LOW) }
            unread(LOW, listOf(4.0), stillRead = listOf(3.0))
            settle()
            answer.complete(Unit)
            settle()

            progress(LOW) shouldBe 3.0
        }
    }

    private fun novels(case: suspend NovelWorld.() -> Unit) = racing(Type.NOVEL) { (this as NovelWorld).case() }

    private fun racing(type: Type, case: suspend World.() -> Unit) = runTest {
        val world = type.world(this)
        world.case()
        TrackRowLock.held shouldBe 0
    }

    /** The tracker's own side: what it holds, and answers that can be held back. */
    class Service {
        var progress = 5.0
        val updates = mutableListOf<Double>()
        var refreshes = 0
        var wholeChapters = false
        var offline = false
        var refuses = false
        var deleted: Long? = null
        var movedTo: Long? = null
        var editMovesTo: Long? = null
        var onRefreshed: () -> Unit = {}
        private var refreshGate: CompletableDeferred<Unit>? = null
        private var updateGate: CompletableDeferred<Unit>? = null

        /** Holds back the next answer alone. */
        fun holdRefresh() = CompletableDeferred<Unit>().also { refreshGate = it }
        fun holdUpdate() = CompletableDeferred<Unit>().also { updateGate = it }

        suspend fun refresh(track: DbTrack): DbTrack {
            refreshes++
            if (offline) throw IOException("offline")
            val read = progress
            refreshGate.also { refreshGate = null }?.await()
            onRefreshed()
            return track.apply {
                last_chapter_read = read
                movedTo?.let { remote_id = it }
            }
        }

        suspend fun update(track: DbTrack): DbTrack {
            updateGate.also { updateGate = null }?.await()
            if (refuses) throw IOException("refused")
            progress = track.last_chapter_read
            updates += progress
            editMovesTo?.let { track.remote_id = it }
            if (wholeChapters) track.last_chapter_read = progress.toInt().toDouble()
            return track
        }
    }

    /** A tracker over [service] that can follow rereads and move back on unread, as NovelUpdates does. */
    open class SlowTracker(private val service: Service, dependencies: TrackerDependencies) :
        BaseTracker(1L, "Tracker", dependencies),
        DeletableTracker,
        RereadPushTracker,
        UnreadPushTracker {
        override var followsRereads = false
        override val isLoggedIn = true
        override suspend fun refresh(track: DbTrack) = service.refresh(track)
        override suspend fun update(track: DbTrack, didReadChapter: Boolean) = service.update(track)
        override suspend fun delete(track: Track) {
            service.deleted = track.remoteId
        }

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

    /** The same tracker as a self-hosted server's, which follows one source. */
    class ServerTracker(service: Service, dependencies: TrackerDependencies) :
        SlowTracker(service, dependencies),
        EnhancedTracker {
        override fun getAcceptedSources() = emptyList<Long>()
        override fun loginNoop() = Unit
        override suspend fun match(manga: Manga) = null
        override fun isTrackFrom(track: Track, manga: Manga, source: Source?) = true
        override fun migrateTrack(track: Track, manga: Manga, newSource: Source) = null
    }

    abstract class World(private val scope: TestScope, private val onServer: Boolean = false) {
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
            val dependencies = trackerTestDependencies(
                getTracks = getTracks,
                upsertTrack = upsertTrack,
                delayedTrackingStore = queue,
            )
            if (onServer) ServerTracker(service, dependencies) else SlowTracker(service, dependencies)
        }

        /** Whether the two entries are one merged series, and which are in the library. */
        var merged = true
        val inLibrary = mutableSetOf(LOW, HIGH)
        protected fun addedAt(entry: Long) = Instant.fromEpochMilliseconds(1L).takeIf { entry in inLibrary }

        var chaptersReadable = true
        private var chaptersGate: CompletableDeferred<Unit>? = null

        /** Holds back the next read of an entry's chapters, which answers as they were when asked. */
        fun holdChapters() = CompletableDeferred<Unit>().also { chaptersGate = it }

        protected suspend fun <T> readChapters(read: () -> T): T {
            if (!chaptersReadable) throw IOException("unreadable")
            val answer = read()
            chaptersGate.also { chaptersGate = null }?.await()
            return answer
        }

        private var saveGate: CompletableDeferred<Unit>? = null
        private var gatesBefore = false

        /** Holds back the next save of a row, once the row is written unless [before]. */
        fun holdSave(before: Boolean = false) = CompletableDeferred<Unit>().also {
            saveGate = it
            gatesBefore = before
        }

        protected suspend fun save(write: () -> Unit) {
            val gate = saveGate.also { saveGate = null }
            if (gatesBefore) gate?.await()
            write()
            if (!gatesBefore) gate?.await()
        }

        /** The end of the read run a bind finds. */
        var readRun = 5.0

        /** How far this source's chapter numbers run ahead of the main source's, which pushes count by. */
        var countedAhead = 0.0
        var unmapped: Double? = null
        protected val pushedNumbers = mockk<TrackedChapterNumber> {
            coEvery { staleManga(any(), any(), any()) } answers { secondArg<Double>() == unmapped }
            coEvery { staleNovel(any(), any()) } answers { secondArg<Double>() == unmapped }
            coEvery { ofManga(any(), any()) } answers
                { firstArg<List<Chapter>>().map { it.chapterNumber - countedAhead } }
            coEvery { ofNovels(any(), any()) } answers
                { firstArg<List<NovelChapter>>().map { it.chapterNumber - countedAhead } }
        }
        protected val trackerManager = mockk<TrackerManager> { every { this@mockk.get(any()) } answers { tracker } }

        fun followRereads() {
            tracker.followsRereads = true
        }

        fun rowId(entry: Long) = entry * 10
        fun wait(entry: Long, chapter: Double) = queue.add(rowId(entry), chapter, titleKey(1L, 9L))
        fun waiting(entry: Long): Float? = queue.getItems().find { it.trackId == rowId(entry) }?.lastChapterRead
        fun progress(entry: Long): Double? = row(entry)?.last_chapter_read
        fun stored(entry: Long): DbTrack? = row(entry)

        /** A search result as the tracking sheet hands it over. */
        fun picked(remoteId: Long): DbTrack = DbTrack.create(1L).apply {
            remote_id = remoteId
            title = "title"
            status = READING
        }

        abstract fun put(entry: Long, progress: Double)
        protected abstract fun row(entry: Long): DbTrack?
        abstract fun forget(entry: Long)

        /** Pushes chapters [numbers] of [entry], marked read at once. */
        abstract suspend fun push(entry: Long, vararg numbers: Double)

        /** What the database holds of [entry]'s chapters. */
        abstract fun chapters(entry: Long, read: List<Double>, unread: List<Double>)
        abstract suspend fun retry(entry: Long)
        abstract suspend fun refresh(entry: Long)

        /** Marks chapters [numbers] of [entry] unread, leaving [stillRead] as its read ones. */
        abstract fun unread(entry: Long, numbers: List<Double>, stillRead: List<Double>)

        /** Binds [item] to an entry read up to [readRun]. */
        abstract suspend fun bind(entry: Long, item: DbTrack)

        suspend fun editChapter(entry: Long, chapter: Int) =
            writer.setRemoteLastChapterRead(tracker, row(entry)!!, chapter)

        suspend fun editStartDate(entry: Long) = writer.setRemoteStartDate(
            tracker,
            row(entry)!!,
            TrackDate.Day(LocalDate(1970, 1, 1)),
        )

        /** The tracking sheet's removal, from this app alone unless [alsoFromService]. */
        fun remove(entry: Long, alsoFromService: Boolean = false) {
            val port = mockk<EntryTrackPort> {
                coEvery { track(any()) } answers { row(entry)?.toDomainTrack(idRequired = false) }
                coEvery { unbindInGroup(any()) } answers { forget(entry) }
            }
            port.removeTrack(RemoteFirstRemoval(context, scope), tracker, sheetRow(entry), alsoFromService)
        }

        private fun sheetRow(entry: Long) = mangaRow(entry, row(entry)!!.last_chapter_read)

        fun settle() = scope.advanceUntilIdle()
        fun runCurrent() = scope.runCurrent()

        /** Starts [write] and runs everything up to where it waits. */
        fun start(write: suspend () -> Unit) {
            scope.launch { write() }
            settle()
        }

        fun startThenCancel(write: suspend () -> Unit) {
            val job = scope.launch { write() }
            settle()
            job.cancel()
        }
    }

    class MangaWorld(scope: TestScope, onServer: Boolean = false) : World(scope, onServer) {
        private val rows = mutableMapOf<Long, Track>()
        override val mangaRows = mockk<TrackRepository> {
            coEvery { getTrackById(any()) } answers { rows.values.find { it.id == firstArg<Long>() } }
            coEvery { getTracksByMangaId(any()) } answers { listOfNotNull(rows[firstArg()]) }
            coEvery { upsert(any()) } coAnswers {
                val track = firstArg<Track>()
                save { rows[track.mangaId] = track.copy(id = rowId(track.mangaId)) }
            }
        }
        override val queue = DelayedTrackingStore(context)
        override val writer = MangaTrackWriter

        private val inGroup = GetTracksInGroup(
            preferences = preferences,
            getTracks = getTracks,
            mergeManager = mockk<MangaMergeManager> {
                every { relatedIdsChanges() } returns flowOf(Unit)
                coEvery { relatedIdsList(any()) } answers { if (merged) listOf(LOW, HIGH) else listOf(firstArg()) }
            },
            serverTracks = { null },
        )
        private val trackChapter by lazy { TrackChapter(inGroup, trackerManager, upsertTrack, queue, dropUnread) }
        private val refreshTracks by lazy {
            RefreshTracks(inGroup, trackerManager, upsertTrack, mockk(relaxed = true), queue)
        }
        private var chapters = emptyList<Chapter>()
        private val dropUnread by lazy {
            DropUnreadProgress(
                scope = scope,
                getTracks = inGroup,
                getManga = mockk {
                    coEvery { awaitAll(any()) } answers {
                        firstArg<Collection<Long>>().map { Manga.create().copy(id = it, favoriteAt = addedAt(it)) }
                    }
                },
                chapterRepository = mockk {
                    coEvery { getChapterByMangaId(any(), any()) } coAnswers {
                        readChapters { chapters.filter { it.mangaId == firstArg<Long>() } }
                    }
                    coEvery { getChaptersByMangaIds(any()) } coAnswers
                        { readChapters { chapters.groupBy { it.mangaId }.filterKeys { it in firstArg<List<Long>>() } } }
                },
                trackedChapterNumber = pushedNumbers,
                trackerManager = trackerManager,
                delayedTrackingStore = queue,
            )
        }

        override fun unread(entry: Long, numbers: List<Double>, stillRead: List<Double>) {
            chapters(entry, read = stillRead, unread = numbers)
            dropUnread.launch(numbers.map { chapter(entry, it) })
        }

        override fun chapters(entry: Long, read: List<Double>, unread: List<Double>) {
            chapters = chapters.filterNot { it.mangaId == entry } +
                unread.map { chapter(entry, it).copy(read = false) } + read.map { chapter(entry, it) }
        }

        private fun chapter(entry: Long, number: Double) =
            Chapter.create().copy(id = number.toLong(), mangaId = entry, chapterNumber = number, read = true)

        override fun put(entry: Long, progress: Double) {
            rows[entry] = mangaRow(entry, progress)
        }

        override fun row(entry: Long) = rows[entry]?.toDbTrack()
        override fun forget(entry: Long) {
            rows.remove(entry)
        }

        override suspend fun push(entry: Long, vararg numbers: Double) {
            val _ = trackChapter.await(
                context,
                entry,
                numbers.max(),
                numbers.map { chapter(entry, it) },
                setupJobOnFailure = false,
            )
        }

        override suspend fun retry(entry: Long) {
            val _ = trackChapter.retry(rows.getValue(entry))
        }

        override suspend fun refresh(entry: Long) {
            val _ = refreshTracks.await(entry)
        }

        override suspend fun bind(entry: Long, item: DbTrack) {
            item.manga_id = entry
            AddTracks(
                upsertTrack = upsertTrack,
                syncChapterProgressWithTrack = mockk(relaxed = true),
                getChaptersByMangaId = mockk { coEvery { await(entry) } answers { listOf(chapter(entry, readRun)) } },
                getHistory = mockk {
                    coEvery { await(entry) } returns
                        listOf(History.create().copy(readAt = Instant.fromEpochMilliseconds(FIRST_READ_AT)))
                },
                autoBindTrackers = mockk(),
                getTracks = getTracks,
                trackedNumber = ownChapterNumbers(),
            ).bind(tracker, item, entry)
        }
    }

    class NovelWorld(scope: TestScope) : World(scope) {
        private val rows = mutableMapOf<Long, NovelTrack>()
        private val repository = mockk<NovelTrackRepository> {
            coEvery { getTrackById(any()) } answers { rows.values.find { it.id == firstArg<Long>() } }
            coEvery { getTracksByNovelId(any()) } answers { listOfNotNull(rows[firstArg()]) }
            coEvery { upsert(any()) } coAnswers {
                val track = firstArg<NovelTrack>()
                save { rows[track.novelId] = track.copy(id = rowId(track.novelId)) }
                true
            }
        }
        private val upsertNovelTrack = UpsertNovelTrack(repository)
        private val getNovelTracks = GetNovelTracks(
            repository = repository,
            mergeManager = mockk<NovelMergeManager> {
                every { relatedIdsChanges() } returns flowOf(Unit)
                coEvery { relatedIdsList(any()) } answers { if (merged) listOf(LOW, HIGH) else listOf(firstArg()) }
            },
            preferences = preferences,
        )
        override val queue = NovelDelayedTrackingStore(context)
        override val writer = NovelTrackUpdater(upsertNovelTrack, getNovelTracks, context, queue)

        private val trackChapter by lazy {
            TrackNovelChapter(getNovelTracks, trackerManager, upsertNovelTrack, queue, pushUnread)
        }
        private val refreshTracks by lazy {
            RefreshNovelTracks(getNovelTracks, trackerManager, upsertNovelTrack, queue)
        }
        private var chapters = emptyList<NovelChapter>()
        private val pushUnread by lazy {
            PushNovelUnread(
                scope = scope,
                getNovelTracks = getNovelTracks,
                novelChapterRepository = mockk {
                    coEvery { getByNovelId(any()) } coAnswers {
                        readChapters { chapters.filter { it.novelId == firstArg<Long>() } }
                    }
                    coEvery { getByNovelIds(any()) } coAnswers
                        { readChapters { chapters.groupBy { it.novelId }.filterKeys { it in firstArg<List<Long>>() } } }
                },
                novelRepository = mockk {
                    coEvery { getByIds(any()) } answers {
                        firstArg<List<Long>>().map { Novel.create().copy(id = it, favoriteAt = addedAt(it)) }
                    }
                },
                trackedChapterNumber = pushedNumbers,
                trackerManager = trackerManager,
                upsertNovelTrack = upsertNovelTrack,
                delayedTrackingStore = queue,
            )
        }

        override fun put(entry: Long, progress: Double) {
            rows[entry] = novelRow(entry, progress)
        }

        override fun row(entry: Long) = rows[entry]?.toDbTrack()
        override fun forget(entry: Long) {
            rows.remove(entry)
        }

        /** Reads chapter [number] of [entry] to its end in the reader. */
        suspend fun finish(entry: Long, number: Double) {
            val _ = trackChapter.await(
                context,
                entry,
                number,
                listOf(chapter(entry, number)),
                setupJobOnFailure = false,
                finishedInReader = true,
            )
        }

        override suspend fun push(entry: Long, vararg numbers: Double) {
            val _ = trackChapter.await(
                context,
                entry,
                numbers.max(),
                numbers.map { chapter(entry, it) },
                setupJobOnFailure = false,
            )
        }

        override suspend fun retry(entry: Long) {
            val _ = trackChapter.retry(rows.getValue(entry))
        }

        override suspend fun refresh(entry: Long) {
            val _ = refreshTracks.await(entry)
        }

        override suspend fun bind(entry: Long, item: DbTrack) {
            val _ = AddNovelTrack(
                upsertNovelTrack = upsertNovelTrack,
                getNovelTracks = getNovelTracks,
                novelTrackUpdater = writer,
                novelChapterRepository = mockk {
                    coEvery { getByNovelId(entry) } answers { listOf(chapter(entry, readRun)) }
                },
                novelHistoryRepository = mockk {
                    coEvery { getHistoryByNovelId(entry) } returns
                        listOf(NovelHistory(1L, Instant.fromEpochMilliseconds(FIRST_READ_AT), 0L))
                },
                trackedNumber = ownChapterNumbers(),
            ).bind(tracker, item, entry)
        }

        override fun unread(entry: Long, numbers: List<Double>, stillRead: List<Double>) {
            chapters(entry, read = stillRead, unread = numbers)
            pushUnread.launch(numbers.map { chapter(entry, it) })
        }

        override fun chapters(entry: Long, read: List<Double>, unread: List<Double>) {
            chapters = chapters.filterNot { it.novelId == entry } +
                unread.map { chapter(entry, it).copy(read = false) } + read.map { chapter(entry, it) }
        }

        private fun chapter(entry: Long, number: Double) = NovelChapter(
            id = number.toLong(), novelId = entry, url = "", name = "", read = true, bookmark = false,
            lastTextProgress = 0L, chapterNumber = number, sourceOrder = 1L,
            dateFetch = Instant.fromEpochMilliseconds(0L), dateUpload = null, page = "",
        )
    }

    private companion object {
        const val LOW = 7L
        const val TOAST = "eu.kanade.tachiyomi.util.system.ToastExtensionsKt"
        const val TRACKER_ERROR = "reikai.presentation.track.TrackerErrorMessageKt"
        const val HIGH = 8L
        const val READING = 1L
        const val COMPLETED = 2L
        const val REREADING = 3L
        const val FIRST_READ_AT = 1_700_000_000_000L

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
