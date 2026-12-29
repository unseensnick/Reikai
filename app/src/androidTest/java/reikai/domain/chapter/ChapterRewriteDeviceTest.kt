package reikai.domain.chapter

import android.os.SystemClock
import android.util.Log
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import reikai.domain.library.StoredType

/** Exercise the real Android URI and label parsers on a complete rewrite, including an ambiguous tail. */
class ChapterRewriteDeviceTest {
    @Test
    fun mangaLinkRewrite() = rewrite(StoredType.MANGA)

    @Test
    fun novelLinkRewrite() = rewrite(StoredType.NOVELS)

    private fun rewrite(type: StoredType) {
        val known = (1L..10_000L).map { id ->
            RemoteEvidence(
                id,
                "/old/$id",
                "Chapter $id",
                id.toDouble(),
                emptyList(),
                false,
                null,
                emptySet(),
            )
        }
        val next = known.map {
            ReleaseCandidate(
                "https://new.example.org/read/${it.id}",
                it.name,
                it.number,
                it.groups,
                order = known.size - it.id,
                page = if (type == StoredType.NOVELS) "3" else null,
            )
        }
        val duplicate = next.last().copy(url = "https://new.example.org/read/alternate")
        val incoming = next + duplicate + ReleaseCandidate("/fresh", "Chapter 10001", 10001.0, emptyList())
        val listing = RemoteListing(
            type,
            1,
            "source",
            "https://old.example.org/book",
            true,
            known.map { SyncedChapter(it.id, it.url) },
            incoming,
        )
        val start = SystemClock.elapsedRealtime()
        val plan = listing.match(known)
        repeat(2) { assertSame(plan, listing.match(known.map { it.copy() })) }
        val elapsed = SystemClock.elapsedRealtime() - start
        Log.i("ChapterRewrite", "$type 10000 releases with two rechecks in $elapsed ms")
        assertEquals(9999, plan.moves.size)
        for (move in plan.moves) {
            val row = next[move.id.toInt() - 1]
            assertEquals(row.url, move.to)
            assertEquals(row.page, move.page)
            assertEquals(row.order, move.order)
        }
        assertEquals(10000L, plan.retain.single().id)
        assertTrue(plan.blocked.isEmpty())
        assertTrue(next.last().url in plan.keepUnread && duplicate.url in plan.keepUnread)
        assertTrue("/fresh" !in plan.keepUnread)
    }
}
