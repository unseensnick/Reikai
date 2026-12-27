@file:OptIn(EngineTransport::class)

package reikai.translate

import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationFilesStub
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.Spending
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult

/**
 * What one chapter pays an engine whose answers are of no use, once the queue has paid it under a tap and was paused:
 * the real queue, run, jobs and reader's asks, over a chapter whose pages each send one text or one shorter line.
 */
class PaidOncePerTapTest {

    private enum class Who { QUEUE, READER, BOTH }

    private enum class Since { PAUSED, SETTINGS, REOPENED }

    private enum class Form { TEXT, LINE }

    // What the engine answers every line but "w" with
    enum class Answer(val result: (List<String>) -> TranslationResult) {
        CUT_OFF({ texts ->
            TranslationResult.Success(texts.map { null }, broken = TranslationResult.Broken.CUT_OFF)
        }),
        BLANK({ texts -> TranslationResult.Success(texts.map { "" }) }),
        DECLINED({ TranslationResult.Error("declined", TranslationResult.ErrorCode.DECLINED) }),
        UNREADABLE({ TranslationResult.Error("no JSON", TranslationResult.ErrorCode.BAD_ANSWER) }),
    }

    // How many such answers in a row the engine gave before: one with a whole answer after it, one, or two, which stop
    // an engine that cuts them off
    enum class Before(val pages: List<String>) { NONE(listOf("q", "w")), ONE(listOf("q")), TWO(listOf("q", "p")) }

    // What outlives the app: the database, the queue's file and the taps for chapters to come
    private class Phone {
        val rows = MemoryTranslationCache()
        var queue = emptyList<QueueEntry>()
        val taps = object : SeriesTapStore {
            var saved = emptyList<SeriesTap>()
            override fun load() = saved
            override fun save(taps: List<SeriesTap>) = true.also { saved = taps }
        }
    }

    private class Engine(private val answer: Answer) : TranslationEngine {
        override val id = 9L
        override val name = "Engine"
        override val requiresApiKey = false
        override val isOffline = true
        override var chargesPerUse = true
        override val tags = TagHandling.AS_WRITTEN
        val requests = mutableListOf<String>()
        var onRequest: () -> Unit = {}

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            // As every network engine does once its request is built
            currentCoroutineContext()[SpendGate]?.check(this)
            requests += request.texts
            onRequest()
            return when {
                request.texts.any { it.startsWith("w") } -> TranslationResult.Success(request.texts.map { "EN $it" })
                request.texts.any { it == OFFLINE } ->
                    TranslationResult.Error("offline", TranslationResult.ErrorCode.NETWORK_ERROR)
                else -> answer.result(request.texts)
            }
        }
    }

    // One made again over the same [phone] is the app started anew
    private class Chapter(
        private val scope: TestScope,
        private val lines: Set<String>,
        answer: Answer,
        phone: Phone = Phone(),
    ) {
        val engine = Engine(answer)
        private val payees get() = Payees(Spending.payee(engine)).takeIf { engine.chargesPerUse }
        private val chapter = TranslatedChapter(EntryId.Manga(1), 10, "src", "/m", "Chapter 1", "/c1")
        private val files = object : TranslationFilesStub() {
            override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
            override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true
            override suspend fun finish(chapter: TranslatedChapter, to: String, name: String?) = true
        }
        private val storage = TranslationStorage(
            phone.rows,
            files,
            NoPendingCarries,
            TranslationTaps(SeriesTaps(phone.taps)),
        )
        private val paid = PaidRequests()
        private val runs = TranslationRun(
            scope,
            ChapterTranslator(scope, storage, FakeGlossaryRepository(), EchoedAnswers { null }, paid),
            storage,
            mockk { coEvery { translate(any(), any(), any(), any()) } returns null },
        )
        var pages = emptyList<String>()
        var version = 0L
        val paused = MutableStateFlow(false)
        private val subject = mockk<QueueSubject> {
            every { type } returns StoredType.MANGA
            every { roles } returns setOf(EngineRole.TEXT)
            coEvery { plan(any()) } coAnswers {
                QueuePlan.Run(setOf(EngineRole.TEXT), "plan $version", { "plan $version" }, { false }) { caller ->
                    chapterOutcome(
                        runs.run(Pages(storage.planStamp()), caller).parts.values,
                        pages.size,
                        caller.wanted(),
                    )
                }
            }
        }
        private val queue = TranslationQueue(
            listOf(subject),
            object : TranslationQueueStore {
                override suspend fun load() = phone.queue
                override suspend fun save(entries: List<QueueEntry>) = true.also { phone.queue = entries }
            },
            paused,
            MutableStateFlow(false),
            scope,
            object : EngineSelection {
                override fun selected() = engine
            },
            payees = { payees },
            isOn = { true },
            settingsVersion = { version },
            parallel = { 1 },
            wholeRun = { null },
            storage.taps,
            storage::forgetSpent,
        ) {}
        private val asked = AskedChapters(StoredType.MANGA, queue.asked, { payees }, storage.taps)

        suspend fun retranslate() = storage.renew(listOf(chapter), "en") {}

        suspend fun tapQueue() =
            queue.enqueue(chapter.series, listOf(chapter.chapterId to 1L), tap = true, agreed = payees)

        fun tapReader() = asked.ask(chapter.chapterId)

        // Resumed, its count of answers cut off in a row begins again
        suspend fun tapAndResumeQueue() {
            val _ = tapQueue()
            queue.resume()
        }

        suspend fun retryInQueue() = queue.retry()

        // One tap on the chapter before this one that counts for it too
        fun tapForMore() {
            val before = chapter.copy(chapterId = 9, chapterUrl = "/c0")
            asked.askAhead(before, setOf(chapter.owner.address), checkNotNull(payees), more = 5)
        }

        suspend fun reachInReader() =
            asked.reached(chapter) { storage.isSettled(chapter, "en") }

        suspend fun delete() = storage.forget(listOf(chapter)) {}

        suspend fun runQueue() {
            queue.resume()
            queue.run()
        }

        suspend fun openReader() {
            val _ = runs.run(
                Pages(storage.planStamp()),
                TranslationCaller(asked.consent(chapter.chapterId, payees)) {
                    true
                },
            )
        }

        private inner class Pages(stamp: Long) : TranslationSubject<String, String> {
            override val plan = RunPlan(
                ChapterJobSpec(chapter, emptyList(), engine, engine.cacheKey, "ko", "en").stamped(stamp),
                inReadingLanguage = false,
                namesApart = false,
                key = "plan $version",
            )
            override val parts = pages.asFlow()
            override val partCount = pages.size

            // Named by the settings too, as a page's file is
            private val named = version
            override fun partId(part: String) = "$part.$named"
            override fun place(part: String) = part
            override fun hold() = {}
            override suspend fun kept(part: String): PartResult? = null
            override suspend fun read(parts: List<String>, gate: SpendGate) = parts.map { PartRead.Ok(it) }

            // A page named "x=q" holds the line "q"
            override fun units(read: String) = if (read in lines) emptyList() else listOf(read.substringAfter('='))

            override suspend fun apply(parts: List<Answered<String, String>>, gate: SpendGate) = parts.map {
                if (it.part in lines) shortened(it.part, gate) else it.result
            }

            // As a page's cramped line is asked shorter while the page is drawn
            private suspend fun shortened(line: String, gate: SpendGate): PartResult {
                val asked = withContext(gate) {
                    paid.texts(
                        engine,
                        listOf(Ask(line, "shorter $line")),
                        { TranslationRequest(it, "en", "en") },
                        cached = { emptyMap() },
                        judge = { _, answer -> answer.takeIf(String::isNotBlank) },
                        store = { true },
                    )
                }
                return when (val end = asked.end) {
                    is Asked.End.Failed -> PartResult.Failed(end.error.code)
                    is Asked.End.Stopped -> PartResult.Partial(
                        emptyMap(),
                        if (end.notAgreed) {
                            ChapterTranslationResult.Reason.NOT_ASKED
                        } else {
                            ChapterTranslationResult.Reason.STOPPED
                        },
                    )
                    else -> if (asked.answers.isEmpty()) {
                        PartResult.Failed(TranslationResult.ErrorCode.BAD_ANSWER)
                    } else {
                        PartResult.Whole(emptyMap(), engine.name)
                    }
                }
            }
        }
    }

    // Retranslate is the user asking for the whole chapter again, though the tap that queued it stands
    @ParameterizedTest
    @EnumSource(Answer::class)
    fun `a chapter given Retranslate while paused is asked once more for what came to no use`(answer: Answer) =
        runTest {
            val chapter = Chapter(this, emptySet(), answer)
            chapter.pages = listOf("q", "w")
            chapter.engine.onRequest = { if (chapter.engine.requests.size == 2) chapter.paused.value = true }
            val _ = chapter.tapQueue()
            chapter.runQueue()

            chapter.retranslate()
            repeat(2) { chapter.runQueue() }
            chapter.openReader()

            chapter.engine.requests.count { it == "q" } shouldBe 2
        }

    // Its page with no answer yet carries on by itself, the one answered to no use waits for Retry
    @ParameterizedTest
    @EnumSource(Answer::class)
    fun `a chapter reached under a tap for more is not paid for again as the app is killed`(answer: Answer) = runTest {
        val phone = Phone()
        fun opened() = Chapter(this, emptySet(), answer, phone).also { it.pages = listOf("q", OFFLINE) }
        val first = opened()
        first.tapForMore()
        first.reachInReader() shouldBe true
        first.openReader()

        val later = List(3) {
            val chapter = opened()
            chapter.reachInReader()
            chapter.openReader()
            chapter.engine.requests.toList()
        }

        first.engine.requests shouldBe listOf("q", OFFLINE)
        later shouldBe List(3) { listOf(OFFLINE) }
    }

    @ParameterizedTest
    @EnumSource(Answer::class)
    fun `a queued chapter is not paid for again for what came to no use before the app was killed`(answer: Answer) =
        runTest {
            val phone = Phone()
            val first = Chapter(this, emptySet(), answer, phone).also { it.pages = listOf("q", "w") }
            first.engine.onRequest = { if (first.engine.requests.size == 1) first.paused.value = true }
            val _ = first.tapQueue()
            first.runQueue()

            val after = Chapter(this, emptySet(), answer, phone).also { it.pages = listOf("q", "w") }
            after.runQueue()

            first.engine.requests shouldBe listOf("q")
            after.engine.requests shouldBe listOf("w")
        }

    enum class Again { TRANSLATE, QUEUED, QUEUED_THEN_KILLED, RETRY, RETRY_THEN_KILLED }

    @ParameterizedTest
    @EnumSource(Again::class)
    fun `only a tap on the chapter asks again for what came to no use before the app was killed`(ask: Again) = runTest {
        val phone = Phone()
        fun started() = Chapter(this, emptySet(), Answer.DECLINED, phone).also { it.pages = listOf("q") }
        val first = started()
        val _ = first.tapQueue()
        first.runQueue()

        var chapter = started()
        chapter.runQueue()
        chapter.openReader()
        val untapped = chapter.engine.requests.toList()
        when (ask) {
            Again.TRANSLATE -> chapter.tapReader()
            Again.QUEUED, Again.QUEUED_THEN_KILLED -> chapter.tapQueue()
            Again.RETRY, Again.RETRY_THEN_KILLED -> chapter.retryInQueue()
        }
        // Once the queue's save landed
        runCurrent()
        if (ask == Again.QUEUED_THEN_KILLED || ask == Again.RETRY_THEN_KILLED) chapter = started()
        repeat(2) { if (ask == Again.TRANSLATE) chapter.openReader() else chapter.runQueue() }

        untapped shouldBe emptyList()
        chapter.engine.requests shouldBe listOf("q")
    }

    // Neither counted nor paid for: the agreement is for chapters nobody paid for yet
    @ParameterizedTest(name = "killed since: {0}, its translation deleted: {1}")
    @CsvSource("false, false", "true, false", "false, true")
    fun `a tap for more leaves a chapter the queue paid for to no use to Retry`(killed: Boolean, deleted: Boolean) =
        runTest {
            val phone = Phone()
            fun started() = Chapter(this, emptySet(), Answer.CUT_OFF, phone).also { it.pages = listOf("q", "w") }
            var chapter = started()
            val _ = chapter.tapQueue()
            chapter.runQueue()
            if (killed) chapter = started()
            if (deleted) chapter.delete()
            val before = chapter.engine.requests.size

            chapter.tapForMore()
            val counted = chapter.reachInReader()
            chapter.openReader()

            counted shouldBe deleted
            chapter.engine.requests.drop(before) shouldBe if (deleted) listOf("q", "w") else emptyList()
        }

    // Nobody was paid for it, so it is a chapter nobody paid for yet
    @Test
    fun `a tap for more counts a chapter a free engine left short`() = runTest {
        val chapter = Chapter(this, emptySet(), Answer.BLANK).also { it.pages = listOf("q", "w") }
        chapter.engine.chargesPerUse = false
        val _ = chapter.tapQueue()
        chapter.runQueue()
        chapter.engine.chargesPerUse = true

        chapter.tapForMore()

        chapter.reachInReader() shouldBe true
    }

    // The engine that reads a manga page is paid as well as the one its text goes to
    @ParameterizedTest(name = "text {0}, backup {1}, page reader {2}: charges {3}")
    @CsvSource(
        "false, , , false",
        "false, false, false, false",
        "true, false, false, true",
        "false, true, , true",
        "false, , true, true",
    )
    fun `a run charges where any engine it asks does`(
        text: Boolean,
        backup: Boolean?,
        reader: Boolean?,
        charges: Boolean,
    ) {
        fun engine(charging: Boolean) = Engine(Answer.BLANK).apply { chargesPerUse = charging }
        fun spec(charging: Boolean) = ChapterJobSpec(
            TranslatedChapter(EntryId.Manga(1), 10, "src", "/m", "Chapter 1", "/c1"),
            emptyList(),
            engine(charging),
            "9",
            "ko",
            "en",
        )

        RunPlan(
            spec(text).copy(backup = backup?.let(::spec)),
            inReadingLanguage = false,
            namesApart = false,
            key = "plan",
            reader = reader?.let(::engine),
        ).charges shouldBe charges
    }

    // A tap made before what came to no use agreed to nothing after it
    @Test
    fun `a chapter still queued is not paid for again for what a reader's later tap paid for to no use`() = runTest {
        val chapter = Chapter(this, emptySet(), Answer.DECLINED).also { it.pages = listOf("q") }
        val _ = chapter.tapQueue()
        chapter.tapReader()
        chapter.openReader()

        chapter.runQueue()

        chapter.engine.requests shouldBe listOf("q")
    }

    private data class Case(val answer: Answer, val form: Form, val who: Who, val since: Since)

    // Under the same tap nothing answered to no use is paid for again; another tap pays for each once more, up to two
    // cut off in a row. The same line on another page is another question, but for a shorter line, asked once for all
    // the pages of a batch that hold it
    @ParameterizedTest(name = "{0} tap, {1} question, unusable before: {2}")
    @CsvSource(
        "same, same, NONE, 0, 0",
        "same, same, ONE, 0, 0",
        "same, same, TWO, 0, 0",
        "same, other, NONE, 1, 1",
        "same, other, ONE, 1, 1",
        "same, other, TWO, 0, 1",
        "same, elsewhere, NONE, 1, 1",
        "same, elsewhere, ONE, 1, 1",
        "same, elsewhere, TWO, 0, 1",
        "new, same, NONE, 1, 1",
        "new, same, ONE, 1, 1",
        "new, same, TWO, 2, 2",
        "new, other, NONE, 2, 2",
        "new, other, ONE, 2, 2",
        "new, other, TWO, 2, 3",
        "new, elsewhere, NONE, 2, 2",
        "new, elsewhere, ONE, 2, 2",
        "new, elsewhere, TWO, 2, 3",
    )
    fun `a question answered to no use is paid for once under each tap, whoever asks it and whatever happened since`(
        tap: String,
        question: String,
        before: Before,
        cutOff: Int,
        otherwise: Int,
    ) = runTest {
        val cases = Answer.entries.flatMap { answer ->
            Form.entries.filter { it == Form.TEXT || question != "elsewhere" }.flatMap { form ->
                Who.entries.flatMap { who -> Since.entries.map { since -> Case(answer, form, who, since) } }
            }
        }

        val counts = cases.associateWith { (answer, form, who, since) ->
            val asked = if (question == "same") "q" else "x"
            val chapter = Chapter(this, setOf(asked).filterTo(mutableSetOf()) { form == Form.LINE }, answer)
            chapter.pages = before.pages
            chapter.engine.onRequest = {
                if (chapter.engine.requests.size == before.pages.size) chapter.paused.value = true
            }
            val _ = chapter.tapQueue()
            chapter.runQueue()
            chapter.engine.requests shouldBe before.pages
            chapter.engine.onRequest = {}

            if (question == "other") chapter.pages += "x"
            if (question == "elsewhere") chapter.pages += "x=q"
            if (since == Since.SETTINGS) chapter.version++
            if (tap == "new") if (who == Who.READER) chapter.tapReader() else chapter.tapAndResumeQueue()
            if (since == Since.REOPENED) chapter.openReader()
            when (who) {
                Who.QUEUE -> chapter.runQueue()
                Who.READER -> chapter.openReader()
                Who.BOTH -> listOf(async { chapter.runQueue() }, async { chapter.openReader() }).awaitAll()
            }
            chapter.engine.requests.size - before.pages.size
        }

        counts shouldBe cases.associateWith { if (it.answer == Answer.CUT_OFF) cutOff else otherwise }
    }

    private companion object {
        const val OFFLINE = "offline"
    }
}
