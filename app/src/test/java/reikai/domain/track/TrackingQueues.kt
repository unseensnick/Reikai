package reikai.domain.track

import android.content.Context
import eu.kanade.domain.track.store.DelayedTrackingStore
import io.mockk.every
import io.mockk.mockk
import reikai.domain.novel.track.NovelDelayedTrackingStore
import reikai.novel.download.FakeSharedPreferences

/** The real queues over preferences held in memory, since a push sends only what waits in one. */
fun mangaTrackingQueue() = DelayedTrackingStore(inMemory())

fun novelTrackingQueue() = NovelDelayedTrackingStore(inMemory())

private fun inMemory() = mockk<Context> {
    every { getSharedPreferences(any(), any()) } returns FakeSharedPreferences()
}
