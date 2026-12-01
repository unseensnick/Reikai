package eu.kanade.tachiyomi.data.download

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import org.junit.jupiter.api.Test

/** The download index read back from disk links the source ids that share one folder to one entry. */
class LinkedByFolderTest {

    private class Entry(val folder: String?, var contents: Set<String> = emptySet())

    private fun Map<Long, Entry>.linked() = linkedByFolder({ it.folder }) { kept, other ->
        kept.contents +=
            other.contents
    }

    @Test
    fun `ids sharing a folder share one entry and the others keep their own`() {
        val shared = Entry("a")
        val other = Entry("b")
        val noFolder = Entry(null)

        val linked = mapOf(1L to shared, 2L to Entry("a"), 3L to other, 4L to noFolder, 5L to Entry(null)).linked()

        linked.getValue(2L) shouldBeSameInstanceAs shared
        linked.getValue(3L) shouldBeSameInstanceAs other
        linked.getValue(5L) shouldNotBeSameInstanceAs noFolder
    }

    /** A chapter downloaded through the second id was saved under that id's entry alone. */
    @Test
    fun `the shared entry keeps what each id's saved entry held`() {
        val linked = mapOf(1L to Entry("a", setOf("one")), 2L to Entry("a", setOf("two"))).linked()

        linked.getValue(1L).contents shouldBe setOf("one", "two")
    }
}
