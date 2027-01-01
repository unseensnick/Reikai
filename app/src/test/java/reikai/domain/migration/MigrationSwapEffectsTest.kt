package reikai.domain.migration

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.chapter.ChapterCopyMark
import reikai.domain.chapter.ChapterMatch
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.HiddenChapterCarry
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.hiddenChapterKey
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaGroupCategories
import reikai.domain.manga.MangaPreferences
import reikai.domain.novel.NovelPreferences
import reikai.domain.track.source.SourceTrackerDispatcher
import reikai.presentation.recents.EmittingPreferenceStore
import kotlin.time.Instant

/** A swap that has committed keeps its follow-up steps, whatever happens to the run around it. */
class MigrationSwapEffectsTest {

    private val sourceTracker = mockk<SourceTrackerDispatcher>(relaxed = true)
    private val from = EntryId.Manga(1L)
    private val to = EntryId.Manga(2L)
    private val preferences = EmittingPreferenceStore()
    private val copyMarks = InMemoryChapterCopyMarks()

    private fun effects(categories: MangaGroupCategories) =
        MigrationSwapEffects(categories, mockk(), mockk(), mockk(), sourceTracker, mockk(), mockk())

    @Test
    fun `a failed category write neither fails the committed swap nor skips the source tracker`() = runTest {
        val categories = mockk<MangaGroupCategories> {
            coEvery { fileMigrationTarget(any(), any(), any()) } throws IllegalStateException("write failed")
        }

        effects(
            categories,
        ).afterSwap(
            from,
            to,
            replace = true,
            categoryIds = listOf(
                3L,
            ),
            settingsOwner = 1L,
            carriedChapters = false,
            moveReadingTime = {
            },
        )

        verify { sourceTracker.migrated(from, to, true, false) }
    }

    @Test
    fun `a stop while the target is being filed still files it and tells the source tracker`() = runTest {
        val filing = CompletableDeferred<Unit>()
        var filed = false
        val categories = mockk<MangaGroupCategories> {
            coEvery { fileMigrationTarget(any(), any(), any()) } coAnswers {
                filing.await()
                filed = true
            }
        }
        val run = launch {
            effects(
                categories,
            ).afterSwap(
                from,
                to,
                replace = true,
                categoryIds = listOf(
                    3L,
                ),
                settingsOwner = 1L,
                carriedChapters = false,
                moveReadingTime = {
                },
            )
        }
        runCurrent()

        run.cancel()
        filing.complete(Unit)
        run.join()

        filed shouldBe true
        verify { sourceTracker.migrated(from, to, true, false) }
    }

    /** A hide is kept by link alone, so at a link two releases used it may be the other one's. */
    @Test
    fun `a chapter at a link another one used carries no hide`() = runTest {
        val hidden = MangaPreferences(preferences).hiddenChapters()
        val before = setOf(hiddenChapterKey("1", "reused"), hiddenChapterKey("1", "own"))
        hidden.set(before)

        carryMarks()

        hidden.get() shouldBe before + hiddenChapterKey("2", "own-new")
    }

    @Test
    fun `a chapter at a link another one used carries no mark made by hand`() = runTest {
        copyMarks.set(
            StoredType.MANGA,
            listOf("reused", "own").map { ChapterCopyMark(from.rawId, it, CopyMark.KeepSeparate) },
        )

        carryMarks()

        copyMarks.loadedMarks(StoredType.MANGA, to.rawId) shouldBe mapOf("own-new" to CopyMark.KeepSeparate)
    }

    /** Carries the marks of two matched chapters, "reused" also being the link of a chapter no longer listed. */
    private suspend fun carryMarks() = MigrationSwapEffects(
        mockk(),
        mockk(),
        mockk(),
        mockk(),
        sourceTracker,
        copyMarks,
        HiddenChapterCarry(MangaPreferences(preferences), NovelPreferences(preferences)),
    ).carryChapterMarks(
        from,
        to,
        fromSource = "1",
        toSource = "2",
        matches = listOf("reused", "own").map { ChapterTransfer(chapter(it), chapter("$it-new")) },
        originalUrls = listOf("reused", "reused", "own"),
        replace = true,
    )

    private fun chapter(url: String) = MigrationChapter(
        id = 1L,
        url = url,
        name = "Chapter 1",
        number = 1.0,
        match = ChapterMatch.Empty,
        read = false,
        bookmark = false,
        dateFetch = Instant.fromEpochMilliseconds(0L),
        groups = emptyList(),
        sourceLanguage = null,
    )
}
