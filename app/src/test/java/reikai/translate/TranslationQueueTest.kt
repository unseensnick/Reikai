package reikai.translate

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import java.io.File
import kotlin.coroutines.CoroutineContext

/** The background queue over the real chapter job, with a fake engine, cache, folder and saved queue. */
class TranslationQueueTest {

    private class Engine : TranslationEngine {
        override val id = 9L
        override val name = "Fake"
        override val requiresApiKey = false
        override val isRateLimited = false
        override val isOffline = true
        override val tags = TagHandling.AS_WRITTEN
        override var cacheKey = "9"
        val requests = mutableListOf<List<String>>()
        var onRequest: (Int) -> Unit = {}
        var fail = false
        var failure = TranslationResult.ErrorCode.UNKNOWN
        var blanks = emptySet<String>()
        private var inFlight = 0
        var mostAtOnce = 0
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            requests += request.texts
            onRequest(requests.size)
            inFlight++
            mostAtOnce = maxOf(mostAtOnce, inFlight)
            gate?.await()
            yield()
            inFlight--
            if (fail) return TranslationResult.Error("down", failure)
            return TranslationResult.Success(request.texts.map { if (it in blanks) "" else "EN $it" })
        }
    }

    private class Cache : TranslationCacheRepository {
        val rows = mutableMapOf<String, String>()
        override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
        override suspend fun put(entries: Map<String, String>) = rows.putAll(entries)
        override suspend fun clear() = rows.clear()
    }

    private class Folder : TranslationFiles {
        override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = Unit
    }

    private class Saved : TranslationQueueStore {
        var tasks = emptyList<TranslationTask>()
        var saves = 0
        override suspend fun load() = tasks
        override suspend fun save(tasks: List<TranslationTask>) {
            saves++
            this.tasks = tasks
        }
    }

    private inner class Specs : ChapterSpecs {
        lateinit var translator: ChapterTranslator
        var target = "en"
        var version = 0L
        var waiting = false
        var heldFor = emptySet<Long>()
        var pages: suspend (TranslationCaller) -> PagesOutcome = { PagesOutcome.Done }
        var charging = false
        var holdUnasked = false
        var unitWord = ""
        override fun settingsVersion(task: TranslationTask) = version
        override fun charges(task: TranslationTask) = charging
        override suspend fun planFor(task: TranslationTask) = when {
            waiting || task.chapterId in heldFor || (holdUnasked && !task.asked) -> QueuePlan.Wait
            task.series is EntryId.Manga -> QueuePlan.Pages(pages)
            else -> QueuePlan.Translate { caller -> translator.translate(specFor(task), caller) }
        }

        fun specFor(task: TranslationTask) = ChapterJobSpec(
            TranslatedChapter(
                task.series,
                task.chapterId,
                "src",
                "Novel",
                "Chapter ${task.chapterId}",
                "/${task.chapterId}",
            ),
            units = (1..4).map { "$unitWord${task.chapterId}-$it" },
            engine = engine,
            engineKey = engine.cacheKey,
            from = "ko",
            to = target,
            epoch = "e",
            chunkSize = 2,
        )
    }

    private val engine = Engine()
    private val cache = Cache()
    private val saved = Saved()
    private val specs = Specs()
    private val paused = MutableStateFlow(false)
    private var jobStarts = 0

    private var parallel = 1

    private fun queue(scope: CoroutineScope) =
        TranslationQueue(
            specs.apply {
                translator =
                    ChapterTranslator(
                        scope,
                        TranslationStorage(cache, Folder()),
                        FakeGlossaryRepository(),
                        EchoedAnswers {
                            null
                        },
                    )
            },
            saved,
            paused,
            scope,
            parallel = { parallel },
        ) {
            jobStarts++
        }

    private fun TestScope.queue() = queue(this)

    /** Counts dispatches, and calls [onLimit] once a busy loop has clearly taken over. */
    private class Counting(val inner: CoroutineDispatcher) : CoroutineDispatcher() {
        var count = 0
        var onLimit: () -> Unit = {}
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            count++
            if (count == LIMIT) onLimit()
            inner.dispatch(context, block)
        }

        companion object {
            const val LIMIT = 20_000
        }
    }

    @Test
    fun `a novel's chapters run in reading order whatever order they were queued in`() = runTest {
        val queue = queue()
        listOf(30L to 3L, 10L to 1L, 20L to 2L).forEach { queue.enqueue(EntryId.Novel(1), listOf(it)) }

        queue.run()

        engine.requests.map { it.first().substringBefore('-') }.distinct() shouldBe listOf("10", "20", "30")
    }

    @ParameterizedTest(name = "{0} at once")
    @CsvSource("1", "2")
    fun `the queue translates as many chapters at once as the setting says, and every one of them`(most: Int) =
        runTest {
            parallel = most
            val queue = queue()
            queue.enqueue(EntryId.Novel(1), listOf(10L to 1L, 20L to 2L, 30L to 3L))

            queue.run()

            (engine.mostAtOnce to queue.queued.value) shouldBe (most to emptyList())
        }

    @Test
    fun `a chapter freed by a wake takes a free slot while another is still running`() = runTest {
        parallel = 2
        specs.heldFor = setOf(20L)
        engine.gate = CompletableDeferred()
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L, 20L to 2L))
        val run = launch { queue.run() }
        runCurrent()

        specs.heldFor = emptySet()
        queue.wake()
        runCurrent()
        val startedWhileHeld = engine.requests.map { it.first().substringBefore('-') }.distinct()
        engine.gate?.complete(Unit)
        run.join()

        startedWhileHeld shouldBe listOf("10", "20")
    }

    @Test
    fun `a free slot beside a failed chapter waits for work rather than spinning`() = runTest {
        parallel = 2
        saved.tasks = listOf(
            TranslationTask(1, 1, 99, 9, failure = QueueFailure.Engine(TranslationResult.ErrorCode.UNKNOWN)),
        )
        engine.gate = CompletableDeferred()
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        val counting = Counting(StandardTestDispatcher(testScheduler))
        var run: Job? = null
        counting.onLimit = { run?.cancel() }
        run = launch(counting) { queue.run() }
        runCurrent()
        val dispatches = counting.count
        run.cancel()
        engine.gate?.complete(Unit)
        runCurrent()

        dispatches shouldBeLessThan 1_000
    }

    @Test
    fun `a running chapter taken out and queued again is still translated`() = runTest {
        engine.gate = CompletableDeferred()
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        val run = launch { queue.run() }
        runCurrent()

        queue.dequeue(listOf(ChapterKey(StoredType.NOVELS, 10)))
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        engine.gate?.complete(Unit)
        run.join()

        val translatedWhole = engine.requests.flatten().contains("10-3")
        val stillQueued = queue.queued.value.any { it.chapterId == 10L }
        withClue("translated whole=$translatedWhole, still queued=$stillQueued") {
            (translatedWhole || stillQueued) shouldBe true
        }
    }

    @Test
    fun `a chapter held as nobody asked for it runs once a tap queues it again`() = runTest {
        specs.holdUnasked = true
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.run()

        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), asked = true)
        queue.run()

        engine.requests.shouldNotBeEmpty()
    }

    @Test
    fun `the run ends only once the tasks it was started for are done`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))

        queue.run()

        (engine.requests.size to queue.queued.value) shouldBe (2 to emptyList())
    }

    @Test
    fun `a run the system kills resumes from the cache without resending a finished chunk`() = runTest {
        val killed =
            CoroutineScope(SupervisorJob() + testScheduler.let { kotlinx.coroutines.test.StandardTestDispatcher(it) })
        val first = queue(killed)
        first.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        engine.onRequest = { if (it == 2) killed.cancel() }
        killed.launch { first.run() }
        runCurrent()
        engine.onRequest = {}
        engine.requests.clear()

        queue().run()

        engine.requests shouldBe listOf(listOf("10-3", "10-4"))
    }

    @Test
    fun `a paused queue's run ends at once, and an enqueue neither unpauses nor starts it`() = runTest {
        val queue = queue()
        queue.pause()

        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.run()

        (engine.requests.isEmpty() to jobStarts to paused.value) shouldBe (true to 0 to true)
    }

    @Test
    fun `a resume starts the job again`() = runTest {
        val queue = queue()
        queue.pause()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))

        queue.resume()

        (jobStarts to paused.value) shouldBe (1 to false)
    }

    @Test
    fun `a pause mid-chapter ends the run and keeps the chapter queued`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        engine.onRequest = { queue.pause() }

        queue.run()

        (engine.requests.size to queue.queued.value.map { it.chapterId }) shouldBe (1 to listOf(10L))
    }

    @ParameterizedTest(name = "paused partway: {0}")
    @CsvSource("false, 0", "true, 1")
    fun `a manga chapter's pages run from the queue, kept queued when a pause stops them short`(
        pause: Boolean,
        left: Int,
    ) = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Manga(1), listOf(10L to 1L))
        specs.pages = {
            if (pause) queue.pause()
            if (pause) PagesOutcome.Stopped else PagesOutcome.Done
        }

        queue.run()

        queue.queued.value.size shouldBe left
    }

    @Test
    fun `a run stopped at the time limit pauses the queue`() = runTest {
        val queue = queue()

        queue.onRunStopped(atTimeLimit = true, ran = true)

        paused.value shouldBe true
    }

    @Test
    fun `a setting changed mid-chapter stops the old job and starts the chapter under the new one`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        engine.onRequest = {
            if (it == 1) {
                specs.target = "de"
                specs.version++
            }
        }

        queue.run()

        engine.requests.size shouldBe 3
    }

    @Test
    fun `a chapter taken out of the queue mid-chapter stops at its next chunk`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        engine.onRequest = { launch { queue.dequeue(listOf(ChapterKey(StoredType.NOVELS, 10L))) } }

        queue.run()

        engine.requests.size shouldBe 1
    }

    enum class TryAgain(val ask: suspend (TranslationQueue) -> Unit) {
        RETRY({ it.retry() }),
        QUEUED_AGAIN({ it.enqueue(EntryId.Novel(1), listOf(10L to 1L)) }),
    }

    @ParameterizedTest(name = "tried again by {0}")
    @EnumSource(TryAgain::class)
    fun `a chapter that failed stays listed with why, and is tried again only when asked`(how: TryAgain) = runTest {
        engine.fail = true
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.run()
        runCurrent()
        val kept = queue.failed.value.map { it.failure } to saved.tasks.map { it.failure }
        val stillQueued = queue.queued.value.size
        queue.run()

        engine.fail = false
        how.ask(queue)
        queue.run()

        val failedOnce = QueueFailure.Engine(TranslationResult.ErrorCode.UNKNOWN)
        kept.first shouldBe listOf(failedOnce)
        kept.second shouldBe listOf(failedOnce)
        stillQueued shouldBe 0
        engine.requests.size shouldBe 3
        queue.failed.value.shouldBeEmpty()
    }

    @ParameterizedTest(name = "{0}, engine charges {1}: {2} requests")
    @CsvSource("NETWORK_ERROR, false, 2", "NETWORK_ERROR, true, 1", "BAD_ANSWER, false, 1")
    fun `only a network fault on an engine that does not charge is tried once more on its own`(
        code: TranslationResult.ErrorCode,
        charging: Boolean,
        requests: Int,
    ) = runTest {
        engine.fail = true
        engine.failure = code
        specs.charging = charging
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))

        queue.run()

        engine.requests.size shouldBe requests
        queue.failed.value.size shouldBe 1
    }

    @ParameterizedTest(name = "engine said {0}: {1} runs")
    @CsvSource(", 1", "NETWORK_ERROR, 2")
    fun `a manga chapter with pages left untranslated stays failed, for the engine's reason where it gave one`(
        error: TranslationResult.ErrorCode?,
        runs: Int,
    ) = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Manga(1), listOf(10L to 1L))
        var ran = 0
        specs.pages = {
            ran++
            PagesOutcome.Failed(error)
        }

        queue.run()

        ran shouldBe runs
        queue.failed.value.map { it.failure } shouldBe
            listOf(error?.let { QueueFailure.Engine(it) } ?: QueueFailure.PagesMissing)
    }

    @Test
    fun `a chapter the engine left partly unanswered stays listed as failed`() = runTest {
        specs.unitWord = "line "
        engine.blanks = setOf("line 10-2")
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))

        queue.run()

        queue.failed.value.map { it.failure } shouldBe
            listOf(QueueFailure.Engine(TranslationResult.ErrorCode.BAD_ANSWER))
    }

    @Test
    fun `a failure saved under a code this version does not know reads as unknown`() {
        QueueFailure.Engine("GONE_SINCE").code shouldBe TranslationResult.ErrorCode.UNKNOWN
    }

    @Test
    fun `a run counts only the chapters that failed during it, not ones saved failed before it`() = runTest {
        saved.tasks = listOf(
            TranslationTask(1, 1, 9, 0, failure = QueueFailure.Engine(TranslationResult.ErrorCode.UNKNOWN)),
        )
        engine.fail = true
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))

        queue.run()

        queue.failedInLastRun() shouldBe 1
    }

    @Test
    fun `an enqueue starts a job only when none is started or running`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.enqueue(EntryId.Novel(1), listOf(15L to 1L))
        engine.onRequest = { if (it == 1) launch { queue.enqueue(EntryId.Novel(1), listOf(20L to 2L)) } }

        queue.run()
        queue.enqueue(EntryId.Novel(1), listOf(30L to 3L))

        jobStarts shouldBe 2
    }

    @Test
    fun `a run cancelled mid-chapter lets the next enqueue start a job`() = runTest {
        val killed =
            CoroutineScope(SupervisorJob() + testScheduler.let { kotlinx.coroutines.test.StandardTestDispatcher(it) })
        val queue = queue(killed)
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        engine.onRequest = { if (it == 1) killed.cancel() }
        killed.launch { queue.run() }
        runCurrent()

        queue.enqueue(EntryId.Novel(1), listOf(20L to 2L))

        jobStarts shouldBe 2
    }

    @ParameterizedTest(name = "run reached {0}: jobs started {1}")
    @CsvSource("false, 2", "true, 1")
    fun `a job that never reached its run lets the next enqueue start one`(ran: Boolean, starts: Int) = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))

        queue.onRunStopped(atTimeLimit = false, ran = ran)
        queue.enqueue(EntryId.Novel(1), listOf(20L to 2L))

        jobStarts shouldBe starts
    }

    @Test
    fun `a chunk answered under settings changed meanwhile is sent again under the new ones`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        engine.onRequest = { if (it == 1) engine.cacheKey = "another model" }

        queue.run()

        (engine.requests.size to queue.queued.value) shouldBe (3 to emptyList())
    }

    @Test
    fun `a chapter waiting for its language model is kept, and runs at the next wake`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        specs.waiting = true
        queue.run()

        specs.waiting = false
        queue.wake()
        queue.run()

        (engine.requests.size to queue.queued.value) shouldBe (2 to emptyList())
    }

    @Test
    fun `a saved queue is shown once restored, before anything else touches it`() = runTest {
        saved.tasks = listOf(TranslationTask(1, 1, 10, 1))
        val queue = queue()

        queue.restore()

        queue.queued.value.map { it.chapterId } shouldBe listOf(10L)
    }

    @Test
    fun `edits made together write the saved queue once`() = runTest {
        val queue = queue()

        listOf(10L, 20L, 30L).forEach { queue.enqueue(EntryId.Novel(1), listOf(it to it)) }
        runCurrent()

        (saved.saves to saved.tasks.size) shouldBe (1 to 3)
    }

    @Test
    fun `a chapter already queued is not queued twice`() = runTest {
        val queue = queue()

        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        val second = queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))

        (second to queue.queued.value.size) shouldBe (0 to 1)
        engine.requests.shouldBeEmpty()
    }

    @ParameterizedTest(name = "setting {0}, novel translated {1}: queued {2}")
    @CsvSource("true, true, true", "true, false, false", "false, true, false")
    fun `a downloaded chapter is queued only with the setting on and its novel translated`(
        setting: Boolean,
        translated: Boolean,
        queued: Boolean,
    ) = runTest {
        paused.value = true
        val queue = queue()
        val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { translateDownloads().set(setting) }
        val translation = object : NovelChapterTranslation by NovelChapterTranslation.Off {
            override fun translates(viewerFlags: Long) = translated
        }
        val novels = mockk<NovelRepository> { coEvery { getById(1L) } returns Novel.create().copy(id = 1L) }

        PretranslateDownloads(preferences, novels, queue, translation, this).saved(1L, 10L, 0L)
        runCurrent()

        queue.queued.value.map { it.chapterId } shouldBe listOfNotNull(10L.takeIf { queued })
    }

    @Test
    fun `a queue saved before manga loads as novel chapters, and a novel's task saves as it was`(
        @TempDir dir: File,
    ) = runTest {
        val saved = """[{"id":1,"novelId":5,"chapterId":10,"sourceOrder":2}]"""
        File(dir, "translation_queue.json").writeText(saved)
        val file = TranslationQueueFile(mockk { every { filesDir } returns dir })

        val loaded = file.load().single()
        file.save(listOf(loaded))

        (loaded.series to loaded.key) shouldBe (EntryId.Novel(5) to ChapterKey(StoredType.NOVELS, 10))
        File(dir, "translation_queue.json").readText() shouldBe saved
    }

    @Test
    fun `one unreadable entry in the saved queue does not lose the rest`(@TempDir dir: File) = runTest {
        File(dir, "translation_queue.json").writeText(
            """[{"id":1,"novelId":1,"chapterId":10,"sourceOrder":1},""" +
                """{"id":2,"novelId":1,"chapterId":11,"sourceOrder":2,"type":"AUDIOBOOK"}]""",
        )
        val file = TranslationQueueFile(mockk { every { filesDir } returns dir })

        file.load().map { it.chapterId } shouldBe listOf(10L)
    }
}
