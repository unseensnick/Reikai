package reikai.domain.track

import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.Tracker
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.IOException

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

    /** Or an unread waiting for the row would look for the chapter before it is there. */
    @Test
    fun `a push that fails queues its chapter while it still holds the row`() = runTest {
        var heldThen: Int? = null
        val queue = mockk<DelayedTrackingStore> {
            every { add(7L, 12.0) } answers { heldThen = TrackRowLock.held }
        }
        val tracker = mockk<Tracker> { coEvery { refresh(any()) } throws IOException("offline") }

        shouldThrow<IOException> {
            tracker.pushToStoredRow(track(remoteId = 1L), 12.0, queue, reread = { track(remoteId = 1L) }, save = {})
        }

        heldThen shouldBe 1
        verify(exactly = 1) { queue.add(any(), any()) }
    }

    private fun track(remoteId: Long) = Track.create(1L).apply {
        id = 7L
        remote_id = remoteId
    }
}
