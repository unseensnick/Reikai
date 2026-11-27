package eu.kanade.tachiyomi.data.download

import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import org.junit.jupiter.api.Test

/** The download index read back from disk links the source ids that share one folder to one entry. */
class LinkedByFolderTest {

    private class Entry(val folder: String?)

    @Test
    fun `ids sharing a folder share one entry and the others keep their own`() {
        val shared = Entry("a")
        val other = Entry("b")
        val noFolder = Entry(null)

        val linked = mapOf(1L to shared, 2L to Entry("a"), 3L to other, 4L to noFolder, 5L to Entry(null))
            .linkedByFolder { it.folder }

        linked.getValue(2L) shouldBeSameInstanceAs shared
        linked.getValue(3L) shouldBeSameInstanceAs other
        linked.getValue(5L) shouldNotBeSameInstanceAs noFolder
    }
}
