package reikai.translate.page

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.manga.MergedChapterProvider
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.ChapterJobSpec
import reikai.translate.ChapterOutcome
import reikai.translate.Consent
import reikai.translate.PartResult
import reikai.translate.Payees
import reikai.translate.QueueEntry
import reikai.translate.QueuePlan
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationCaller
import reikai.translate.engine.TranslationResult.ErrorCode
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

class MangaQueueSubjectTest {

    private val manga = Manga.create().copy(id = 1, source = 2, url = "/m")
    private val chapter = Chapter.create().copy(id = 7, mangaId = 1, url = "/c", name = "C")

    private fun subject(payees: Payees?, vararg results: PartResult) = MangaQueueSubject(
        mangas = mockk {
            coEvery { getMangaById(1) } returns manga
            coEvery { getMangaByIds(any()) } returns listOf(manga)
        },
        chapters = mockk { coEvery { getChapterById(7) } returns chapter },
        downloadManager = mockk { every { getDownloadedChapterIds(any(), any()) } returns hashSetOf(7L) },
        deviceRuns = mockk {
            coEvery { run(any(), any(), any(), any()) } returns DeviceChapterRuns.Ran(results.toList(), results.size)
        },
        translator = mockk {
            coEvery { plan(any(), any()) } returns MangaPageTranslator.Plan.Run(
                translated,
                "ja",
                "en",
                "Engine",
                "",
                "decision",
                ChapterJobSpec(translated, emptyList(), mockk(relaxed = true), "engine", "ja", "en"),
                payees = payees,
            )
            every { modelsReady() } returns true
        },
        preferences = TranslationPreferences(EmittingPreferenceStore()).apply { translateMangaPages().set(true) },
        setFlags = mockk(),
        mergedChapters = mockk {
            coEvery { load(any()) } returns
                MergedChapterProvider.Group(
                    mapOf(1L to manga),
                    listOf(chapter),
                    emptyMap(),
                    emptyList(),
                    listOf(chapter),
                )
        },
        mergeManager = mockk(),
    )

    private val translated = TranslatedChapter(EntryId.Manga(1), 7, "2", "/m", "C", "/c")

    // Named for the network, a Retry would pay for the runaway answer again unsaid; free, the queue tries again itself
    @ParameterizedTest(name = "charging {0}: {1}")
    @CsvSource("true, CUT_OFF", "false, NETWORK_ERROR")
    fun `a queued chapter whose paid page was cut off fails for that`(charges: Boolean, why: ErrorCode) = runTest {
        val subject = subject(
            Payees("engine").takeIf { charges },
            PartResult.Failed(ErrorCode.NETWORK_ERROR),
            PartResult.Failed(ErrorCode.CUT_OFF),
        )

        val plan = subject.plan(QueueEntry(1, 1, 7, 1, StoredType.MANGA)) as QueuePlan.Run

        plan.run(TranslationCaller(Consent.FREE) { true }) shouldBe ChapterOutcome.Failed(why)
    }
}
