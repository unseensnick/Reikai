package reikai.domain.track

import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.Tracker
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class TrackRowLockTest {

    /** A refresh gives a row another remote id on some services, and a write that waited it out holds the old one. */
    @Test
    fun `a write whose row moved to another remote id waits for that entry's writes`() = runTest {
        val moved = track(remoteId = 2L)
        val other = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()

        launch {
            TrackRowLock.around(moved) {
                other.await()
                order += "other"
            }
        }
        launch {
            val _ = TrackRowLock.onStoredRow(track(remoteId = 1L), reread = { moved }) { order += "write" }
        }
        advanceUntilIdle()
        other.complete(Unit)
        advanceUntilIdle()

        order shouldBe listOf("other", "write")
        TrackRowLock.held shouldBe 0
    }

    @Test
    fun `a delayed retry leaves the next owner's queued read alone when a row id is reused`() = runTest {
        val old = track(remoteId = 1L).apply { manga_id = 3L }
        val next = track(remoteId = 2L).apply { manga_id = 4L }
        val queue = mangaTrackingQueue()
        queue.add(next.id!!, 12.0, next.titleKey)

        mockk<Tracker>(relaxed = true).pushToStoredRow(old, queue, reread = { next }, save = {}, stale = { true })

        queue.waiting(next.id!!)?.chapter shouldBe 12.0
        TrackRowLock.held shouldBe 0
    }

    /** Read 12, 10 and 8, and only 10 still fits the edition by the time the push looks again. */
    @Test
    fun `the highest chapter read that can still be sent is sent`() = runTest {
        val row = track(remoteId = 1L)
        val queue = mangaTrackingQueue()
        for (chapter in listOf(12.0, 10.0, 8.0)) queue.add(row.id!!, chapter, row.titleKey)
        val sent = mutableListOf<Double>()
        val service = mockk<Tracker>(relaxed = true) {
            coEvery { refresh(any()) } answers { firstArg() }
            coEvery { update(any(), any()) } answers { firstArg<Track>().also { sent += it.last_chapter_read } }
        }

        service.pushToStoredRow(row, queue, reread = { row }, save = {}, stale = { it != 10.0 })

        sent shouldBe listOf(10.0)
    }

    private fun track(remoteId: Long) = Track.create(1L).apply {
        id = 7L
        remote_id = remoteId
    }
}
