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
import reikai.translate.TranslationStatus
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
            coEvery { plan(any(), any()) } returns run("decision", payees)
            coEvery { plan(any(), any(), recorded = false) } answers { now }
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

    private fun run(decision: String, payees: Payees? = null, backup: ChapterJobSpec? = null) =
        MangaPageTranslator.Plan.Run(
            translated,
            "ja",
            "en",
            "Engine",
            "",
            decision,
            spec("engine").copy(backup = backup),
            payees = payees,
        )

    private fun spec(engineKey: String) =
        ChapterJobSpec(translated, emptyList(), mockk(relaxed = true), engineKey, "ja", "en")

    // What a plan made as the chapter runs comes to
    private var now: MangaPageTranslator.Plan = run("decision")

    // A page's key names no backup, which would be paid for though the user took it off
    @ParameterizedTest(name = "{0}: goes on {1}")
    @CsvSource("the same, true", "another decision, false", "another backup, false", "switched off, false")
    fun `a running manga chapter's plan stands while what decides its pages does`(change: String, stands: Boolean) =
        runTest {
            val plan = subject(null).plan(QueueEntry(1, 1, 7, 1, StoredType.MANGA)) as QueuePlan.Run

            now = when (change) {
                "the same" -> run("decision")
                "another decision" -> run("other")
                "another backup" -> run("decision", backup = spec("backup"))
                else -> MangaPageTranslator.Plan.Skip(TranslationStatus.Off)
            }

            (plan.keyNow() == plan.key) shouldBe stands
        }

    private val translated get() = TranslatedChapter(EntryId.Manga(1), 7, "2", "/m", "C", "/c")

    // Named for the network, a Retry would pay for the runaway answer again unsaid; free, the queue tries again itself
    @ParameterizedTest(name = "cut off paid {0}: {1}")
    @CsvSource("true, CUT_OFF", "false, NETWORK_ERROR")
    fun `a queued chapter whose paid page was cut off fails for that`(paid: Boolean, why: ErrorCode) = runTest {
        val subject = subject(
            Payees("engine"),
            PartResult.Failed(ErrorCode.NETWORK_ERROR),
            PartResult.Failed(ErrorCode.CUT_OFF, paidCutOff = paid),
        )

        val plan = subject.plan(QueueEntry(1, 1, 7, 1, StoredType.MANGA)) as QueuePlan.Run

        plan.run(TranslationCaller(Consent.FREE) { true }) shouldBe ChapterOutcome.Failed(why)
    }
}
