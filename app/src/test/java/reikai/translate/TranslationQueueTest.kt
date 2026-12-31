@file:OptIn(EngineTransport::class)

package reikai.translate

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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import mihon.app.di.ReikaiBindings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.merge.EntryMergeManager
import reikai.domain.translate.TranslationPreferences
import reikai.translate.TranslationPlanning.Companion.BILLED_TOGETHER
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.Spending
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.TranslationResult.ErrorCode.NETWORK_ERROR
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The background queue over the real chapter job, with a fake engine, cache, folder and saved queue. */
class TranslationQueueTest {

    private class Engine : TranslationEngine {
        override val id = 9L
        override var name = "Fake"
        override val requiresApiKey = false
        override val isOffline = true
        override val tags = TagHandling.AS_WRITTEN
        override var cacheKey = "9"
        var charges = false
        override val chargesPerUse get() = charges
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

    private class Saved : TranslationQueueStore {
        var tasks = emptyList<QueueEntry>()
        var saves = 0

        /** Awaited by a load, which holds the queue's lock meanwhile. */
        var loading: CompletableDeferred<Unit>? = null

        /** Whether a load cannot read the saved queue, and a save cannot write it. */
        var unreadable = false
        var failsSaves = false

        /** Whether the saved queue cannot be deleted either, which a full disk still allows. */
        var failsDrops = false

        override suspend fun load(): List<QueueEntry>? {
            loading?.await()
            return tasks.takeUnless { unreadable }
        }

        /** Awaited by the save that starts while it is set, as a slow disk would hold it. */
        var held: CompletableDeferred<Unit>? = null

        override suspend fun save(entries: List<QueueEntry>): Boolean {
            saves++
            held?.await()
            if (if (entries.isEmpty()) failsDrops else failsSaves) return false
            this.tasks = entries
            return true
        }
    }

    private inner class Specs {
        lateinit var translator: ChapterTranslator
        var target = "en"
        var version = 0L
        var on = true
        var waiting = false
        var heldFor = emptySet<Long>()
        var heldAs = HoldReason.MODELS

        /** Each entry planned, as it was then. */
        val planned = mutableListOf<QueueEntry>()
        var skippedAs: TranslationStatus? = null
        var pages: suspend (TranslationCaller) -> ChapterOutcome = { ChapterOutcome.Done }
        var unitWord = ""

        /** Awaited by a plan already stamped, as the rest of it reads the chapter. */
        var planning: CompletableDeferred<Unit>? = null
        var gone = false

        /** The copy each row's chapter is read from, by id, where it is another of its merged series'. */
        var copies = emptyMap<Long, Long>()

        /** The series each look up of merged copies read, and what one awaits. */
        val lookedUp = mutableListOf<Long>()
        var lookingUp: CompletableDeferred<Unit>? = null

        /** Runs as a chapter is planned, where its source is read. */
        var beforePlan: suspend (QueueEntry) -> Unit = {}

        private suspend fun lookUp(series: Collection<Long>) {
            lookedUp += series
            lookingUp?.await()
        }

        /** Whether each chapter is recorded translated whole. */
        var finished = false

        /** How many times a chapter was run, whichever its type. */
        var runs = 0

        /** Awaited as a running chapter's plan is made again. */
        var planningAgain: CompletableDeferred<Unit>? = null

        private suspend fun keyNow(key: () -> String): String {
            planningAgain?.await()
            return key()
        }

        /** Why nothing can translate a chapter now. */
        var unready: TranslationStatus? = null

        fun subject(type: StoredType) = object : QueueSubject {
            override val type = type
            override val roles = EngineRole.TEXT_WITH_BACKUP
            override suspend fun plan(entry: QueueEntry) = planOf(entry.also { planned += it }.also { beforePlan(it) })

            private suspend fun planOf(entry: QueueEntry) = when {
                gone -> QueuePlan.Gone
                waiting || entry.chapterId in heldFor -> QueuePlan.Held(heldAs)
                skippedAs != null -> QueuePlan.Skipped(skippedAs!!)
                type == StoredType.MANGA ->
                    QueuePlan.Run(roles, "pages in $target", { keyNow { "pages in $target" } }, { finished }, unready) {
                        runs++
                        pages(it)
                    }
                else -> {
                    val spec = specFor(entry).stamped(counted.storage.planStamp())
                    planning?.await()
                    val key = { standingKey(specFor(entry).jobKey, specFor(entry).backup) }
                    QueuePlan.Run(roles, key(), { keyNow(key) }, { finished }, unready) { caller ->
                        runs++
                        chapterOutcome(listOf(translator.translate(spec, caller).toPart()), 1, caller.wanted())
                    }
                }
            }

            override val translatesByDefault get() = error("Not the queue's")
            override suspend fun rows(seriesIds: Collection<Long>) = error("Not the queue's")
            override suspend fun chapterNames(seriesIds: Collection<Long>) = error("Not the queue's")
            override val mergeManager = mockk<EntryMergeManager> {
                coEvery { computeRelatedIds(any()) } answers {
                    val id = firstArg<Long>()
                    if (id == 1L || id == 101L) longArrayOf(1, 101) else longArrayOf(id)
                }
            }
            override suspend fun setTranslationOn(seriesId: Long) = error("Not the queue's")
            override suspend fun chapters(seriesIds: Collection<Long>) = error("Not the queue's")
            override suspend fun allChapters(seriesIds: Collection<Long>) = lookUp(seriesIds).let {
                listOf(10L, 20L).map { PickedChapter(it, seriesIds.first(), it, "", "") }
            }
            override suspend fun translatedAs(picked: List<PickedChapter>) =
                picked.map { row -> copies[row.id]?.let { row.copy(id = it, seriesId = 101) } ?: row }
        }

        fun specFor(entry: QueueEntry) = ChapterJobSpec(
            TranslatedChapter(
                entry.series,
                entry.chapterId,
                "src",
                "Novel",
                "Chapter ${entry.chapterId}",
                "/${entry.chapterId}",
            ),
            units = (1..4).map { "$unitWord${entry.chapterId}-$it" },
            engine = engine,
            engineKey = engine.cacheKey,
            from = "ko",
            to = target,
            chunkSize = 2,
        )
    }

    private val engine = Engine()

    // The engines a row names: Fake is the one the queue asks, the others another model it may be switched to
    private val byName = mapOf(
        "Fake" to engine,
        "Claude" to Engine().apply { cacheKey = "claude" },
        "Backup" to Engine().apply { cacheKey = "backup" },
    )

    /** What a tap agrees to pay when it names [names], each engine as its payee. */
    private fun agreedTo(names: String?) = names?.split(BILLED_TOGETHER)
        ?.joinToString(BILLED_TOGETHER) { Spending.payee(byName.getValue(it)) }
        ?.let(::Payees)
    private val counted = CountedStorage()
    private val saved = Saved()
    private val specs = Specs()
    private val paused = MutableStateFlow(false)
    private var jobStarts = 0

    private var parallel = 1

    private fun queue(scope: CoroutineScope): TranslationQueue {
        specs.translator =
            ChapterTranslator(
                scope,
                counted.storage,
                FakeSpellings(),
                EchoedAnswers {
                    null
                },
                PaidRequests(),
            )
        return TranslationQueue(
            listOf(specs.subject(StoredType.NOVELS), specs.subject(StoredType.MANGA)),
            saved,
            paused,
            MutableStateFlow(false),
            scope,
            object : EngineSelection {
                override fun selected() = engine
            },
            payees = { roles ->
                engine.takeIf { EngineRole.TEXT in roles && it.chargesPerUse }?.let { Payees(Spending.payee(it)) }
            },
            isOn = { specs.on },
            settingsVersion = { specs.version },
            parallel = { parallel },
            wholeRun = wholes::get,
            counted.storage.taps,
            counted.storage::forgetSpent,
        ) {
            jobStarts++
        }
    }

    private fun TestScope.queue() = queue(this)

    // The last run of each chapter that ended whole and still stands
    private val wholes = mutableMapOf<ChapterKey, WholeRun>()

    // A run of [chapter] ends whole now, a merged copy's under its own series
    private fun endWhole(chapter: ChapterKey) {
        val series = if (chapter.chapterId >= 30) 101L else 1L
        wholes[chapter] = WholeRun(EntryId.of(chapter.type, series), Tap.tick())
    }

    private suspend fun TranslationQueue.finish(chapter: ChapterKey) {
        endWhole(chapter)
        finished(chapter)
    }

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

            engine.mostAtOnce shouldBe most
            queue.queued.value shouldBe emptyList()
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
        queue.wake(Replan.All)
        runCurrent()
        val startedWhileHeld = engine.requests.map { it.first().substringBefore('-') }.distinct()
        engine.gate?.complete(Unit)
        run.join()

        startedWhileHeld shouldBe listOf("10", "20")
    }

    /** Taken for a cancelled run, it went back to its place and the site was asked for it without end. */
    @Test
    fun `a chapter whose source times out fails once and the next one runs`() = runTest {
        var asked = 0
        // Bounded, so the fault fails this test rather than hanging it
        specs.beforePlan = { if (it.chapterId == 10L && ++asked < 5) withTimeout(1) { awaitCancellation() } }
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L, 20L to 2L))

        queue.run()

        asked shouldBe 1
        engine.requests.map { it.first().substringBefore('-') }.distinct() shouldBe listOf("20")
    }

    @Test
    fun `a free slot beside a failed chapter waits for work rather than spinning`() = runTest {
        parallel = 2
        saved.tasks = listOf(QueueEntry(1, 1, 99, 9, state = QueueState.Failed.of(TranslationResult.ErrorCode.UNKNOWN)))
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
    fun `a chapter taken out while running is gone from the saved queue at once`() = runTest {
        engine.gate = CompletableDeferred()
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        val run = launch { queue.run() }
        runCurrent()

        queue.dequeue(listOf(ChapterKey(StoredType.NOVELS, 10)))
        runCurrent()
        val savedNow = saved.tasks.map { it.chapterId }
        engine.gate?.complete(Unit)
        run.join()

        savedNow shouldBe emptyList<Long>()
    }

    @Test
    fun `a running chapter taken out and queued again carries on, each line sent once`() = runTest {
        engine.gate = CompletableDeferred()
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        val run = launch { queue.run() }
        runCurrent()

        queue.dequeue(listOf(ChapterKey(StoredType.NOVELS, 10)))
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        engine.gate?.complete(Unit)
        run.join()

        engine.requests.flatten() shouldBe listOf("10-1", "10-2", "10-3", "10-4")
        queue.queued.value shouldBe emptyList()
        queue.doneInRun.value shouldBe 1
    }

    @Test
    fun `a chapter held as nobody asked for it runs once a tap queues it again`() = runTest {
        engine.charges = true
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.run()

        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = true, agreed = agreedTo("Fake"))
        queue.run()

        engine.requests.shouldNotBeEmpty()
    }

    // Every chapter after it would be paid for with nowhere to keep it either; a free engine loses nothing by going on
    @ParameterizedTest(name = "charges {0}: {1} chapters asked, paused {2}")
    @CsvSource("true, 1, true", "false, 2, false")
    fun `a chapter that could not be stored pauses the queue only where the next would be paid for`(
        charges: Boolean,
        chapters: Int,
        pauses: Boolean,
    ) = runTest {
        engine.charges = charges
        counted.full = true
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L, 11L to 2L), tap = true, agreed = agreedTo("Fake"))

        queue.run()

        engine.requests.map { it.first().substringBefore('-') }.distinct().size shouldBe chapters
        paused.value shouldBe pauses
    }

    // A run marks the tap whose answer nothing could keep. Planned again under it, the chapter would be paid for twice
    @ParameterizedTest(name = "charges {0}, ended {1}: run {2} times, paused {3}")
    @CsvSource(
        "true, SettingsChanged, 1, true",
        "true, Stopped, 1, true",
        "false, SettingsChanged, 2, false",
    )
    fun `a chapter nothing could store is not paid for again as its settings change`(
        charges: Boolean,
        ended: String,
        runs: Int,
        pauses: Boolean,
    ) = runTest {
        engine.charges = charges
        var ran = 0
        specs.pages = { caller ->
            (caller.consent as Consent.Agreed).tap?.unstored = true
            specs.version++
            when {
                ++ran > 1 -> ChapterOutcome.Done
                ended == "Stopped" -> ChapterOutcome.Stopped
                else -> ChapterOutcome.SettingsChanged
            }
        }
        val queue = queue()
        queue.enqueue(EntryId.Manga(1), listOf(10L to 1L), tap = true, agreed = agreedTo("Fake"))

        queue.run()

        ran shouldBe runs
        paused.value shouldBe pauses
    }

    // Read again before each request, as a reader can run the chapter under the same tap meanwhile
    @ParameterizedTest(name = "{0}")
    @CsvSource("its translation deleted", "an answer nothing could keep", "nothing")
    fun `a chapter's run in the queue pays for nothing more once its tap ends`(meanwhile: String) = runTest {
        engine.charges = true
        val queue = queue()
        val paid = mutableListOf<Boolean>()
        specs.pages = { caller ->
            paid += caller.consent.mayPay(engine)
            when (meanwhile) {
                "its translation deleted" -> counted.storage.taps.allOver()
                "an answer nothing could keep" -> caller.consent.unstored()
            }
            paid += caller.consent.mayPay(engine)
            ChapterOutcome.Done
        }
        queue.enqueue(EntryId.Manga(1), listOf(10L to 1L), tap = true, agreed = agreedTo("Fake"))

        queue.run()

        paid shouldBe listOf(true, meanwhile == "nothing")
    }

    @Test
    fun `a chapter tapped again while nothing could store its answers runs again under that tap`() = runTest {
        engine.charges = true
        val queue = queue()
        suspend fun tap() =
            queue.enqueue(EntryId.Manga(1), listOf(10L to 1L), tap = true, agreed = agreedTo("Fake"))
        var ran = 0
        specs.pages = { caller ->
            if (++ran == 1) {
                caller.consent.unstored()
                tap()
                ChapterOutcome.Stopped
            } else {
                ChapterOutcome.Done
            }
        }
        tap()

        queue.run()

        Triple(ran, queue.failed.value, paused.value) shouldBe Triple(2, emptyList(), false)
    }

    @Test
    fun `a chapter a tap queued still counts as asked for once the app starts again`() = runTest {
        saved.tasks = listOf(QueueEntry(1, 1, 10, 1, asked = agreedTo("Fake")?.joined))
        val queue = queue()

        queue.restore()

        queue.asked.value.values.map { it.payees } shouldBe listOf(agreedTo("Fake"))
    }

    // A reader showing a queued chapter runs it under the queue's own tap. Only Retry or a queuing by a tap is another
    @ParameterizedTest(name = "then {0}: asked {1}")
    @CsvSource("nothing, false", "Retry, true", "queued by a tap, true", "queued by a download, false")
    fun `the queue pays nothing for a chapter a reader paid for with nowhere to keep it, until another tap`(
        then: String,
        asked: Boolean,
    ) = runTest {
        engine.charges = true
        paused.value = true
        val queue = queue()
        val chapter = listOf(10L to 1L)
        queue.enqueue(EntryId.Novel(1), chapter, tap = true, agreed = agreedTo("Fake"))
        queue.asked.value.values.single().tap.unstored = true
        queue.resume()

        queue.run()
        val state = queue.failed.value.single().state
        val (before, pauses) = engine.requests.size to paused.value
        queue.resume()
        when (then) {
            "Retry" -> queue.retry()
            "queued by a tap" -> queue.enqueue(EntryId.Novel(1), chapter, tap = true, agreed = agreedTo("Fake"))
            "queued by a download" -> queue.enqueue(EntryId.Novel(1), chapter)
        }
        queue.run()

        Triple(before, state, pauses) shouldBe
            Triple(0, QueueState.Failed.of(TranslationResult.ErrorCode.STORAGE_FAILED), true)
        engine.requests.isNotEmpty() shouldBe asked
    }

    // The next chapter would lose a request to the phone still full
    @Test
    fun `a chapter a reader paid for with nowhere to keep it pays for no chapter after it`() = runTest {
        engine.charges = true
        counted.full = true
        paused.value = true
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L, 11L to 2L), tap = true, agreed = agreedTo("Fake"))
        queue.asked.value.getValue(ChapterKey(StoredType.NOVELS, 10)).tap.unstored = true
        queue.resume()

        queue.run()

        (engine.requests to queue.queued.value.map { it.chapterId }) shouldBe (emptyList<List<String>>() to listOf(11L))
    }

    // The app killed after a reader's run spent the tap, its mark in memory alone
    @ParameterizedTest(name = "spent {0}: asked again {1}")
    @CsvSource("true, false", "false, true")
    fun `a chapter whose tap is spent waits for another once the app starts again`(
        spent: Boolean,
        asked: Boolean,
    ) = runTest {
        engine.charges = true
        paused.value = true
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = true, agreed = agreedTo("Fake"))
        advanceUntilIdle()
        if (spent) queue.asked.value.values.single().tap.unstored = true
        advanceUntilIdle()
        paused.value = false

        val again = queue()
        again.run()

        engine.requests.isNotEmpty() shouldBe asked
        again.queued.value.map { it.state } shouldBe
            listOf(QueueState.Held(HoldReason.CHARGES)).filterNot { asked }
    }

    @Test
    fun `a chapter that failed on a full phone can still be retried once the app starts again`() = runTest {
        engine.charges = true
        counted.full = true
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = true, agreed = agreedTo("Fake"))
        queue.run()
        advanceUntilIdle()
        val before = engine.requests.size
        counted.full = false
        paused.value = false

        val again = queue()
        again.retry()
        again.run()

        (engine.requests.size > before) shouldBe true
        again.failed.value shouldBe emptyList()
    }

    // Clear ends every tap, so the chapters the full phone kept waiting want one again
    @Test
    fun `a queue paused by a full phone pays for nothing after Clear until a tap, which pays once`() = runTest {
        engine.charges = true
        counted.full = true
        val queue = queue()
        val chapters = listOf(10L to 1L, 11L to 2L)
        queue.enqueue(EntryId.Novel(1), chapters, tap = true, agreed = agreedTo("Fake"))
        queue.run()
        val sent = engine.requests.size

        queue.endTaps()
        val _ = counted.storage.clear()
        counted.full = false
        queue.retry()
        queue.resume()
        queue.run()
        val afterClear = engine.requests.size
        val held = queue.queued.value.map { it.state }
        queue.enqueue(EntryId.Novel(1), chapters, tap = true, agreed = agreedTo("Fake"))
        queue.run()

        (sent to afterClear) shouldBe (1 to 1)
        held shouldBe List(2) { QueueState.Held(HoldReason.CHARGES) }
        // Two requests a chapter
        engine.requests.size shouldBe afterClear + 4
        (counted.kept > 0) shouldBe true
        queue.queued.value shouldBe emptyList()
    }

    // Planned past the hold, a chapter runs and leaves the queue; held, it stays queued with nothing sent. A tap agrees
    // to the engine it was asked about, none when nothing charged, and pays no other
    @ParameterizedTest(name = "{0}: on {1}, {2} charges, a tap agreed to {3}: held {4}")
    @CsvSource(
        "NOVELS, false, , Fake, true",
        "NOVELS, true, Fake, , true",
        "NOVELS, true, Fake, Fake, false",
        "NOVELS, true, Claude, Fake, true",
        "NOVELS, true, , , false",
        "MANGA, false, , Fake, true",
        "MANGA, true, Fake, , true",
        "MANGA, true, Fake, Fake, false",
        "MANGA, true, Claude, Fake, true",
        "MANGA, true, , , false",
        "MANGA, true, Fake, Fake + Backup, false",
    )
    fun `a queued chapter of either type is held while translation is off, or an engine charges unasked`(
        type: StoredType,
        on: Boolean,
        charging: String?,
        agreed: String?,
        held: Boolean,
    ) = runTest {
        specs.on = on
        val agreedPayees = agreedTo(agreed)
        engine.charges = charging != null
        charging?.let {
            engine.name = it
            engine.cacheKey = byName.getValue(it).cacheKey
        }
        var ran = false
        specs.pages = {
            ran = true
            ChapterOutcome.Done
        }
        val queue = queue()
        queue.enqueue(EntryId.of(type, 1), listOf(10L to 1L), tap = true, agreed = agreedPayees)

        queue.run()

        val sent = engine.requests.isNotEmpty() || ran
        (queue.queued.value.map { it.state is QueueState.Held } to sent) shouldBe
            (listOfNotNull(true.takeIf { held }) to !held)
    }

    // A key typed mid-chapter makes the engine charge: one no tap agreed to pay it for, a free tap included, stops at
    // its next request and waits, while one agreed for that engine goes on, as it would be planned again anyway
    @ParameterizedTest(name = "a tap {0}, agreed to {1}: requests {2}, held {3}")
    @CsvSource("false, , 1, true", "true, , 1, true", "true, Fake, 2, false")
    fun `an engine starting to charge mid-chapter stops a chapter no tap agreed to pay it for at its next request`(
        tap: Boolean,
        agreed: String?,
        requests: Int,
        held: Boolean,
    ) = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = tap, agreed = agreedTo(agreed))
        engine.onRequest = { engine.charges = true }

        queue.run()

        engine.requests.size shouldBe requests
        val heldForCharges = queue.queued.value.map { it.state == QueueState.Held(HoldReason.CHARGES) }
        heldForCharges shouldBe listOfNotNull(true.takeIf { held })
    }

    @Test
    fun `a wake plans held chapters again, never failed ones`() = runTest {
        saved.tasks = listOf(QueueEntry(1, 1, 99, 9, state = QueueState.Failed.of(TranslationResult.ErrorCode.UNKNOWN)))
        specs.waiting = true
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.run()

        specs.waiting = false
        queue.wake(Replan.All)
        queue.run()

        (
            engine.requests.flatten().map {
                it.substringBefore('-')
            }.distinct() to queue.failed.value.map { it.chapterId }
            )
            .shouldBe(listOf("10") to listOf(99L))
    }

    enum class WakeCase(val replan: Replan, val off: Boolean, val onAtWake: Boolean, val wakes: Boolean) {
        ITS_SERIES(Replan.Series(EntryId.Novel(1)), off = false, onAtWake = true, wakes = true),
        ANOTHER_SERIES(Replan.Series(EntryId.Novel(2)), off = false, onAtWake = true, wakes = false),
        ANOTHER_TYPE(Replan.Type(StoredType.MANGA), off = false, onAtWake = true, wakes = false),
        OFF_STILL_OFF(Replan.All, off = true, onAtWake = false, wakes = false),
        OFF_SWITCHED_ON(Replan.All, off = true, onAtWake = true, wakes = true),
    }

    // A wake that frees a held chapter starts a job for it; one that reaches none, or only a chapter still off, does not
    @ParameterizedTest(name = "{0}")
    @EnumSource(WakeCase::class)
    fun `a wake plans again only the held chapters it reaches`(case: WakeCase) = runTest {
        specs.on = !case.off
        specs.heldFor = setOf(10L)
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.run()
        val before = jobStarts

        specs.on = case.onAtWake
        queue.wake(case.replan)

        (jobStarts - before) shouldBe if (case.wakes) 1 else 0
    }

    @Test
    fun `the run ends only once the tasks it was started for are done`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))

        queue.run()

        engine.requests.size shouldBe 2
        queue.queued.value shouldBe emptyList()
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

        engine.requests shouldBe emptyList()
        jobStarts shouldBe 0
        paused.value shouldBe true
    }

    // A reader finished it while it waited: a change since, or an Undo, is no new tap on it
    @ParameterizedTest(name = "a {0} chapter, cleared and put back meanwhile {1}")
    @CsvSource("NOVELS, false", "NOVELS, true", "MANGA, false", "MANGA, true")
    fun `a queued chapter translated whole elsewhere waits for a new tap to be paid for again`(
        type: StoredType,
        undone: Boolean,
    ) = runTest {
        answering(false, false, false)
        val queue = queue()
        queue.tapOn(type, 10)
        if (undone) queue.clear()
        queue.finish(ChapterKey(type, 10))
        if (undone) queue.undoClear()

        queue.run()

        engine.requests shouldBe emptyList()
        queue.queued.value.map { it.state } shouldBe listOf(QueueState.Held(HoldReason.CHARGES))

        queue.tapOn(type, 10)
        queue.run()

        queue.queued.value shouldBe emptyList()
        engine.requests.isEmpty() shouldBe false
    }

    // Read from what is kept alone, a chapter kept whole is done, and one short of that is held for a tap as before
    @ParameterizedTest(name = "recorded finished {0}, kept whole {1}: held {2}")
    @CsvSource("true, true, false", "true, false, true", "false, true, true")
    fun `a chapter finished before leaves the queue unpaid`(
        finished: Boolean,
        whole: Boolean,
        held: Boolean,
    ) = runTest {
        val queue = queue()
        val manga = mutableListOf<Consent>()
        specs.pages = { caller ->
            manga += caller.consent
            if (whole) ChapterOutcome.Done else ChapterOutcome.Stopped
        }
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.run()
        engine.requests.clear()
        engine.charges = true
        specs.finished = finished
        if (!whole) specs.unitWord = "new"
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.enqueue(EntryId.Manga(1), listOf(10L to 1L))

        queue.run()

        engine.requests shouldBe emptyList()
        manga shouldBe List(if (finished) 1 else 0) { Consent.KeptOnly }
        queue.queued.value.map { it.state } shouldBe List(if (held) 2 else 0) { QueueState.Held(HoldReason.CHARGES) }
    }

    // Whatever stopped its engine, or what it charges, a chapter kept whole has nothing left to wait for
    @ParameterizedTest(name = "recorded finished {0}, read whole {1}: held {2}")
    @CsvSource("true, true, false", "true, false, true", "false, true, true")
    fun `a chapter no engine can translate now leaves the queue only where it is kept whole`(
        finished: Boolean,
        whole: Boolean,
        held: Boolean,
    ) = runTest {
        val queue = queue()
        val consents = mutableListOf<Consent>()
        specs.pages = { caller ->
            consents += caller.consent
            if (whole) ChapterOutcome.Done else ChapterOutcome.Stopped
        }
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.run()
        engine.requests.clear()
        specs.finished = finished
        specs.unready = TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE)
        if (!whole) specs.unitWord = "new"
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = true)
        queue.enqueue(EntryId.Manga(1), listOf(10L to 1L), tap = true)

        queue.run()

        engine.requests shouldBe emptyList()
        consents shouldBe List(if (finished) 1 else 0) { Consent.KeptOnly }
        queue.queued.value.map { it.state } shouldBe List(if (held) 2 else 0) { QueueState.Held(HoldReason.SETUP) }
    }

    @Test
    fun `a chapter read from what is kept as its engine stops charging is translated, not held`() = runTest {
        val queue = queue()
        engine.charges = true
        specs.finished = true
        val consents = mutableListOf<Boolean>()
        specs.pages = { caller ->
            consents += caller.consent.mayPay(engine)
            engine.charges = false
            specs.version++
            if (consents.last()) ChapterOutcome.Done else ChapterOutcome.Stopped
        }
        queue.enqueue(EntryId.Manga(1), listOf(10L to 1L))

        queue.run()

        consents shouldBe listOf(false, true)
        queue.queued.value shouldBe emptyList()
    }

    // Pays the engine once for each of [answers], cut off or whole, whichever way its type asks: a novel through its
    // job, a manga chapter as its pages do
    private fun answering(vararg answers: Boolean): MutableList<Boolean> {
        engine.charges = true
        engine.failure = TranslationResult.ErrorCode.CUT_OFF
        val left = answers.toMutableList()
        engine.onRequest = { engine.fail = left.removeFirst() }
        specs.pages = { caller ->
            engine.requests += listOf("page")
            val cutOff = left.removeFirst()
            caller.consent.record.run { if (cutOff) cutOff(engine) else whole(engine) }
            if (cutOff) ChapterOutcome.Failed(TranslationResult.ErrorCode.CUT_OFF) else ChapterOutcome.Done
        }
        return left
    }

    private suspend fun TranslationQueue.tapOn(type: StoredType, vararg chapters: Long) =
        enqueue(EntryId.of(type, 1), chapters.map { it to it }, tap = true, agreed = agreedTo("Fake"))

    // Each chapter has a tap of its own, so none of them reaches its own stop
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an engine cut off in two chapters in a row pauses the queue, which says why until it is resumed`(
        type: StoredType,
    ) = runTest {
        answering(true, true)
        val queue = queue()
        queue.tapOn(type, 10, 11, 12)

        queue.run()

        engine.requests.size shouldBe 2
        queue.failed.value.map { it.chapterId } shouldBe listOf(10L, 11L)
        queue.queued.value.map { it.chapterId } shouldBe listOf(12L)
        queue.stoppedRunaway.first() shouldBe true

        queue.resume()

        paused.value shouldBe false
        queue.stoppedRunaway.first() shouldBe false
    }

    // Its own tap counts one cut-off alone, so only the queue's count says the engine is stopped
    @Test
    fun `a manga chapter whose cut-off paused the queue pays the engine for no page after it`() = runTest {
        engine.charges = true
        var chapters = 0
        var askedAfter = 0
        specs.pages = { caller ->
            val record = caller.consent.record
            record.cutOff(engine)
            if (++chapters == 2) {
                repeat(3) {
                    askedAfter += listOf(record, record.ofImages())
                        .count { caller.wanted() && caller.consent.mayPay(engine) && it.refusal(engine) == null }
                    // As a request already out may be answered, which starts nothing again
                    record.whole(engine)
                }
            }
            ChapterOutcome.Failed(TranslationResult.ErrorCode.CUT_OFF)
        }
        val queue = queue()
        queue.tapOn(StoredType.MANGA, 10, 11, 12)

        queue.run()

        (chapters to askedAfter) shouldBe (2 to 0)
    }

    // As the tap's own count goes: a whole answer between two is no runaway, and a resume starts the count again
    @ParameterizedTest(name = "resumed between: {0}")
    @ValueSource(booleans = [false, true])
    fun `an engine cut off now and then does not pause the queue`(resumed: Boolean) = runTest {
        if (resumed) answering(true, true, true) else answering(true, false, true)
        val queue = queue()
        queue.tapOn(StoredType.MANGA, 10, 11, 12)

        queue.run()
        if (resumed) {
            queue.resume()
            queue.run()
        }

        engine.requests.size shouldBe 3
        paused.value shouldBe false
    }

    // Its engine is asked nothing more for it, so its backup may finish it; another chapter would pay under its own tap
    @Test
    fun `the chapter an engine ran away on goes on to its end, and one beside it stops`() = runTest {
        engine.charges = true
        parallel = 2
        val ranAway = CompletableDeferred<Unit>()
        val wanted = mutableMapOf<String, Boolean>()
        var chapters = 0
        specs.pages = { caller ->
            if (chapters++ == 0) {
                repeat(2) { caller.consent.record.cutOff(engine) }
                ranAway.complete(Unit)
                wanted["ran away"] = caller.wanted()
                ChapterOutcome.Done
            } else {
                ranAway.await()
                wanted["beside"] = caller.wanted()
                ChapterOutcome.Stopped
            }
        }
        val queue = queue()
        queue.tapOn(StoredType.MANGA, 10, 11)

        queue.run()

        wanted shouldBe mapOf("ran away" to true, "beside" to false)
        queue.queued.value.map { it.chapterId } shouldBe listOf(11L)
    }

    // Paused by the user before the second cut-off lands, it was not the engine that paused it
    @ParameterizedTest(name = "the user pauses first: {0}")
    @ValueSource(booleans = [false, true])
    fun `the user's own pause stops the chapter an engine ran away on too`(first: Boolean) = runTest {
        engine.charges = true
        val wanted = mutableListOf<Boolean>()
        val queue = queue()
        specs.pages = { caller ->
            if (first) queue.pause()
            repeat(2) { caller.consent.record.cutOff(engine) }
            if (!first) queue.pause()
            wanted += caller.wanted()
            ChapterOutcome.Stopped
        }
        queue.tapOn(StoredType.MANGA, 10)

        queue.run()

        wanted shouldBe listOf(false)
        queue.stoppedRunaway.first() shouldBe !first
    }

    @Test
    fun `a resume starts the job again`() = runTest {
        val queue = queue()
        queue.pause()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))

        queue.resume()

        jobStarts shouldBe 1
        paused.value shouldBe false
    }

    @Test
    fun `a pause mid-chapter ends the run and keeps the chapter queued`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        engine.onRequest = { queue.pause() }

        queue.run()

        engine.requests.size shouldBe 1
        queue.queued.value.map { it.chapterId } shouldBe listOf(10L)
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
            if (pause) ChapterOutcome.Stopped else ChapterOutcome.Done
        }

        queue.run()

        queue.queued.value.size shouldBe left
    }

    @Test
    fun `a manga chapter whose pages left the device leaves the queue uncounted`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Manga(1), listOf(10L to 1L))
        specs.pages = { ChapterOutcome.Gone }

        queue.run()

        queue.queued.value.size shouldBe 0
        queue.doneInRun.value shouldBe 0
    }

    @Test
    fun `a job stopped at the time limit before its run pauses the queue`() = runTest {
        val queue = queue()

        queue.onRunStopped(atTimeLimit = true, ran = false)

        paused.value shouldBe true
    }

    // WorkManager starts a job the system stopped again at once, while the stopped one may still be ending a page
    @ParameterizedTest(name = "at the time limit {0}: {1} chapters left")
    @CsvSource("false, 0", "true, 1")
    fun `a run the system stops leaves the queue to the rerun waiting for it, unless its time ran out`(
        atLimit: Boolean,
        left: Int,
    ) =
        runTest {
            val queue = queue()
            queue.enqueue(EntryId.Manga(1), listOf(10L to 1L, 20L to 2L))
            val ending = CompletableDeferred<Unit>()
            var ran = 0
            specs.pages = {
                if (ran++ == 0) withContext(NonCancellable) { ending.await() }
                ChapterOutcome.Done
            }
            val stopped = launch { queue.run { atLimit } }
            runCurrent()
            stopped.cancel()

            val rerun = launch { queue.run() }
            runCurrent()
            ending.complete(Unit)
            rerun.join()

            queue.queued.value.size shouldBe left
            paused.value shouldBe atLimit
        }

    @Test
    fun `a rerun stopped at the time limit while it waits for the first pauses the queue`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Manga(1), listOf(10L to 1L, 20L to 2L))
        val ending = CompletableDeferred<Unit>()
        specs.pages = {
            withContext(NonCancellable) { ending.await() }
            ChapterOutcome.Done
        }
        val stopped = launch { queue.run() }
        runCurrent()
        stopped.cancel()

        val rerun = launch { queue.run { true } }
        runCurrent()
        rerun.cancel()
        runCurrent()
        val pausedWaiting = paused.value
        queue.resume()
        val next = launch { queue.run() }
        runCurrent()
        ending.complete(Unit)
        next.join()

        pausedWaiting shouldBe true
        // Only the run that held the runner lets it go, so the next waits its turn and takes the rest
        queue.queued.value.size shouldBe 0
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

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a setting that decides none of a running chapter's answers leaves it running`(type: StoredType) = runTest {
        val queue = queue()
        specs.pages = { caller ->
            specs.version++
            caller.held()
            if (caller.wanted()) ChapterOutcome.Done else ChapterOutcome.Stopped
        }
        engine.onRequest = { specs.version++ }
        queue.enqueue(EntryId.of(type, 1), listOf(10L to 1L))

        queue.run()

        specs.runs shouldBe 1
        queue.doneInRun.value shouldBe 1
    }

    // Asked under the old key, a line would be paid for again under the new one
    @Test
    fun `nothing is sent for a running chapter while a change of settings is checked`() = runTest {
        specs.planningAgain = CompletableDeferred()
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        engine.onRequest = {
            if (it == 1) {
                specs.target = "de"
                specs.version++
            }
        }
        val run = launch { queue.run() }
        runCurrent()
        val sentMeanwhile = engine.requests.size

        specs.planningAgain?.complete(Unit)
        run.join()

        sentMeanwhile shouldBe 1
        engine.requests.size shouldBe 3
    }

    // The engine that failed is no longer the one asked
    @Test
    fun `a chapter whose request fails as its engine is changed is planned again under the new one`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        engine.onRequest = {
            engine.fail = it == 1
            if (it == 1) {
                specs.target = "de"
                specs.version++
            }
        }

        queue.run()

        queue.failed.value shouldBe emptyList()
        queue.doneInRun.value shouldBe 1
    }

    @Test
    fun `switching translation off mid-chapter holds the chapter before its next request`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        engine.onRequest = {
            specs.on = false
            specs.version++
        }

        queue.run()

        engine.requests.size shouldBe 1
        queue.queued.value.map { it.state } shouldBe listOf(QueueState.Held(HoldReason.OFF))
    }

    @Test
    fun `a chapter taken out of the queue mid-chapter stops at its next chunk`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        engine.onRequest = { launch { queue.dequeue(listOf(ChapterKey(StoredType.NOVELS, 10L))) } }

        queue.run()

        engine.requests.size shouldBe 1
    }

    @Test
    fun `a cleared queue comes back in its order, with its failures, holds and what was agreed, ahead of later ones`() =
        runTest {
            saved.tasks = listOf(QueueEntry(1, 1, 30, 3, state = QueueState.Failed.of(NETWORK_ERROR)))
            specs.heldFor = setOf(20L)
            val queue = queue()
            queue.enqueue(EntryId.Novel(1), listOf(20L to 2L), tap = true, agreed = agreedTo("Fake"))
            queue.run()
            queue.enqueue(EntryId.Manga(1), listOf(10L to 1L))
            val queued = queue.queued.value
            val failed = queue.failed.value

            queue.clear()
            val left = queue.queued.value + queue.failed.value
            queue.enqueue(EntryId.Novel(1), listOf(40L to 4L))
            queue.undoClear()

            left shouldBe emptyList()
            queue.queued.value.dropLast(1) shouldBe queued
            queue.queued.value.last().chapterId shouldBe 40L
            queue.failed.value shouldBe failed
        }

    enum class UndoneClear(
        val atRequest: Int,
        val then: suspend (TranslationQueue) -> Unit,
        val backInQueue: List<Long>,
    ) {
        WHILE_STILL_STOPPING(1, { it.undoClear() }, emptyList()),
        ONCE_STOPPED_SHORT(1, {}, listOf(10L)),
        ONCE_IT_FINISHED(2, {}, emptyList()),
    }

    // Two requests translate the chapter, and Clear lands while one of them is out
    @ParameterizedTest(name = "{0}")
    @EnumSource(UndoneClear::class)
    fun `a chapter being translated when the queue is cleared is never paid for twice by Undo`(case: UndoneClear) =
        runTest {
            engine.charges = true
            val queue = queue()
            queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = true, agreed = agreedTo("Fake"))
            val clears = mapOf<Int, suspend () -> Unit>(
                case.atRequest to {
                    queue.clear()
                    case.then(queue)
                },
            )
            engine.onRequest = { launch { clears[it]?.invoke() } }
            queue.run()

            queue.undoClear()
            val back = queue.queued.value.map { it.chapterId }
            queue.run()

            back shouldBe case.backInQueue
            engine.requests.flatten() shouldBe listOf("10-1", "10-2", "10-3", "10-4")
            queue.queued.value shouldBe emptyList()
        }

    enum class SinceClear(val change: suspend (TranslationQueue) -> Unit, val back: List<Long>) {
        CLEARED_AGAIN({ it.clear() }, listOf(10L)),
        TAKEN_OFF_FOR_GOOD({ it.dequeue(listOf(ChapterKey(StoredType.NOVELS, 10L))) }, emptyList()),
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(SinceClear::class)
    fun `Undo brings back what the last clear took, less a chapter taken off since`(case: SinceClear) = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.clear()

        case.change(queue)
        queue.undoClear()

        queue.queued.value.map { it.chapterId } shouldBe case.back
    }

    // A model that lands between Clear and Undo wakes nothing again, so the chapter must not come back held for it
    @Test
    fun `a chapter held when cleared is planned again if a wake reached it before the Undo`() = runTest {
        specs.heldFor = setOf(10L)
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.run()
        queue.clear()
        specs.heldFor = emptySet()
        queue.wake(Replan.All)

        queue.undoClear()
        queue.run()

        engine.requests.size shouldBe 2
    }

    // Clear translations deletes what a tap paid for, so a chapter still in the queue asks again before it is paid for
    @ParameterizedTest(name = "a chapter {0}: requests {1}, then a new tap: {2}")
    @CsvSource(
        "waiting, 0, 2",
        "held, 0, 2",
        "failed, 1, 3",
        "taken off and put back, 0, 2",
        "being translated, 1, 2",
    )
    fun `ending every tap leaves each chapter queued and waiting for a new one`(
        chapter: String,
        requests: Int,
        afterATap: Int,
    ) = runTest {
        engine.charges = true
        val queue = queue()
        val tap = suspend {
            queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = true, agreed = agreedTo("Fake"))
        }
        val _ = tap()
        when (chapter) {
            "held" -> {
                specs.heldFor = setOf(10L)
                queue.run()
                specs.heldFor = emptySet()
            }
            "failed" -> {
                engine.fail = true
                queue.run()
                engine.fail = false
            }
            "taken off and put back" -> queue.clear()
            "being translated" -> engine.onRequest = { if (it == 1) launch { queue.endTaps() } }
        }
        if (chapter != "being translated") queue.endTaps()
        queue.undoClear()
        queue.retry()
        queue.wake(Replan.All)

        queue.run()
        val sent = engine.requests.size
        val left = queue.queued.value.map { it.state }
        val _ = tap()
        queue.run()

        (sent to left) shouldBe (requests to listOf(QueueState.Held(HoldReason.CHARGES)))
        (engine.requests.size to queue.queued.value) shouldBe (afterATap to emptyList<QueueEntry>())
    }

    // Two requests a chapter, the one numbered [out] on its way as the translation is deleted. A free engine goes on by
    // itself where the chapter is still queued
    @ParameterizedTest(name = "{0}, charges {1}, out {2}, tapped again {3}: sent {4}, dropped {5}, left {6}")
    @CsvSource(
        "Clear, true, 1, false, 1, 1, 1",
        "Clear, true, 1, true, 3, 1, 0",
        "Clear, true, 2, false, 2, 1, 1",
        "Clear, true, 2, true, 4, 1, 0",
        "Delete, true, 1, false, 1, 1, 0",
        "Delete, true, 1, true, 3, 1, 0",
        "Clear, false, 1, false, 3, 1, 0",
        "Clear, false, 2, false, 4, 1, 0",
    )
    fun `a queued chapter whose translation is deleted as it runs is paid for again only by a tap made since`(
        ended: String,
        charges: Boolean,
        out: Int,
        again: Boolean,
        sent: Int,
        dropped: Int,
        left: Int,
    ) = runTest {
        engine.charges = charges
        // Lines with no letters would count as answered
        specs.unitWord = "가"
        val queue = queue()
        val tap = suspend {
            val _ = queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = true, agreed = agreedTo("Fake"))
        }
        tap()
        engine.onRequest = { if (it == out) engine.gate = CompletableDeferred() }
        val run = launch { queue.run() }
        runCurrent()

        if (ended == "Clear") {
            queue.endTaps()
            val _ = counted.storage.clear()
        } else {
            val chapter = specs.specFor(queue.queued.value.single()).chapter
            queue.dequeue(listOf(chapter.key))
            val _ = counted.storage.forget(listOf(chapter)) { specs.translator.stop { it.key == chapter.key } }
        }
        if (again) tap()
        engine.gate!!.complete(Unit)
        run.join()

        // Each request carries two lines
        Triple(engine.requests.size, engine.requests.size - counted.kept / 2, queue.queued.value.size) shouldBe
            Triple(sent, dropped, left)
        queue.failed.value shouldBe emptyList()
    }

    // The run planned before keeps nothing, so a tap made since must pay for the next plan alone, and it is no failure
    @ParameterizedTest(name = "{0}, charges {1}")
    @CsvSource("Delete, true", "Delete, false", "Translate again, true", "Translate again, false")
    fun `a queued chapter ended and tapped again while it is planned pays for no answer the storage drops`(
        verb: String,
        charges: Boolean,
    ) =
        runTest {
            engine.charges = charges
            specs.unitWord = "가"
            val planning = CompletableDeferred<Unit>().also { specs.planning = it }
            val queue = queue()
            val tap = suspend {
                val _ = queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = true, agreed = agreedTo("Fake"))
            }
            tap()
            val run = launch { queue.run() }
            runCurrent()

            val chapter = specs.specFor(queue.queued.value.single()).chapter
            val stop = { specs.translator.stop { it.key == chapter.key } }
            if (verb == "Delete") {
                queue.dequeue(listOf(chapter.key))
                val _ = counted.storage.forget(listOf(chapter), stop = stop)
            } else {
                counted.storage.renew(listOf(chapter), "en", stop = stop)
            }
            tap()
            planning.complete(Unit)
            run.join()

            (engine.requests.size to counted.kept / 2) shouldBe (2 to 2)
            (queue.queued.value + queue.failed.value) shouldBe emptyList()
        }

    enum class Outcome(val done: Int, val arrange: TranslationQueueTest.(TestScope, TranslationQueue) -> Unit) {
        TRANSLATED(1, { _, _ -> }),
        REMOVED(0, { scope, queue ->
            engine.onRequest = { scope.launch { queue.dequeue(listOf(ChapterKey(StoredType.NOVELS, 10L))) } }
        }),
        CLEARED(0, { scope, queue -> engine.onRequest = { scope.launch { queue.clear() } } }),

        // Taken off during its last request, so its run ends translated but it no longer counts
        REMOVED_AT_ITS_LAST_REQUEST(0, { scope, queue ->
            val removedAt = mapOf(2 to listOf(ChapterKey(StoredType.NOVELS, 10L)))
            engine.onRequest = { scope.launch { queue.dequeue(removedAt[it].orEmpty()) } }
        }),
        GONE(0, { _, _ -> specs.gone = true }),
        FAILED(0, { _, _ -> engine.fail = true }),
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Outcome::class)
    fun `a run counts as done only the chapters it translated`(outcome: Outcome) = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        outcome.arrange(this@TranslationQueueTest, this, queue)

        queue.run()

        queue.doneInRun.value shouldBe outcome.done
    }

    enum class TryAgain(val ask: suspend (TranslationQueue) -> Unit) {
        RETRY({ it.retry() }),
        QUEUED_AGAIN({ it.enqueue(EntryId.Novel(1), listOf(10L to 1L)) }),
    }

    enum class AskedCase(val agreed: String?, val after: suspend (TranslationQueue) -> Unit) {
        QUEUED_BY_A_TAP("Fake", {}),
        QUEUED_WITHOUT_ONE(null, {}),
        FAILED("Fake", { it.run() }),
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(AskedCase::class)
    fun `a chapter counts as asked for while the queue holds it as a tap queued it`(case: AskedCase) = runTest {
        engine.fail = true
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = true, agreed = agreedTo(case.agreed))

        case.after(queue)

        queue.asked.value.mapValues { it.value.payees } shouldBe if (case == AskedCase.QUEUED_BY_A_TAP) {
            mapOf(ChapterKey(StoredType.NOVELS, 10L) to agreedTo("Fake"))
        } else {
            emptyMap()
        }
    }

    @ParameterizedTest(name = "tried again by {0}")
    @EnumSource(TryAgain::class)
    fun `a chapter that failed stays listed with why, and is tried again only when asked`(how: TryAgain) = runTest {
        engine.fail = true
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.run()
        runCurrent()
        val kept = queue.failed.value.map { it.state } to saved.tasks.map { it.state }
        val stillQueued = queue.queued.value.size
        queue.run()

        engine.fail = false
        how.ask(queue)
        queue.run()

        val failedOnce = QueueState.Failed.of(TranslationResult.ErrorCode.UNKNOWN)
        kept.first shouldBe listOf(failedOnce)
        kept.second shouldBe listOf(failedOnce)
        stillQueued shouldBe 0
        engine.requests.size shouldBe 3
        queue.failed.value.shouldBeEmpty()
    }

    @ParameterizedTest(name = "{0}, engine charges {1}: {2} requests")
    // An answer no unit can be matched to is asked again by the request path itself, a unit at a time (the chapter's
    // first chunk, then its two units alone, ending it failed), never again by the queue
    @CsvSource(
        "NETWORK_ERROR, false, 2",
        "SERVICE_UNAVAILABLE, false, 2",
        "NETWORK_ERROR, true, 1",
        "BAD_ANSWER, false, 3",
    )
    fun `only a network fault on an engine that does not charge is tried once more on its own`(
        code: TranslationResult.ErrorCode,
        charging: Boolean,
        requests: Int,
    ) = runTest {
        engine.fail = true
        engine.failure = code
        engine.charges = charging
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = true, agreed = agreedTo("Fake"))

        queue.run()

        engine.requests.size shouldBe requests
        queue.failed.value.size shouldBe 1
    }

    @ParameterizedTest(name = "engine said {0}, partly blank {1}: {2} runs, listed for {3}")
    @CsvSource(", false, 1, ", "NETWORK_ERROR, false, 2, NETWORK_ERROR", "NETWORK_ERROR, true, 2, ")
    fun `a manga chapter with pages left untranslated stays failed, for the reason its reader gives`(
        error: TranslationResult.ErrorCode?,
        partlyBlank: Boolean,
        runs: Int,
        listed: TranslationResult.ErrorCode?,
    ) = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Manga(1), listOf(10L to 1L))
        var ran = 0
        specs.pages = {
            ran++
            ChapterOutcome.Failed(error, partlyBlank)
        }

        queue.run()

        ran shouldBe runs
        queue.failed.value.map { it.state } shouldBe listOf(QueueState.Failed.of(listed))
    }

    @Test
    fun `a chapter the engine left partly unanswered stays listed as failed`() = runTest {
        specs.unitWord = "line "
        engine.blanks = setOf("line 10-2")
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))

        queue.run()

        queue.failed.value.map { it.state } shouldBe listOf(QueueState.Failed.of(null))
    }

    @Test
    fun `a failure saved under a code this version does not know reads as unknown`() {
        QueueState.Failed("GONE_SINCE").code shouldBe TranslationResult.ErrorCode.UNKNOWN
    }

    @Test
    fun `a run counts only the chapters that failed during it, not ones saved or failed in an earlier run`() = runTest {
        saved.tasks = listOf(QueueEntry(1, 1, 9, 0, state = QueueState.Failed.of(TranslationResult.ErrorCode.UNKNOWN)))
        engine.fail = true
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.run()
        queue.enqueue(EntryId.Novel(1), listOf(20L to 2L))

        queue.run()

        queue.lastRunEnd() shouldBe RunEnd.Failed(1, canRetry = true)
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

    @Test
    fun `a run cancelled while it waits for the queue lets a later run translate`() = runTest {
        saved.tasks = listOf(QueueEntry(1, 1, 10, 1))
        saved.loading = CompletableDeferred()
        val queue = queue()
        val loading = launch { queue.restore() }
        val waiting = launch { queue.run() }
        runCurrent()
        waiting.cancel()
        saved.loading?.complete(Unit)
        loading.join()

        queue.run()

        queue.queued.value shouldBe emptyList()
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

        engine.requests.size shouldBe 3
        queue.queued.value shouldBe emptyList()
    }

    @Test
    fun `a chapter waiting for its language model is kept, and runs at the next wake`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        specs.waiting = true
        queue.run()

        specs.waiting = false
        queue.wake(Replan.All)
        queue.run()

        engine.requests.size shouldBe 2
        queue.queued.value shouldBe emptyList()
    }

    @ParameterizedTest(name = "saved {0}, paused {1}, on {2}: jobs started {3}")
    @CsvSource("queued, false, true, 1", "queued, true, true, 0", "failed, false, true, 0", "queued, false, false, 0")
    fun `a saved queue is shown once restored, and starts a job for what it still holds to translate`(
        state: String,
        isPaused: Boolean,
        isOn: Boolean,
        starts: Int,
    ) = runTest {
        specs.on = isOn
        val entry = QueueEntry(1, 1, 10, 1)
        val failed = entry.copy(state = QueueState.Failed.of(TranslationResult.ErrorCode.UNKNOWN))
        saved.tasks = listOf(mapOf("queued" to entry, "failed" to failed).getValue(state))
        paused.value = isPaused
        val queue = queue()

        queue.restore()

        (queue.queued.value.map { it.chapterId } + queue.failed.value.map { it.chapterId }) shouldBe listOf(10L)
        jobStarts shouldBe starts
    }

    @Test
    fun `an edit made while a save is still writing is saved after it, never overtaken by it`() = runTest {
        val queue = queue()
        val slow = CompletableDeferred<Unit>()
        saved.held = slow
        queue.enqueue(EntryId.Novel(1), listOf(10L to 10L))
        runCurrent()
        saved.held = null

        queue.enqueue(EntryId.Novel(1), listOf(20L to 20L))
        runCurrent()
        slow.complete(Unit)
        runCurrent()

        saved.tasks.map { it.chapterId } shouldBe listOf(10L, 20L)
    }

    @Test
    fun `edits made together write the saved queue once`() = runTest {
        val queue = queue()

        listOf(10L, 20L, 30L).forEach { queue.enqueue(EntryId.Novel(1), listOf(it to it)) }
        runCurrent()

        saved.saves shouldBe 1
        saved.tasks.size shouldBe 3
    }

    @Test
    fun `a chapter already queued is not queued twice`() = runTest {
        val queue = queue()

        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        val second = queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))

        second shouldBe 0
        queue.queued.value.size shouldBe 1
        engine.requests.shouldBeEmpty()
    }

    @Test
    fun `a saved queue keeps a chapter's failure, and loads a running or held one as queued`(@TempDir dir: File) =
        runTest {
            val file = TranslationQueueFile(mockk { every { filesDir } returns dir })
            val failed = QueueEntry(1, 5, 10, 2, StoredType.MANGA, asked = "Fake", state = QueueState.Failed.of(null))
            saved.tasks = listOf(
                failed,
                QueueEntry(2, 5, 11, 3, state = QueueState.Running(1)),
                QueueEntry(3, 5, 12, 4, state = QueueState.Held(HoldReason.CHARGES)),
            )
            val queue = queue()

            queue.enqueue(EntryId.Novel(5), listOf(13L to 5L))
            runCurrent()
            file.save(saved.tasks)

            val loaded = file.load()!!
            loaded.first() shouldBe failed
            loaded.drop(1).map { it.state } shouldBe List(3) { QueueState.Queued }
        }

    // Read as empty, the next save would replace every chapter the file holds
    @Test
    fun `a saved queue that cannot be read is never saved over, says so, and its chapters join the edits meanwhile`() =
        runTest {
            saved.tasks = listOf(QueueEntry(1, 1, 99, 9, state = QueueState.Failed.of(null)))
            saved.unreadable = true
            val queue = queue()

            queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
            runCurrent()
            val whileUnreadable = saved.saves
            val shownUnsaved = queue.notSaved.value
            saved.unreadable = false
            queue.enqueue(EntryId.Novel(1), listOf(20L to 2L))
            runCurrent()

            (whileUnreadable to shownUnsaved) shouldBe (0 to true)
            saved.tasks.map { it.chapterId }.sorted() shouldBe listOf(10L, 20L, 99L)
            queue.notSaved.value shouldBe false
        }

    // Logged and dropped, a failed save left the queue unsaved with nothing showing it or trying again
    @Test
    fun `a save that fails is tried again later, and the queue says so meanwhile`() = runTest {
        saved.failsSaves = true
        val queue = queue()

        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        runCurrent()
        val shown = queue.notSaved.value
        saved.failsSaves = false
        advanceTimeBy(6.seconds)

        (shown to queue.notSaved.value) shouldBe (true to false)
        saved.tasks.map { it.chapterId } shouldBe listOf(10L)
    }

    /** What the disk does as the taps are ended, and what the saved queue then is. */
    enum class Disk(val writes: Boolean, val drops: Boolean, val safe: Boolean, val left: Int) {
        WORKS(true, true, true, 1),
        FULL(false, true, true, 0),
        BROKEN(false, false, false, 1),
    }

    // The app killed right after, before the queue's own saving ran: what the disk holds is all the next start reads
    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("killedAfter")
    fun `a tap ended by Clear or Delete charges for nothing once the app is killed and started again`(
        verb: String,
        disk: Disk,
    ) = runTest {
        engine.charges = true
        specs.unitWord = "가"
        saved.tasks = listOf(QueueEntry(1, 1, 10, 1, asked = agreedTo("Fake")?.joined))
        val killed = CoroutineScope(StandardTestDispatcher(TestCoroutineScheduler()))
        val before = queue(killed)
        before.restore()
        saved.failsSaves = !disk.writes
        saved.failsDrops = !disk.drops

        if (verb == "Clear") before.endTaps() else before.dequeue(listOf(ChapterKey(StoredType.NOVELS, 10)))
        val safe = before.saveNow()
        val left = saved.tasks.size
        if (safe) queue().run()

        safe shouldBe disk.safe
        left shouldBe if (verb == "Delete" && disk.safe) 0 else disk.left
        engine.requests.size shouldBe 0
    }

    // A full disk is tried again only minutes later, which Clear translations must not wait for
    @Test
    fun `saving at once waits for no later try of a save that failed`() = runTest {
        saved.failsSaves = true
        val queue = queue(backgroundScope)
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        advanceTimeBy(3.minutes)
        val from = testScheduler.currentTime

        val _ = queue.saveNow()

        testScheduler.currentTime shouldBe from
    }

    // Overtaken by a save already on its way, the disk would hold the taps again
    @Test
    fun `saving at once waits for the save already on its way, and lands after it`() = runTest {
        engine.charges = true
        val queue = queue()
        val slow = CompletableDeferred<Unit>().also { saved.held = it }
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = true, agreed = agreedTo("Fake"))
        runCurrent()
        saved.held = null

        queue.endTaps()
        val now = async { queue.saveNow() }
        runCurrent()
        slow.complete(Unit)
        val _ = now.await()
        runCurrent()

        saved.tasks.map { it.asked } shouldBe listOf(null)
    }

    // The unread file may hold taps, which would join the queue again once it is read
    @Test
    fun `saving at once is not done while the saved queue could not be read`() = runTest {
        saved.unreadable = true
        val queue = queue()

        queue.endTaps()

        queue.saveNow() shouldBe false
    }

    // A read that failed may pass, so the file stays; one read whole but corrupt is set aside, not written over
    @ParameterizedTest(name = "{0}")
    @CsvSource("unreadable, true", "corrupt, false")
    fun `a saved queue file that cannot be read is kept, and a corrupt one set aside`(
        fault: String,
        cannotTell: Boolean,
        @TempDir dir: File,
    ) = runTest {
        val path = File(dir, "translation_queue.json")
        // A folder where the file should be fails every read, as a storage fault does
        if (fault == "unreadable") path.mkdir() else path.writeText("[{")
        val file = TranslationQueueFile(mockk { every { filesDir } returns dir })

        val loaded = file.load()

        (loaded == null) shouldBe cannotTell
        File(dir, "translation_queue.unreadable.json").exists() shouldBe !cannotTell
    }

    @Test
    fun `one unreadable entry in the saved queue does not lose the rest`(@TempDir dir: File) = runTest {
        File(dir, "translation_queue.json").writeText(
            """[{"id":1,"seriesId":1,"chapterId":10,"sourceOrder":1},""" +
                """{"id":2,"seriesId":1,"chapterId":11,"sourceOrder":2,"type":"AUDIOBOOK"}]""",
        )
        val file = TranslationQueueFile(mockk { every { filesDir } returns dir })

        file.load()?.map { it.chapterId } shouldBe listOf(10L)
    }

    // Older builds saved the ask as the engine's name, and before that as a flag; neither is consent now
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["\"askedEngine\":\"Claude\"", "\"asked\":true", "\"asked\":false"])
    fun `a saved queue from an older build keeps every chapter, as asked by no tap`(
        oldAsk: String,
        @TempDir dir: File,
    ) = runTest {
        File(dir, "translation_queue.json")
            .writeText("""[{"id":1,"seriesId":1,"chapterId":10,"sourceOrder":1,$oldAsk}]""")
        val file = TranslationQueueFile(mockk { every { filesDir } returns dir })

        file.load()?.map { it.chapterId to it.asked } shouldBe listOf(10L to null)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("skips")
    fun `a chapter planned as its original waits on what it needs, fails where asking again cannot help, else leaves`(
        status: TranslationStatus,
        left: QueueState?,
    ) = runTest {
        specs.skippedAs = status
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))

        queue.run()

        (queue.queued.value + queue.failed.value).map { it.state } shouldBe listOfNotNull(left)
    }

    // Finished by Retry in the reader, a chapter that failed here is no longer one that could not be translated
    @ParameterizedTest(name = "{0}: failed listed {1}")
    @CsvSource("finished, 0", "another chapter finished, 1", "finished between Clear and Undo, 0")
    fun `a failed entry goes once its chapter is translated whole elsewhere`(case: String, listed: Int) = runTest {
        saved.tasks = listOf(QueueEntry(1, 1, 10, 1, state = QueueState.Failed.of(NETWORK_ERROR)))
        val queue = queue()
        queue.restore()
        if ("Clear" in case) queue.clear()

        queue.finish(ChapterKey(StoredType.NOVELS, if ("another" in case) 20 else 10))
        queue.undoClear()
        advanceUntilIdle()

        queue.failed.value.size shouldBe listed
        saved.tasks.size shouldBe listed
    }

    // A reader's run is told under the copy it read, where the row names the chapter it was queued as
    @ParameterizedTest(name = "row read from {0}, {1}: failed listed {2}")
    @CsvSource("30, finished, 0", "40, finished, 1", "30, finished between Clear and Undo, 0")
    fun `a failed entry goes once the merged copy its chapter is read from is translated whole`(
        copy: Long,
        case: String,
        listed: Int,
    ) = runTest {
        specs.copies = mapOf(10L to copy)
        saved.tasks = listOf(QueueEntry(1, 1, 10, 1, state = QueueState.Failed.of(NETWORK_ERROR)))
        val queue = queue()
        queue.restore()
        if ("Clear" in case) queue.clear()

        queue.finish(ChapterKey(StoredType.NOVELS, 30))
        queue.undoClear()

        queue.failed.value.size shouldBe listed
    }

    @Test
    fun `a chapter whose merged copy a reader finished while the queue failed it is not listed as failed`() = runTest {
        specs.copies = mapOf(10L to 30L)
        val queue = queue()
        val _ = queue.enqueue(EntryId.Manga(1), listOf(10L to 1L))
        specs.pages = {
            queue.finish(ChapterKey(StoredType.MANGA, 30))
            ChapterOutcome.Failed(TranslationResult.ErrorCode.BAD_ANSWER)
        }

        queue.run()

        queue.failed.value shouldBe emptyList()
    }

    @Test
    fun `a tap on a queued chapter is over once the merged copy it is read from is translated whole`() = runTest {
        specs.copies = mapOf(10L to 30L)
        specs.heldFor = setOf(10L)
        val queue = queue()
        val _ = queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = true, agreed = agreedTo("Fake"))

        queue.finish(ChapterKey(StoredType.NOVELS, 30))

        queue.queued.value.map { it.asked } shouldBe listOf(null)
    }

    // Told late, as events wait behind a slow look up of merged copies
    @ParameterizedTest(name = "finished as {0}")
    @ValueSource(longs = [10, 30])
    fun `a tap made since the run that finished its chapter still pays`(finished: Long) = runTest {
        specs.copies = mapOf(10L to 30L)
        specs.heldFor = setOf(10L)
        val queue = queue()
        endWhole(ChapterKey(StoredType.NOVELS, finished))
        val _ = queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = true, agreed = agreedTo("Fake"))

        queue.finished(ChapterKey(StoredType.NOVELS, finished))

        queue.queued.value.map { it.agreed } shouldBe listOf(agreedTo("Fake"))
    }

    @ParameterizedTest(name = "finished as {0}")
    @ValueSource(longs = [10, 30])
    fun `a chapter that failed in a run begun since it was finished stays listed`(finished: Long) = runTest {
        specs.copies = mapOf(10L to 30L)
        engine.fail = true
        val queue = queue()
        endWhole(ChapterKey(StoredType.NOVELS, finished))
        val _ = queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        queue.run()

        queue.finished(ChapterKey(StoredType.NOVELS, finished))

        queue.failed.value.map { it.chapterId } shouldBe listOf(10L)
    }

    // Deleted or given Translate again before its finish is told, or while its merged copies are looked up
    @ParameterizedTest(name = "finished as {0}, over {1}")
    @CsvSource("10, before it is told", "30, before it is told", "30, as copies are looked up")
    fun `a chapter no longer translated whole settles nothing`(finished: Long, over: String) = runTest {
        specs.copies = mapOf(10L to 30L)
        saved.tasks = listOf(QueueEntry(1, 1, 10, 1, state = QueueState.Failed.of(NETWORK_ERROR)))
        val chapter = ChapterKey(StoredType.NOVELS, finished)
        val looking = CompletableDeferred<Unit>().also { specs.lookingUp = it }
        val queue = queue()
        queue.restore()
        endWhole(chapter)
        if ("told" in over) wholes -= chapter

        val told = launch { queue.finished(chapter) }
        runCurrent()
        wholes -= chapter
        looking.complete(Unit)
        told.join()

        queue.failed.value.size shouldBe 1
    }

    // One tap can queue a whole library, and every chapter finished asks this
    @ParameterizedTest(name = "chapter of series {0}: looked up {1}")
    @CsvSource("101, 1", "50, ''", "2, ''")
    fun `only rows of the finished chapter's own merged series are looked up`(series: Long, read: String) = runTest {
        saved.tasks = (1L..5L).map { QueueEntry(it, it, 9 + it, 1, state = QueueState.Failed.of(NETWORK_ERROR)) }
        val queue = queue()
        val chapter = ChapterKey(StoredType.NOVELS, 30)
        wholes[chapter] = WholeRun(EntryId.Novel(series), Tap.tick())

        queue.finished(chapter)

        specs.lookedUp.joinToString() shouldBe read
    }

    // The queue as the graph wires it, told of [translation]'s events for as long as the app runs
    private fun TestScope.wired(preferences: TranslationPreferences, translation: ChapterTranslationService) =
        ReikaiBindings.providesTranslationQueue(
            subjects = emptyList(),
            saved,
            preferences,
            translation,
            engines = mockk(relaxed = true),
            planning = mockk(relaxed = true),
            taps = TranslationTaps(),
            context = mockk(relaxed = true),
            scope = backgroundScope,
        )

    @Test
    fun `a finished chapter the queue fails on is passed over, and the next one is settled`() = runTest {
        val broken = ChapterKey(StoredType.NOVELS, 5)
        val chapter = ChapterKey(StoredType.NOVELS, 10)
        val told = MutableSharedFlow<ChapterKey>()
        val translation = mockk<ChapterTranslationService> {
            every { replans } returns MutableSharedFlow()
            every { whole } returns told
            every { wholeRun(broken) } throws IllegalStateException("database is locked")
            every { wholeRun(chapter) } answers { WholeRun(EntryId.Novel(1), Tap.tick()) }
        }
        saved.tasks = listOf(QueueEntry(1, 1, 10, 1, state = QueueState.Failed.of(NETWORK_ERROR)))
        val queue = wired(TranslationPreferences(InMemoryPreferenceStore()), translation)
        queue.restore()
        runCurrent()

        told.emit(broken)
        told.emit(chapter)
        runCurrent()

        queue.failed.value shouldBe emptyList()
    }

    @Test
    fun `a change the queue fails on is passed over, and the next one is taken`() = runTest {
        val changes = MutableSharedFlow<Replan>()
        val translation = mockk<ChapterTranslationService> {
            every { replans } returns changes
            every { whole } returns MutableSharedFlow()
        }
        val stored = TranslationPreferences(InMemoryPreferenceStore())
        var asked = 0
        val preferences = mockk<TranslationPreferences> {
            every { queuePaused() } returns stored.queuePaused()
            every { queueRanAway() } returns stored.queueRanAway()
            every { enabled() } answers { if (asked++ == 0) error("not read") else stored.enabled() }
        }
        val _ = wired(preferences, translation)
        runCurrent()

        changes.emit(Replan.All)
        changes.emit(Replan.All)
        runCurrent()

        (asked > 1) shouldBe true
    }

    // Asked for under its own source chip, it is not the copy another reader finished
    @ParameterizedTest(name = "{0}, failed {1}")
    @CsvSource("NOVELS, true", "NOVELS, false", "MANGA, true", "MANGA, false")
    fun `a chapter asked for as its own copy is not settled by another copy's translation`(
        type: StoredType,
        failed: Boolean,
    ) = runTest {
        specs.copies = mapOf(10L to 30L)
        val state = if (failed) QueueState.Failed.of(NETWORK_ERROR) else QueueState.Queued
        val entry = QueueEntry(1, 1, 10, 1, type, agreedTo("Fake")!!.joined, state, ownCopy = true)
        saved.tasks = listOf(entry)
        paused.value = true
        val queue = queue()
        queue.restore()

        queue.finish(ChapterKey(type, 30))

        (queue.failed.value + queue.queued.value).map { it.asked to it.state } shouldBe listOf(entry.asked to state)
    }

    // Queued as a merged row, it may be running as another source's copy, which the chip's tap did not agree to pay for
    @ParameterizedTest(name = "{0}, that run {1}")
    @CsvSource("NOVELS, is still planned", "MANGA, ends whole", "MANGA, fails")
    fun `a chapter asked for as its own copy while it runs is run again as that`(
        type: StoredType,
        that: String,
    ) = runTest {
        val series = EntryId.of(type, 1)
        val chapter = listOf(10L to 1L)
        val queue = queue()
        val _ = queue.enqueue(series, chapter)
        suspend fun tapChip() = queue.enqueue(series, chapter, tap = true, agreedTo("Fake"), ownCopy = true)
        val planning = CompletableDeferred<Unit>().also { specs.planning = it }
        var paysOther = false
        specs.pages = { caller ->
            if (specs.runs == 1) {
                val _ = tapChip()
                engine.charges = true
                paysOther = caller.wanted() || caller.consent.mayPay(engine)
            }
            val fails = specs.runs == 1 && that == "fails"
            if (fails) ChapterOutcome.Failed(TranslationResult.ErrorCode.BAD_ANSWER) else ChapterOutcome.Done
        }
        val run = launch { queue.run() }
        runCurrent()
        if (type == StoredType.NOVELS) {
            val _ = tapChip()
        }
        planning.complete(Unit)
        run.join()

        specs.planned.map { it.ownCopy } shouldBe listOf(false, true)
        paysOther shouldBe false
        (queue.queued.value + queue.failed.value) shouldBe emptyList()
    }

    // Whichever way it is queued again, it stays the copy its tap was for
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["retried", "tapped as a merged row", "cleared and brought back", "saved and loaded"])
    fun `a chapter asked for as its own copy stays so`(again: String, @TempDir dir: File) = runTest {
        saved.tasks = listOf(QueueEntry(1, 1, 10, 1, state = QueueState.Failed.of(NETWORK_ERROR), ownCopy = true))
        if (again == "saved and loaded") {
            val file = TranslationQueueFile(mockk { every { filesDir } returns dir })
            val _ = file.save(saved.tasks)
            saved.tasks = file.load()!!
        }
        val queue = queue()
        queue.restore()

        when (again) {
            "retried" -> queue.retry()
            "tapped as a merged row" -> {
                val _ = queue.enqueue(EntryId.Novel(1), listOf(10L to 1L), tap = true)
            }
            "cleared and brought back" -> {
                queue.clear()
                queue.undoClear()
            }
        }

        (queue.queued.value + queue.failed.value).map { it.ownCopy } shouldBe listOf(true)
    }

    // The queue saved before and after the update reads the same: the field is only written where it says something
    @Test
    fun `a merged row is saved as it was before a chapter could be asked for as its own copy`(@TempDir dir: File) =
        runTest {
            val _ = TranslationQueueFile(mockk { every { filesDir } returns dir }).save(listOf(QueueEntry(1, 1, 10, 1)))

            File(dir, "translation_queue.json").readText() shouldBe
                """[{"id":1,"seriesId":1,"chapterId":10,"sourceOrder":1}]"""
        }

    // The other type's row of the same chapter id, queued after it, is another chapter
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a merged copy finished settles its own type's row, whatever row of the other shares its id`(type: StoredType) =
        runTest {
            specs.copies = mapOf(10L to 30L)
            val other = StoredType.entries.single { it != type }
            val failed = QueueState.Failed.of(NETWORK_ERROR)
            saved.tasks = listOf(
                QueueEntry(1, 1, 10, 1, type, state = failed),
                QueueEntry(2, 2, 10, 1, other, state = failed),
            )
            val queue = queue()
            queue.restore()

            queue.finish(ChapterKey(type, 30))

            queue.failed.value.map { it.type } shouldBe listOf(other)
        }

    // Taken apart again (unmerged, or kept separate), a row is another chapter than the copy it was once read from
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a row that fails once taken apart from its copy is listed, though a reader finishes that copy meanwhile`(
        type: StoredType,
    ) = runTest {
        val copy = ChapterKey(type, 30)
        specs.copies = mapOf(10L to 30L)
        val queue = queue()
        val _ = queue.enqueue(EntryId.of(type, 1), listOf(10L to 1L))
        queue.finish(copy)
        specs.copies = emptyMap()
        engine.fail = true
        engine.onRequest = { endWhole(copy) }
        specs.pages = {
            endWhole(copy)
            ChapterOutcome.Failed(TranslationResult.ErrorCode.BAD_ANSWER)
        }

        queue.run()

        queue.failed.value.map { it.chapterId } shouldBe listOf(10L)
    }

    // Not started, an entry is its own run's to settle
    @Test
    fun `a chapter still to translate stays queued though it was translated whole elsewhere`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))

        queue.finish(ChapterKey(StoredType.NOVELS, 10))

        queue.queued.value.map { it.chapterId } shouldBe listOf(10L)
    }

    // Whatever it waited for, there is nothing left to wait for
    @ParameterizedTest(name = "{0} held as {1}, finished as {2}, between Clear and Undo {3}")
    @CsvSource(
        "NOVELS, CHARGES, 10, false",
        "MANGA, CHARGES, 10, false",
        "NOVELS, CHARGES, 30, false",
        "MANGA, CHARGES, 30, false",
        "NOVELS, MODELS, 10, false",
        "MANGA, MODELS, 10, false",
        "NOVELS, OFF, 10, false",
        "MANGA, OFF, 10, false",
        "NOVELS, SETUP, 10, false",
        "MANGA, SETUP, 10, false",
        "NOVELS, CHARGES, 10, true",
        "MANGA, CHARGES, 10, true",
    )
    fun `a held chapter leaves the queue once it is translated whole elsewhere`(
        type: StoredType,
        reason: HoldReason,
        finished: Long,
        cleared: Boolean,
    ) = runTest {
        specs.copies = mapOf(10L to 30L)
        engine.charges = reason == HoldReason.CHARGES
        if (reason != HoldReason.CHARGES) specs.heldFor = setOf(10L)
        specs.heldAs = reason
        val queue = queue()
        val _ = queue.enqueue(EntryId.of(type, 1), listOf(10L to 1L))
        queue.run()
        queue.queued.value.map { it.state } shouldBe listOf(QueueState.Held(reason))
        if (cleared) queue.clear()

        queue.finish(ChapterKey(type, finished))
        if (cleared) queue.undoClear()

        queue.queued.value shouldBe emptyList()
    }

    // Its plan found it short of whole, and a reader finished it before the hold was written down
    @Test
    fun `a chapter finished as it is planned is not held`() = runTest {
        engine.charges = true
        val planning = CompletableDeferred<Unit>().also { specs.planning = it }
        val queue = queue()
        val _ = queue.enqueue(EntryId.Novel(1), listOf(10L to 1L))
        val run = launch { queue.run() }
        runCurrent()

        queue.finish(ChapterKey(StoredType.NOVELS, 10))
        planning.complete(Unit)
        run.join()

        queue.queued.value shouldBe emptyList()
    }

    @ParameterizedTest(name = "a reader finishes it {0}: failed listed {1}")
    @CsvSource("as the queue runs it, 0", "never, 1")
    fun `a chapter a reader finished while the queue failed it is not listed as failed`(
        finishes: String,
        listed: Int,
    ) = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Manga(1), listOf(10L to 1L))
        specs.pages = {
            if (finishes != "never") queue.finish(ChapterKey(StoredType.MANGA, 10))
            ChapterOutcome.Failed(TranslationResult.ErrorCode.BAD_ANSWER)
        }

        queue.run()

        queue.failed.value.size shouldBe listed
        queue.lastRunEnd() shouldBe RunEnd.Failed(1, canRetry = true).takeIf { listed == 1 }
        queue.queued.value shouldBe emptyList()
    }

    @Test
    fun `a chapter that failed in the last run and was finished since is not told of as failed`() = runTest {
        engine.fail = true
        val queue = queue()
        queue.enqueue(EntryId.Novel(1), listOf(10L to 1L, 20L to 2L))
        queue.run()

        queue.finish(ChapterKey(StoredType.NOVELS, 10))

        queue.lastRunEnd() shouldBe RunEnd.Failed(1, canRetry = true)
    }

    // A Retry on a paused queue starts nothing, so its end says why it paused and offers none
    @ParameterizedTest(name = "{0}: {1} left, told {2}")
    @CsvSource(
        "MANGA, 0, ran away",
        "NOVELS, 0, ran away",
        "MANGA, 1, ran away",
        "NOVELS, 1, ran away",
        "MANGA, 0, full",
        "NOVELS, 0, full",
        "NOVELS, 1, full",
    )
    fun `a run that paused by itself ends saying why, with nothing left to translate too`(
        type: StoredType,
        left: Int,
        why: String,
    ) = runTest {
        if (why == "full") {
            engine.charges = true
            engine.fail = true
            engine.failure = TranslationResult.ErrorCode.STORAGE_FAILED
            specs.pages = { ChapterOutcome.Failed(TranslationResult.ErrorCode.STORAGE_FAILED) }
        } else {
            answering(true, true)
        }
        val queue = queue()
        val taken = if (why == "full") 1 else 2
        queue.tapOn(type, *(1L..taken + left).toList().toLongArray())

        queue.run()

        queue.lastRunEnd() shouldBe RunEnd.Paused(left, isFull = why == "full")
    }

    @Test
    fun `a run the user paused after a failure offers no Retry`() = runTest {
        val queue = queue()
        queue.enqueue(EntryId.Manga(1), listOf(10L to 1L))
        specs.pages = {
            queue.pause()
            ChapterOutcome.Failed(TranslationResult.ErrorCode.BAD_ANSWER)
        }

        queue.run()

        queue.lastRunEnd() shouldBe RunEnd.Failed(1, canRetry = false)
    }

    // Nothing is left for the runaway to pay for, and no row would be left to resume it by
    @ParameterizedTest(name = "{0}, paused by the user {1}: still paused {2}")
    @CsvSource(
        "cleared, false, false",
        "each removed, false, false",
        "each finished, false, false",
        "one removed, false, true",
        "cleared and undone, false, true",
        "cleared, true, true",
        "each removed, true, true",
    )
    fun `a queue emptied is no longer paused by the engine that ran away`(
        emptied: String,
        byUser: Boolean,
        stillPaused: Boolean,
    ) = runTest {
        if (!byUser) answering(true, true)
        val queue = queue()
        queue.tapOn(StoredType.MANGA, 10, 11)
        if (byUser) queue.pause() else queue.run()
        val both = listOf(10L, 11L).map { ChapterKey(StoredType.MANGA, it) }

        when (emptied) {
            "each removed" -> both.forEach { queue.dequeue(listOf(it)) }
            "each finished" -> both.forEach { queue.finish(it) }
            "one removed" -> queue.dequeue(both.take(1))
            else -> queue.clear()
        }
        if ("undone" in emptied) queue.undoClear()

        paused.value shouldBe stillPaused
        queue.stoppedRunaway.first() shouldBe (stillPaused && !byUser)
    }

    // The runaway's count is over with its pause, or the first cut-off of what is queued next would pause it again
    @Test
    fun `a queue emptied after a runaway counts cut-offs from none`() = runTest {
        answering(true, true, true)
        val queue = queue()
        queue.tapOn(StoredType.MANGA, 10, 11)
        queue.run()
        queue.clear()

        queue.tapOn(StoredType.MANGA, 12)
        queue.run()

        engine.requests.size shouldBe 3
        paused.value shouldBe false
    }

    companion object {
        private fun original(reason: TranslationStatus.Reason) = TranslationStatus.Original(reason)

        private fun failed(code: TranslationResult.ErrorCode) = QueueState.Failed.of(code)

        @JvmStatic
        fun killedAfter() = listOf("Clear", "Delete").flatMap { verb -> Disk.entries.map { Arguments.of(verb, it) } }

        @JvmStatic
        fun skips() = listOf(
            Arguments.of(TranslationStatus.Off, null),
            Arguments.of(TranslationStatus.AsWritten, null),
            // An engine picked before its key is typed keeps every chapter
            Arguments.of(original(TranslationStatus.Reason.NO_ENGINE), QueueState.Held(HoldReason.SETUP)),
            Arguments.of(original(TranslationStatus.Reason.DOWNLOADING), QueueState.Held(HoldReason.MODELS)),
            Arguments.of(original(TranslationStatus.Reason.MODELS_MISSING), QueueState.Held(HoldReason.MODELS)),
            Arguments.of(original(TranslationStatus.Reason.MODELS_FAILED), QueueState.Held(HoldReason.MODELS)),
            Arguments.of(
                original(TranslationStatus.Reason.LANGUAGE_MODEL_FAILED),
                failed(TranslationResult.ErrorCode.MODEL_DOWNLOAD_FAILED),
            ),
            Arguments.of(
                original(TranslationStatus.Reason.UNSUPPORTED_LANGUAGE),
                failed(TranslationResult.ErrorCode.LANGUAGE_NOT_SUPPORTED),
            ),
            Arguments.of(
                original(TranslationStatus.Reason.UNREADABLE_LANGUAGE),
                failed(TranslationResult.ErrorCode.LANGUAGE_NOT_SUPPORTED),
            ),
            Arguments.of(
                TranslationStatus.Original(
                    TranslationStatus.Reason.ENGINE_FAILED,
                    TranslationResult.ErrorCode.API_KEY_MISSING,
                ),
                failed(TranslationResult.ErrorCode.API_KEY_MISSING),
            ),
            Arguments.of(original(TranslationStatus.Reason.INCOMPLETE), QueueState.Failed.of(null)),
            Arguments.of(original(TranslationStatus.Reason.STOPPED), null),
            Arguments.of(original(TranslationStatus.Reason.NOT_ASKED), null),
        )
    }
}
