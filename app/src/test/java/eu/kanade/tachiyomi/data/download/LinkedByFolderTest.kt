package eu.kanade.tachiyomi.data.download

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import org.junit.jupiter.api.Test

/** The download index read back from disk links the source ids that share one folder to one entry. */
class LinkedByFolderTest {

    private class Entry(val folder: String?, val contents: Set<String> = emptySet())

    private fun Map<Long, Entry>.linked() = linkedByFolder({ it.folder }) { kept, other ->
        kept.contents ==
            other.contents
    }

    @Test
    fun `ids sharing a folder share one entry and the others keep their own`() {
        val shared = Entry("a")
        val other = Entry("b")
        val noFolder = Entry(null)

        val linked = mapOf(1L to shared, 2L to Entry("a"), 3L to other, 4L to noFolder, 5L to Entry(null))
            .linked().shouldNotBeNull()

        linked.getValue(2L) shouldBeSameInstanceAs shared
        linked.getValue(3L) shouldBeSameInstanceAs other
        linked.getValue(5L) shouldNotBeSameInstanceAs noFolder
    }

    /** An index saved before the ids were linked holds each id's copy apart, and either may be the stale one. */
    @Test
    fun `copies of one folder that disagree leave nothing to link`() {
        mapOf(1L to Entry("a", setOf("one")), 2L to Entry("a", setOf("one", "two"))).linked().shouldBeNull()
    }
}
