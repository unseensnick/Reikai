package reikai.presentation.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.translate.ChapterKey
import reikai.translate.HoldReason
import reikai.translate.ModelsState

/** The queue screen offers the page models' fetch only where a manga chapter would otherwise wait for good. */
class ModelsBannerTest {

    @ParameterizedTest(name = "{0}, models {2}: banner {3}")
    @MethodSource("cases")
    fun `the banner shows only while a manga chapter is held for models no download is fetching`(
        case: String,
        row: WaitingSeries,
        models: ModelsState,
        banner: ModelsState?,
    ) {
        modelsBanner(listOf(row), models) shouldBe banner
    }

    companion object {
        private val held = QueueRowStatus.Held(HoldReason.MODELS)
        private val manga = WaitingSeries(EntryId.Manga(1), "A", listOf(WaitingChapter(mangaKey(), "One", held)))
        private val novel = WaitingSeries(
            EntryId.Novel(1),
            "A",
            listOf(WaitingChapter(ChapterKey(StoredType.NOVELS, 1), "One", held)),
        )
        private val waiting = WaitingSeries(EntryId.Manga(1), "A", listOf(WaitingChapter(mangaKey(), "One")))

        private fun mangaKey() = ChapterKey(StoredType.MANGA, 1)

        @JvmStatic
        fun cases() = listOf(
            Arguments.of("a manga chapter held for models", manga, ModelsState.MISSING, ModelsState.MISSING),
            Arguments.of("a manga chapter held for models", manga, ModelsState.FAILED, ModelsState.FAILED),
            Arguments.of("a manga chapter held for models", manga, ModelsState.DOWNLOADING, null),
            Arguments.of("a manga chapter held for models", manga, ModelsState.READY, null),
            Arguments.of("a novel chapter held for models", novel, ModelsState.MISSING, null),
            Arguments.of("a manga chapter waiting", waiting, ModelsState.MISSING, null),
        )
    }
}
