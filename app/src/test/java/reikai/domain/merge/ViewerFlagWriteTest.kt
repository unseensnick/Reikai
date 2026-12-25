package reikai.domain.merge

import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.entry.EntryId
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.interactor.SetNovelViewerFlags
import reikai.domain.translate.TranslationSwitch
import tachiyomi.domain.manga.repository.MangaRepository

/** A merged series handing its reader flags over announces each member's translate switch, which they carry. */
class ViewerFlagWriteTest {

    @Test
    fun `a hand-over writes the flags, then announces every member's switch`() = runTest {
        val announced = mutableListOf<EntryId?>()
        val watching = launch(UnconfinedTestDispatcher(testScheduler)) { TranslationSwitch.switched.toList(announced) }
        val written = mutableListOf<Pair<List<Long>, Long>>()

        viewerFlagWrite({ EntryId.Manga(it) }) { ids, flags -> written.add(ids to flags) }(listOf(1L, 2L), 0x400L)
        watching.cancel()

        written shouldBe listOf(listOf(1L, 2L) to 0x400L)
        announced shouldBe listOf(EntryId.Manga(1), EntryId.Manga(2))
    }

    enum class Writer(val write: suspend () -> Unit) {
        MANGA(
            {
                val rows = mockk<MangaRepository> { coEvery { setViewerFlags(any(), any(), any()) } returns false }
                SetMangaViewerFlags(rows).awaitSetTranslation(1, false)
            },
        ),
        NOVEL(
            {
                val rows = mockk<NovelRepository> { coEvery { setViewerFlags(any(), any(), any()) } returns false }
                SetNovelViewerFlags(rows).awaitSetTranslation(1, false)
            },
        ),
        HAND_OVER({ viewerFlagWrite({ EntryId.Manga(it) }) { _, _ -> false }(listOf(1L, 2L), 0x400L) }),
    }

    // The repositories catch a failed write and answer false
    @ParameterizedTest
    @EnumSource
    fun `a switch write that fails announces nothing`(writer: Writer) = runTest {
        val announced = mutableListOf<EntryId?>()
        val watching = launch(UnconfinedTestDispatcher(testScheduler)) { TranslationSwitch.switched.toList(announced) }

        writer.write()
        watching.cancel()

        announced shouldBe emptyList()
    }
}
