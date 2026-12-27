@file:OptIn(EngineTransport::class)

package reikai.translate

import eu.kanade.tachiyomi.util.lang.Hash
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.entry.EntryId
import reikai.domain.library.ContentType
import reikai.domain.library.StoredType
import reikai.domain.merge.TestMergeManagers
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.GlossaryUses
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.RenewedChapter
import reikai.domain.translate.TranslationFilesStub
import reikai.translate.ChapterTranslationResult.Original
import reikai.translate.ChapterTranslationResult.Reason
import reikai.translate.ChapterTranslationResult.Translated
import reikai.translate.engine.ContextUnit
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.LearnedName
import reikai.translate.engine.Spending
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult

/** One job per chapter and settings, over a fake engine, cache and storage folder. */
class ChapterTranslatorTest {

    private class FakeEngine(
        override val tags: TagHandling = TagHandling.AS_WRITTEN,
        override val name: String = "Fake",
    ) : TranslationEngine {
        override val id = 9L
        override val requiresApiKey = false
        override val isOffline = true
        override var cacheKey = "fake"
        val requests = mutableListOf<List<String>>()
        var gate: CompletableDeferred<Unit>? = null
        var fail = false
        var failure = TranslationResult.ErrorCode.UNKNOWN
        var dropTags = false
        var prefix = "EN "
        var blanks = emptySet<String>()
        var echoes = emptySet<String>()

        // Units answered so, as a model told of tags writes some onto a line with none
        var answersAs = emptyMap<String, String>()

        // Left out of the answer, as a model merging two sentences leaves one
        var gaps = emptySet<String>()
        var onRequest: () -> Unit = {}
        var onSend: suspend () -> Unit = {}
        override var takesPrompt = false
        override var chargesPerUse = false

        // The unit whose request fails with [failure], each unit then sent alone, as a later batch failing does
        var failsFrom: String? = null
        override val batchCount get() = if (failsFrom != null) 1 else Int.MAX_VALUE
        val listed = mutableListOf<List<Pair<String, String>>>()
        var names = emptyList<LearnedName>()
        val askedNames = mutableListOf<Boolean>()
        val contexts = mutableListOf<List<ContextUnit>>()

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            // As every network engine does once its request is built
            currentCoroutineContext()[SpendGate]?.check(this)
            requests += request.texts
            listed += request.terms
            askedNames += request.learnNames
            contexts += request.context
            onRequest()
            onSend()
            gate?.await()
            if (fail || failsFrom in request.texts) return TranslationResult.Error("down", failure)
            val answers = request.texts.map {
                when {
                    it in gaps -> null
                    it in blanks -> ""
                    it in echoes -> it
                    it in answersAs -> answersAs.getValue(it)
                    dropTags -> prefix + TranslationSegments.plainOf(it)
                    else -> prefix + it
                }
            }
            return TranslationResult.Success(answers, names = if (request.learnNames) names else emptyList())
        }
    }

    private class FakeFiles : TranslationFilesStub() {
        val stored = mutableMapOf<String, String>()

        // Without what finds them once the engine is changed
        val answers get() = stored.filterKeys { !KeptNote.isNote(it) }
        var writes = 0
        var unreadable = false

        // As a full disk: nothing lands
        var refuses = false
        override suspend fun read(chapter: TranslatedChapter, to: String) = stored.toMap().takeUnless { unreadable }

        // Held open, a job's closing write keeps it in its last step, where a caller may still reach it
        var writing: CompletableDeferred<Unit>? = null

        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>): Boolean {
            writing?.await()
            if (refuses) return false
            writes++
            stored.putAll(entries)
            return true
        }

        var clearing: CompletableDeferred<Unit>? = null

        override suspend fun clearAll(): Boolean {
            clearing?.await()
            stored.clear()
            return true
        }
    }

    private val engine = FakeEngine()
    private val cache = MemoryTranslationCache()
    private val files = FakeFiles()
    private val chapter = TranslatedChapter(EntryId.Novel(1), 10, "src", "Novel", "Chapter 1", "/c1")

    private fun spec(units: List<String> = listOf("가", "나", "다", "라"), engine: TranslationEngine = this.engine) =
        ChapterJobSpec(chapter, units, engine, "fake", "ko", "en", chunkSize = 2)

    // [spec]'s chapter, as either type, on an engine that charges
    private fun paidSpec(type: StoredType, units: List<String> = listOf("가", "나", "다", "라")): ChapterJobSpec {
        engine.chargesPerUse = true
        return spec(units).copy(chapter = chapter.copy(series = EntryId.of(type, 1)))
    }

    private val changedTo = FakeEngine(name = "Other").apply {
        cacheKey = "other"
        chargesPerUse = true
    }

    private fun ChapterJobSpec.on(other: FakeEngine) = copy(engine = other, engineKey = other.cacheKey)

    // As the app started again and its cache was cleared, so only the storage folder says what is kept
    private fun forgetCache() = cache.rows.clear()

    /** An engine, a prompt or a source language changed after a chapter was paid for hides none of it and asks nothing. */
    @ParameterizedTest(name = "{0}, {1} changed, asked for {2}")
    @CsvSource(
        "NOVELS, engine, true",
        "MANGA, engine, true",
        "NOVELS, engine, false",
        "MANGA, engine, false",
        "NOVELS, prompt, true",
        "NOVELS, source language, true",
    )
    fun `a chapter keeps the translation it was paid for after a change, credited to who made it`(
        type: StoredType,
        change: String,
        asked: Boolean,
    ) = runTest {
        val spec = paidSpec(type)
        val _ = translator().translate(spec, agreed())
        forgetCache()
        engine.takesPrompt = true
        val since = when (change) {
            "engine" -> spec.on(changedTo)
            "prompt" -> spec.copy(prompt = "Another")
            else -> spec.copy(from = "ja")
        }

        val result = translator().translate(
            since,
            if (asked) {
                agreed(since.engine)
            } else {
                TranslationCaller(Consent.KeptOnly) {
                    true
                }
            },
        )

        result.shouldBeInstanceOf<Translated>().translations shouldBe spec.units.associateWith { "EN $it" }
        result.engine shouldBe "Fake"
        (engine.requests.size to changedTo.requests) shouldBe (2 to emptyList<List<String>>())
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a chapter partly translated at the change asks the new engine for the rest alone`(type: StoredType) = runTest {
        val _ = translator().translate(paidSpec(type, listOf("가", "나")), agreed())
        forgetCache()

        val result = translator().translate(paidSpec(type).on(changedTo), agreed(changedTo))

        result.shouldBeInstanceOf<Translated>().engine.split(TranslationPlanning.BILLED_TOGETHER).toSet() shouldBe
            setOf("Fake", "Other")
        changedTo.requests shouldBe listOf(listOf("다", "라"))
    }

    // Else a page or a paragraph would be paid for anew each time the engine is changed there and back
    @Test
    fun `changing the engine back and forth pays for nothing again`() = runTest {
        val spec = paidSpec(StoredType.NOVELS)
        val _ = translator().translate(spec, agreed())
        repeat(2) {
            forgetCache()
            val _ = translator().translate(spec.on(changedTo), agreed(changedTo))
            forgetCache()
            val _ = translator().translate(spec, agreed())
        }

        (engine.requests.size to changedTo.requests.size) shouldBe (2 to 0)
    }

    // A name corrected is meant to reach the text, as it was before an engine could be changed
    @Test
    fun `a glossary name changed asks for the lines it is in under the same engine`() = runTest {
        val spec = paidSpec(StoredType.NOVELS, listOf("가나", "다", "라", "마"))
        val _ = translator().translate(spec, agreed())

        val _ = translator().translate(spec.copy(terms = listOf(GlossaryTerm("가나", "Ga"))), agreed())

        engine.requests.drop(2).flatten().size shouldBe 1
    }

    @ParameterizedTest(name = "{0}, the new engine fails {1}")
    @CsvSource("NOVELS, false", "MANGA, false", "NOVELS, true", "MANGA, true")
    fun `Translate again asks the new engine for all of it, the old translation shown until it answers`(
        type: StoredType,
        fails: Boolean,
    ) = runTest {
        val spec = paidSpec(type)
        val _ = translator().translate(spec, agreed())
        storage.renew(listOf(spec.chapter), "en") {}
        forgetCache()
        changedTo.fail = fails
        val again = spec.on(changedTo).stamped(storage.planStamp())

        val result = translator().translate(again, agreed(changedTo))

        result.shown.keys shouldBe spec.units.toSet()
        if (fails) {
            result.shouldBeInstanceOf<Original>()
        } else {
            result.shouldBeInstanceOf<Translated>().engine shouldBe "Other"
            changedTo.requests.flatten() shouldBe spec.units
        }
    }

    // The first engine's own answers are still there, older; opened twice, as the first opening may write notes of its own
    @ParameterizedTest(name = "{0}, the mark ended {1}")
    @CsvSource("NOVELS, true", "MANGA, true", "NOVELS, false", "MANGA, false")
    fun `back on the first engine, the translation asked for last is the one that stays`(
        type: StoredType,
        ended: Boolean,
    ) = runTest {
        val spec = paidSpec(type)
        translateThenAgain(spec, on = changedTo, ended)
        val back = spec.stamped(storage.planStamp())

        val engines = List(2) {
            translator().translate(back, agreed()).shouldBeInstanceOf<Translated>().engine
        }

        (engines to engine.requests.size) shouldBe (listOf("Other", "Other") to 2)
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `Translate again back on the first engine shows that one's new translation`(type: StoredType) = runTest {
        val spec = paidSpec(type)
        translateThenAgain(spec, on = changedTo)
        engine.prefix = "Newer "
        translateThenAgain(spec, on = engine, first = false)

        val shown = listOf(spec, spec.on(changedTo)).map {
            translator().translate(it.stamped(storage.planStamp()), agreed(it.engine as FakeEngine))
        }

        shown.map { it.shown.values.toSet() } shouldBe List(2) { spec.units.map { "Newer $it" }.toSet() }
    }

    // The first engine's own answers are older than those it was given Translate again for on another
    @Test
    fun `the first engine picked as the backup neither shows nor is named for its older translation`() = runTest {
        val spec = paidSpec(StoredType.NOVELS)
        changedTo.prefix = "Other "
        translateThenAgain(spec, on = changedTo)
        val third = FakeEngine(name = "Third").apply { cacheKey = "third" }
        val planned = spec.on(third).copy(backup = spec).stamped(storage.planStamp())

        // Twice, as the first opening may write notes of its own
        val shown = List(2) { translator().translate(planned, agreed()).shouldBeInstanceOf<Translated>() }

        shown.map { it.engine to it.shown } shouldBe
            List(2) { "Other" to spec.units.associateWith { "Other $it" } }
    }

    // What it held before is shown while the new engine fails, and that is the translation asked for last
    @Test
    fun `Translate again that fails still shows the translation asked for last`() = runTest {
        val spec = paidSpec(StoredType.NOVELS)
        changedTo.prefix = "Other "
        translateThenAgain(spec, on = changedTo)
        translateAgain(spec)
        engine.fail = true

        val result = translator().translate(spec.stamped(storage.planStamp()), agreed())

        result.shown shouldBe spec.units.associateWith { "Other $it" }
    }

    // The same engine's notes say the same as before, so no later run writes them; another's are still to be written, or
    // the old engine's answers would be shown in place of those just paid for
    @ParameterizedTest(name = "translated before by the same engine {0}")
    @ValueSource(booleans = [true, false])
    fun `Translate again ends though its file write was refused once, its new translation shown`(
        same: Boolean,
    ) = runTest {
        val spec = paidSpec(StoredType.NOVELS)
        val before = if (same) spec else spec.on(changedTo)
        val _ = translator().translate(before, agreed(before.engine))
        engine.prefix = "Newer "
        translateAgain(spec)
        val again = spec.stamped(storage.planStamp())
        files.refuses = true
        val _ = translator().translate(again, agreed())
        files.refuses = false

        // As the refused run ends, then as the chapter is opened again
        val _ = storage.session().finish(spec.chapter, "en", null, again.stamp)
        val _ = translator().translate(again, agreed())
        val _ = storage.session().finish(spec.chapter, "en", null, again.stamp)

        val shown = translator().translate(spec.stamped(storage.planStamp()), agreed()).shown
        (cache.renewed.keys to shown) shouldBe
            (emptySet<RenewedChapter>() to spec.units.associateWith { "Newer $it" })
    }

    // Marked by the real clock, a later moment than every answer before it was paid for
    private suspend fun translateAgain(spec: ChapterJobSpec) {
        val paid = System.currentTimeMillis()
        while (System.currentTimeMillis() == paid) Thread.onSpinWait()
        storage.renew(listOf(spec.chapter), "en") {}
    }

    // Translated on the engine picked first unless [first] is false, then again [on] another, its mark ended as a run ends it
    private suspend fun TestScope.translateThenAgain(
        spec: ChapterJobSpec,
        on: FakeEngine,
        ended: Boolean = true,
        first: Boolean = true,
    ) {
        if (first) translator().translate(spec, agreed()).shouldBeInstanceOf<Translated>()
        translateAgain(spec)
        val again = spec.on(on).stamped(storage.planStamp())
        translator().translate(again, agreed(on)).shouldBeInstanceOf<Translated>()
        if (ended) storage.session().finish(spec.chapter, "en", null, again.stamp) shouldBe true
    }

    // A chapter's name goes in a request of its own, keyed apart from a heading that reads the same
    @Test
    fun `opening a chapter whose heading is its name again writes no file`() = runTest {
        val specs = listOf(spec(listOf("Chapter 1", "가")), spec(listOf("Chapter 1")).copy(alone = true))
        specs.forEach { val _ = translator().translate(it, always) }
        val written = files.writes

        specs.forEach { val _ = translator().translate(it, always) }

        files.writes shouldBe written
    }

    @Test
    fun `a chapter translated before its lines were noted keeps them after a change once it was opened`() = runTest {
        val spec = paidSpec(StoredType.NOVELS)
        val _ = translator().translate(spec, agreed())
        files.stored.keys.removeAll(KeptNote::isNote)
        val _ = translator().translate(spec, TranslationCaller(Consent.KeptOnly) { true })

        val _ = translator().translate(spec.on(changedTo), agreed(changedTo))

        changedTo.requests.shouldBeEmpty()
    }

    // One whose tags were lost, as a build before that was checked kept, is asked again as it is under its own engine
    @Test
    fun `an earlier engine's answer that cannot be shown is asked anew`() = runTest {
        val spec = paidSpec(StoredType.NOVELS, listOf("<b1>가</b1> 나"))
        val _ = translator().translate(spec, agreed())
        files.stored[ChapterTranslator.unitKey(spec, spec.units.single())] = "<b2>EN</b2>"
        forgetCache()

        val result = translator().translate(spec.on(changedTo), agreed(changedTo))

        changedTo.requests.flatten() shouldBe spec.units
        result.shouldBeInstanceOf<Translated>().engine shouldBe "Other"
    }

    @Test
    fun `a paid line's words are the new engine's though an earlier one answered the plain text`() = runTest {
        engine.answersAs = mapOf("가 나" to "Earlier")
        val _ = translator().translate(paidSpec(StoredType.NOVELS, listOf("가 나")), agreed())
        changedTo.dropTags = true

        val result = translator()
            .translate(paidSpec(StoredType.NOVELS, listOf("<b1>가</b1> 나")).on(changedTo), agreed(changedTo))

        result.shouldBeInstanceOf<Translated>().translations["가 나"] shouldBe "EN 가 나"
    }

    // The two are different texts: one put into the language, one in it already and reworded
    @Test
    fun `a line's translation never answers for its rewrite`() = runTest {
        val spec = paidSpec(StoredType.NOVELS, listOf("가"))
        val _ = translator().translate(spec, agreed())

        val _ = translator().translate(spec.copy(from = "en"), agreed())

        engine.requests.size shouldBe 2
    }

    private val glossary = FakeGlossaryRepository()
    private val spellings = FakeSpellings(glossary)

    private val storage = TranslationStorage(cache, files, NoPendingCarries)
    private val paid = PaidRequests()

    private fun TestScope.translator() = ChapterTranslator(this, storage, spellings, EchoedAnswers { null }, paid)

    private val always = TranslationCaller(Consent.FREE) { true }

    private fun agreed(to: TranslationEngine = engine) =
        TranslationCaller(Consent.Agreed(Tap()) { Payees(Spending.payee(to)) }) { true }

    @Test
    fun `two callers of one chapter make one job and one call per chunk`() = runTest {
        val translator = translator()

        val first = async { translator.translate(spec(), always) }
        val second = async { translator.translate(spec(), TranslationCaller(Consent.FREE) { true }) }

        (first.await() to engine.requests.size) shouldBe (second.await() to 2)
    }

    // An engine that charges is asked nothing again, so a line refused for them would stay in the original
    @ParameterizedTest(name = "{0}: {1} answered {2}")
    @CsvSource(
        "NOVELS, 가, <b1>EN</b1>, EN",
        "MANGA, 가, <b1>EN</b1>, EN",
        "NOVELS, 【레벨업】, <b1>[Level up]</b1>, [Level up]",
        "NOVELS, <a href=x>여기</a>를, Click <a href=x>here</a>, Click <a href=x>here</a>",
        "NOVELS, <b1>[레벨]</b1> 상승, <b1>[Level]</b1> <i2>up</i2>, <b1>[Level]</b1> up",
        "NOVELS, <b1>가</b1> 나, <b1>EN</b1> <i2>B</i2>, <b1>EN</b1> B",
    )
    fun `a paid line answered with tags it does not have is kept without them`(
        type: StoredType,
        unit: String,
        answer: String,
        kept: String,
    ) = runTest {
        engine.chargesPerUse = true
        engine.answersAs = mapOf(unit to answer)
        val spec = spec(listOf(unit, "다")).copy(chapter = chapter.copy(series = EntryId.of(type, 1)))

        val result = translator().translate(spec, agreed())

        result.shouldBeInstanceOf<ChapterTranslationResult.Translated>()
            .translations shouldBe mapOf(unit to kept, "다" to "EN 다")
        engine.requests shouldBe listOf(listOf(unit, "다"))
        cache.rows[ChapterTranslator.unitKey(spec, unit)] shouldBe kept
    }

    @Test
    fun `a line handed back untranslated in tags it does not have is still an echo`() = runTest {
        engine.answersAs = mapOf("가" to "<b1>가</b1>")

        val result = translator().translate(spec(listOf("가")), always)

        result.translations shouldBe emptyMap()
    }

    @ParameterizedTest(name = "main fails {0}: answered by {1}")
    @CsvSource("true, Backup, 1", "false, Fake, 0")
    fun `a chapter the engine fails is translated by the backup engine, which is not asked otherwise`(
        mainFails: Boolean,
        answeredBy: String,
        backupCalls: Int,
    ) = runTest {
        engine.fail = mainFails

        val result = translator().translate(withBackup(), always)

        (result as ChapterTranslationResult.Translated).engine shouldBe answeredBy
        backupEngine.requests.size.coerceAtMost(1) shouldBe backupCalls
    }

    @Test
    fun `a main engine refused for want of a tap leaves the chapter waiting, not finished by a free backup`() =
        runTest {
            engine.chargesPerUse = true

            val result = translator().translate(withBackup(), always)

            (result.shouldBeInstanceOf<Original>().reason to backupEngine.requests.size) shouldBe
                (Reason.NOT_ASKED to 0)
        }

    @ParameterizedTest(name = "context of {0}")
    @CsvSource("1, true", "0, false")
    fun `a chunk after stored units reads the units before it, with their translations`(units: Int, read: Boolean) =
        runTest {
            val translator = translator()
            val _ = translator.translate(spec(units = listOf("가")), always)

            val _ = translator.translate(spec(units = listOf("가", "나")).copy(contextUnits = units), always)

            engine.contexts.last() shouldBe if (read) listOf(ContextUnit("가", "EN 가")) else emptyList()
        }

    // A manga page's lead is the page before it: its lines, the first one's answer missing
    @ParameterizedTest(name = "up to {0}: first chunk {1}, second {2}")
    @CsvSource(
        "5, 이 앞 뒤, 이 앞 뒤 가 나",
        "2, 앞 뒤, 가 나",
        "3, 이 앞 뒤, 뒤 가 나",
        "0, '', ''",
    )
    fun `a job's first chunk reads its lead, and a later one the lead's end before its own units`(
        cap: Int,
        first: String,
        second: String,
    ) = runTest {
        val lead = listOf(ContextUnit("이"), ContextUnit("앞", "EN 앞"), ContextUnit("뒤", "EN 뒤"))
        fun contextOf(units: String) = units.split(' ').filter { it.isNotEmpty() }
            .map { unit -> lead.firstOrNull { it.text == unit } ?: ContextUnit(unit, "EN $unit") }

        val _ = translator().translate(spec().copy(lead = lead, contextUnits = cap), always)

        (engine.contexts.first() to engine.contexts[1]) shouldBe (contextOf(first) to contextOf(second))
    }

    @Test
    fun `a stopped job sends no more chunks and stores nothing it was sent`() = runTest {
        val translator = translator()
        engine.gate = CompletableDeferred()
        val result = async { translator.translate(spec(), always) }
        runCurrent()

        translator.stop { it.key == chapter.key }
        engine.gate?.complete(Unit)

        result.await().translations shouldBe emptyMap()
        (engine.requests.size to cache.rows.size + files.stored.size) shouldBe (1 to 0)
    }

    // Its answers are kept nowhere, so a caller planned since that joined its job would be handed its end
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["Translate again", "Delete"])
    fun `a job planned before its translation ended sends nothing, and is not joined by one planned since`(
        verb: String,
    ) = runTest {
        val translator = translator()
        val late = spec().stamped(storage.planStamp())
        val stop = { translator.stop { it.key == chapter.key } }
        if (verb == "Delete") {
            val _ = storage.forget(listOf(chapter), stop = stop)
        } else {
            storage.renew(listOf(chapter), "en", stop = stop)
        }
        val next = spec().stamped(storage.planStamp())

        // Both in before either job begins
        val stopped = async { translator.translate(late, always) }
        val fresh = async { translator.translate(next, always) }

        stopped.await().shouldBeInstanceOf<Original>().reason shouldBe Reason.STOPPED
        fresh.await().shouldBeInstanceOf<ChapterTranslationResult.Translated>()
        (engine.requests.size to cache.rows.size) shouldBe (2 to 4)
    }

    // A local move discards nothing: the chunk already on its way is kept for its text, though no more is sent
    @Test
    fun `a job stopped as its chapter is carried away keeps the answer already on its way`() = runTest {
        val translator = translator()
        engine.gate = CompletableDeferred()
        val result = async { translator.translate(spec(), always) }
        runCurrent()

        translator.stopCarried { it.key == chapter.key }
        engine.gate?.complete(Unit)
        val _ = result.await()

        (engine.requests.size to cache.rows.isNotEmpty()) shouldBe (1 to true)
    }

    // Answers are keyed by what was sent, so one kept anywhere, the cache included, would be found again; a chapter's
    // name asked alone is a job of its own, which a forget ends as well
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["its text", "its name asked alone"])
    fun `a job whose chapter is forgotten mid-chunk keeps nothing it was answered`(job: String) = runTest {
        val translator = translator()
        engine.gate = CompletableDeferred()
        val planned = if (job == "its text") spec() else spec(listOf("가")).copy(nameUnit = "가", alone = true)
        val result = async { translator.translate(planned.stamped(storage.planStamp()), always) }
        runCurrent()

        val _ = storage.forget(listOf(chapter)) {}
        engine.gate?.complete(Unit)
        val _ = result.await()

        (files.writes to cache.rows.size) shouldBe (0 to 0)
    }

    // Keys no longer change with Translate again, so a plan after it has the job key of the job it stopped
    @Test
    fun `a caller planning after a forget starts its own job rather than join the one stopped`() = runTest {
        val translator = translator()
        engine.gate = CompletableDeferred()
        val stale = async { translator.translate(spec().stamped(storage.planStamp()), always) }
        runCurrent()
        val _ = storage.forget(listOf(chapter)) { translator.stop { it.key == chapter.key } }
        val fresh = async { translator.translate(spec().stamped(storage.planStamp()), always) }
        runCurrent()

        engine.gate?.complete(Unit)
        val _ = stale.await()

        fresh.await().shouldBeInstanceOf<Translated>()
    }

    // After a clear a second job takes the first one's place, so a delete stops only the second by name
    @Test
    fun `a job another took the place of ends as stopped once its translation is deleted, not as failed`() = runTest {
        val translator = translator()
        engine.gate = CompletableDeferred()
        val first = async { translator.translate(spec(listOf("가")).stamped(storage.planStamp()), always) }
        runCurrent()
        val _ = storage.clear()
        val second = async { translator.translate(spec(listOf("가")).stamped(storage.planStamp()), always) }
        runCurrent()

        val _ = storage.forget(listOf(chapter)) { translator.stop { it.key == chapter.key } }
        engine.gate?.complete(Unit)

        listOf(first, second).map { it.await().shouldBeInstanceOf<Original>().reason } shouldBe
            listOf(Reason.STOPPED, Reason.STOPPED)
    }

    // Answers stored under the keys made before keys were made from what is sent hold no text, so they are found by
    // their old key and filed under the new one: nothing paid for is asked again, and the next read needs no old key
    @ParameterizedTest(name = "stored in {0}")
    @ValueSource(strings = ["its file", "the cache"])
    fun `an answer stored under its old key is found and filed under its new one`(where: String) = runTest {
        val old = spec().copy(legacyEpoch = "e/c")
        val stored = old.units.associate { ChapterTranslator.legacyKey(old, it)!! to "old $it" }
        if (where == "its file") files.stored += stored else cache.rows += stored

        val result = translator().translate(old, always)

        engine.requests shouldBe emptyList()
        result.translations shouldBe old.units.associateWith { "old $it" }
        files.answers.filterKeys { it !in stored } shouldBe
            old.units.associate { ChapterTranslator.unitKey(old, it) to "old $it" }
        cache.rows.filterKeys { it !in stored }.keys shouldBe
            old.units.map { ChapterTranslator.unitKey(old, it) }.toSet()
    }

    // A name was keyed as the source wrote it before it was sent as a line of the chapter's text
    @Test
    fun `a name stored under its old key with stray spaces is found, not asked again`() = runTest {
        val named = chapter.copy(chapterName = " Chapter  1 ")
        val old = spec(
            units = listOf(named.nameLine),
        ).copy(chapter = named, legacyEpoch = "e", nameUnit = named.nameLine)
        files.stored += ChapterTranslator.legacyKey(old, named.chapterName)!! to "Old name"

        val result = translator().translate(old, always)

        engine.requests shouldBe emptyList()
        result.translations shouldBe mapOf(named.nameLine to "Old name")
    }

    // Under another epoch, or one Translate again retired (no lookup at all), the old answer is not this chapter's now
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["another epoch", "retired"])
    fun `an answer under an old key the chapter no longer has is not found`(case: String) = runTest {
        val then = spec().copy(legacyEpoch = "e")
        files.stored += then.units.associate { ChapterTranslator.legacyKey(then, it)!! to "old $it" }

        val _ = translator().translate(then.copy(legacyEpoch = "e/c".takeIf { case == "another epoch" }), always)

        engine.requests.flatten() shouldBe then.units
    }

    @Test
    fun `a backup is asked nothing once the chapter is deleted as the main engine fails`() = runTest {
        engine.fail = true
        engine.gate = CompletableDeferred()
        val stale = withBackup().stamped(storage.planStamp())
        val run = launch { val _ = translator().translate(stale, always) }
        runCurrent()

        val _ = storage.forget(listOf(chapter)) {}
        engine.gate!!.complete(Unit)
        run.join()

        (backupEngine.requests.size to files.writes) shouldBe (0 to 0)
    }

    @Test
    fun `a caller leaving mid-chunk does not cancel the chunk, which is stored`() = runTest {
        val translator = translator()
        engine.gate = CompletableDeferred()
        val caller = launch { val _ = translator.translate(spec(), always) }
        runCurrent()

        caller.cancel()
        engine.gate!!.complete(Unit)
        runCurrent()

        (engine.requests.size to cache.rows.size) shouldBe (1 to 2)
    }

    @Test
    fun `a chapter whose file cannot be read sends nothing, so what it keeps is not paid for again`() = runTest {
        files.unreadable = true

        val result = translator().translate(spec(), always)

        (engine.requests.size to result.shouldBeInstanceOf<Original>().error) shouldBe
            (0 to TranslationResult.ErrorCode.STORAGE_FAILED)
    }

    @Test
    fun `a chapter the engine fails carries why, for the reader to name`() = runTest {
        engine.fail = true
        engine.failure = TranslationResult.ErrorCode.API_KEY_INVALID

        val result = translator().translate(spec(), always)

        result.shouldBeInstanceOf<Original>().error shouldBe TranslationResult.ErrorCode.API_KEY_INVALID
    }

    @Test
    fun `a chapter the engine left a paragraph of blank is shown as it is, and its retry sends only that one`() =
        runTest {
            engine.blanks = setOf("다")
            val first = translator().translate(spec(), always)
            engine.blanks = emptySet()
            engine.requests.clear()

            val retried = translator().translate(spec(), always)

            first.shouldBeInstanceOf<Original>().reason shouldBe ChapterTranslationResult.Reason.INCOMPLETE
            engine.requests shouldBe listOf(listOf("다"))
            retried.shouldBeInstanceOf<Translated>()
        }

    @ParameterizedTest(name = "stored before: {0}")
    @ValueSource(booleans = [false, true])
    fun `a paragraph handed back untranslated counts as unanswered and is asked again once`(storedBefore: Boolean) =
        runTest {
            if (storedBefore) {
                listOf("가", "나", "라").forEach { cache.rows[ChapterTranslator.unitKey(spec(), it)] = "EN $it" }
                cache.rows[ChapterTranslator.unitKey(spec(), "다")] = "다"
            }
            engine.echoes = setOf("다")

            val result = translator().translate(spec(), always)

            (result.shouldBeInstanceOf<Original>().reason to engine.requests.flatten().count { it == "다" }) shouldBe
                (ChapterTranslationResult.Reason.INCOMPLETE to 2)
        }

    private val backupEngine = FakeEngine(name = "Backup").apply { cacheKey = "backup" }

    private fun withBackup() = spec().let { it.copy(backup = it.copy(engine = backupEngine, engineKey = "backup")) }

    @Test
    fun `two jobs of one chapter that differ only in the backup pay the main engine once for each unit`() = runTest {
        val translator = translator()
        engine.gate = CompletableDeferred()
        val plain = async { translator.translate(spec(), always) }
        runCurrent()
        val backed = async { translator.translate(withBackup(), always) }
        runCurrent()

        engine.gate!!.complete(Unit)

        listOf(plain.await(), backed.await()).map { it.shouldBeInstanceOf<Translated>().translations.size } shouldBe
            listOf(4, 4)
        engine.requests.flatten() shouldBe listOf("가", "나", "다", "라")
    }

    // A unit another job asked and got no answer for was asked: the job waiting on it does not pay for it again
    @Test
    fun `a unit another job asked that came back blank is not sent again by the job that waited on it`() = runTest {
        val translator = translator()
        engine.blanks = setOf("가")
        engine.gate = CompletableDeferred()
        val plain = async { translator.translate(spec(), always) }
        runCurrent()
        val backed = async { translator.translate(withBackup(), always) }
        runCurrent()

        engine.gate!!.complete(Unit)
        plain.await()
        backed.await()

        engine.requests.count { "가" in it } shouldBe 2
    }

    // A caller left wanting nothing, or agreeing to no charge, ends a job; one joining as it files must not inherit that
    enum class CallerEnding(val charges: Boolean, val cached: List<String>, val wantedAfterSend: Boolean) {
        NOT_WANTED(charges = false, cached = emptyList(), wantedAfterSend = false),
        NOT_AGREED(charges = true, cached = listOf("가"), wantedAfterSend = true),
    }

    @ParameterizedTest
    @EnumSource(CallerEnding::class)
    fun `a caller arriving as a job ends for its callers' sake gets a job of its own`(case: CallerEnding) = runTest {
        val translator = translator()
        engine.chargesPerUse = case.charges
        case.cached.forEach { cache.rows[ChapterTranslator.unitKey(spec(), it)] = "EN $it" }
        var wanted = true
        engine.onRequest = { wanted = case.wantedAfterSend }
        files.writing = CompletableDeferred()
        val first = async { translator.translate(spec(), TranslationCaller(Consent.FREE) { wanted }) }
        runCurrent()

        val agreed = TranslationCaller(Consent.Agreed(Tap()) { Payees(Spending.payee(engine)) }) { true }
        val second = async { translator.translate(spec(), agreed) }
        runCurrent()
        files.writing!!.complete(Unit)

        first.await().shouldBeInstanceOf<Original>()
        second.await().shouldBeInstanceOf<Translated>().translations.keys shouldBe setOf("가", "나", "다", "라")
    }

    // Asked beside the chapter's text or before it, a name is short, so a model that runs away on text still answers it
    @Test
    fun `a chapter's name answered leaves its tap's count of cut-off answers as it was`() = runTest {
        engine.chargesPerUse = true
        val tap = Tap()
        tap.cutOff(engine)

        val _ = translator().translate(
            spec(listOf("가")).copy(nameUnit = "가", alone = true),
            TranslationCaller(Consent.Agreed(tap) { Payees(Spending.payee(engine)) }) { true },
        )
        engine.requests.size shouldBe 1
        tap.cutOff(engine)

        (tap.refusal(engine) != null) shouldBe true
    }

    // The join lands while the job reads its callers, as one from another thread can
    @Test
    fun `a caller joining while a job asks whether anyone still wants it keeps the job going`() = runTest {
        val translator = translator()
        val second = CompletableDeferred<ChapterTranslationResult>()
        val joining = lazy {
            launch(start = CoroutineStart.UNDISPATCHED) { second.complete(translator.translate(spec(), always)) }
        }
        val leaving = TranslationCaller(Consent.FREE) { joining.value.let { false } }

        val first = translator.translate(spec(), leaving)

        (first to second.await()).toList().map { it.shouldBeInstanceOf<Translated>().translations.size } shouldBe
            listOf(4, 4)
    }

    // Cancelled outright, not stopped through the gate, as a scope going away does: what a request already brought back
    // was paid for, so it is in the cache before the next request goes out
    @Test
    fun `a job cancelled between two requests keeps what the first one brought back`() = runTest {
        engine.dropTags = true
        var sent = 0
        engine.onRequest = { if (sent++ == 1) throw CancellationException("gone") }

        val _ = runCatching { translator().translate(spec(listOf("가", "그는 <b1>검</b1>을 들었다.")), always) }

        cache.rows[ChapterTranslator.unitKey(spec(), "가")] shouldBe "EN 가"
    }

    // A unit the main engine failed on, or answered blank, goes to the backup alone, and the chapter names both
    @ParameterizedTest(name = "{0}")
    @CsvSource("failed", "blank")
    fun `the backup engine is sent only the units the main engine left unanswered`(left: String) = runTest {
        if (left == "failed") engine.failsFrom = "라" else engine.blanks = setOf("라")

        val result = translator().translate(withBackup(), always)

        (backupEngine.requests to result.shouldBeInstanceOf<Translated>().engine) shouldBe
            (listOf(listOf("라")) to "Fake + Backup")
    }

    @Test
    fun `a unit the main engine answered only with an echo is the backup's to answer, and shows translated`() =
        runTest {
            val plain = FakeEngine(TagHandling.NONE).apply { echoes = setOf("그는 검을 들었다.", "검") }
            val units = listOf("그는 <b1>검</b1>을 들었다.")
            val spec = spec(units, engine = plain).let {
                it.copy(backup = it.copy(engine = backupEngine, engineKey = "backup"))
            }

            val result = translator().translate(spec, always)

            result.shouldBeInstanceOf<Translated>().engine shouldBe "Backup"
        }

    @Test
    fun `a stored answer with only its tags gives way to the backup's stored answer, asking neither`() = runTest {
        val units = listOf("<b1>가</b1> 왔다")
        val spec = spec(units).let { it.copy(backup = it.copy(engine = backupEngine, engineKey = "backup")) }
        cache.rows[ChapterTranslator.unitKey(spec, units[0])] = "<b1></b1>"
        cache.rows[ChapterTranslator.unitKey(spec.backup!!, units[0])] = "<b1>A</b1> came"

        val result = translator().translate(spec, TranslationCaller(Consent.KeptOnly) { true })

        result.shouldBeInstanceOf<Translated>().engine shouldBe "Backup"
    }

    @Test
    fun `a backup stopped as its chapter is deleted files nothing it was sent`() = runTest {
        engine.fail = true
        val translator = translator()
        backupEngine.onRequest = { if (backupEngine.requests.size == 2) translator.stop { it.key == chapter.key } }

        val _ = translator.translate(withBackup(), always)

        files.stored shouldBe emptyMap()
    }

    @Test
    fun `a chapter the two engines filled together is read back with no call to either`() = runTest {
        engine.failsFrom = "라"
        val translator = translator()
        val _ = translator.translate(withBackup(), always)
        val sent = engine.requests.size to backupEngine.requests.size
        engine.failsFrom = null

        val again = translator.translate(withBackup(), always)

        (engine.requests.size to backupEngine.requests.size to again.shouldBeInstanceOf<Translated>().engine) shouldBe
            (sent to "Fake + Backup")
    }

    @Test
    fun `a paragraph with no letters, never sent to an engine without tags, leaves a chapter whole`() =
        runTest {
            val plain = FakeEngine(tags = TagHandling.NONE)

            translator().translate(spec(listOf("가", "……"), engine = plain), always).shouldBeInstanceOf<Translated>()
        }

    // The name rides as a unit of its own, or is a heading of the chapter that reads as its name
    @ParameterizedTest(name = "name its own unit {0}: translated {1}")
    @CsvSource("true, true", "false, false")
    fun `a chapter whose name alone came back blank is translated, unless the name is text of the chapter`(
        ownUnit: Boolean,
        translated: Boolean,
    ) = runTest {
        val units = listOf("가", "나", chapter.chapterName)
        engine.blanks = setOf(chapter.chapterName)

        val result = translator().translate(spec(units).copy(nameUnit = chapter.chapterName.takeIf { ownUnit }), always)

        (result is Translated) shouldBe translated
    }

    @Test
    fun `a chapter nobody wants stops at the next chunk and answers that it stopped`() = runTest {
        var wanted = true
        engine.onRequest = { wanted = false }

        val result = translator().translate(spec(), TranslationCaller(Consent.FREE) { wanted })

        (result.shouldBeInstanceOf<Original>().reason to engine.requests.size) shouldBe (Reason.STOPPED to 1)
    }

    @Test
    fun `a failed job answers every caller once, without sending again`() = runTest {
        engine.fail = true
        val translator = translator()

        val first = async { translator.translate(spec(), always) }
        val second = async { translator.translate(spec(), always) }

        listOf(first.await(), second.await()).map { (it as Original).reason } shouldBe
            listOf(Reason.ENGINE_FAILED, Reason.ENGINE_FAILED)
        engine.requests.size shouldBe 1
    }

    @Test
    fun `a setting changed mid-chapter starts a job of its own`() = runTest {
        val translator = translator()
        engine.gate = CompletableDeferred()
        launch { val _ = translator.translate(spec(), always) }
        launch { val _ = translator.translate(spec().copy(to = "de"), always) }
        runCurrent()

        engine.requests.size shouldBe 2
        engine.gate!!.complete(Unit)
    }

    @Test
    fun `a caller that may not translate makes no call and is served the cache and the file`() = runTest {
        cache.rows[ChapterTranslator.unitKey(spec(), "가")] = "A"
        files.stored[ChapterTranslator.unitKey(spec(), "나")] = "B"

        val result = translator().translate(spec(), TranslationCaller(Consent.KeptOnly) { true })

        result shouldBe Original(Reason.NOT_ASKED, mapOf("가" to "A", "나" to "B"), engine = "Fake")
        engine.requests.shouldBeEmpty()
    }

    // Read from what is kept alone (an export), a chapter whose old text cannot be read fails rather than show originals
    // over what it held
    @Test
    fun `a chapter translated again whose file cannot be read fails when read from what is kept`() = runTest {
        files.unreadable = true
        val _ = storage.renew(listOf(chapter), "en") {}

        val result = translator().translate(spec(), TranslationCaller(Consent.KeptOnly) { true })

        (result as Original).error shouldBe TranslationResult.ErrorCode.STORAGE_FAILED
    }

    // Every line paid for since the mark but the file unreadable: finished now, nothing would be owed to the file, the mark
    // would end and the file's old lines would later beat the paid ones
    @Test
    fun `a chapter translated again whose file cannot be read fails though every line was paid for since`() = runTest {
        val _ = storage.renew(listOf(chapter), "en") {}
        val planned = spec()
        val _ = storage.session().put(
            planned.units.associate { ChapterTranslator.unitKey(planned, it) to "New" },
            chapter,
            storage.planStamp(),
        )
        files.unreadable = true

        val result = translator().translate(planned, always)

        (engine.requests.size to (result as? Original)?.error) shouldBe
            (0 to TranslationResult.ErrorCode.STORAGE_FAILED)
    }

    // The chunk in hand is used and filed, and the next one, which could be kept nowhere either, is not sent
    @Test
    fun `a chapter translated with the database full keeps the answers it has and asks no more`() = runTest {
        cache.full = true

        val result = translator().translate(withBackup(), always)

        (result as Original).error shouldBe TranslationResult.ErrorCode.STORAGE_FAILED
        result.translations shouldBe mapOf("가" to "EN 가", "나" to "EN 나")
        (engine.requests to backupEngine.requests.size) shouldBe (listOf(listOf("가", "나")) to 0)

        cache.full = false
        engine.requests.clear()
        val again = translator().translate(withBackup(), always)

        (again is ChapterTranslationResult.Translated) shouldBe true
        engine.requests shouldBe listOf(listOf("다", "라"))
    }

    @Test
    fun `names that cannot be stored cost a chapter none of its text`() = runTest {
        engine.takesPrompt = true
        engine.names = listOf(LearnedName("나", "Na", "person"))
        val full = object : GlossaryRepository by glossary {
            override suspend fun learn(type: StoredType, entryId: Long, names: List<GlossaryTerm>) = error("full")
        }

        val result = ChapterTranslator(this, storage, FakeSpellings(full), EchoedAnswers { null }, paid)
            .translate(spec().copy(learnNames = true), always)

        (result is ChapterTranslationResult.Translated) shouldBe true
    }

    // What it held before is shown wherever it was kept: answered by the backup engine, or under a key from before keys
    // were made from what is sent, as a chapter not opened since the upgrade holds it
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["the backup engine", "a key from before"])
    fun `a chapter translated again shows what it held under the backup engine or an old key`(where: String) = runTest {
        val planned = if (where == "the backup engine") withBackup() else spec().copy(legacyEpoch = "e/c")
        val keyOf = { text: String ->
            if (where == "the backup engine") {
                ChapterTranslator.unitKey(planned.backup!!, text)
            } else {
                ChapterTranslator.legacyKey(planned, text)!!
            }
        }
        cache.put(planned.units.associate { keyOf(it) to "Old" })
        val _ = storage.renew(listOf(chapter), "en") {}

        val result = translator().translate(planned, TranslationCaller(Consent.KeptOnly) { true })

        result.shown shouldBe planned.units.associateWith { "Old" }
    }

    // What a chapter held before Translate again is shown, apart from what it was answered: a page's next part reads only
    // the new answers as its lead, and nothing old counts towards whole
    @Test
    fun `a chapter translated again shows its old answers apart from what it is answered`() = runTest {
        val keys = spec().units.associateWith { ChapterTranslator.unitKey(spec(), it) }
        cache.put(keys.values.associateWith { "Old" })
        val _ = storage.renew(listOf(chapter), "en") {}

        val result = translator().translate(spec(), TranslationCaller(Consent.KeptOnly) { true })

        (result.translations to result.shown.values.toSet()) shouldBe (emptyMap<String, String>() to setOf("Old"))
    }

    // A run killed under Translate again leaves its paid answers in the cache alone, its file still holding the old ones:
    // after a restart the answer paid since is read and filed over the old, and nothing is asked again
    @Test
    fun `a chapter translated again reads and files what it was paid for since over its file's old answer`() = runTest {
        val keys = spec().units.associateWith { ChapterTranslator.unitKey(spec(), it) }
        files.stored += keys.values.associateWith { "Old" }
        val _ = TranslationStorage(cache, files, NoPendingCarries).run {
            val _ = renew(listOf(chapter), "en") {}
            session().put(keys.values.associateWith { "New" }, chapter, planStamp())
        }

        val result = translator().translate(spec(), always)

        result.translations.values.toSet() shouldBe setOf("New")
        (files.answers.values.toSet() to engine.requests) shouldBe (setOf("New") to emptyList<List<String>>())
    }

    // A row another chapter stored again for the same text (its Translate again, a re-filing after the cache lost the
    // row) never hides the answer this chapter kept in its own file
    @Test
    fun `a chapter's own file entry wins over a cache row stored for the same text`() = runTest {
        cache.rows[ChapterTranslator.unitKey(spec(), "가")] = "Sibling's"
        files.stored[ChapterTranslator.unitKey(spec(), "가")] = "Own"

        val result = translator().translate(spec(), TranslationCaller(Consent.KeptOnly) { true })

        result.translations["가"] shouldBe "Own"
    }

    @Test
    fun `a stored chapter whose name was never translated is still served whole`() = runTest {
        val units = listOf("가", "나", chapter.chapterName)
        listOf("가", "나").forEach { cache.rows[ChapterTranslator.unitKey(spec(units), it)] = "EN $it" }

        val result = translator().translate(
            spec(units).copy(nameUnit = chapter.chapterName),
            TranslationCaller(Consent.KeptOnly) { true },
        )

        result.shouldBeInstanceOf<Translated>()
    }

    @Test
    fun `a job running across Clear translations keeps only the chunks it sent after it`() = runTest {
        val translator = translator()
        files.stored[ChapterTranslator.unitKey(spec(), "가")] = "A"
        files.clearing = CompletableDeferred()
        engine.gate = CompletableDeferred()
        val job = async { translator.translate(spec(), always) }
        runCurrent()
        val clear = launch { storage.clear() }
        runCurrent()

        files.clearing!!.complete(Unit)
        engine.gate!!.complete(Unit)
        clear.join()
        val _ = job.await()

        // 가 came from the file, so the chunks were 나 and 다, sent before the clear, then 라 after it
        val after = setOf(ChapterTranslator.unitKey(spec(), "라"))
        (cache.rows.keys to files.answers.keys) shouldBe (after to after)
    }

    @Test
    fun `a caller asking after Clear translations starts its own job rather than join the one out`() = runTest {
        val translator = translator()
        engine.gate = CompletableDeferred()
        val before = async { translator.translate(spec(), always) }
        runCurrent()
        val _ = storage.clear()

        val since = async { translator.translate(spec(), always) }
        runCurrent()
        engine.gate!!.complete(Unit)

        val _ = before.await()
        since.await().shouldBeInstanceOf<Translated>()
    }

    @Test
    fun `a job that reads the old file while Clear translations deletes stores none of it back`() = runTest {
        val translator = translator()
        val old = ChapterTranslator.unitKey(spec(), "가")
        files.stored[old] = "A"
        files.clearing = CompletableDeferred()
        val clear = launch { storage.clear() }
        runCurrent()
        val job = async { translator.translate(spec(), always) }
        runCurrent()

        files.clearing!!.complete(Unit)
        clear.join()
        val _ = job.await()

        // Read once the clear is done, the unit is asked afresh, and only the engine's new answer is under its key
        listOf(cache.rows[old], files.stored[old]) shouldNotContain "A"
    }

    @Test
    fun `a chapter whose cache rows were cleared is read from its file with no call`() = runTest {
        val translator = translator()
        val first = translator.translate(spec(), always)
        cache.rows.clear()

        val second = translator.translate(spec(), always)

        (second to engine.requests.size) shouldBe (first to 2)
    }

    @Test
    fun `a run after one cut short before its file was written files what the cache kept from it`() = runTest {
        val translator = translator()
        val _ = translator.translate(spec(listOf("가", "나")), always)
        // Killed after the answers reached the cache, before the file did
        files.stored.clear()

        val _ = translator.translate(spec(listOf("가", "나", "다")), always)

        files.answers.size shouldBe 3
    }

    @ParameterizedTest(name = "consent {0}")
    @MethodSource("consents")
    fun `a chapter the cache holds whole is filed with no call`(consent: Consent) = runTest {
        val keys = listOf("가", "나", "다", "라").map { ChapterTranslator.unitKey(spec(), it) }
        keys.forEach { cache.rows[it] = "EN" }

        val _ = translator().translate(spec(), TranslationCaller(consent) { true })

        files.answers.keys shouldBe keys.toSet()
        engine.requests.shouldBeEmpty()
    }

    @Test
    fun `a line the cache held only echoed is filed with the answer it is asked for again`() = runTest {
        val key = ChapterTranslator.unitKey(spec(), "가")
        cache.rows[key] = "가"

        val _ = translator().translate(spec(), always)

        files.stored[key] shouldBe cache.rows[key]
        cache.rows[key] shouldNotBe "가"
    }

    @Test
    fun `a line the cache held only echoed is never filed by a caller that only reads`() = runTest {
        val key = ChapterTranslator.unitKey(spec(), "가")
        cache.rows[key] = "가"
        cache.rows[ChapterTranslator.unitKey(spec(), "나")] = "B"

        val _ = translator().translate(spec(), TranslationCaller(Consent.KeptOnly) { true })

        files.answers.keys shouldBe setOf(ChapterTranslator.unitKey(spec(), "나"))
    }

    enum class Unusable(val unit: String, val stored: String?, val echoes: Set<String>) {
        // The engine hands back the text as sent, the user's name swapped in
        SWAPPED_ECHO_SENT("레온 왔다", null, setOf("Leon 왔다")),
        SWAPPED_ECHO_STORED("레온 왔다", "Leon 왔다", emptySet()),
        TAGS_ONLY_STORED("<b1>가</b1> 왔다", "<b1></b1>", emptySet()),
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Unusable::class)
    fun `an answer that is no translation is never kept, and one stored before is asked again`(case: Unusable) =
        runTest {
            val spec = spec(listOf(case.unit)).copy(terms = listOf(GlossaryTerm("레온", "Leon")))
            val key = ChapterTranslator.unitKey(spec, case.unit)
            case.stored?.let { cache.rows[key] = it }
            engine.echoes = case.echoes

            val _ = translator().translate(spec, always)

            (cache.rows[key] in setOf("Leon 왔다", "<b1></b1>")) shouldBe false
        }

    @Test
    fun `a job with nothing new writes no file`() = runTest {
        val translator = translator()
        val _ = translator.translate(spec(), always)

        val _ = translator.translate(spec(), always)

        files.writes shouldBe 1
    }

    @Test
    fun `an answer that loses its tags is asked again once, plain and run by run`() = runTest {
        engine.dropTags = true

        val result = translator().translate(spec(listOf("그는 <b1>검</b1>을 들었다.")), always)

        engine.requests shouldBe listOf(
            listOf("그는 <b1>검</b1>을 들었다."),
            listOf("그는 검을 들었다.", "검"),
        )
        result.shouldBeInstanceOf<Translated>().translations shouldBe mapOf(
            "그는 <b1>검</b1>을 들었다." to ChapterTranslator.FALLBACK,
            "그는 검을 들었다." to "EN 그는 검을 들었다.",
            "검" to "EN 검",
        )
    }

    @Test
    fun `a unit left out of the answer is asked again once, with the chunk's other failures in one request`() =
        runTest {
            engine.dropTags = true
            engine.gaps = setOf("가")

            val result = translator().translate(spec(listOf("가", "그는 <b1>검</b1>을 들었다.", "나")), always)

            engine.requests.take(2) shouldBe listOf(
                listOf("가", "그는 <b1>검</b1>을 들었다."),
                listOf("가", "그는 검을 들었다.", "검"),
            )
            engine.requests.count { "가" in it } shouldBe 2
            result.shouldBeInstanceOf<Original>().translations.keys shouldNotContain "가"
        }

    // The formatting is lost and the words shown, as after a free engine's re-ask, and a reopen asks nothing
    @Test
    fun `an engine that charges and loses a line's tags is not asked again, its words kept without them`() = runTest {
        engine.dropTags = true
        engine.chargesPerUse = true
        val units = listOf("그는 <b1>검</b1>을 들었다.")
        val translator = translator()

        val result = translator.translate(spec(units), agreed())
        val reopened = translator.translate(spec(units), TranslationCaller(Consent.KeptOnly) { true })

        val kept = mapOf(units[0] to ChapterTranslator.FALLBACK, "그는 검을 들었다." to "EN 그는 검을 들었다.")
        result.shouldBeInstanceOf<Translated>().translations shouldBe kept
        reopened.shouldBeInstanceOf<Translated>().translations shouldBe kept
        engine.requests shouldBe listOf(units)
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "its text handed back, 그는 검을 들었다.",
        "nothing in its tags, <b1></b1>",
        "a tag never closed, He took <b1>the sword.",
        "an unnumbered tag never closed, He took <b>the sword.",
    )
    fun `a paid line whose words cannot be used either is left unanswered`(case: String, answer: String) = runTest {
        engine.chargesPerUse = true
        engine.answersAs = mapOf("그는 <b1>검</b1>을 들었다." to answer)

        val result = translator().translate(spec(listOf("그는 <b1>검</b1>을 들었다.")), agreed())

        (engine.requests.size to result.shouldBeInstanceOf<Original>().reason) shouldBe (1 to Reason.INCOMPLETE)
    }

    @ParameterizedTest(name = "{0} answered {1}")
    @CsvSource(
        "<b1>【레벨】</b1> 상승, <b>[Level]</b> up, 【레벨】 상승, [Level] up",
        "<b1>【레벨】</b1> 상승, <B1>[Level]</B1> up, 【레벨】 상승, [Level] up",
        "<b1>그는</b1> 떠났다, <b1>He</b> left., 그는 떠났다, He left.",
    )
    fun `a paid line whose own tag came back misspelled is kept as its words alone`(
        unit: String,
        answer: String,
        plain: String,
        words: String,
    ) = runTest {
        engine.chargesPerUse = true
        engine.answersAs = mapOf(unit to answer)

        val result = translator().translate(spec(listOf(unit)), agreed())

        result.shouldBeInstanceOf<Translated>().translations shouldBe
            mapOf(unit to ChapterTranslator.FALLBACK, plain to words)
    }

    @Test
    fun `a paid line's words are the engine's own though its backup answered the plain text`() = runTest {
        engine.dropTags = true
        engine.chargesPerUse = true
        val alone = spec(listOf("<b1>가</b1> 나"))
        val backed = alone.copy(backup = alone.copy(engine = backupEngine, engineKey = "backup"))
        cache.rows[ChapterTranslator.unitKey(backed.backup!!, "가 나")] = "Backup's"
        val translator = translator()
        val _ = translator.translate(backed, agreed())

        val withoutBackup = translator.translate(alone, TranslationCaller(Consent.KeptOnly) { true })

        withoutBackup.shouldBeInstanceOf<Translated>().translations["가 나"] shouldBe "EN 가 나"
        engine.requests.size shouldBe 1
    }

    // As one stored beside a backup's words is, once that backup is gone
    @Test
    fun `a kept fallback with no words is asked again on the next tap`() = runTest {
        engine.dropTags = true
        engine.chargesPerUse = true
        val spec = spec(listOf("<b1>가</b1> 나"))
        cache.rows[ChapterTranslator.unitKey(spec, "<b1>가</b1> 나")] = ChapterTranslator.FALLBACK

        val result = translator().translate(spec, agreed())

        result.shouldBeInstanceOf<Translated>().translations["가 나"] shouldBe "EN 가 나"
        engine.requests.size shouldBe 1
    }

    @Test
    fun `a line another job kept meanwhile as its words counts as one line found kept`() = runTest {
        val spec = spec(listOf("다", "<b1>가</b1> 나")).copy(chunkSize = 1)
        engine.onRequest = {
            cache.rows[ChapterTranslator.unitKey(spec, "<b1>가</b1> 나")] = ChapterTranslator.FALLBACK
            cache.rows[ChapterTranslator.unitKey(spec, "가 나")] = "A B"
        }

        val result = translator().translate(spec, always)

        result.shouldBeInstanceOf<Translated>()
        engine.requests shouldBe listOf(listOf("다"))
        paid.spend.value.getValue(chapter.key).cached shouldBe 1
    }

    @ParameterizedTest(name = "the plain line {0}")
    @CsvSource("answered in the same request", "kept from before")
    fun `a line answered itself keeps its answer over a formatted twin's words`(plain: String) = runTest {
        engine.chargesPerUse = true
        engine.answersAs = mapOf("<b1>가</b1> 나" to "Twin")
        val units = listOf("<b1>가</b1> 나", "가 나")
        if (plain == "kept from before") cache.rows[ChapterTranslator.unitKey(spec(), "가 나")] = "EN 가 나"

        val result = translator().translate(spec(units), agreed())

        result.shouldBeInstanceOf<Translated>().translations["가 나"] shouldBe "EN 가 나"
        cache.rows[ChapterTranslator.unitKey(spec(), "가 나")] shouldBe "EN 가 나"
    }

    @Test
    fun `a chapter waiting on another's line that lost its tags reads its words too`() = runTest {
        engine.dropTags = true
        engine.chargesPerUse = true
        engine.gate = CompletableDeferred()
        val translator = translator()
        val here = spec(listOf("<b1>가</b1> 나"))
        val first = async { translator.translate(here, agreed()) }
        runCurrent()
        val elsewhere = here.copy(chapter = chapter.copy(chapterId = 11, chapterUrl = "/c2"))
        val second = async { translator.translate(elsewhere, agreed()) }
        runCurrent()

        engine.gate?.complete(Unit)

        listOf(first, second).forEach { it.await().shouldBeInstanceOf<Translated>() }
        engine.requests.size shouldBe 1
    }

    @Test
    fun `a chapter nobody wants any more mid-chunk sends no further request`() = runTest {
        engine.dropTags = true
        var wanted = true
        engine.onRequest = { wanted = false }
        val caller = TranslationCaller(Consent.FREE) { wanted }

        val result = translator().translate(spec(listOf("그는 <b1>검</b1>을 들었다.")), caller)

        (engine.requests.size to result.shouldBeInstanceOf<Original>().reason) shouldBe (1 to Reason.STOPPED)
    }

    @Test
    fun `a chapter the engine fails part way keeps what landed, and its retry sends only the rest`() = runTest {
        engine.failsFrom = "라"
        engine.failure = TranslationResult.ErrorCode.NETWORK_ERROR
        val translator = translator()

        val failed = translator.translate(spec(), always).shouldBeInstanceOf<Original>()
        engine.failsFrom = null
        val _ = translator.translate(spec(), always)

        (failed.reason to failed.error to engine.requests.last()) shouldBe
            (Reason.ENGINE_FAILED to TranslationResult.ErrorCode.NETWORK_ERROR to listOf("라"))
    }

    @Test
    fun `an engine that cannot carry tags is sent each unit plain and run by run at once`() = runTest {
        val plain = FakeEngine(TagHandling.NONE)

        val _ = translator().translate(spec(listOf("그는 <b1>검</b1>을 들었다."), engine = plain), always)

        plain.requests shouldBe listOf(listOf("그는 검을 들었다.", "검"))
    }

    @Test
    fun `a glossary term is swapped in before the engine sees it`() = runTest {
        val withTerms = spec(listOf("레온 왔다")).copy(terms = listOf(GlossaryTerm("레온", "Leon")))

        val _ = translator().translate(withTerms, always)

        engine.requests.single() shouldBe listOf("Leon 왔다")
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["engine", "prompt", "from", "to", "user term", "asked alone", "text"])
    fun `a unit's cache key misses on each part that decides its answer`(part: String) {
        // Two characters, the shortest term the swap applies, so it is in the unit's key
        val base = spec().copy(terms = listOf(GlossaryTerm("가나", "A")))
        val changed = when (part) {
            "engine" -> base.copy(engineKey = "other")
            "prompt" -> base.copy(prompt = "Be terse")
            "from" -> base.copy(from = "ja")
            "to" -> base.copy(to = "de")
            "user term" -> base.copy(terms = listOf(GlossaryTerm("가나", "Ga")))
            "asked alone" -> base.copy(alone = true)
            else -> base
        }
        val text = if (part == "text") "가나다" else "가나"

        ChapterTranslator.unitKey(changed, text) shouldNotBe ChapterTranslator.unitKey(base, "가나")
    }

    @Test
    fun `a learned name the user has not touched leaves the cache key alone`() {
        val base = spec()

        ChapterTranslator.unitKey(base.copy(terms = listOf(GlossaryTerm("가", "A", learned = true))), "가") shouldBe
            ChapterTranslator.unitKey(base, "가")
    }

    // "Kim" is never swapped inside "Kim Dokja", so the unit goes out byte for byte the same after the edit
    @Test
    fun `an edit to a term met only inside a longer one keeps the unit's and the job's keys`() {
        val units = listOf("Kim Dokja smiled.")
        val base = spec(
            units,
        ).copy(from = "en", terms = listOf(GlossaryTerm("Kim", "Gim"), GlossaryTerm("Kim Dokja", "Kim Dokja")))
        val edited = base.copy(terms = listOf(GlossaryTerm("Kim", "Ghim"), GlossaryTerm("Kim Dokja", "Kim Dokja")))

        ChapterTranslator.unitKey(edited, units.single()) shouldBe ChapterTranslator.unitKey(base, units.single())
        edited.jobKey shouldBe base.jobKey
    }

    // Everything kept is found by these, so a change of what a request says around the text must not move them: a moved
    // key asks again for what was paid for
    @ParameterizedTest(name = "{0} into {1}")
    @CsvSource(
        "ja, en, ed4ecb1b1f1a2e52, e1a10046c257d7ee",
        "en, en, b0e7ad413440642d, a7c0a5b35c839a49",
    )
    fun `the keys of a translated line and of its chapter stay the ones already stored`(
        from: String,
        to: String,
        unit: String,
        job: String,
    ) {
        val spec = spec(listOf("「行こう」")).copy(from = from, to = to, prompt = "Be terse", learnNames = true)

        (ChapterTranslator.unitKey(spec, "「行こう」").take(16) to Hash.sha256(spec.jobKey).take(16)) shouldBe
            (unit to job)
    }

    @Test
    fun `a job with no units is still keyed by its engine`() {
        spec(emptyList()).copy(engineKey = "other").jobKey shouldNotBe spec(emptyList()).jobKey
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["engine", "prompt", "from", "to", "user term", "chapter", "text"])
    fun `a job's key misses on each part that misses a unit's key`(part: String) {
        val base = spec(listOf("가나")).copy(terms = listOf(GlossaryTerm("가나", "A")))
        val changed = when (part) {
            "engine" -> base.copy(engineKey = "other")
            "prompt" -> base.copy(prompt = "Be terse")
            "from" -> base.copy(from = "ja")
            "to" -> base.copy(to = "de")
            "user term" -> base.copy(terms = listOf(GlossaryTerm("가나", "Ga")))
            "chapter" -> base.copy(chapter = base.chapter.copy(chapterId = 99L))
            else -> base.copy(units = listOf("가나다"))
        }

        changed.jobKey shouldNotBe base.jobKey
    }

    // An answer follows its text wherever its chapter moves, and nothing renews it: Translate again deletes it
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["series address", "source", "content type", "chapter", "old epoch"])
    fun `a unit's key names no series, chapter or epoch`(part: String) {
        val base = spec().copy(terms = listOf(GlossaryTerm("가나", "A")))
        val changed = when (part) {
            "series address" -> base.copy(chapter = base.chapter.copy(seriesUrl = "/another-novel"))
            "source" -> base.copy(chapter = base.chapter.copy(source = "other"))
            "content type" -> base.copy(chapter = base.chapter.copy(series = EntryId.Manga(1)))
            "chapter" -> base.copy(chapter = base.chapter.copy(chapterId = 99L, chapterUrl = "/other"))
            else -> base.copy(legacyEpoch = "renewed")
        }

        ChapterTranslator.unitKey(changed, "가나") shouldBe ChapterTranslator.unitKey(base, "가나")
    }

    // The keys answers paid for before keys were made from what is sent are stored under, which are looked up once
    @Test
    fun `a unit's old key is the one its answers were stored under before`() {
        val spec = spec().copy(
            prompt = "Be terse",
            terms = listOf(GlossaryTerm("가나", "A"), GlossaryTerm("나다", "B")),
            legacyEpoch = "epoch",
        )
        val stored = listOf(
            "NOVELS", "src", "Novel", "fake", Hash.sha256("Be terse"), TranslationSegments.VERSION.toString(), "ko",
            "en", Hash.sha256("가나 라"), "가나\u0002A", "epoch",
        ).joinToString("\u0000")

        ChapterTranslator.legacyKey(spec, "가나 라") shouldBe Hash.sha256(stored)
    }

    // A prompted engine is sent the user's terms a unit holds, swapped or not, so an edit to one changes what is sent
    @ParameterizedTest(name = "prompted {0}")
    @CsvSource("true, false", "false, true")
    fun `an edit to a term met only inside a longer one re-asks only an engine it is listed to`(
        prompted: Boolean,
        kept: Boolean,
    ) {
        engine.takesPrompt = prompted
        val units = listOf("Kim Dokja smiled.")
        val base = spec(units)
            .copy(from = "en", terms = listOf(GlossaryTerm("Kim", "Gim"), GlossaryTerm("Kim Dokja", "Kim Dokja")))
        val edited = base.copy(terms = listOf(GlossaryTerm("Kim", "Ghim"), GlossaryTerm("Kim Dokja", "Kim Dokja")))

        (ChapterTranslator.unitKey(edited, units.single()) == ChapterTranslator.unitKey(base, units.single())) shouldBe
            kept
    }

    // Every field of the request is either in a unit's key or named here as deciding no answer, so a field added to
    // the request cannot be sent without a decision on whether it keys an answer
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "texts, true",
        "from, true",
        "to, true",
        "prompt, true",
        "terms, true",
        "context, false",
        "learnNames, false",
        "byName, false",
    )
    fun `a unit's key reads each field of the request it is sent in`(field: String, keys: Boolean) {
        val base = TranslationRequest(listOf("가나"), "ko", "en", prompt = "p", terms = listOf("가나" to "A"))
        val changed = when (field) {
            "texts" -> base.copy(texts = listOf("가다"))
            "from" -> base.copy(from = "ja")
            "to" -> base.copy(to = "de")
            "prompt" -> base.copy(prompt = "q")
            "terms" -> base.copy(terms = listOf("가나" to "B"))
            "context" -> base.copy(context = listOf(ContextUnit("앞", "Before")))
            "learnNames" -> base.copy(learnNames = true)
            else -> base.copy(byName = true)
        }
        val swap = GlossarySwap.of("가나", emptyList(), spacedSource = false)
        fun keyOf(request: TranslationRequest) = ChapterTranslator.answerKey("e", request, swap, emptySet(), false)

        TranslationRequest::class.java.declaredFields.filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .map { it.name }.toSet() shouldBe REQUEST_FIELDS
        (keyOf(changed) != keyOf(base)) shouldBe keys
    }

    @Test
    fun `answers given after the engine's settings changed are not stored`() = runTest {
        engine.onRequest = { engine.cacheKey = "another model" }

        val result = translator().translate(spec(), always)

        (result.shouldBeInstanceOf<Original>().reason to cache.rows) shouldBe
            (Reason.SETTINGS_CHANGED to emptyMap<String, String>())
    }

    @Test
    fun `a stopped job keeps the chunks it finished in its file`() = runTest {
        var wanted = true
        engine.onRequest = { wanted = false }

        val _ = translator().translate(spec(), TranslationCaller(Consent.FREE) { wanted })

        files.stored.keys shouldContainAll listOf("가", "나").map { ChapterTranslator.unitKey(spec(), it) }
    }

    // An engine reading a names list may be sent a series' learned names, which stay out of the key, so its answers
    // are kept apart by series (ruled); a moved chapter stays keyed by the series it first left; an engine reading no
    // names list shares an answer between series
    @ParameterizedTest(name = "names read {0}: {1}")
    @CsvSource(
        "true,  another series,              false",
        "true,  moved here from this series, true",
        "false, another series,              true",
    )
    fun `an answer is kept apart by series exactly where its engine reads names`(
        readsNames: Boolean,
        asked: String,
        shared: Boolean,
    ) {
        engine.takesPrompt = readsNames
        val other = TranslatedSeries(EntryId.Novel(2), "src", "Other").chapter(11, "Chapter 1", "/c1")
        val askedFor = when (asked) {
            "another series" -> spec().copy(chapter = other)
            else -> spec().copy(chapter = other, keyedAs = chapter.seriesUrl)
        }

        (ChapterTranslator.unitKey(askedFor, "가") == ChapterTranslator.unitKey(spec(), "가")) shouldBe shared
    }

    @Test
    fun `an AI engine's prompt lists only the glossary terms its batch holds`() = runTest {
        engine.takesPrompt = true
        val terms = listOf(GlossaryTerm("가나", "Gana"), GlossaryTerm("마바", "Maba"))

        val _ = translator().translate(spec(units = listOf("가나 왔다", "다")).copy(terms = terms), always)

        engine.listed shouldBe listOf(listOf("가나" to "Gana"))
    }

    @Test
    fun `an answer naming more than a request could hold teaches no names`() = runTest {
        engine.takesPrompt = true
        engine.names = (10..30).map { LearnedName("가$it", "Ga$it", "character") }

        val _ = translator().translate(spec(units = listOf("가", "나")).copy(learnNames = true), always)

        glossary.terms(StoredType.NOVELS, chapter.series.rawId) shouldBe emptyList()
    }

    // A model listing everything it saw lists the names it was told among them
    @Test
    fun `names already known count towards more than a request could hold`() = runTest {
        engine.takesPrompt = true
        engine.names = (10..30).map { LearnedName("가$it", "Ga$it", "character") }
        val known = (10..14).map { GlossaryTerm("가$it", "Ga$it", learned = true) }
        glossary.learn(StoredType.NOVELS, chapter.series.rawId, known)

        val _ = translator().translate(spec(units = listOf("가", "나")).copy(learnNames = true), always)

        glossary.terms(StoredType.NOVELS, chapter.series.rawId) shouldBe known
    }

    // A page's units are its balloons, and one handed back whole as a name would be told to every later page
    @Test
    fun `a page's balloon handed back as a name is not learned, where a novel's paragraph is`() = runTest {
        engine.takesPrompt = true
        engine.names = listOf(LearnedName("민철", "Mincheol", "character"), LearnedName("쓰르르", "Chirr", "sfx"))
        val novel = spec(units = listOf("민철 형", "쓰르르")).copy(learnNames = true)
        val page = novel.copy(chapter = chapter.copy(series = EntryId.Manga(1)))

        val _ = translator().translate(novel, always)
        val _ = translator().translate(page, always)

        glossary.terms(StoredType.MANGA, 1).map { it.source } shouldBe listOf("민철")
        glossary.terms(StoredType.NOVELS, chapter.series.rawId).map { it.source } shouldBe listOf("민철", "쓰르르")
    }

    @ParameterizedTest(name = "learning {0}")
    @ValueSource(booleans = [true, false])
    fun `names an AI engine meets go to the chapter's own novel as learned, never over or as the user's`(
        learn: Boolean,
    ) =
        runTest {
            engine.takesPrompt = true
            val users = GlossaryTerm("가나", "Gana")
            engine.names = listOf(
                LearnedName("가나", "Kana", "character"),
                // The user's spelling, swapped into what the engine was sent
                LearnedName("Gana", "Gana", "character"),
                LearnedName("다라", "Dara", "place"),
            )
            glossary.put(StoredType.NOVELS, chapter.series.rawId, users)

            val _ = translator().translate(
                spec(units = listOf("가나", "다라")).copy(learnNames = learn, terms = listOf(users)),
                always,
            )

            (engine.askedNames to glossary.terms(StoredType.NOVELS, chapter.series.rawId)) shouldBe (
                listOf(learn) to listOfNotNull(
                    GlossaryTerm("가나", "Gana"),
                    GlossaryTerm("다라", "Dara", "place", learned = true, language = "en").takeIf { learn },
                )
                )
        }

    // Kept, a name deleted from its own series would come back from this one
    @ParameterizedTest(name = "{0}, answered {1}")
    @CsvSource("MANGA, Dara", "NOVELS, Dara", "MANGA, Dala", "NOVELS, Dala")
    fun `another member's name handed back is not learned, in its spelling or a new one`(
        type: StoredType,
        answer: String,
    ) =
        runTest {
            engine.takesPrompt = true
            engine.names = listOf(LearnedName("다라", answer, "place"))
            val asked = spec(units = listOf("다라")).copy(
                chapter = chapter.copy(series = EntryId.of(type, 1)),
                learnNames = true,
            )

            spellings.members = listOf(
                EntryId.of(type, 2) to listOf(GlossaryTerm("다라", "Dara", learned = true)),
                EntryId.of(type, 1) to emptyList(),
            )

            val _ = translator().translate(asked, always)

            engine.listed shouldBe listOf(listOf("다라" to "Dara"))
            glossary.terms(type, 1) shouldBe emptyList()
        }

    // One text a request, each as [type] of series 1 asks it
    private fun oneByOne(type: StoredType, vararg units: String) =
        spec(
            units.toList(),
        ).copy(chapter = chapter.copy(series = EntryId.of(type, 1)), chunkSize = 1, learnNames = true)

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a name one request learns is listed by the next, and asks for nothing kept again`(type: StoredType) = runTest {
        engine.takesPrompt = true
        engine.names = listOf(LearnedName("다라", "Dara", "place"))
        val asked = oneByOne(type, "다라 왔다", "다라 갔다", "다라 산다")

        val _ = translator().translate(asked, always)
        engine.requests.clear()
        forgetCache()
        val resumed = translator().translate(asked.copy(units = asked.units + "다라 잔다"), always)

        engine.listed shouldBe listOf(emptyList<Pair<String, String>>()) + List(3) { listOf("다라" to "Dara") }
        engine.requests shouldBe listOf(listOf("다라 잔다"))
        (resumed is Translated) shouldBe true
    }

    // Swapped into what is sent, and in its keys
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `the user's own names stay as the run was planned, whatever is edited meanwhile`(type: StoredType) = runTest {
        engine.takesPrompt = true
        val planned = GlossaryTerm("가나", "Gana")
        glossary.put(type, 1, planned)
        engine.onRequest = { glossary.stored[type to 1L] = listOf(planned.copy(target = "Kana")) }

        val _ = translator().translate(oneByOne(type, "가나 왔다", "가나 갔다").copy(terms = listOf(planned)), always)

        engine.requests shouldBe listOf(listOf("Gana 왔다"), listOf("Gana 갔다"))
        engine.listed shouldBe List(2) { listOf("가나" to "Gana") }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a learned name deleted during a run is listed by no later request`(type: StoredType) = runTest {
        engine.takesPrompt = true
        val learned = GlossaryTerm("다라", "Dara", learned = true)
        glossary.learn(type, 1, listOf(learned))
        engine.onRequest = { glossary.stored.clear() }

        val _ = translator().translate(oneByOne(type, "다라 왔다", "다라 갔다").copy(terms = listOf(learned)), always)

        engine.listed shouldBe listOf(listOf("다라" to "Dara"), emptyList())
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a name the user keeps out of translations is listed by no request`(type: StoredType) = runTest {
        engine.takesPrompt = true
        glossary.put(type, 1, GlossaryTerm("다라", "Dara", uses = GlossaryUses.KEEP))

        val _ = translator().translate(oneByOne(type, "다라 왔다"), always)

        engine.listed shouldBe listOf(emptyList())
    }

    // Its names are those it leaves as they stand; one of a translation would be told as a spelling to change
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a rewrite in one language lists the names it was planned with alone`(type: StoredType) = runTest {
        engine.takesPrompt = true
        val kept = GlossaryTerm("Reon", "Reon", learned = true, uses = GlossaryUses.KEEP)
        glossary.learn(type, 1, listOf(kept, GlossaryTerm("Kail", "Kyle", learned = true)))
        val asked = oneByOne(type, "Reon met Kail").copy(from = "en", to = "en", terms = listOf(kept))

        val _ = translator().translate(asked, always)

        engine.listed shouldBe listOf(listOf("Reon" to "Reon"))
    }

    // One person written two ways, or two people the engine spelled alike
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a name is still listed once another is learned in its spelling`(type: StoredType) = runTest {
        engine.takesPrompt = true
        val name = GlossaryTerm("다라", "Dara", learned = true)
        spellings.members = listOf(EntryId.of(type, 2) to listOf(name), EntryId.of(type, 1) to emptyList())
        engine.onRequest = {
            engine.names = listOf(LearnedName("따라", "Dara", "person")).filter { engine.requests.size == 2 }
        }

        val _ = translator().translate(oneByOne(type, "다라 왔다", "따라 왔다", "다라 갔다"), always)

        glossary.terms(type, 1).map { it.source } shouldBe listOf("따라")
        engine.listed shouldBe listOf(listOf("다라" to "Dara"), emptyList(), listOf("다라" to "Dara"))
    }

    // The real reader of the glossaries, which reads them again only once one was written
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a run on a merged series is told what it and a better ranked member learn meanwhile`(type: StoredType) =
        runTest {
            engine.takesPrompt = true
            engine.names = listOf(LearnedName("다라", "Dara", "place"))
            val content = if (type == StoredType.MANGA) ContentType.MANGA else ContentType.NOVELS
            val managers = TestMergeManagers(mapOf(content to mapOf(1L to 100L, 2L to 100L)), mergingOn = true)
            val merged = MergedSpellings(
                glossary,
                FakeEntryTranslationSettings(),
                managers.manga,
                managers.novel,
                mockk { coEvery { rankedMemberIds(any(), any()) } returns listOf(2L, 1L) },
                mockk { coEvery { rankedMemberIds(any(), any(), any()) } returns listOf(2L, 1L) },
                backgroundScope,
            )
            engine.onSend = {
                val better = GlossaryTerm("다라", "Dala", learned = true)
                if (engine.requests.size == 2) merged.learn(EntryId.of(type, 2), listOf(better))
            }
            val translator = ChapterTranslator(this, storage, merged, EchoedAnswers { null }, paid)

            val _ = translator.translate(oneByOne(type, "다라 왔다", "다라 갔다", "다라 산다"), always)

            engine.listed shouldBe listOf(emptyList(), listOf("다라" to "Dara"), listOf("다라" to "Dala"))
            glossary.terms(type, 1).map { it.target } shouldBe listOf("Dara")
        }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a run is told no name of another language, known before it or learned meanwhile, and learns its own`(
        type: StoredType,
    ) = runTest {
        engine.takesPrompt = true
        val spanish = GlossaryTerm("다라", "Dará", learned = true, language = "es")
        spellings.members = listOf(EntryId.of(type, 2) to listOf(spanish), EntryId.of(type, 1) to emptyList())
        engine.onSend = {
            if (engine.requests.size == 2) glossary.learn(type, 1, listOf(spanish.copy(source = "나라", target = "Nará")))
            engine.names = listOf(LearnedName("다라", "Dara", "place")).filter { engine.requests.size == 2 }
        }

        val _ = translator().translate(oneByOne(type, "다라 왔다", "나라 다라", "나라 다라 갔다"), always)

        engine.listed shouldBe listOf(emptyList(), emptyList(), listOf("다라" to "Dara"))
        glossary.terms(type, 1).map { it.target to it.language } shouldBe listOf("Nará" to "es", "Dara" to "en")
    }

    // By another series of the merge, while this one's request was out
    @ParameterizedTest(name = "{0}, answered {1}")
    @CsvSource("MANGA, Dara", "NOVELS, Dara", "MANGA, Dala", "NOVELS, Dala")
    fun `a name learned elsewhere while a request is out is learned in the spelling it has there`(
        type: StoredType,
        answer: String,
    ) =
        runTest {
            engine.takesPrompt = true
            engine.names = listOf(LearnedName("다라", answer, "place"))
            engine.onRequest = {
                val name = GlossaryTerm("다라", "Dara", learned = true)
                spellings.members = listOf(EntryId.of(type, 2) to listOf(name), EntryId.of(type, 1) to emptyList())
            }

            val _ = translator().translate(oneByOne(type, "다라 왔다", "다라 갔다"), always)

            engine.listed shouldBe listOf(emptyList(), listOf("다라" to "Dara"))
            glossary.terms(type, 1).map { it.source to it.target } shouldBe listOf("다라" to "Dara")
        }

    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `learning switched off during a run is asked for by no later request`(type: StoredType) = runTest {
        engine.takesPrompt = true
        engine.onRequest = { spellings.learns = false }

        val _ = translator().translate(oneByOne(type, "다라 왔다", "다라 갔다"), always)

        engine.askedNames shouldBe listOf(true, false)
    }

    private fun gaspSpec(vararg units: String) = spec(units.toList()).copy(from = "ja")

    // Handed back as it was it read as a skipped line, so its chapter offered a paid Retry for no word at all
    @ParameterizedTest(name = "{0}")
    @EnumSource(StoredType::class)
    fun `a line of sound marks is answered by its punctuation, asking for the chapter's words alone`(type: StoredType) =
        runTest {
            engine.chargesPerUse = true
            val spec = gaspSpec("「……っ！」", "行く").copy(chapter = chapter.copy(series = EntryId.of(type, 1)))

            val result = translator().translate(spec, agreed())

            result.shouldBeInstanceOf<Translated>().translations shouldBe
                mapOf("「……っ！」" to "「……！」", "行く" to "EN 行く")
            engine.requests shouldBe listOf(listOf("行く"))
        }

    @Test
    fun `a paid answer in words to a line of sound marks is kept over its punctuation`() = runTest {
        val spec = gaspSpec("「……っ！」")
        cache.put(mapOf(ChapterTranslator.unitKey(spec, "「……っ！」") to "Ngh!"))

        translator().translate(spec, always).translations shouldBe mapOf("「……っ！」" to "Ngh!")
    }

    // Its Translate again not done, a line it paid for before stays in sight
    @ParameterizedTest(name = "the engine down {0}: {1}")
    @CsvSource("true, Ngh!", "false, 「……！」")
    fun `a paid answer to a line of sound marks is shown after Translate again until the chapter is whole`(
        down: Boolean,
        shown: String,
    ) = runTest {
        val spec = gaspSpec("「……っ！」", "行く")
        cache.put(spec.units.associate { ChapterTranslator.unitKey(spec, it) to "Ngh!" })
        val _ = storage.renew(listOf(chapter), "en") {}
        engine.fail = down

        val result = translator().translate(spec.stamped(storage.planStamp()), always)

        result.shown["「……っ！」"] shouldBe shown
    }

    @Test
    fun `a chapter is named for the backup alone where the main engine answered no more than sound marks`() = runTest {
        engine.fail = true
        val spec = gaspSpec("「……っ！」", "行く")
            .let { it.copy(backup = it.copy(engine = backupEngine, engineKey = "backup")) }

        translator().translate(spec, always).shouldBeInstanceOf<Translated>().engine shouldBe "Backup"
    }

    @Test
    fun `a chapter short of whole is named for the backup alone where the main engine gave no more than sound marks`() =
        runTest {
            engine.fail = true
            backupEngine.blanks = setOf("来る")
            val spec = gaspSpec("「……っ！」", "行く", "来る")
                .let { it.copy(backup = it.copy(engine = backupEngine, engineKey = "backup")) }

            translator().translate(spec, always).shouldBeInstanceOf<Original>().engine shouldBe "Backup"
        }

    // Its punctuation alone would show the chapter as partly translated by an engine that answered nothing
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["read from what is kept", "the engine down", "an echo kept", "an echo kept from before"])
    fun `a chapter with nothing but a line of sound marks answered has no translation`(case: String) = runTest {
        val spec = gaspSpec("「……っ！」", "行く")
        if ("echo" in case) cache.put(mapOf(ChapterTranslator.unitKey(spec, "「……っ！」") to "「……っ！」"))
        if ("before" in case) {
            val _ = storage.renew(listOf(chapter), "en") {}
        }
        engine.fail = true
        val caller = if (case == "the engine down") always else TranslationCaller(Consent.KeptOnly) { true }

        val result = translator().translate(spec.stamped(storage.planStamp()), caller)

        result.shouldBeInstanceOf<Original>().shown shouldBe emptyMap()
    }

    @Test
    fun `a line of sound marks answered in words is shown though nothing else is answered`() = runTest {
        val spec = gaspSpec("「……っ！」", "行く")
        cache.put(mapOf(ChapterTranslator.unitKey(spec, "「……っ！」") to "Ngh!"))

        val result = translator().translate(spec, TranslationCaller(Consent.KeptOnly) { true })

        result.shown shouldBe mapOf("「……っ！」" to "Ngh!")
    }

    @Test
    fun `a line of sound marks is shown beside a line answered`() = runTest {
        val spec = gaspSpec("「……っ！」", "行く", "来る")
        cache.put(mapOf(ChapterTranslator.unitKey(spec, "行く") to "Go"))

        val result = translator().translate(spec, TranslationCaller(Consent.KeptOnly) { true })

        result.shown shouldBe mapOf("「……っ！」" to "「……！」", "行く" to "Go")
    }

    // A formatted run of marks inside a line whose tags broke goes with no request of its own
    @Test
    fun `a run of sound marks is not asked for beside its line`() = runTest {
        engine.dropTags = true

        val _ = translator().translate(gaspSpec("<b1>っ</b1>行く"), always)

        engine.requests.flatten() shouldBe listOf("<b1>っ</b1>行く", "っ行く")
    }

    // Retry would pay the main engine for the same runaway answer, which the backup's fault must not hide
    @ParameterizedTest(name = "main charges {0}, backup fails with {1}: {2}")
    @CsvSource(
        "true, NETWORK_ERROR, CUT_OFF",
        "false, NETWORK_ERROR, NETWORK_ERROR",
        "true, RATE_LIMITED, RATE_LIMITED",
    )
    fun `a paid answer cut off is named over its backup's network fault`(
        charges: Boolean,
        backupFails: TranslationResult.ErrorCode,
        named: TranslationResult.ErrorCode,
    ) = runTest {
        engine.chargesPerUse = charges
        engine.fail = true
        engine.failure = TranslationResult.ErrorCode.CUT_OFF
        backupEngine.fail = true
        backupEngine.failure = backupFails

        val result = translator().translate(withBackup(), agreed())

        result.shouldBeInstanceOf<Original>().error shouldBe named
    }

    // As a part's result, which its chapter's outcome ranks by
    @ParameterizedTest(name = "main charges {0}, backup {1}: paid {2}")
    @CsvSource("true, false, true", "false, true, true", "false, false, false")
    fun `an answer cut off is paid for where the engine it names charges`(
        mainCharges: Boolean,
        backupCharges: Boolean,
        paid: Boolean,
    ) = runTest {
        listOf(engine to mainCharges, backupEngine to backupCharges).forEach { (cutOff, charges) ->
            cutOff.chargesPerUse = charges
            cutOff.fail = true
            cutOff.failure = TranslationResult.ErrorCode.CUT_OFF
        }

        val tapped = agreed(if (backupCharges) backupEngine else engine)

        translator().translate(withBackup(), tapped).toPart().paidCutOff shouldBe paid
    }

    companion object {
        @JvmStatic
        fun consents() = listOf(Consent.FREE, Consent.KeptOnly)

        val REQUEST_FIELDS = setOf("texts", "from", "to", "prompt", "terms", "context", "learnNames", "byName")
    }
}
