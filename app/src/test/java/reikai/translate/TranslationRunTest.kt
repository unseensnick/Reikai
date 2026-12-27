@file:OptIn(EngineTransport::class)

package reikai.translate

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.db.PassThroughTransactions
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeEpochFiles
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.RenewedChapter
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.TranslationFilesStub
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.ChapterTranslationResult.Reason
import reikai.translate.engine.ContextUnit
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.Spending
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.TranslationResult.ErrorCode

/** A chapter as one run of parts, over a fake subject whose parts each send two units to a fake engine. */
class TranslationRunTest {

    private class Engine(override val name: String = "Engine") : TranslationEngine {
        override val id = 9L
        override val requiresApiKey = false
        var offline = true
        override val isOffline get() = offline
        override val tags = TagHandling.AS_WRITTEN
        override val cacheKey = name.lowercase()
        val requests = mutableListOf<List<String>>()
        override var chargesPerUse = false
        var blanks = emptySet<String>()
        var failing = emptySet<String>()
        var failure = ErrorCode.UNKNOWN

        // The texts an answer is broken before, and how
        var breaking = emptySet<String>()
        var broken: TranslationResult.Broken? = null

        // A request holding a text [gated] picks waits for this
        var gate: CompletableDeferred<Unit>? = null
        var gated: (String) -> Boolean = { true }
        var onRequest: () -> Unit = {}

        // The context each request went with, by its first text
        val contexts = mutableMapOf<String, List<ContextUnit>>()

        // The language each request was told, by its first text
        val froms = mutableMapOf<String, String>()

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            requests += request.texts
            contexts[request.texts.first()] = request.context
            froms[request.texts.first()] = request.from
            onRequest()
            if (request.texts.any(gated)) gate?.await()
            if (request.texts.any { it in failing }) return TranslationResult.Error("down", failure)
            val broken = broken?.takeIf { request.texts.any(breaking::contains) }
            return TranslationResult.Success(
                request.texts.map {
                    when {
                        broken != null && it in breaking -> null
                        it in blanks -> ""
                        else -> "EN $it"
                    }
                },
                broken = broken,
            )
        }
    }

    private class Folder : TranslationFilesStub() {
        val finished = mutableMapOf<Long, String?>()
        override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true

        // As the folder does, true only when the record changed
        override suspend fun finish(chapter: TranslatedChapter, to: String, name: String?): Boolean {
            val changed = chapter.chapterId !in finished || finished[chapter.chapterId] != name
            finished[chapter.chapterId] = name
            return changed
        }
    }

    private inner class Subject(
        ids: List<String>,
        chapter: TranslatedChapter = this.chapter,
        override val partCount: Int = ids.size,
        private val batch: Int = 1,
        chunkSize: Int = ChapterJobSpec.DEFAULT_CHUNK,
        inReadingLanguage: Boolean = false,
        namesApart: Boolean = false,
        private val keptIds: Set<String> = emptySet(),
        private val failures: Map<String, ErrorCode> = emptyMap(),
        override val parts: Flow<String> = ids.asFlow(),
        private val readFails: Throwable? = null,
        // Parts too large to share a read, as a tall strip is
        private val alone: Set<String> = emptySet(),
        // Whether each part follows the one before it in [ids], as a manga page does
        private val inSequence: Boolean = false,
        // An apply of a part [held] picks waits for this, as a page's draw takes its time
        private val applyGate: CompletableDeferred<Unit>? = null,
        private val held: (String) -> Boolean = { true },
        // Parts whose apply fails, as a page the folder cannot keep
        private val applyFailures: Map<String, ErrorCode> = emptyMap(),
        // Whether those are its text's, as a page's shorter lines are, or its images'
        private val ofText: Boolean = true,
        // What ends the run after a part's read, as an answer nothing could store
        private val ends: Map<String, ErrorCode> = emptyMap(),
        // A part's own language, as a manga page read on no one language shows by its script
        private val ownFrom: Map<String, String> = emptyMap(),
        // When its plan began, as a plan is stamped before it reads the settings
        stamp: Long = Long.MAX_VALUE,
        // A backup text engine its plan names, its key left out of the plan's as a part answers alike either way
        backup: TranslationEngine? = null,
        from: String = "ko",
        // A read waits for this, as a page's read takes its time
        private val readGate: CompletableDeferred<Unit>? = null,
        private val readHeld: (String) -> Boolean = { true },
        // Run as each part is applied, as a page asks its shorter lines
        private val applying: suspend (String, SpendGate) -> Unit = { _, _ -> },
        // A part's lines, where another part holds one of them too
        private val lines: Map<String, List<String>> = emptyMap(),
        // What reads its parts and what shortens its lines, as a manga page's are
        reader: TranslationEngine? = null,
        shortens: TranslationEngine? = null,
    ) : TranslationSubject<String, String> {
        val order = ids
        val reads = mutableListOf<List<String>>()
        val applied = mutableListOf<List<String>>()

        // What a kept part's output was handed to, as the reader draws a kept page
        val shown = mutableListOf<String>()

        // Whether what its parts are read again from was let go, as a page loader is recycled
        var released = false
        private val source = SourceHold { released = true }

        override fun hold() = source.take()
        override val plan = RunPlan(
            ChapterJobSpec(chapter, emptyList(), engine, engine.cacheKey, from, "en", chunkSize = chunkSize)
                .let { spec -> spec.copy(backup = backup?.let { spec.copy(engine = it, engineKey = it.cacheKey) }) }
                .stamped(stamp),
            inReadingLanguage,
            namesApart,
            key = "plan${chapter.chapterId}",
            reader = reader,
            shortens = shortens,
        )
        override fun partId(part: String) = part
        override fun follows(before: String, part: String) =
            inSequence && order.indexOf(part) == order.indexOf(before) + 1
        override fun joins(group: List<String>, part: String) =
            group.size < batch && part !in alone && group.none { it in alone }
        override suspend fun kept(part: String) = PartResult.Whole(emptyMap(), plan.engine)
            .takeIf { part in keptIds || part in stored }?.also { shown += part }

        // Each gate a read was handed, whether open then, kept only, and whether it would pay the engine
        val gates = mutableListOf<Triple<Boolean, Boolean, Boolean>>()

        override suspend fun read(parts: List<String>, gate: SpendGate): List<PartRead<String>> {
            gates += Triple(gate.isOpen(), gate.keptOnly, gate.mayPay(engine))
            gate.check()
            if (parts.any(readHeld)) readGate?.await()
            // As a page with nothing kept, which is never read anew for a caller who agreed to pay nothing
            if (gate.keptOnly) return parts.map { PartRead.NotAsked }
            readFails?.let { throw it }
            reads += parts
            return parts.map { failures[it]?.let { code -> PartRead.Failed(code) } ?: PartRead.Ok(it, ends[it]) }
        }
        override fun units(read: String) = lines[read] ?: listOf("$read-1", "$read-2")

        override fun from(read: String) = ownFrom[read] ?: plan.text.from

        override suspend fun apply(parts: List<Answered<String, String>>, gate: SpendGate): List<PartResult> {
            if (parts.any { held(it.part) }) applyGate?.await()
            parts.forEach { applying(it.part, gate) }
            applied += parts.map { it.part }
            stored += parts.filter { it.result is PartResult.Whole }.map { it.part }
            return parts.map { answered ->
                applyFailures[answered.part]?.let { PartResult.Failed(it, ofText) }
                    ?: answered.result
            }
        }
    }

    private val engine = Engine()
    private val rows = MemoryTranslationCache()

    // Holds Translate again and Delete translation part way, as a slow storage folder does
    private var ending: CompletableDeferred<Unit>? = null
    private val cache = object : TranslationCacheRepository by rows {
        override suspend fun renew(chapters: Collection<RenewedChapter>, at: Long) {
            ending?.await()
            rows.renew(chapters, at)
        }

        override suspend fun forget(keys: Collection<String>, chapters: Collection<CachedChapter>) {
            ending?.await()
            rows.forget(keys, chapters)
        }
    }

    // The parts kept by any run, as a manga page's file is
    private val stored = mutableSetOf<String>()
    private val folder = Folder()
    private val storage = TranslationStorage(cache, folder, NoPendingCarries)
    private val paid = PaidRequests()
    private val glossary = FakeGlossaryRepository()
    private val chapter = TranslatedChapter(EntryId.Manga(1), 10, "src", "/m", "제1장 서윤", "/c1")
    private val preferences = TranslationPreferences(EmittingPreferenceStore()).apply {
        enabled().set(true)
        targetLanguage().set("en")
    }
    private val engines = object : EngineSelection {
        override fun selected() = engine
        override fun backup() = this@TranslationRunTest.backup
    }
    private var backup: TranslationEngine? = null
    private val always = TranslationCaller(Consent.FREE) { true }

    private fun TestScope.runs(): TranslationRun {
        val translator = ChapterTranslator(this, storage, FakeSpellings(glossary), EchoedAnswers { null }, paid)
        val planning =
            TranslationPlanning(preferences, engines, glossary, mockk(relaxed = true), FakeSpellings(glossary))
        val names = ChapterNameTranslation(
            preferences,
            planning,
            SeriesTranslationSettings(FakeEntryTranslationSettings(), FakeEpochFiles(), PassThroughTransactions),
            translator,
            storage,
            { null },
        )
        return TranslationRun(this, translator, storage, names)
    }

    enum class Outcome { WHOLE, PARTIAL, FAILED, UNSEEN }

    @ParameterizedTest(name = "{0}, in reading language {1}: recorded {2}")
    @CsvSource(
        "WHOLE, false, true",
        "WHOLE, true, false",
        "PARTIAL, false, false",
        "FAILED, false, false",
        "UNSEEN, false, false",
    )
    fun `a chapter is recorded only once every part it has is whole, outside the reading language`(
        outcome: Outcome,
        inReadingLanguage: Boolean,
        recorded: Boolean,
    ) = runTest {
        when (outcome) {
            Outcome.PARTIAL -> engine.blanks = setOf("b-2")
            else -> Unit
        }
        val subject = Subject(
            listOf("a", "b"),
            partCount = if (outcome == Outcome.UNSEEN) 3 else 2,
            inReadingLanguage = inReadingLanguage,
            failures = if (outcome == Outcome.FAILED) mapOf("b" to ErrorCode.UNKNOWN) else emptyMap(),
        )

        val _ = runs().run(subject, always)

        (chapter.chapterId in folder.finished) shouldBe recorded
    }

    // A reader drawing a chapter the queue finished runs it again whole; announcing that too would set it off again
    @Test
    fun `a chapter translated whole is announced once, when first recorded, not each time it runs whole again`() =
        runTest {
            val runs = runs()
            val announced = mutableListOf<ChapterKey>()
            backgroundScope.launch { runs.finished.collect { announced += it } }
            runCurrent()

            repeat(2) { val _ = runs.run(Subject(listOf("a")), always) }
            runCurrent()

            announced shouldBe listOf(chapter.key)
        }

    // A listener busy with the first finish, as a reader on the main thread or the queue's wake can be, misses none
    @Test
    fun `every chapter finished while a listener is busy is announced to it`() = runTest {
        val runs = runs()
        val busy = CompletableDeferred<Unit>()
        val announced = mutableSetOf<ChapterKey>()
        backgroundScope.launch {
            runs.finished.collect {
                busy.await()
                announced += it
            }
        }
        runCurrent()
        val chapters = (1L..90L).map { chapter.copy(chapterId = 100 + it, chapterUrl = "/c$it") }

        chapters.forEach { val _ = runs.run(Subject(listOf("a"), chapter = it), always) }
        busy.complete(Unit)
        runCurrent()

        announced shouldBe chapters.map { it.key }.toSet()
    }

    // Translate again keeps the finished record, so the run that makes the chapter whole again changes no record: it is
    // announced as the mark ends, or an open reader showing the chapter short would never draw it again
    @Test
    fun `a chapter translated again is announced when its run makes it whole again`() = runTest {
        val runs = runs()
        val announced = mutableListOf<ChapterKey>()
        backgroundScope.launch { runs.finished.collect { announced += it } }
        runCurrent()

        val _ = runs.run(Subject(listOf("a")), always)
        runCurrent()
        val _ = storage.renew(listOf(chapter), "en") {}
        val _ = runs.run(Subject(listOf("a")), always)
        runCurrent()

        announced shouldBe listOf(chapter.key, chapter.key)
    }

    // A rewrite or a cleaned scanlation records nothing finished, but made whole it ends its Translate again mark, or its
    // earlier paid rewrites would be asked again for good
    @Test
    fun `a chapter in the reading language made whole again ends its Translate again mark`() = runTest {
        val runs = runs()
        val _ = storage.renew(listOf(chapter), "en") {}

        val _ = runs.run(Subject(listOf("a"), inReadingLanguage = true), always)
        runCurrent()

        cache.renewedAt(
            RenewedChapter(chapter.series.storedType, chapter.series.rawId, chapter.chapterUrl, "en"),
        ) shouldBe
            null
    }

    // Delete translation or Translate again renews a chapter's epochs while its run is under way
    @ParameterizedTest(name = "renewed after its plan began {0}: recorded finished {1}")
    @CsvSource("false, true", "true, false")
    fun `a chapter renewed after its plan began is not recorded finished by that plan's run`(
        renewed: Boolean,
        finished: Boolean,
    ) = runTest {
        val subject = Subject(listOf("a"), stamp = storage.planStamp())
        if (renewed) {
            val _ = storage.forget(listOf(chapter)) {}
        }

        val _ = runs().run(subject, always)

        (chapter.chapterId in folder.finished) shouldBe finished
    }

    private var changed = false

    // As the queue's: it finds out whether its plan still stands only as it is waited on
    private fun checking(tap: Tap?): TranslationCaller {
        var over = false
        return TranslationCaller(
            Consent.Agreed(tap) { Payees(Spending.payee(engine)) },
            held = { if (changed) over = true },
        ) { !over }
    }

    // The change lands while the last text request is out
    @Test
    fun `a chapter's name is not asked and paid for once its plan stopped standing`() = runTest {
        engine.chargesPerUse = true
        engine.onRequest = { changed = true }

        val _ = runs().run(Subject(listOf("a"), namesApart = true), checking(Tap()))

        engine.requests shouldBe listOf(listOf("a-1", "a-2"))
    }

    // Without a tap the run keeps the caller as it came, with one it adds what was spent before
    @ParameterizedTest(name = "under a tap {0}")
    @ValueSource(booleans = [true, false])
    fun `a novel's next chunk is not sent once its plan stopped standing`(tapped: Boolean) = runTest {
        engine.onRequest = { changed = true }
        val novel = TranslatedChapter(EntryId.Novel(1), 10, "src", "/n", "1", "/c1")

        val _ = runs().run(Subject(listOf("a"), novel, chunkSize = 1), checking(Tap().takeIf { tapped }))

        engine.requests shouldBe listOf(listOf("a-1"))
    }

    // A page's read asks its engine under the run's own gate, before any text job
    @ParameterizedTest(name = "under a tap {0}")
    @ValueSource(booleans = [true, false])
    fun `a manga's page is not read once its plan stopped standing`(tapped: Boolean) = runTest {
        changed = true
        val subject = Subject(listOf("a"))

        val _ = runs().run(subject, checking(Tap().takeIf { tapped }))

        subject.reads shouldBe emptyList()
    }

    // The name is its job's only line, so a job counted whole without it never reached the backup
    @Test
    fun `a name the main engine leaves blank is filled by the backup`() = runTest {
        engine.blanks = setOf(chapter.nameLine)
        backup = Engine("Backup")

        runs().run(Subject(listOf("a"), namesApart = true), always).name shouldBe "EN ${chapter.nameLine}"
    }

    // A reader runs a chapter again each time it draws it anew, and no engine's blank is stored
    @ParameterizedTest(name = "main {0}, tapped again {1}: asked {2} times each")
    @CsvSource("blank, false, 1", "blank, true, 2", "failing, false, 1", "blank with a failing backup, false, 1")
    fun `a name no engine answers is asked of each engine once under one tap`(
        main: String,
        tappedAgain: Boolean,
        times: Int,
    ) = runTest {
        if (main == "failing") engine.failing = setOf(chapter.nameLine) else engine.blanks = setOf(chapter.nameLine)
        val second = Engine("Backup").apply {
            if ("backup" in main) failing = setOf(chapter.nameLine) else blanks = setOf(chapter.nameLine)
        }
        backup = second
        listOf(engine, second).forEach { it.chargesPerUse = true }
        val agreed =
            Payees(
                listOf(engine, second).joinToString(TranslationPlanning.BILLED_TOGETHER, transform = Spending::payee),
            )
        val runs = runs()
        val tap = Tap()

        // Tapped again only once the first run came to its end
        listOf({ tap }, { if (tappedAgain) Tap() else tap }).forEach {
            val caller = TranslationCaller(Consent.Agreed(it()) { agreed }) { true }
            val _ = runs.run(Subject(listOf("a"), namesApart = true), caller)
        }

        listOf(engine, second).map { asked -> asked.requests.count { it == listOf(chapter.nameLine) } }
            .distinct() shouldBe listOf(times)
    }

    // Free or not, the tap that queued the chapter stands
    @ParameterizedTest(name = "engine charges {0}")
    @ValueSource(booleans = [true, false])
    fun `a name no engine answers is asked once more after Retranslate, under the same tap`(charges: Boolean) =
        runTest {
            engine.blanks = setOf(chapter.nameLine)
            engine.chargesPerUse = charges
            val runs = runs()
            val caller = TranslationCaller(Consent.Agreed(Tap()) { Payees(Spending.payee(engine)) }) { true }
            suspend fun run() = runs.run(Subject(listOf("a"), namesApart = true), caller)
            fun asked() = engine.requests.count { it == listOf(chapter.nameLine) }
            val _ = run()
            val before = asked()

            storage.renew(listOf(chapter), "en") {}
            repeat(2) { val _ = run() }

            asked() shouldBe before * 2
        }

    // The first part's failure names its chapter's, and a table of parts keeps no order of its own
    @Test
    fun `a run gives its parts in the order it came to them`() = runTest {
        val ids = listOf("c", "a", "d", "b")

        runs().run(Subject(ids), always).parts.keys.toList() shouldBe ids
    }

    @Test
    fun `a chapter whose name fails is still recorded, with no name`() = runTest {
        engine.failing = setOf(chapter.chapterName)

        val _ = runs().run(Subject(listOf("a"), namesApart = true), always)

        folder.finished shouldBe mapOf(chapter.chapterId to null)
    }

    @Test
    fun `progress counts the parts done and the units of every part in flight, and nothing once the run ends`() =
        runTest {
            val runs = runs()
            engine.gate = CompletableDeferred()
            // Each part's first unit lands, its second waits; a read's parts are answered one at a time
            engine.gated = { it.endsWith("-2") }
            val subject = Subject(listOf("k", "a", "b"), batch = 2, chunkSize = 1, keptIds = setOf("k"))
            val run = async { runs.run(subject, always) }
            runCurrent()

            val during = runs.progress(chapter.key).first()
            engine.gate!!.complete(Unit)
            run.await()

            (during to runs.progress(chapter.key).first()) shouldBe (RunProgress(1, 3, 1, 2) to null)
        }

    @Test
    fun `a second run of the chapter ending first leaves the first run's progress showing`() = runTest {
        val runs = runs()
        engine.gate = CompletableDeferred()
        engine.gated = { true }
        val first = async { runs.run(Subject(listOf("a", "b", "c")), always) }
        runCurrent()

        runs.run(Subject(listOf("k"), keptIds = setOf("k")), always)
        val afterSecond = runs.progress(chapter.key).first()
        engine.gate!!.complete(Unit)
        first.await()

        afterSecond?.parts shouldBe 3
    }

    @ParameterizedTest(name = "{0}: {1} reads the part before it {2}")
    @CsvSource(
        "the chapter's first part, a, false, true",
        "a part in the same read, b, true, true",
        "a part in the next read, c, true, true",
        "a part after a kept one, k2, false, true",
        "a part after a failed read, f2, false, true",
        "parts that do not follow on, b, false, false",
    )
    fun `a part goes with the units and answers of the part before it, when that part was answered in this run`(
        case: String,
        part: String,
        reads: Boolean,
        inSequence: Boolean,
    ) = runTest {
        val subject = Subject(
            listOf("a", "b", "c", "k", "k2", "f", "f2"),
            batch = 2,
            keptIds = setOf("k"),
            failures = mapOf("f" to ErrorCode.UNKNOWN),
            inSequence = inSequence,
        )

        runs().run(subject, always)

        engine.contexts.getValue("$part-1") shouldBe if (reads) {
            val before = subject.order.let { it[it.indexOf(part) - 1] }
            listOf(ContextUnit("$before-1", "EN $before-1"), ContextUnit("$before-2", "EN $before-2"))
        } else {
            emptyList()
        }
    }

    @Test
    fun `a part's units are told the text engine in the part's own language, else the plan's`() = runTest {
        val subject = Subject(listOf("a", "b"), ownFrom = mapOf("a" to "ja"))

        runs().run(subject, always)

        (engine.froms["a-1"] to engine.froms["b-1"]) shouldBe ("ja" to "ko")
    }

    @Test
    fun `a part that will not join a read starts the next one, and every part is read once`() = runTest {
        val subject = Subject(listOf("a", "big", "c", "d"), batch = 4, alone = setOf("big"))

        val result = runs().run(subject, always)

        subject.reads shouldBe listOf(listOf("a"), listOf("big"), listOf("c", "d"))
        result.parts.keys shouldBe setOf("a", "big", "c", "d")
    }

    @Test
    fun `a part nobody wants any more is stopped before its read, keeping the parts answered before it`() = runTest {
        var wanted = true
        engine.onRequest = { wanted = false }

        val result = runs().run(Subject(listOf("a", "b")), TranslationCaller(Consent.FREE) { wanted })

        result.parts shouldBe mapOf(
            "a" to PartResult.Whole(mapOf("a-1" to "EN a-1", "a-2" to "EN a-2"), engine.name),
            "b" to PartResult.Partial(emptyMap(), Reason.STOPPED),
        )
    }

    // Translate again leaves a chapter's plan key as it was, answers being keyed by what was sent, so a run begun after
    // the stop must not join the stopped run's parts, which pay for nothing more
    @Test
    fun `a run begun after its chapter was stopped reads its own parts`() = runTest {
        val runs = runs()
        engine.gate = CompletableDeferred()
        val stale = async { runs.run(Subject(listOf("a")), always) }
        runCurrent()
        runs.stop { it.key == chapter.key }
        val fresh = async { runs.run(Subject(listOf("a")), always) }
        runCurrent()

        engine.gate?.complete(Unit)
        val _ = stale.await()

        fresh.await().parts["a"] shouldBe PartResult.Whole(mapOf("a-1" to "EN a-1", "a-2" to "EN a-2"), engine.name)
    }

    // Its part asks one unit at a time, so a run that joined the stopped part would be cut off at the next request
    @Test
    fun `a run begun after its chapter was stopped is not cut off with the stopped run's part`() = runTest {
        val runs = runs()
        engine.gate = CompletableDeferred()
        val stale = async { runs.run(Subject(listOf("a"), chunkSize = 1), always) }
        runCurrent()
        runs.stop { it.key == chapter.key }
        val fresh = async { runs.run(Subject(listOf("a"), chunkSize = 1), always) }
        runCurrent()

        engine.gate?.complete(Unit)
        val _ = stale.await()

        fresh.await().parts["a"] shouldBe PartResult.Whole(mapOf("a-1" to "EN a-1", "a-2" to "EN a-2"), engine.name)
    }

    // Planned before Translate again or Delete translation, its answers are kept nowhere, so it asks for none, and a run
    // planned since, under the same key, pays for each of its two parts once
    @ParameterizedTest(name = "{0}, begun {1}")
    @CsvSource(
        "Translate again, before the next run",
        "Translate again, beside the next run",
        "Translate again, while it is under way",
        "Delete, before the next run",
        "Delete, beside the next run",
        "Delete, while it is under way",
    )
    fun `a run planned before its translation ended, but begun after, pays for nothing`(verb: String, begun: String) =
        runTest {
            val runs = runs()
            val late = Subject(listOf("a", "b"), stamp = storage.planStamp())
            val held = CompletableDeferred<Unit>()
            if (begun == "while it is under way") ending = held
            val verbRun = launch {
                val stop = { runs.stop { it.key == chapter.key } }
                if (verb == "Delete") {
                    val _ = storage.forget(listOf(chapter), stop = stop)
                } else {
                    storage.renew(listOf(chapter), "en", stop = stop)
                }
            }
            runCurrent()
            val lateRun = suspend { runs.run(late, always).parts.values.map { (it as? PartResult.Partial)?.reason } }
            val stopped = async { if (begun == "beside the next run") null else lateRun() }
            runCurrent()
            held.complete(Unit)
            verbRun.join()

            engine.gate = CompletableDeferred()
            val next = Subject(listOf("a", "b"), stamp = storage.planStamp())
            val fresh = async { runs.run(next, always) }
            runCurrent()
            val beside = async { if (begun == "beside the next run") lateRun() else null }
            runCurrent()
            engine.gate?.complete(Unit)

            (stopped.await() ?: beside.await()) shouldBe listOf(Reason.STOPPED, Reason.STOPPED)
            fresh.await().parts.values.all { it is PartResult.Whole } shouldBe true
            (engine.requests.size to rows.rows.size) shouldBe (2 to 4)
        }

    // A reader closed leaves its part in flight with no run of its own, which a verb then finds no run to stop for
    @ParameterizedTest(name = "{0}, the part in flight on its {1}: asked by the new run {2}")
    @CsvSource(
        "Translate again, text, true",
        "Translate again, read, true",
        "Delete, text, true",
        "Delete, read, true",
        "nothing, text, false",
        "nothing, read, false",
    )
    fun `a part left in flight is joined by a later run, unless its translation ended meanwhile`(
        verb: String,
        phase: String,
        anew: Boolean,
    ) = runTest {
        val runs = runs()
        val held = CompletableDeferred<Unit>()
        if (phase == "text") engine.gate = held
        val left = Subject(listOf("a"), stamp = storage.planStamp(), readGate = held.takeIf { phase == "read" })
        val closed = async { runs.run(left, always) }
        runCurrent()
        closed.cancel()
        runCurrent()

        val stop = { runs.stop { it.key == chapter.key } }
        when (verb) {
            "Delete" -> {
                val _ = storage.forget(listOf(chapter), stop = stop)
            }
            "Translate again" -> storage.renew(listOf(chapter), "en", stop = stop)
        }
        val next = Subject(listOf("a"), stamp = storage.planStamp())
        val fresh = async { runs.run(next, always) }
        runCurrent()
        held.complete(Unit)

        fresh.await().parts["a"] shouldBe PartResult.Whole(mapOf("a-1" to "EN a-1", "a-2" to "EN a-2"), engine.name)
        next.reads shouldBe listOf(listOf("a")).filter { anew }
        // One paid request for what is kept, beside the one already out as the translation ended
        engine.requests.size shouldBe if (anew && phase == "text") 2 else 1
    }

    @Test
    fun `a chapter renewed mid-run reads no further part, though its caller still wants it`() = runTest {
        val runs = runs()
        engine.onRequest = { runs.stop { it.key == chapter.key } }

        val result = runs.run(Subject(listOf("a", "b")), always)

        result.parts shouldBe mapOf(
            "a" to PartResult.Whole(mapOf("a-1" to "EN a-1", "a-2" to "EN a-2"), engine.name),
            "b" to PartResult.Partial(emptyMap(), Reason.STOPPED),
        )
    }

    @Test
    fun `a rate limit ends the rest of its own run, and only its own`() = runTest {
        val runs = runs()
        val failing = Subject(listOf("a", "b", "c"), failures = mapOf("a" to ErrorCode.RATE_LIMITED))
        val other = Subject(listOf("x", "y"), chapter = chapter.copy(chapterId = 11))

        val first = async { runs.run(failing, always) }
        val second = async { runs.run(other, always) }

        (failing.reads to first.await().parts.values.toSet()) shouldBe
            (listOf(listOf("a")) to setOf(PartResult.Failed(ErrorCode.RATE_LIMITED)))
        val _ = second.await()
        (11L in folder.finished) shouldBe true
    }

    // A manga page is a part, so a runaway model would else be paid its full cap on every page, and ending the run at
    // the first would keep every page after an odd one from ever being asked
    @ParameterizedTest(name = "charging {0}, answers broken as {1}, a backup {2}: asked {3}, the backup {4}")
    @CsvSource(
        nullValues = ["null"],
        value = [
            "true, CUT_OFF, null, a|b, null, 2",
            "true, MISQUOTED, null, a|b|c, null, 3",
            "false, CUT_OFF, null, a|b|c, null, 3",
            // The backup goes on alone, and ends the run only once its own answers are cut off
            "true, CUT_OFF, whole, a|b, a|b|c, 3",
            "true, CUT_OFF, blank, a|b, a|b|c, 3",
            "true, CUT_OFF, cut off, a|b, a|b, 2",
        ],
    )
    fun `the second text answer in a row cut off is the last its engine is paid for in the run`(
        charging: Boolean,
        broken: TranslationResult.Broken,
        backup: String?,
        asked: String,
        backupAsked: String?,
        reads: Int,
    ) = runTest {
        val last = setOf("a-2", "b-2", "c-2")
        val second = backup?.let { Engine("Backup") }
        listOfNotNull(engine, second).forEach {
            it.chargesPerUse = charging
            it.offline = false
        }
        engine.breaking = last
        engine.broken = broken
        second?.breaking = last
        if (backup == "blank") second?.blanks = last
        second?.broken = broken.takeIf { backup == "cut off" }
        val subject = Subject(listOf("a", "b", "c"), backup = second)
        val agreed = Payees(
            listOfNotNull(
                engine,
                second,
            ).joinToString(TranslationPlanning.BILLED_TOGETHER, transform = Spending::payee),
        )
        fun parts(engine: Engine) = engine.requests.map { it.first().substringBefore('-') }.distinct().joinToString("|")

        val result = runs().run(subject, TranslationCaller(Consent.Agreed(Tap()) { agreed }) { true })

        (parts(engine) to second?.let(::parts)) shouldBe (asked to backupAsked)
        subject.reads.size shouldBe reads
        val whole = backup == "whole"
        result.parts.values.map { it is PartResult.Whole } shouldBe List(3) { whole }
        if (reads == 2) result.parts.values.map { it.error }.distinct() shouldBe listOf(ErrorCode.CUT_OFF)
    }

    private fun tapped(tap: Tap = Tap()) =
        TranslationCaller(Consent.Agreed(tap) { Payees(Spending.payee(engine)) }) { true }

    // One of a page's shorter lines, asked as the page is drawn: kept nowhere, its answer told by the engine's requests
    private suspend fun shorten(line: String, gate: SpendGate) = withContext(gate) {
        paid.texts(
            engine,
            listOf(Ask(line, "shorter $line")),
            { TranslationRequest(it, "en", "en") },
            cached = { emptyMap() },
            judge = { _, answer -> answer.takeIf(String::isNotBlank) },
            store = { true },
        )
    }

    private infix fun Asked.End?.shouldBeCutOff(cutOff: Boolean) =
        ((this as? Asked.End.Failed)?.error?.code == ErrorCode.CUT_OFF) shouldBe cutOff

    // The backup answers each page whole, so only its cramped lines go to the main engine between the pages
    @Test
    fun `a shorter line answered whole leaves the count of cut-off pages as it was`() = runTest {
        val backup = Engine("Backup")
        engine.chargesPerUse = true
        engine.broken = TranslationResult.Broken.CUT_OFF
        engine.breaking = setOf("a-2", "b-2", "c-2")
        val subject = Subject(
            listOf("a", "b", "c"),
            backup = backup,
            applying = { part, gate -> val _ = shorten("line $part", gate) },
        )

        val _ = runs().run(subject, tapped())

        engine.requests.map { it.first() } shouldBe listOf("a-1", "line a", "b-1")
    }

    // Paid for under both taps, so both remember it, and the run that joined has nothing to read its pages again for
    @ParameterizedTest(name = "cut off as they are applied {0}")
    @ValueSource(booleans = [false, true])
    fun `pages of one group cut off by their own answers are not done again for a run that joined them`(
        applied: Boolean,
    ) = runTest {
        val pages = listOf("a", "b")
        engine.chargesPerUse = true
        engine.broken = TranslationResult.Broken.CUT_OFF
        engine.breaking = if (applied) setOf("line a", "line b") else setOf("a-2", "b-2")
        engine.gate = CompletableDeferred()
        val runs = runs()
        val taps = List(2) { Tap() }
        val subjects = taps.map {
            Subject(
                pages,
                batch = 2,
                applyFailures = if (applied) pages.associateWith { ErrorCode.CUT_OFF } else emptyMap(),
                applying = { part, gate -> if (applied) shorten("line $part", gate).end shouldBeCutOff true },
            )
        }
        val both = subjects.zip(taps) { subject, tap ->
            async { runs.run(subject, tapped(tap)) }.also { runCurrent() }
        }
        engine.gate!!.complete(Unit)

        both.awaitAll().map { run -> run.parts.values.map { it.error } } shouldBe
            List(2) { List(2) { ErrorCode.CUT_OFF } }
        engine.requests.map { it.first() } shouldBe
            if (applied) listOf("a-1", "b-1", "line a", "line b") else listOf("a-1", "b-1")
        subjects.map { it.reads.toList() } shouldBe listOf(listOf(pages), emptyList())
        taps.map { it.refusal(engine) != null } shouldBe listOf(true, true)
    }

    // How the engine leaves every line in [lines] unanswered
    private fun leaveUnanswered(cutOff: Boolean, lines: Set<String>) {
        engine.broken = TranslationResult.Broken.CUT_OFF.takeIf { cutOff }
        engine.breaking = lines.takeIf { cutOff }.orEmpty()
        engine.blanks = lines.takeIf { !cutOff }.orEmpty()
    }

    // Only where the line was asked is it known to be of no use, as a page's own request may well answer it
    @ParameterizedTest(name = "cut off {0}, the line held by another chapter {1}")
    @CsvSource("true, false", "true, true", "false, false", "false, true")
    fun `a line one page was left without is asked for the next page that holds it, under the same tap`(
        cutOff: Boolean,
        anotherChapter: Boolean,
    ) = runTest {
        engine.chargesPerUse = true
        leaveUnanswered(cutOff, setOf("え？"))
        engine.onRequest = { if (engine.requests.size == 2) leaveUnanswered(cutOff, emptySet()) }
        val lines = mapOf("a" to listOf("a-1", "え？"), "b" to listOf("b-1", "え？"))
        val tap = Tap()
        val runs = runs()

        val results = if (anotherChapter) {
            val first = runs.run(Subject(listOf("a"), lines = lines), tapped(tap))
            val second = Subject(listOf("a"), chapter.copy(chapterId = 11), lines = mapOf("a" to lines.getValue("b")))
            first.parts.values + runs.run(second, tapped(tap)).parts.values
        } else {
            runs.run(Subject(listOf("a", "b"), lines = lines), tapped(tap)).parts.values
        }

        engine.requests shouldBe listOf(lines.getValue("a"), lines.getValue("b"))
        results.map { it is PartResult.Whole } shouldBe listOf(false, true)
    }

    // The rest stays shown, and only a tap asks for the line again
    @ParameterizedTest(name = "cut off {0}")
    @ValueSource(booleans = [false, true])
    fun `a page short of one line ends the same each time it is run, until a tap asks for that line alone`(
        cutOff: Boolean,
    ) = runTest {
        engine.chargesPerUse = true
        leaveUnanswered(cutOff, setOf("a-2"))
        val tap = Tap()
        val runs = runs()

        val ends = List(3) { runs.run(Subject(listOf("a")), tapped(tap)).parts.getValue("a") }
        val asked = engine.requests.toList()
        leaveUnanswered(cutOff, emptySet())
        val retried = runs.run(Subject(listOf("a")), tapped()).parts.getValue("a")

        ends.distinct().single().let {
            it.answers shouldBe mapOf("a-1" to "EN a-1")
            it.error shouldBe ErrorCode.CUT_OFF.takeIf { cutOff }
        }
        asked shouldBe listOf(listOf("a-1", "a-2"))
        engine.requests.drop(1) shouldBe listOf(listOf("a-2"))
        (retried is PartResult.Whole) shouldBe true
    }

    // The page's answer landed before the tap was made, its group still busy with the page after it
    @ParameterizedTest(name = "cut off {0}, joined under another tap {1}")
    @CsvSource("true, true", "true, false", "false, true", "false, false")
    fun `Retry on a page whose group is still working asks it anew, a run under the same tap does not`(
        cutOff: Boolean,
        another: Boolean,
    ) = runTest {
        engine.chargesPerUse = true
        leaveUnanswered(cutOff, setOf("a-2"))
        engine.gate = CompletableDeferred()
        engine.gated = { it == "b-1" }
        val runs = runs()
        val tap = Tap()
        val first = async { runs.run(Subject(listOf("a", "b"), batch = 2), tapped(tap)) }
        runCurrent()

        leaveUnanswered(cutOff, emptySet())
        val second = async {
            runs.run(Subject(listOf("a", "b"), batch = 2), if (another) tapped() else tapped(tap))
        }
        runCurrent()
        engine.gate!!.complete(Unit)

        (first.await().parts.getValue("a") is PartResult.Whole) shouldBe false
        (second.await().parts.getValue("a") is PartResult.Whole) shouldBe another
        engine.requests shouldBe
            listOf(listOf("a-1", "a-2"), listOf("b-1", "b-2")) + listOf(listOf("a-2")).filter { another }
    }

    // The same on the backup engine, once the main one is down
    @Test
    fun `a line the backup left out on one page is asked for the next page that holds it`() = runTest {
        engine.failing = setOf("a-1", "b-1")
        val backup = Engine("Backup").apply {
            chargesPerUse = true
            blanks = setOf("え？")
            onRequest = { if (requests.size == 2) blanks = emptySet() }
        }
        val lines = mapOf("a" to listOf("a-1", "え？"), "b" to listOf("b-1", "え？"))
        val consent = Consent.Agreed(Tap()) { Payees(Spending.payee(backup)) }

        val _ = runs().run(
            Subject(listOf("a", "b"), lines = lines, backup = backup),
            TranslationCaller(consent) { true },
        )

        backup.requests shouldBe listOf(lines.getValue("a"), lines.getValue("b"))
    }

    // Nobody paid a free engine, and a caller under no tap has nothing to ask one that charges with
    @ParameterizedTest(name = "charging {0}")
    @ValueSource(booleans = [false, true])
    fun `a part joined under no tap is not asked again for the line it was left without`(charges: Boolean) = runTest {
        engine.chargesPerUse = charges
        engine.blanks = setOf("a-2")
        engine.gate = CompletableDeferred()
        val runs = runs()
        val first = async { runs.run(Subject(listOf("a")), if (charges) tapped() else always) }
        runCurrent()
        val second = async { runs.run(Subject(listOf("a")), always) }
        runCurrent()
        engine.gate!!.complete(Unit)

        second.await() shouldBe first.await()
        // A free engine is asked once more by the call itself
        engine.requests.size shouldBe if (charges) 1 else 2
    }

    // A limit would only be met again, and a page made whole needs nothing more, whatever a side request came to
    @ParameterizedTest
    @EnumSource(ErrorCode::class, names = ["UNKNOWN", "RATE_LIMITED"])
    fun `a part joined that ended by a failure, or whole, is not asked again for what it went without`(
        ends: ErrorCode,
    ) = runTest {
        engine.chargesPerUse = true
        engine.blanks = setOf("one")
        val drawing = CompletableDeferred<Unit>()
        val runs = runs()
        fun subject() = Subject(
            listOf("a"),
            applying = { _, gate ->
                shorten("one", gate).answers shouldBe emptyMap()
                drawing.await()
            },
            applyFailures = mapOf("a" to ends).filterValues { it == ErrorCode.RATE_LIMITED },
        )
        val first = async { runs.run(subject(), tapped()) }
        runCurrent()
        engine.blanks = emptySet()
        val second = async { runs.run(subject(), tapped()) }
        runCurrent()
        drawing.complete(Unit)

        second.await() shouldBe first.await()
        engine.requests.map { it.first() } shouldBe listOf("a-1", "one")
    }

    @Test
    fun `text answers cut off with a whole one between them end only their own parts`() = runTest {
        engine.chargesPerUse = true
        engine.broken = TranslationResult.Broken.CUT_OFF
        engine.breaking = setOf("a-2", "c-2", "e-2")

        val result = runs().run(Subject(listOf("a", "b", "c", "d", "e")), tapped())

        engine.requests.map { it.first() } shouldBe listOf("a-1", "b-1", "c-1", "d-1", "e-1")
        result.parts.mapValues { it.value.error } shouldBe
            mapOf(
                "a" to ErrorCode.CUT_OFF,
                "b" to null,
                "c" to ErrorCode.CUT_OFF,
                "d" to null,
                "e" to ErrorCode.CUT_OFF,
            )
    }

    // Counted with the taps beside it, as the queue's chapters are, each cut off once
    @Test
    fun `a part cut off as another chapter's was is the run's last to be asked`() = runTest {
        engine.chargesPerUse = true
        engine.broken = TranslationResult.Broken.CUT_OFF
        engine.breaking = setOf("a-2")
        val among = CutOffs()
        Tap(among).cutOff(engine)

        val result = runs().run(Subject(listOf("a", "b", "c")), tapped(Tap(among)))

        engine.requests.map { it.first() } shouldBe listOf("a-1")
        result.parts.values.map { it.error }.distinct() shouldBe listOf(ErrorCode.CUT_OFF)
    }

    // A page's shorter lines go to the same engine as its text, so they are counted with it
    @Test
    fun `an engine cut off as a part is applied counts with its text's answers`() = runTest {
        engine.chargesPerUse = true
        engine.broken = TranslationResult.Broken.CUT_OFF
        engine.breaking = setOf("b-2", "line a")
        val subject = Subject(
            listOf("a", "b", "c"),
            applyFailures = mapOf("a" to ErrorCode.CUT_OFF),
            applying = { part, gate -> if (part != "c") shorten("line $part", gate).end shouldBeCutOff true },
        )

        val result = runs().run(subject, tapped())

        engine.requests.map { it.first() } shouldBe listOf("a-1", "line a", "b-1")
        result.parts.getValue("c") shouldBe PartResult.Failed(ErrorCode.CUT_OFF, paidCutOff = true)
    }

    // The engine beside it charging says nothing of what a Retry of the part cut off costs
    @ParameterizedTest(name = "cut off as a line was shortened {0}, reader charges {1}: paid {2}")
    @CsvSource("true, true, false", "true, false, true", "false, true, true", "false, false, false")
    fun `a part cut off is paid for where the engine that cut it off charges`(
        ofText: Boolean,
        readerCharges: Boolean,
        paid: Boolean,
    ) = runTest {
        val subject = Subject(
            listOf("a"),
            applyFailures = mapOf("a" to ErrorCode.CUT_OFF),
            ofText = ofText,
            reader = Engine().apply { chargesPerUse = readerCharges },
            shortens = Engine().apply { chargesPerUse = !readerCharges },
        )

        runs().run(subject, tapped()).parts.getValue("a").paidCutOff shouldBe paid
    }

    // Stopped for its text by another chapter under the same tap, as an export's, the engine still reads images
    @ParameterizedTest(name = "cut off as it was read {0}")
    @ValueSource(booleans = [true, false])
    fun `a question about a page's images cut off ends that page alone though the engine is stopped for its text`(
        read: Boolean,
    ) = runTest {
        engine.chargesPerUse = true
        val tap = Tap().also { tap -> repeat(2) { tap.cutOff(engine) } }
        val failure = mapOf("a" to ErrorCode.CUT_OFF)
        val subject = Subject(
            listOf("a", "b", "c"),
            failures = if (read) failure else emptyMap(),
            applyFailures = if (read) emptyMap() else failure,
            ofText = false,
            lines = listOf("a", "b", "c").associateWith { emptyList() },
        )

        val result = runs().run(subject, tapped(tap))

        subject.reads shouldBe listOf(listOf("a"), listOf("b"), listOf("c"))
        result.parts.mapValues { it.value.error } shouldBe mapOf("a" to ErrorCode.CUT_OFF, "b" to null, "c" to null)
    }

    // The first run is held drawing, so its count still stands as the second begins
    @ParameterizedTest(name = "another tap {0}: asked again {1}")
    @CsvSource("true, true", "false, false")
    fun `a run beside one whose engine was stopped asks it again only under another tap`(
        another: Boolean,
        again: Boolean,
    ) = runTest {
        engine.chargesPerUse = true
        engine.offline = false
        engine.broken = TranslationResult.Broken.CUT_OFF
        engine.breaking = setOf("a-2", "b-2")
        val runs = runs()
        val held = CompletableDeferred<Unit>()
        val tap = tapped()
        val first = async { runs.run(Subject(listOf("a", "b"), applyGate = held), tap) }
        runCurrent()

        val second = runs.run(Subject(listOf("c")), if (another) tapped() else tap)
        held.complete(Unit)
        val _ = first.await()

        ("c-1" in engine.requests.map { it.first() }) shouldBe again
        (second.parts.getValue("c") is PartResult.Whole) shouldBe again
    }

    // Joined before its text was asked, the part is asked under the tap that still allows it; after, it was refused, and
    // the tap's own run asks it once the other lets it go
    @ParameterizedTest(name = "joined once refused {0}")
    @ValueSource(booleans = [false, true])
    fun `a part of a run whose tap stopped the engine is asked under a tap that joins it`(late: Boolean) = runTest {
        engine.chargesPerUse = true
        engine.offline = false
        engine.broken = TranslationResult.Broken.CUT_OFF
        engine.breaking = setOf("one", "two")
        val runs = runs()
        val reading = CompletableDeferred<Unit>()
        val drawing = CompletableDeferred<Unit>()
        val stops = Subject(
            listOf("a", "b"),
            readGate = reading,
            readHeld = { it == "b" },
            applying = { part, gate ->
                if (part == "a") {
                    listOf("one", "two").forEach { shorten(it, gate).end shouldBeCutOff true }
                    drawing.await()
                }
            },
        )
        val first = async { runs.run(stops, tapped()) }
        runCurrent()
        if (late) reading.complete(Unit)
        runCurrent()
        val second = async { runs.run(Subject(listOf("b")), tapped()) }
        runCurrent()
        reading.complete(Unit)
        drawing.complete(Unit)

        first.await().parts.getValue("b").error shouldBe ErrorCode.CUT_OFF.takeIf { late }
        second.await().parts.getValue("b") shouldBe
            PartResult.Whole(mapOf("b-1" to "EN b-1", "b-2" to "EN b-2"), engine.name)
        engine.requests.map { it.first() } shouldBe listOf("a-1", "one", "two", "b-1")
    }

    // The backup answered its text, so only the shorter lines asked as it is applied meet the stopped engine
    @Test
    fun `a part whose lines another tap's run left unasked is asked for them under this tap`() = runTest {
        engine.chargesPerUse = true
        engine.broken = TranslationResult.Broken.CUT_OFF
        engine.breaking = setOf("one", "two")
        val backup = Engine("Backup")
        val runs = runs()
        val drawing = CompletableDeferred<Unit>()
        val stops = Subject(
            listOf("a", "b"),
            applying = { part, gate ->
                if (part == "a") {
                    listOf("one", "two").forEach { shorten(it, gate).end shouldBeCutOff true }
                } else {
                    shorten("three", gate).end shouldBeCutOff true
                    drawing.await()
                }
            },
            applyFailures = mapOf("b" to ErrorCode.CUT_OFF),
            backup = backup,
        )
        val first = async { runs.run(stops, tapped()) }
        runCurrent()
        val lines = Subject(
            listOf("b"),
            backup = backup,
            applying = { _, gate -> shorten("three", gate).end shouldBeCutOff false },
        )
        val second = async { runs.run(lines, tapped()) }
        runCurrent()
        drawing.complete(Unit)

        first.await().parts.getValue("b") shouldBe PartResult.Failed(ErrorCode.CUT_OFF, ofText = true)
        (second.await().parts.getValue("b") is PartResult.Whole) shouldBe true
        engine.requests.map { it.first() } shouldBe listOf("a-1", "one", "two", "three")
    }

    @Test
    fun `a part cut off by its own answer is not asked again for a run that joined it`() = runTest {
        engine.chargesPerUse = true
        engine.broken = TranslationResult.Broken.CUT_OFF
        engine.breaking = setOf("a-2")
        engine.gate = CompletableDeferred()
        val runs = runs()
        val first = async { runs.run(Subject(listOf("a")), tapped()) }
        runCurrent()
        val second = async { runs.run(Subject(listOf("a")), tapped()) }
        runCurrent()
        engine.gate!!.complete(Unit)
        val _ = first.await()

        second.await().parts.getValue("a").error shouldBe ErrorCode.CUT_OFF
        engine.requests.size shouldBe 1
    }

    @Test
    fun `a second run of a part in flight waits on it rather than reading it again`() = runTest {
        val runs = runs()
        engine.gate = CompletableDeferred()
        val subject = Subject(listOf("a"))

        val first = async { runs.run(subject, always) }
        runCurrent()
        val second = async { runs.run(subject, always) }
        runCurrent()
        engine.gate!!.complete(Unit)

        (subject.reads to (first.await().parts == second.await().parts)) shouldBe (listOf(listOf("a")) to true)
    }

    @Test
    fun `a caller that may not pay reads nothing and is given the kept parts`() = runTest {
        val subject = Subject(listOf("k", "a"), keptIds = setOf("k"))

        val result = runs().run(subject, TranslationCaller(Consent.KeptOnly) { true })

        (subject.reads to result.parts) shouldBe (
            emptyList<List<String>>() to mapOf(
                "k" to PartResult.Whole(emptyMap(), engine.name),
                "a" to PartResult.Partial(emptyMap(), Reason.NOT_ASKED),
            )
            )
        // Open while wanted, so what was read before can be drawn again, but paying nothing
        subject.gates shouldBe listOf(Triple(true, true, false))
    }

    @Test
    fun `a kept part arriving while a group is in flight is counted at once`() = runTest {
        val runs = runs()
        engine.gate = CompletableDeferred()
        val subject = Subject(listOf("a", "k"), keptIds = setOf("k"))
        val run = async { runs.run(subject, always) }
        runCurrent()

        val during = runs.progress(chapter.key).first()
        engine.gate!!.complete(Unit)
        run.await()

        during?.partsDone shouldBe 1
    }

    @Test
    fun `only the parts read are applied, and a part whose read failed keeps its failure`() = runTest {
        val subject = Subject(listOf("a", "b"), batch = 2, failures = mapOf("b" to ErrorCode.UNKNOWN))

        val result = runs().run(subject, always)

        (subject.applied to result.parts.getValue("b")) shouldBe
            (listOf(listOf("a")) to PartResult.Failed(ErrorCode.UNKNOWN))
    }

    @Test
    fun `a run that joins a part in flight is handed its kept output once it lands`() = runTest {
        val runs = runs()
        engine.gate = CompletableDeferred()
        val starter = Subject(listOf("a"))
        val joiner = Subject(listOf("a"))

        val first = async { runs.run(starter, always) }
        runCurrent()
        val second = async { runs.run(joiner, always) }
        runCurrent()
        engine.gate!!.complete(Unit)
        first.await()
        second.await()

        (joiner.reads to joiner.shown) shouldBe (emptyList<List<String>>() to listOf("a"))
    }

    // Whatever is asked after an answer nothing could store is billed and lost the same way
    @ParameterizedTest(name = "the {0}: asked {1}")
    @CsvSource("read's answer, 0", "text's answer, 1")
    fun `no part's text is asked once an answer could be kept nowhere`(unstored: String, requests: Int) = runTest {
        rows.full = true
        val ends = if (unstored == "read's answer") mapOf("a" to ErrorCode.STORAGE_FAILED) else emptyMap()

        val _ = runs().run(Subject(listOf("a", "b", "c"), batch = 2, ends = ends), always)

        engine.requests.size shouldBe requests
    }

    // A reader runs a chapter again each time it comes back within reach, all under the one tap. Kept nowhere, the
    // answer paid for would be paid for each time; another tap asks for it anew
    @ParameterizedTest(name = "asked by {0}, charges {1}, scrolled away as it {2}: {3} requests, {4} after another tap")
    @CsvSource(
        "the reader, true, ended, 1, 2",
        "the reader, true, drew, 1, 2",
        "the reader, true, asked, 1, 2",
        "the queue, true, ended, 1, 2",
        "the queue, true, drew, 1, 2",
        "the reader, false, ended, 4, 5",
    )
    fun `a chapter nothing could store is paid for once a tap, however often the reader comes back`(
        askedBy: String,
        charges: Boolean,
        left: String,
        requests: Int,
        afterTap: Int,
    ) = runTest {
        engine.chargesPerUse = charges
        rows.full = true
        val payees = { Payees(Spending.payee(engine)).takeIf { charges } }
        val queued = MutableStateFlow(emptyMap<ChapterKey, TapAsk>())
        val chapters = AskedChapters(StoredType.MANGA, queued, payees, TranslationTaps())
        val runs = runs()
        suspend fun visit(leaves: String) {
            val drawing = CompletableDeferred<Unit>()
            val asking = CompletableDeferred<Unit>()
            engine.gate = asking.takeIf { leaves == "asked" }
            var here = true
            val caller = TranslationCaller(chapters.consent(chapter.chapterId, payees())) { here }
            val visit = launch {
                val _ = runs.run(Subject(listOf("a"), applyGate = drawing.takeIf { leaves == "drew" }), caller)
            }
            runCurrent()
            here = leaves == "ended"
            if (!here) visit.cancel()
            asking.complete(Unit)
            drawing.complete(Unit)
            advanceUntilIdle()
        }
        if (askedBy == "the queue") {
            val ask = TapAsk(Payees(Spending.payee(engine)))
            queued.value = mapOf(ChapterKey(StoredType.MANGA, chapter.chapterId) to ask)
        } else {
            chapters.ask(chapter.chapterId)
        }

        visit(left)
        repeat(3) { visit("ended") }
        engine.requests.size shouldBe requests

        chapters.ask(chapter.chapterId)
        visit("ended")
        engine.requests.size shouldBe afterTap
    }

    private suspend fun TestScope.visit(runs: TranslationRun, chapters: AskedChapters) {
        val payees = Payees(Spending.payee(engine))
        val caller = TranslationCaller(chapters.consent(chapter.chapterId, payees)) { true }
        val _ = runs.run(Subject(listOf("a"), stamp = storage.planStamp()), caller)
        advanceUntilIdle()
    }

    private fun askedChapters() = Payees(Spending.payee(engine)).let { payees ->
        AskedChapters(StoredType.MANGA, MutableStateFlow(emptyMap()), { payees }, storage.taps)
    }

    // How a page's first line is left, and what each later visit then sends of it and a second page, one line a request, its
    // engine well again
    @ParameterizedTest(name = "{0}: opened again it sends {1}, and once tapped again {2}")
    @CsvSource(
        "cut off, 0, 4",
        "declined, 0, 4",
        "unreadable, 0, 4",
        "a network fault, 4, 0",
        "a rate limit, 4, 0",
        "a refused key, 4, 0",
        "cut off with the backup out of reach, 2, 2",
        "a network fault with the backup's declined, 4, 0",
        "cut off with a page still to load, 2, 2",
        "cut off as the reader leaves, 2, 2",
        "cut off then given Translate again, 4, 0",
    )
    fun `a chapter whose last run was answered to no use waits for a tap, and any other carries on`(
        left: String,
        reopened: Int,
        tapped: Int,
    ) = runTest {
        engine.chargesPerUse = true
        val second = Engine("Backup").apply { chargesPerUse = true }.takeIf { "backup" in left }
        val payees =
            Payees(
                listOfNotNull(
                    engine,
                    second,
                ).joinToString(TranslationPlanning.BILLED_TOGETHER, transform = Spending::payee),
            )
        val chapters = AskedChapters(StoredType.MANGA, MutableStateFlow(emptyMap()), { payees }, storage.taps)
        val runs = runs()
        var here = true
        suspend fun visit(pages: List<String> = listOf("a", "b"), count: Int = pages.size) {
            here = true
            val subject =
                Subject(pages, partCount = count, chunkSize = 1, stamp = storage.planStamp(), backup = second)
            val _ = runs.run(subject, TranslationCaller(chapters.consent(chapter.chapterId, payees)) { here })
        }
        engine.failing = setOf("a-1")
        engine.failure = when {
            left.startsWith("cut off") -> ErrorCode.CUT_OFF
            left == "declined" -> ErrorCode.DECLINED
            left == "unreadable" -> ErrorCode.BAD_ANSWER
            left == "a rate limit" -> ErrorCode.RATE_LIMITED
            left == "a refused key" -> ErrorCode.API_KEY_INVALID
            else -> ErrorCode.NETWORK_ERROR
        }
        second?.failing = setOf("a-1", "a-2")
        second?.failure = if (left.endsWith("declined")) ErrorCode.DECLINED else ErrorCode.NETWORK_ERROR
        if (left.endsWith("leaves")) engine.onRequest = { here = false }
        chapters.ask(chapter.chapterId)
        visit(listOf("a"), if ("still to load" in left) 2 else 1)
        engine.failing = emptySet()
        engine.onRequest = {}
        if (left.endsWith("again")) storage.renew(listOf(chapter), "en") {}
        engine.requests.clear()

        visit()
        val again = engine.requests.size
        engine.requests.clear()
        chapters.ask(chapter.chapterId)
        visit()

        (again to engine.requests.size) shouldBe (reopened to tapped)
    }

    @ParameterizedTest(name = "{0}, the backup {1}: {2} left")
    @CsvSource(
        "API_KEY_INVALID, not there, 0",
        "API_KEY_INVALID, whole, 0",
        "API_KEY_INVALID, cut off, 0",
        "API_KEY_MISSING, not there, 0",
        "RATE_LIMITED, not there, 2",
        "RATE_LIMITED, whole, 2",
        "NETWORK_ERROR, not there, 2",
    )
    fun `a refused key ends a tap for chapters to come, and what may pass does not`(
        error: ErrorCode,
        second: String,
        left: Int,
    ) = runTest {
        engine.chargesPerUse = true
        engine.failing = setOf("a-1")
        engine.failure = error
        val backup = Engine("Backup").takeIf { second != "not there" }?.apply {
            chargesPerUse = true
            if (second == "cut off") failing = setOf("a-1")
            failure = ErrorCode.CUT_OFF
        }
        val payees = Payees(
            listOfNotNull(engine, backup)
                .joinToString(TranslationPlanning.BILLED_TOGETHER, transform = Spending::payee),
        )
        val series = chapter.owner.address
        storage.taps.askAhead(chapter, setOf(series), payees, more = 2)
        val caller = TranslationCaller(askedChapters().consent(chapter.chapterId, payees)) { true }

        val _ = runs()
            .run(Subject(listOf("a"), stamp = storage.planStamp(), backup = backup), caller)

        storage.taps.left(chapter.key.type, series).first() shouldBe left
    }

    // A changed name, prompt or font may make new questions of a chapter paid for whole, whoever's tap paid
    @ParameterizedTest(name = "run by {0}")
    @ValueSource(strings = ["the reader", "another caller"])
    fun `a chapter translated whole is paid for no further under the tap made before it`(by: String) = runTest {
        engine.chargesPerUse = true
        val payees = Payees(Spending.payee(engine))
        val runs = runs()
        val chapters = askedChapters().apply { ask(chapter.chapterId) }
        val other = TranslationCaller(Consent.Agreed(Tap()) { payees }) { true }
        suspend fun run(part: String, caller: TranslationCaller) =
            runs.run(Subject(listOf(part), stamp = storage.planStamp()), caller)
        fun reader() = TranslationCaller(chapters.consent(chapter.chapterId, payees)) { true }
        val _ = run("a", if (by == "the reader") reader() else other)
        engine.requests.clear()

        val _ = run("b", reader())
        val under = engine.requests.size
        chapters.ask(chapter.chapterId)
        val _ = run("b", reader())

        (under to engine.requests.size) shouldBe (0 to 1)
    }

    // The reader closed while its request is out, for the chapter's text or for its name asked alone
    @ParameterizedTest(name = "stored {0}, the {1} out: the tap is spent {2}")
    @CsvSource("false, name, true", "false, text, true", "true, name, false")
    fun `a caller that left while its answer was out has its tap spent where nothing could keep it`(
        stored: Boolean,
        out: String,
        spent: Boolean,
    ) = runTest {
        engine.chargesPerUse = true
        engine.gate = CompletableDeferred()
        engine.gated = { (it == chapter.nameLine) == (out == "name") }
        val tap = Tap()
        val caller = TranslationCaller(Consent.Agreed(tap) { Payees(Spending.payee(engine)) }) { true }
        val runs = runs()
        val reader = async { runs.run(Subject(listOf("a"), namesApart = true), caller) }
        runCurrent()

        reader.cancel()
        rows.full = !stored
        engine.gate?.complete(Unit)
        advanceUntilIdle()

        tap.unstored shouldBe spent
    }

    @Test
    fun `Clear after an unstored answer leaves its tap spent, and another pays once and is kept`() = runTest {
        engine.chargesPerUse = true
        rows.full = true
        val runs = runs()
        val chapters = askedChapters().apply { ask(chapter.chapterId) }
        visit(runs, chapters)

        val _ = storage.clear()
        rows.full = false
        visit(runs, chapters)
        val afterClear = engine.requests.size
        chapters.ask(chapter.chapterId)
        repeat(2) { visit(runs, chapters) }

        (afterClear to engine.requests.size) shouldBe (1 to 2)
        rows.rows.size shouldBe 2
    }

    // Translate again ends no tap, so the run planned after it may pay once; what neither run could store then ends it
    @Test
    fun `Translate again with an answer out that nothing can store pays for one more, and no other`() = runTest {
        engine.chargesPerUse = true
        engine.gate = CompletableDeferred()
        val runs = runs()
        val chapters = askedChapters().apply { ask(chapter.chapterId) }
        val out = launch { visit(runs, chapters) }
        runCurrent()

        rows.full = true
        storage.renew(listOf(chapter), "en") { runs.stop { it.key == chapter.key } }
        engine.gate?.complete(Unit)
        out.join()
        repeat(3) { visit(runs, chapters) }

        engine.requests.size shouldBe 2
        chapters.mayTranslate(chapter.chapterId, Payees(Spending.payee(engine))) shouldBe false
    }

    // An output the folder refused is made again for free from the answers kept, so its tap still stands
    @ParameterizedTest(name = "text not stored {0}, applied as {1}: the tap pays for no other run {2}")
    @CsvSource("true, DECLINED, true", "false, STORAGE_FAILED, false", "true, , true", "false, , false")
    fun `a tap is told of an answer nothing could store, not of an output`(
        full: Boolean,
        applied: ErrorCode?,
        told: Boolean,
    ) =
        runTest {
            engine.chargesPerUse = true
            rows.full = full
            val tap = Tap()
            val caller = TranslationCaller(Consent.Agreed(tap) { Payees(Spending.payee(engine)) }) { true }
            val failures = applied?.let { mapOf("a" to it) }.orEmpty()

            val _ = runs().run(Subject(listOf("a"), applyFailures = failures), caller)

            tap.unstored shouldBe told
        }

    // A run whose plan names a backup joins the part a run without one started, and its backup fills what that left
    @Test
    fun `a run planned with a backup joins a part in flight planned without one, and its backup fills the part`() =
        runTest {
            val runs = runs()
            val backup = object : TranslationEngine {
                override val id = 8L
                override val name = "Backup"
                override val requiresApiKey = false
                override val isOffline = true
                override val tags = TagHandling.AS_WRITTEN
                override val cacheKey = "backup"
                override suspend fun translate(request: TranslationRequest) =
                    TranslationResult.Success(request.texts.map { "BK $it" })
            }
            engine.blanks = setOf("a-2")
            val reading = CompletableDeferred<Unit>()
            val starter = Subject(listOf("a"), readGate = reading)
            val joiner = Subject(listOf("a"), backup = backup)

            val first = async { runs.run(starter, always) }
            runCurrent()
            val second = async { runs.run(joiner, always) }
            runCurrent()
            reading.complete(Unit)
            first.await()

            val filled = PartResult.Whole(mapOf("a-1" to "EN a-1", "a-2" to "BK a-2"), "Engine + Backup")
            (joiner.reads to second.await().parts.getValue("a")) shouldBe (emptyList<List<String>>() to filled)
        }

    // The backup is lent by the run whose plan names it, for as long as that run wants the part: once it does not, the
    // run left is never sent through a backup its own plan never named
    @Test
    fun `a backup lent by a run that no longer wants the part is not sent its gaps`() = runTest {
        val runs = runs()
        val backupAsked = mutableListOf<List<String>>()
        val backup = object : TranslationEngine {
            override val id = 8L
            override val name = "Backup"
            override val requiresApiKey = false
            override val isOffline = true
            override val tags = TagHandling.AS_WRITTEN
            override val cacheKey = "backup"
            override suspend fun translate(request: TranslationRequest) =
                TranslationResult.Success(request.texts.map { "BK $it" }).also { backupAsked += request.texts }
        }
        engine.blanks = setOf("a-2")
        val reading = CompletableDeferred<Unit>()
        val starter = Subject(listOf("a"), readGate = reading)
        val lender = Subject(listOf("a"), backup = backup)
        val first = async { runs.run(starter, always) }
        runCurrent()
        var lending = true
        val second = async { runs.run(lender, TranslationCaller(Consent.FREE) { lending }) }
        runCurrent()

        lending = false
        reading.complete(Unit)
        first.await()
        second.cancel()

        backupAsked shouldBe emptyList()
    }

    // The part's end is decided as its callers stop wanting it; a run arriving while it is drawn must not inherit it
    @Test
    fun `a run arriving as a part ends for its callers' sake gets a part of its own`() = runTest {
        val runs = runs()
        var wanted = true
        engine.onRequest = { wanted = false }
        val drawing = CompletableDeferred<Unit>()
        val leaving = Subject(listOf("a"), chunkSize = 1, applyGate = drawing)
        val first = async { runs.run(leaving, TranslationCaller(Consent.FREE) { wanted }) }
        runCurrent()

        val second = async { runs.run(Subject(listOf("a"), chunkSize = 1), always) }
        runCurrent()
        drawing.complete(Unit)
        first.await()

        second.await().parts.getValue("a").shouldBeInstanceOf<PartResult.Whole>()
    }

    @ParameterizedTest(name = "refused for want of a tap {0}: {1}")
    @CsvSource("true, NOT_ASKED", "false, STOPPED")
    fun `a part stopped before its read is told why, so a refused one waits for a tap`(
        notAgreed: Boolean,
        reason: Reason,
    ) = runTest {
        val subject = Subject(listOf("a"), readFails = Stopped(notAgreed))

        val result = runs().run(subject, always)

        result.parts.getValue("a") shouldBe PartResult.Partial(emptyMap(), reason)
    }

    @Test
    fun `a part job another run joined holds its source after the run that started it lets go, until it ends`() =
        runTest {
            val runs = runs()
            engine.gate = CompletableDeferred()
            val starter = Subject(listOf("a"))
            val first = async { runs.run(starter, always) }
            runCurrent()
            val second = async { runs.run(Subject(listOf("a")), always) }
            runCurrent()

            first.cancel()
            runCurrent()
            val whileJoined = starter.released
            engine.gate!!.complete(Unit)
            second.await()
            advanceUntilIdle()

            whileJoined shouldBe false
            starter.released shouldBe true
        }

    @Test
    fun `a part whose work dies of an error fails its run rather than leaving it waiting`() = runTest {
        // A scope of its own, as the app's, so the error it rethrows fails no test
        val appScope = CoroutineScope(
            StandardTestDispatcher(testScheduler) + SupervisorJob() + CoroutineExceptionHandler { _, _ -> },
        )
        val translator = ChapterTranslator(appScope, storage, FakeSpellings(glossary), EchoedAnswers { null }, paid)
        val runs = TranslationRun(appScope, translator, storage, mockk())
        val subject = Subject(listOf("a"), readFails = OutOfMemoryError("page"))

        val run = async { runCatching { runs.run(subject, always) } }
        advanceUntilIdle()

        run.isCompleted shouldBe true
        run.await().exceptionOrNull()?.message shouldBe "page"
    }

    @ParameterizedTest(name = "text engine offline {0}, a2 failing {1}: read while a draws {2}, read in all {3}")
    @CsvSource(
        "false, , a|a2|b|b2, a|a2|b|b2|c|c2",
        // An engine on the phone has no wait to hide
        "true, , a|a2, a|a2|b|b2|c|c2",
        // A read that ends the run is waited out, so nothing is read after it
        "false, RATE_LIMITED, a|a2, a|a2",
        "false, UNKNOWN, a|a2|b|b2, a|a2|b|b2|c|c2",
    )
    fun `the next group is read while one is applied, never two ahead`(
        offline: Boolean,
        failure: ErrorCode?,
        readWhileApplied: String,
        readInAll: String,
    ) = runTest {
        engine.offline = offline
        val applying = CompletableDeferred<Unit>()
        val subject = Subject(
            listOf("a", "a2", "b", "b2", "c", "c2"),
            batch = 2,
            failures = listOfNotNull(failure?.let { "a2" to it }).toMap(),
            applyGate = applying,
            held = { it == "a" },
        )
        val run = async { runs().run(subject, always) }
        runCurrent()

        val beside = subject.reads.flatten().joinToString("|")
        applying.complete(Unit)
        run.await()

        beside shouldBe readWhileApplied
        subject.reads.flatten().joinToString("|") shouldBe readInAll
    }

    @Test
    fun `a group read ahead is applied only after the group before it, so two are never drawn at once`() = runTest {
        engine.offline = false
        val applying = CompletableDeferred<Unit>()
        val subject = Subject(
            listOf("a", "a2", "b", "b2"),
            batch = 2,
            applyGate = applying,
            held = { it == "a" },
        )
        val run = async { runs().run(subject, always) }
        runCurrent()

        val appliedWhileHeld = subject.applied.toList()
        applying.complete(Unit)
        run.await()

        appliedWhileHeld shouldBe emptyList()
        subject.applied shouldBe listOf(listOf("a", "a2"), listOf("b", "b2"))
    }

    @Test
    fun `a part the folder cannot keep ends the run after the group already read beside it`() = runTest {
        engine.offline = false
        val applying = CompletableDeferred<Unit>()
        val subject = Subject(
            listOf("a", "b", "c"),
            applyGate = applying,
            held = { it == "a" },
            applyFailures = mapOf("a" to ErrorCode.STORAGE_FAILED),
        )
        val run = async { runs().run(subject, always) }
        runCurrent()
        applying.complete(Unit)

        val result = run.await()

        subject.reads.flatten() shouldBe listOf("a", "b")
        result.parts.getValue("c") shouldBe PartResult.Failed(ErrorCode.STORAGE_FAILED)
    }

    // Where a run ends whole it is told, a rewrite and a chapter recorded before included, so a failed queue entry goes
    @ParameterizedTest(name = "{0}: told {1} times")
    @CsvSource(
        "a translation run twice, 2",
        "a rewrite, 1",
        "read from what is kept, 1",
        "a part short, 0",
        "deleted meanwhile, 0",
        "cleared meanwhile, 0",
    )
    fun `every run that ends whole and stands is told`(case: String, times: Int) = runTest {
        val runs = runs()
        val told = mutableListOf<Pair<ChapterKey, String>>()
        backgroundScope.launch { runs.whole.collect { told += it } }
        runCurrent()
        if (case == "a part short") engine.blanks = setOf("a-1")
        val kept = if (case == "read from what is kept") setOf("a") else emptySet()
        val caller = if (kept.isEmpty()) always else TranslationCaller(Consent.KeptOnly) { true }
        val subject = Subject(
            listOf("a"),
            inReadingLanguage = case == "a rewrite",
            stamp = storage.planStamp(),
            keptIds = kept,
            applying = { _, _ ->
                if (case == "deleted meanwhile") {
                    val _ = storage.forget(listOf(chapter)) {}
                }
                if (case == "cleared meanwhile") {
                    val _ = storage.clear()
                }
            },
        )

        repeat(if (case == "a translation run twice") 2 else 1) {
            val _ = runs.run(subject, caller)
            runCurrent()
        }

        told shouldBe List(times) { chapter.key to "en" }
    }

    // What the queue settles a chapter's row by, asked as it does so rather than as the run ended
    @ParameterizedTest(name = "{0}: stands {1}")
    @CsvSource("left alone, true", "given Translate again, false", "deleted, false", "cleared, false")
    fun `a run that ended whole stands until its translation is asked for again or gone`(
        since: String,
        stands: Boolean,
    ) = runTest {
        val runs = runs()
        val before = Tap.tick()
        val _ = runs.run(Subject(listOf("a"), stamp = storage.planStamp()), always)
        // Later than what came before it, by which a tap made since is told from one it answered
        (runs.wholeRun(chapter.key, "en")!!.at > before) shouldBe true

        when (since) {
            "given Translate again" -> storage.renew(listOf(chapter), "en") {}
            "deleted" -> storage.forget(listOf(chapter)) {} shouldBe true
            "cleared" -> storage.clear() shouldBe true
        }

        (runs.wholeRun(chapter.key, "en")?.series == chapter.series) shouldBe stands
        runs.wholeRun(chapter.key, "es") shouldBe null
    }

    // The queue is made with the first screen that shows it, which a chapter an export finished can come before
    @Test
    fun `a run that ended whole before anyone listened is told to who does`() = runTest {
        val runs = runs()
        val _ = runs.run(Subject(listOf("a"), stamp = storage.planStamp()), always)
        val told = mutableListOf<Pair<ChapterKey, String>>()

        backgroundScope.launch { runs.whole.collect { told += it } }
        runCurrent()

        told shouldBe listOf(chapter.key to "en")
    }

    // "Chapter 1" of a Korean series read in English has nothing of Korean to translate, though a paid engine would be asked
    @ParameterizedTest(name = "{0} from {1}: asked {2}")
    @CsvSource(
        "Chapter 1, ko, 0",
        "Chapter 1, auto, 0",
        "제1장 서윤, ko, 1",
        "Chapter 5: The Encounter, ko, 1",
    )
    fun `a name with nothing to translate is not asked for`(name: String, from: String, asked: Int) = runTest {
        val subject = Subject(listOf("a"), chapter.copy(chapterName = name), namesApart = true, from = from)

        val result = runs().run(subject, always)

        engine.requests.count { it == listOf(name) } shouldBe asked
        result.name shouldBe if (asked == 0) null else "EN $name"
        (chapter.chapterId in folder.finished) shouldBe true
    }

    @Test
    fun `a name kept before is read though none would be asked for now`() = runTest {
        val spec = ChapterJobSpec(chapter, listOf("Chapter 1"), engine, engine.cacheKey, "ko", "en")
        cache.put(mapOf(ChapterTranslator.unitKey(spec, "Chapter 1") to "Ch. One"))
        val subject = Subject(listOf("a"), chapter.copy(chapterName = "Chapter 1"), namesApart = true)

        runs().run(subject, always).name shouldBe "Ch. One"
    }
}
