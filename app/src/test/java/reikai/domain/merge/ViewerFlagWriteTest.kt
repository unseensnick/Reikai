package reikai.domain.merge

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.entry.EntryId
import reikai.domain.translate.TranslationSwitch

/** A merged series handing its reader flags over announces each member's translate switch, which they carry. */
class ViewerFlagWriteTest {

    @Test
    fun `a hand-over writes the flags, then announces every member's switch`() = runTest {
        val announced = mutableListOf<EntryId?>()
        val watching = launch(UnconfinedTestDispatcher(testScheduler)) { TranslationSwitch.switched.toList(announced) }
        val written = mutableListOf<Pair<List<Long>, Long>>()

        viewerFlagWrite({ EntryId.Manga(it) }) { ids, flags -> written += ids to flags }(listOf(1L, 2L), 0x400L)
        watching.cancel()

        written shouldBe listOf(listOf(1L, 2L) to 0x400L)
        announced shouldBe listOf(EntryId.Manga(1), EntryId.Manga(2))
    }
}
