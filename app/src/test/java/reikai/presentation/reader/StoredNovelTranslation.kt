@file:OptIn(EngineTransport::class)

package reikai.presentation.reader

import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import reikai.domain.novel.model.NovelChapter
import reikai.domain.translate.FakeGlossaryRepository
import reikai.novel.content.NovelChapterContent
import reikai.translate.AskedChapters
import reikai.translate.Billing
import reikai.translate.ChapterJobSpec
import reikai.translate.ChapterKey
import reikai.translate.ChapterTranslator
import reikai.translate.Consent
import reikai.translate.CountedStorage
import reikai.translate.EchoedAnswers
import reikai.translate.NovelChapterTranslation
import reikai.translate.NovelSubject
import reikai.translate.PaidRequests
import reikai.translate.Payees
import reikai.translate.Replan
import reikai.translate.RunPlan
import reikai.translate.TranslatedChapter
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationCaller
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationPlanning.Companion.BILLED_TOGETHER
import reikai.translate.TranslationProgress
import reikai.translate.TranslationRun
import reikai.translate.TranslationStatus
import reikai.translate.chapterResultOf
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.Spending
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.waitsForTranslate

/** Each chapter through the app's own run, job and [counted] storage, on an engine asked for it in three requests. */
class StoredNovelTranslation(scope: CoroutineScope, private val counted: CountedStorage, charges: Boolean) :
    NovelChapterTranslation {

    val engine = Engine(charges)

    /** The engine set up now, [engine] until a test picks another, and its backup. */
    var picked = engine
    var backup: Engine? = null
    private val charging get() = listOfNotNull(picked, backup).filter { it.chargesPerUse }
    private val storage = counted.storage
    private val translator =
        ChapterTranslator(scope, storage, FakeGlossaryRepository(), EchoedAnswers { null }, PaidRequests())
    private val runs = TranslationRun(scope, translator, storage, mockk())

    /** The requests whose answer the storage dropped. */
    val dropped get() = engine.requests - counted.kept

    override val replans = MutableSharedFlow<Replan>()
    override val readAheadIsFree = false
    override val payees get() = charging.takeIf { it.isNotEmpty() }?.let { all ->
        Payees(all.joinToString(BILLED_TOGETHER, transform = Spending::payee))
    }
    override val billing get() = payees?.let { Billing(charging.joinToString(BILLED_TOGETHER) { it.name }, it) }

    override fun translates(viewerFlags: Long) = true

    override fun progress(chapterId: Long) = emptyFlow<TranslationProgress?>()

    override suspend fun translate(
        chapter: NovelChapter,
        prepared: NovelChapterContent,
        consent: Consent,
        wanted: () -> Boolean,
    ): NovelChapterTranslation.Translation {
        val spec = ChapterJobSpec(
            keyed(chapter.id),
            listOf("가", "나", "다").map { "$it${chapter.id}" },
            picked,
            picked.cacheKey,
            "ko",
            "en",
            chunkSize = 1,
        ).stamped(storage.planStamp())
        planning?.await()
        val run = runs.run(
            NovelSubject(RunPlan(spec, inReadingLanguage = true, namesApart = false, key = "plan${chapter.id}")),
            TranslationCaller(consent, wanted = wanted),
        )
        val result = chapterResultOf(run.parts.values, expected = 1)
        val status = TranslationPlanning.statusOf(result, "ko", "en", rewrite = false)
        shown[chapter.id] = status
        return NovelChapterTranslation.Translation(prepared, status)
    }

    /** Awaited by a plan already stamped, as the rest of it reads the chapter. */
    var planning: CompletableDeferred<Unit>? = null

    /** How each chapter last came back, by its id. */
    val shown = mutableMapOf<Long, TranslationStatus>()

    /** Translate again's mark on [chapterId], before an open reader is told ([announce]). */
    suspend fun renew(chapterId: Long) {
        val chapter = keyed(chapterId)
        storage.renew(listOf(chapter), "en") {
            runs.stop { it.key == chapter.key }
            translator.stop { it.key == chapter.key }
        }
    }

    suspend fun announce(chapterId: Long) = replans.emit(Replan.Ended(setOf<ChapterKey>(keyed(chapterId).key)))

    /** The novel whose chapters are translated. */
    var series = TranslatedSeries.novel(1, "src", "/n")

    private fun keyed(chapterId: Long) = series.chapter(chapterId, "Chapter", "/c$chapterId")

    override suspend fun isFinished(chapter: NovelChapter) = shown[chapter.id] is TranslationStatus.Translated

    override suspend fun reached(asked: AskedChapters, chapter: NovelChapter, status: TranslationStatus) =
        status.waitsForTranslate && asked.reached(keyed(chapter.id)) { false }

    /** Clear translations, or Delete translation of [chapterId] as the service does it, told to an open reader. */
    suspend fun delete(ended: String, chapterId: Long) {
        if (ended == "Clear") {
            val _ = storage.clear()
            return
        }
        val chapter = keyed(chapterId)
        val _ = storage.forget(listOf(chapter)) {
            runs.stop { it.key == chapter.key }
            translator.stop { it.key == chapter.key }
        }
        announce(chapterId)
    }

    class Engine(
        override val chargesPerUse: Boolean,
        override val name: String = "Engine",
        override val cacheKey: String = "engine",
    ) : TranslationEngine {
        override val id = 9L
        override val requiresApiKey = false
        override val isOffline = false
        override val tags = TagHandling.AS_WRITTEN
        var requests = 0

        /** The request, by its number, that waits for [gate]. */
        var holds = 0
        val gate = CompletableDeferred<Unit>()

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            if (++requests == holds) gate.await()
            return TranslationResult.Success(request.texts.map { "EN $it" })
        }
    }
}
