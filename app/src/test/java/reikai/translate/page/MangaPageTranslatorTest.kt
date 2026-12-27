package reikai.translate.page

import eu.kanade.tachiyomi.util.lang.Hash
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.EntryTranslationSettingsRepository
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.PromptStyle
import reikai.domain.translate.TranslationFilesStub
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.domain.translate.TranslationSwitch
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.AskedChapters
import reikai.translate.ChapterJobSpec
import reikai.translate.FakeSpellings
import reikai.translate.KeptPage
import reikai.translate.PageWrite
import reikai.translate.PaidRequests
import reikai.translate.SeriesEpochs
import reikai.translate.SeriesLanguage
import reikai.translate.SeriesTranslationSettings
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationPlanning.PageReaderSetup
import reikai.translate.TranslationStatus
import reikai.translate.TranslationStorage
import reikai.translate.TranslationTaps
import reikai.translate.engine.Credentials
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.Readiness
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationEngine
import reikai.translate.keptBytes
import reikai.translate.page.free.TextDetector
import tachiyomi.core.metadata.comicinfo.LOCAL_LANGUAGE_MEMO_KEY
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.source.local.LocalSource

/** Whether a manga chapter's pages are translated, by the rules a novel chapter is planned by. */
class MangaPageTranslatorTest {

    private val engine = mockk<TranslationEngine>(relaxed = true)

    private var hasEngine = true

    private var specTerms = emptyList<GlossaryTerm>()
    private var specBackup: ChapterJobSpec? = null

    // A page in "en" is a scanlation cleaned, its English rewritten by the text engine. None of these moves the key a
    // whole-page reader's kept page is found by
    @ParameterizedTest(name = "{0}, a page in {2} read by {1}: starts over {3}")
    @CsvSource(
        "a name corrected, phone, ja, true",
        "a name corrected, engine, ja, true",
        "a name corrected, engine, en, true",
        "a name learned, engine, ja, false",
        "the prompt in use, engine, ja, false",
        "Check page readings turned off, engine, ja, false",
        "the text backup, phone, ja, true",
        "the text backup, engine, ja, false",
        "the text backup, engine, en, true",
    )
    fun `which change starts a running manga chapter over`(
        change: String,
        reader: String,
        language: String,
        over: Boolean,
    ) =
        runTest {
            suspend fun run(prompt: String, checks: PageReaderSetup.Checks) = planned(
                true,
                true,
                true,
                language,
                reader,
                improve = TranslationPrompt.FIX,
                prompt = prompt,
                checks = checks,
            ) as MangaPageTranslator.Plan.Run
            every { engine.takesPrompt } returns true
            val taro = GlossaryTerm("TARO", "Taro")
            specTerms = listOf(taro)
            val before = run("text", PageReaderSetup.Checks.ON)
            when (change) {
                "a name corrected" -> specTerms = listOf(GlossaryTerm("TARO", "Tarou"))
                "a name learned" -> specTerms = listOf(taro, GlossaryTerm("JIRO", "Jiro", learned = true))
                "the text backup" -> specBackup = ChapterJobSpec(
                    TranslatedChapter(EntryId.Manga(1), 3, "2", "/m", "C", "/c"),
                    emptyList(),
                    engine,
                    "backup",
                    "ja",
                    "en",
                )
            }
            val now = run(
                if (change == "the prompt in use") "edited" else "text",
                if ("Check" in change) PageReaderSetup.Checks.OFF else PageReaderSetup.Checks.ON,
            )

            (now.standingKey != before.standingKey) shouldBe over
            if (reader == "engine" && language == "ja") now.decision shouldBe before.decision
        }

    // The epochs the series' answers were keyed under before keys were made from what is sent
    private var oldEpochs = SeriesEpochs()

    private fun global(
        on: Boolean,
        mangaDefault: Boolean,
        improve: String,
        reader: String,
        checks: PageReaderSetup.Checks,
        prompt: String,
        backup: TranslationEngine?,
        kinds: Set<RegionKind>,
        style: PromptStyle = PromptStyle(),
        findText: Float = TextDetector.THRESHOLD,
        eraseGrow: Double = 1.0,
        fonts: Triple<String, String, String> = Triple("", "", ""),
    ) =
        TranslationPlanning.Global(
            style = style,
            isOn = on,
            translateNovels = false,
            engine = TranslationPlanning.SelectedEngine(engine, "engine").takeIf { hasEngine },
            backup = backup?.let(::selected),
            target = "en",
            prompts = listOf(
                TranslationPrompt(TranslationPrompt.TRANSLATE, "Translate", prompt),
                TranslationPrompt(TranslationPrompt.POLISH, "Polish", "polish", rewrite = true),
            ),
            promptId = TranslationPrompt.TRANSLATE,
            chunkSize = 20,
            contextUnits = 3,
            sourceLanguage = "auto",
            improveEnglish = improve,
            manga = TranslationPlanning.MangaGlobal(
                translate = mangaDefault,
                reader = when (reader) {
                    "phone" -> PageReaderSetup.Phone
                    "missing" -> PageReaderSetup.Unavailable(PageReaderSetup.Reason.NOT_SET_UP)
                    // A model on the user's own machine, led by the phone's detector
                    "local" -> PageReaderSetup.Engine(selected(local), leads = true, checks)
                    else -> PageReaderSetup.Engine(selected(vision), leads = false, checks)
                },
                kinds = kinds,
                font = fonts.first,
                drawnFont = fonts.second,
                captionFont = fonts.third,
                findText = findText,
                eraseGrow = eraseGrow,
            ),
        )

    @ParameterizedTest(name = "read by {0}: {1}")
    @CsvSource("engine, auto", "local, auto", "phone, ja")
    fun `a series of no one language is named only when the phone read it`(reader: String, shown: String) = runTest {
        val plan = planned(true, true, null, "auto", reader) as MangaPageTranslator.Plan.Run

        plan.shownFrom shouldBe shown
    }

    @Test
    fun `a local manga's pages are read in the language its files name`() = runTest {
        val local = Manga.create().copy(
            id = 1,
            source = LocalSource.ID,
            title = "T",
            memo = JsonObject(mapOf(LOCAL_LANGUAGE_MEMO_KEY to JsonPrimitive("en"))),
        )
        val languages = SeriesLanguage(
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk { coEvery { get(LocalSource.ID) } returns mockk { every { lang } returns "other" } },
            mockk(),
            mockk(),
            { null },
        )

        val plan = planned(true, true, null, "unused", "engine", languages = languages, manga = local)

        plan shouldBe MangaPageTranslator.Plan.Skip(TranslationStatus.Off, inReadingLanguage = true)
    }

    @ParameterizedTest(name = "on {0}, manga default {1}, own {2}, {3}, read by {4}: {5}")
    @CsvSource(
        nullValues = ["null"],
        value = [
            "false, true, null, ja, phone, skip",
            "true, false, null, ja, phone, skip",
            "true, false, true, ja, phone, ja",
            "true, true, false, ja, phone, skip",
            "true, true, null, ja, phone, ja",
            // A series of no one language is read as Japanese, the only one the phone's reader reads
            "true, true, null, auto, phone, ja",
            "true, true, null, ko, phone, unreadable",
            "true, true, null, en, phone, skip",
            // An engine that finds the bubbles reads any language; one picked but not set up reads none
            "true, true, null, ko, engine, ko",
            "true, true, null, ja, missing, no engine",
            // A model on the user's own machine is led by the phone's detector and transcribes any original script;
            // on no one language its text is planned as Japanese, a page in Hangul told as Korean (MangaSubject)
            "true, true, null, ja, local, ja",
            "true, true, null, ko, local, ko",
            "true, true, null, zh, local, zh",
            "true, true, null, fr, local, unreadable",
            "true, true, null, auto, local, ja",
            // A scanlation in the reading language is cleaned only when switched on by hand, by an engine finding
            // the bubbles, which reads the English already there; any other reader is said to be unable to
            "true, true, true, en, engine, en",
            "true, true, null, en, engine, skip",
            "true, true, true, en, phone, unreadable",
            "true, true, true, en, local, unreadable",
        ],
    )
    fun `a manga chapter is translated by its switch, its language and what reads its pages`(
        on: Boolean,
        mangaDefault: Boolean,
        own: Boolean?,
        language: String,
        reader: String,
        expected: String,
    ) = runTest {
        val plan = planned(on, mangaDefault, own, language, reader)

        val shown = when (plan) {
            is MangaPageTranslator.Plan.Run -> plan.text.from
            is MangaPageTranslator.Plan.Skip -> when (plan.status) {
                UNREADABLE -> "unreadable"
                NO_ENGINE -> "no engine"
                else -> "skip"
            }
        }
        shown shouldBe expected
    }

    // A chapter finished before is shown and exported whatever the settings hold now
    @ParameterizedTest(name = "engine set up {0}, {1}, read by {2}")
    @CsvSource(
        "false, ja, phone",
        "true, ja, missing",
        "true, ko, phone",
        "true, fr, local",
        "true, en, phone",
        "true, en, missing",
    )
    fun `a chapter nothing can translate now is still planned to be read from what is kept`(
        engineSet: Boolean,
        language: String,
        reader: String,
    ) = runTest {
        hasEngine = engineSet

        val asking = planned(true, true, true, language, reader)
        val kept = planned(true, true, true, language, reader, keptOnly = true)

        (asking is MangaPageTranslator.Plan.Skip) shouldBe true
        (kept as MangaPageTranslator.Plan.Run).mode shouldBe
            if (language == "en") PageMode.OVERLAID else PageMode.RAW
    }

    // A renewal after the epochs were read must drop what the chapter files, so its text carries the stamp they were
    // read with, a cleaned page's rewrite too
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["phone", "rewrite"])
    fun `a chapter's text carries the stamp its epochs were read with`(reader: String) = runTest {
        val plan = if (reader == "rewrite") {
            every { engine.takesPrompt } returns true
            planned(true, true, true, "en", "engine", improve = TranslationPrompt.FIX)
        } else {
            planned(on = true, mangaDefault = true, own = null, language = "ja", reader = "phone")
        }

        (plan as MangaPageTranslator.Plan.Run).text.stamp shouldBe MATCHED_STAMP
        (reader == "rewrite") shouldBe (plan.rewrite != null)
    }

    // An export draws a paid page again after a draw change, as the reader does, and keeps it only under the chapter's
    // newest plan; a plan the reader recorded before the change must not leave the export's draw kept nowhere
    @Test
    fun `a kept-only plan is its pages' newest, so a page it draws after a draw change is kept`() = runTest {
        val storage = TranslationStorage(
            MemoryTranslationCache(),
            object : TranslationFilesStub() {
                override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
                override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true
                override suspend fun writePage(
                    chapter: TranslatedChapter,
                    to: String,
                    index: Int,
                    key: String,
                    bytes: ByteArray,
                    isCurrent: () -> Boolean,
                ) = if (isCurrent()) PageWrite.KEPT else PageWrite.SUPERSEDED
            },
            NoPendingCarries,
        )
        val _ = planned(true, true, null, "ja", "phone", storage = storage, eraseGrow = 2.0)
        val export = planned(true, true, null, "ja", "phone", storage = storage, keptOnly = true)
            as MangaPageTranslator.Plan.Run

        storage.session().writePage(
            export.chapter,
            export.to,
            0,
            "k",
            Long.MAX_VALUE,
            export.decision,
            byteArrayOf(1),
        ) shouldBe
            PageWrite.KEPT
    }

    // The run it is made for goes on drawing until it is told its plan changed
    @Test
    fun `a plan made only to see whether a run's stands leaves that run's pages kept`() = runTest {
        val planned = mutableListOf<String>()
        val storage = mockk<TranslationStorage>(relaxed = true) {
            every { planPages(any(), any(), capture(planned), any()) } just runs
        }
        val run = planned(true, true, null, "ja", "phone", storage = storage) as MangaPageTranslator.Plan.Run

        val now = planned(true, true, null, "ja", "phone", storage = storage, eraseGrow = 2.0, recorded = false)

        planned shouldBe listOf(run.decision)
        ((now as MangaPageTranslator.Plan.Run).runKey == run.runKey) shouldBe false
    }

    // A whole-page reader is told the user's own prompt, its placeholders filled, but nothing for the built-in one left
    // as it is, so its questions and every answer kept under them stay the same
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        the built-in prompt          | BUILT_IN | neutral | ''
        the user's own prompt        | Be terse, in {TARGET_LANG} | neutral | Be terse, in English
        built-in, a tone | BUILT_IN | formal | - Write in formal language, even where the original is casual""",
    )
    fun `a page reader is told only the user's own instructions`(
        case: String,
        prompt: String,
        tone: String,
        told: String,
    ) =
        runTest {
            val text = prompt.replace("BUILT_IN", TranslationPrompt.TRANSLATE_TEXT)

            val plan = planned(true, true, null, "ja", "engine", prompt = text, style = PromptStyle(tone = tone))

            (plan as MangaPageTranslator.Plan.Run).instructions shouldBe told
        }

    // An export reads kept pages only, so an engine still fetching its model neither stops it nor is woken by it
    @ParameterizedTest(name = "kept only {0}")
    @ValueSource(booleans = [false, true])
    fun `a plan for kept pages needs no engine ready to translate`(keptOnly: Boolean) = runTest {
        coEvery { engine.readiness(any(), any()) } returns Readiness.DOWNLOADING

        val plan = planned(true, true, null, "ja", "phone", keptOnly = keptOnly)

        (plan is MangaPageTranslator.Plan.Run) shouldBe keptOnly
    }

    @Test
    fun `a chapter whose series' folder epochs cannot be read is not planned under the database's`() = runTest {
        val plan =
            planned(on = true, mangaDefault = true, own = null, language = "ja", reader = "phone", folderRead = false)

        (plan as MangaPageTranslator.Plan.Skip).status shouldBe TranslationPlanning.FOLDER_UNREADABLE
    }

    @Test
    fun `what reads the pages is part of what decides them, so one reader's pages are never shown as another's`() =
        runTest {
            val readers = listOf("phone", "engine", "local")

            val decisions = readers.map {
                (
                    planned(on = true, mangaDefault = true, own = null, language = "ja", reader = it) as
                        MangaPageTranslator.Plan.Run
                    ).decision
            }

            decisions.distinct().size shouldBe 3
        }

    @Test
    fun `a cleaned chapter takes the series' names, which stay out of what decides its pages`() = runTest {
        val before = planned(on = true, mangaDefault = true, own = true, language = "en", reader = "engine")
        glossary.put(StoredType.MANGA, 1, GlossaryTerm("Reon", "Leon"))

        val after = planned(on = true, mangaDefault = true, own = true, language = "en", reader = "engine")

        (after as MangaPageTranslator.Plan.Run).names shouldBe listOf(GlossaryTerm("Reon", "Leon"))
        after.decision shouldBe (before as MangaPageTranslator.Plan.Run).decision
    }

    // A reader translating a raw page as it reads learns names as a novel's translation does; a reader the phone leads
    // leaves the translating, and its learning, to the text job; a cleaned page's text is English already
    @ParameterizedTest(name = "{0}, {1}, series learns {2}: {3}")
    @CsvSource(
        "engine, ja, , true",
        "engine, ja, true, true",
        "engine, ja, false, false",
        "local, ja, , false",
        "phone, ja, , false",
        "engine, en, , false",
    )
    fun `a raw page read by a reader that translates learns the names it meets unless the series says not`(
        reader: String,
        language: String,
        learns: Boolean?,
        learned: Boolean,
    ) = runTest {
        val run = planned(
            on = true,
            mangaDefault = true,
            own = true,
            language = language,
            reader = reader,
            settingsOfSeries = learns?.let { EntryTranslationSettings(learnNames = it) },
        )

        (run as MangaPageTranslator.Plan.Run).learnNames shouldBe learned
    }

    @Test
    fun `an improved cleaned chapter is rewritten by the text engine, which decides its pages again`() = runTest {
        every { engine.takesPrompt } returns true
        val off = planned(on = true, mangaDefault = true, own = true, language = "en", reader = "engine")

        val on = planned(true, true, true, "en", "engine", improve = TranslationPrompt.FIX)

        (on as MangaPageTranslator.Plan.Run).rewrite?.id shouldBe TranslationPrompt.FIX
        (off as MangaPageTranslator.Plan.Run).rewrite shouldBe null
        on.decision shouldNotBe off.decision
    }

    // A reader that translates as it reads leaves the text engine only the chapter's name, which a cleaned chapter
    // keeps as written
    @ParameterizedTest(name = "{0}, {1}, improve {2}: {3}")
    @CsvSource(
        "phone, ja, false, TEXT BACKUP",
        "engine, ko, false, IMAGE_READER TEXT BACKUP",
        "engine, en, false, IMAGE_READER",
        "local, ja, false, IMAGE_READER TEXT BACKUP",
        "engine, en, true, IMAGE_READER TEXT BACKUP",
    )
    fun `the engines a chapter's pages may bill are the ones its reader uses`(
        reader: String,
        language: String,
        improve: Boolean,
        roles: String,
    ) = runTest {
        every { engine.takesPrompt } returns true
        val fix = TranslationPrompt.FIX.takeIf { improve }.orEmpty()

        val plan = planned(true, true, true, language, reader, improve = fix) as MangaPageTranslator.Plan.Run

        plan.roles shouldBe roles.split(' ').map(EngineRole::valueOf).toSet()
    }

    // A cleaned page's English reaches no text engine unless it is rewritten, so only its reader may bill for it
    @ParameterizedTest(name = "read by {0}, {1}, {2} charging: billed {3}")
    @CsvSource(
        nullValues = ["null"],
        value = [
            "engine, ko, none, null",
            "engine, ko, reader, reader",
            "engine, ko, text, text",
            "engine, ko, backup, backup",
            "engine, ko, reader text backup, reader text backup",
            "engine, en, text backup, null",
            "engine, en, reader text, reader",
            "phone, ja, reader text backup, text backup",
        ],
    )
    fun `a chapter's pages are billed to the charging engines its reader uses, and to none when none charges`(
        reader: String,
        language: String,
        charging: String,
        billed: String?,
    ) = runTest {
        val backup = mockk<TranslationEngine>(relaxed = true)
        val engines = mapOf("text" to engine, "backup" to backup, "reader" to vision)
        fun charges(role: String, id: Long) = engines.getValue(role).let {
            every { it.id } returns id
            every { it.credentials } returns Credentials.NONE
            every { it.chargesPerUse } returns (role in charging)
        }
        charges("text", 1)
        charges("backup", 2)
        charges("reader", 3)

        val plan = planned(true, true, true, language, reader, backup = backup) as MangaPageTranslator.Plan.Run

        plan.payees?.joined?.split(TranslationPlanning.BILLED_TOGETHER)?.map { it.substringBefore(':') } shouldBe
            billed?.split(' ')?.map { engines.getValue(it).id.toString() }
    }

    // A cleaned page is in the reading language already, so it has no original reading to check
    @ParameterizedTest(name = "{0} page, Check readings {1}: runs {2}")
    @CsvSource("ko, ON, true", "ko, WAITING, false", "en, ON, false")
    fun `Check readings runs on a raw page once its models are here`(
        language: String,
        checks: PageReaderSetup.Checks,
        runs: Boolean,
    ) = runTest {
        val plan = planned(true, true, true, language, "engine", checks = checks) as MangaPageTranslator.Plan.Run

        plan.checks shouldBe runs
    }

    @Test
    fun `a series' own rewrite prompt gives way to the translate prompt, as a page is never polished`() = runTest {
        val settings = mockk<EntryTranslationSettings>(relaxed = true) {
            every { promptId } returns TranslationPrompt.POLISH
        }

        val plan = planned(true, true, null, "ja", "phone", settingsOfSeries = settings) as MangaPageTranslator.Plan.Run

        plan.text.prompt shouldBe "text" + MangaPageTranslator.PAGE_LETTERING
    }

    // The phone and a led engine send the page's lines to the text engine; a reader finding the bubbles translates
    @ParameterizedTest(name = "read by {0}: a prompt edit reads the page again {1}")
    @CsvSource("phone, true", "local, true", "engine, false")
    fun `a page's lines go to the text engine as a manga page's, under a prompt that decides their read`(
        reader: String,
        readAgain: Boolean,
    ) = runTest {
        suspend fun plan(prompt: String) =
            planned(true, true, null, "ja", reader, prompt = prompt) as MangaPageTranslator.Plan.Run
        val before = plan("text")

        val after = plan("edited")

        (before.text.prompt to (after.readDecision != before.readDecision)) shouldBe
            ("text" + MangaPageTranslator.PAGE_LETTERING to readAgain)
    }

    private val glossary = FakeGlossaryRepository()

    // Off, nothing is asked at all, which is no other engine
    @Test
    fun `translation switched off keeps a tap that counts for manga chapters to come`() = runTest {
        every { engine.chargesPerUse } returns true
        val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { enabled().set(true) }
        val engines = object : EngineSelection {
            override fun selected() = engine
        }
        val translator = MangaPageTranslator(
            mockk(),
            TranslationPlanning(preferences, engines, glossary, mockk(relaxed = true), FakeSpellings()),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            glossary,
            PaidRequests(),
        )
        val asked = AskedChapters(StoredType.MANGA, MutableStateFlow(emptyMap()), translator::payees, TranslationTaps())
        val chapter = TranslatedChapter(EntryId.Manga(1), 10, "src", "/m", "Chapter 1", "/c1")
        val series = chapter.owner.address
        asked.askAhead(chapter, setOf(series), translator.payees()!!, more = 5)

        preferences.enabled().set(false)
        asked.restore()

        asked.left(series).first() shouldBe 5
    }

    // What a page is kept and paid under, which a merge may not move
    @Test
    fun `a merged series plans its pages under the decisions it had alone`() = runTest {
        val own = GlossaryTerm("레온", "Leon", learned = true, language = "en")
        val merged =
            FakeSpellings(
                listOf(EntryId.Manga(2) to listOf(own.copy(target = "Reon")), EntryId.Manga(1) to listOf(own)),
            )
        suspend fun plan(merged: FakeSpellings) = planned(
            on = true,
            mangaDefault = true,
            own = null,
            language = "ja",
            reader = "engine",
            merged = merged,
        ) as MangaPageTranslator.Plan.Run

        val alone = plan(FakeSpellings())
        val inGroup = plan(merged)

        inGroup.spellings.isEmpty shouldBe false
        listOf(inGroup.decision, inGroup.readDecision, inGroup.text.engineKey, inGroup.legacyDecision) shouldBe
            listOf(alone.decision, alone.readDecision, alone.text.engineKey, alone.legacyDecision)
    }

    // Its page holds no original to tell a name by
    @Test
    fun `a scanlation only cleaned is drawn with no spelling of its merged series`() = runTest {
        val merged = FakeSpellings(
            listOf(2L to "Reon", 1L to "Leon").map { (id, target) ->
                EntryId.Manga(id) to listOf(GlossaryTerm("레온", target, learned = true))
            },
        )

        val plan = planned(
            on = true,
            mangaDefault = true,
            own = true,
            language = "en",
            reader = "engine",
            merged = merged,
        ) as MangaPageTranslator.Plan.Run

        plan.spellings.isEmpty shouldBe true
    }

    private suspend fun planned(
        on: Boolean,
        mangaDefault: Boolean,
        own: Boolean?,
        language: String,
        reader: String,
        improve: String = "",
        checks: PageReaderSetup.Checks = PageReaderSetup.Checks.OFF,
        settingsOfSeries: EntryTranslationSettings? = null,
        folderRead: Boolean = true,
        prompt: String = "text",
        backup: TranslationEngine? = null,
        kinds: Set<RegionKind> = ALL_KINDS,
        storage: TranslationStorage = mockk(relaxed = true),
        keptOnly: Boolean = false,
        style: PromptStyle = PromptStyle(),
        findText: Float = TextDetector.THRESHOLD,
        eraseGrow: Double = 1.0,
        languages: SeriesLanguage = mockk { coEvery { of(any<Manga>(), any(), any()) } returns language },
        manga: Manga = Manga.create().copy(id = 1, source = 2, title = "T"),
        fonts: Triple<String, String, String> = Triple("", "", ""),
        fontsGone: Boolean = false,
        recorded: Boolean = true,
        merged: FakeSpellings = FakeSpellings(),
    ): MangaPageTranslator.Plan {
        val planning = mockk<TranslationPlanning> {
            every { global() } returns
                global(
                    on,
                    mangaDefault,
                    improve,
                    reader,
                    checks,
                    prompt,
                    backup,
                    kinds,
                    style,
                    findText,
                    eraseGrow,
                    fonts,
                )
            every { target() } returns "en"
            every { spellings } returns merged
            coEvery { spec(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                val prompt = arg<TranslationPrompt>(7).text
                val legacy = arg<SeriesEpochs?>(9)?.let {
                    SeriesTranslationSettings.legacyEpochOf(it, arg<TranslatedChapter>(2).chapterUrl)
                }
                ChapterJobSpec(
                    arg(2),
                    emptyList(),
                    engine,
                    "engine",
                    arg(4),
                    arg(5),
                    prompt = prompt,
                    legacyEpoch = legacy,
                    terms = specTerms,
                    backup = specBackup,
                )
            }
        }
        val settings =
            mockk<SeriesTranslationSettings> {
                coEvery { matched(any(), any()) } returns if (folderRead) {
                    SeriesTranslationSettings.Matched.Read(settingsOfSeries, MATCHED_STAMP, oldEpochs)
                } else {
                    SeriesTranslationSettings.Matched.FolderUnreadable
                }
                coEvery { of(any()) } returns settingsOfSeries
            }
        val translator = MangaPageTranslator(
            mockk(),
            planning,
            settings,
            languages,
            mockk(),
            mockk { coEvery { isGone(any()) } returns fontsGone },
            storage,
            glossary,
            PaidRequests(),
        )
        val switched = manga.copy(viewerFlags = TranslationSwitch.flagOf(own))
        return translator.plan(switched, Chapter.create().copy(id = 3, name = "C", url = "/c"), keptOnly, recorded)
    }

    private val vision = mockk<TranslationEngine>(relaxed = true, moreInterfaces = arrayOf(ReadsImages::class)) {
        every { cacheKey } returns "2:http://pc:1234/v1:qwen3-vl-8b"
    }

    private val local = mockk<TranslationEngine>(relaxed = true, moreInterfaces = arrayOf(ReadsImages::class)) {
        every { cacheKey } returns "2:http://127.0.0.1:1234/v1:qwen3-vl-8b"
    }

    private fun selected(engine: TranslationEngine) = TranslationPlanning.SelectedEngine(engine, engine.cacheKey)

    @ParameterizedTest(name = "{0} x {1} in a {2} MB heap is read at 1/{3}")
    @CsvSource(
        "1200, 1800, 512, 1",
        "1600, 2400, 512, 1",
        "3200, 4800, 512, 2",
        "800, 12000, 512, 1",
        "900, 16000, 512, 1",
        "800, 40000, 512, 2",
        "20000, 20000, 512, 16",
        "1000, 1414, 256, 1",
        "1600, 2400, 256, 2",
        "900, 16000, 256, 2",
        "1000, 1414, 100, 1",
    )
    fun `a page is decoded small enough to be drawn alone in the heap, a long strip kept at its width`(
        width: Int,
        height: Int,
        heapMb: Long,
        sample: Int,
    ) {
        MangaPageTranslator.sampleOf(width, height, heapMb * MB) shouldBe sample
    }

    @ParameterizedTest(name = "{0} in a 512 MB heap: one draw {1}")
    @CsvSource(
        "'1000x1414, 1000x1414, 1000x1414, 1000x1414', true",
        "'1000x1414, 1000x1414, 1000x1414, 1000x1414, 1000x1414', false",
        "'1600x2400, 1600x2400, 1600x2400, 1600x2400', true",
        "'900x16000, 900x16000', false",
        "'900x16000, 1000x1414, 1000x1414', true",
    )
    fun `a draw takes up to four pages while their pixels fit the heap, tall strips one at a time`(
        pages: String,
        fits: Boolean,
    ) {
        val sizes = pages.split(", ").map { it.substringBefore('x').toInt() to it.substringAfter('x').toInt() }

        MangaPageTranslator.drawFits(sizes, 512 * MB) shouldBe fits
    }

    // Two slices of a strip in a heap their pixels alone just fit: the draw also lays each seam's band beside them and
    // decodes a page beside the batch to cut one, so they are not grouped into one draw
    @Test
    fun `pages are grouped into one draw only with their seams' bands counted`() {
        fun seam(key: String, atFoot: Boolean) = PageSeam(0, key, key, atFoot, { ByteArray(0) }, 900 to 3000)
        val parts = listOf(
            MangaPart(5, "page", "k5", "r5", 900, 3000, listOf(seam("s45", false), seam("s56", true))) { ByteArray(0) },
            MangaPart(6, "page", "k6", "r6", 900, 3000, listOf(seam("s56", false), seam("s67", true))) { ByteArray(0) },
        )
        val sizes = parts.map { it.width to it.height }
        val heap = MangaPageTranslator.drawBytes(sizes) + 128 * MB

        (MangaPageTranslator.drawFits(sizes, heap) to MangaPageTranslator.drawsTogether(parts, heap)) shouldBe
            (true to false)
    }

    // A draw change draws again from the page's read record; a read change, or a new epoch, reads the page again
    @ParameterizedTest(name = "{0}: drawn again {1}, read again {2}")
    @CsvSource(
        "nothing, false, false",
        "draw version raised, true, false",
        "font changed, true, false",
        "drawn text font changed, true, false",
        "caption font changed, true, false",
        "sound effects left as drawn, true, false",
        "read version raised, true, true",
        "text inputs changed, true, true",
    )
    fun `which change reads a kept page again and which only draws it again`(
        change: String,
        drawn: Boolean,
        read: Boolean,
    ) {
        fun keys(
            readVersion: Int,
            drawVersion: Int,
            font: String,
            epoch: String,
            kinds: Set<RegionKind> = ALL_KINDS,
            drawnFont: String = "",
            captionFont: String = "",
        ) =
            MangaPageTranslator.decisions(
                readVersion,
                drawVersion,
                font,
                drawnFont,
                kinds,
                listOf("engine", "en", epoch),
                captionFont,
            ).let {
                MangaPageTranslator.keyOf(IMAGE, it.second) to MangaPageTranslator.keyOf(IMAGE, it.first)
            }
        val before = keys(1, 1, "", "1")

        val after = when (change) {
            "draw version raised" -> keys(1, 2, "", "1")
            "font changed" -> keys(1, 1, "Serif", "1")
            "drawn text font changed" -> keys(1, 1, "", "1", drawnFont = "OpenDyslexic3-Regular")
            "caption font changed" -> keys(1, 1, "", "1", captionFont = "serif")
            "sound effects left as drawn" -> keys(1, 1, "", "1", ALL_KINDS - RegionKind.SFX)
            "read version raised" -> keys(2, 1, "", "1")
            "text inputs changed" -> keys(1, 1, "", "2")
            else -> keys(1, 1, "", "1")
        }

        (after.first != before.first) shouldBe drawn
        (after.second != before.second) shouldBe read
    }

    // Lettered in the bundled font, a page kept as the gone one's would never be drawn in it again; the pages it was
    // drawn in before it went are found under its name still, so none is drawn anew
    @ParameterizedTest(name = "{0} / {1} / {2}")
    @CsvSource("Mine.ttf, '', ''", "'', Mine.ttf, ''", "'', '', Mine.ttf", "Mine.ttf, Mine.ttf, Mine.ttf")
    fun `a page lettered while the picked font is gone is kept as the bundled font's`(
        font: String,
        drawn: String,
        caption: String,
    ) = runTest {
        oldEpochs = SeriesEpochs(EntryTranslationSettingsRepository.RETIRED)
        suspend fun plan(fonts: Triple<String, String, String>, gone: Boolean = false) =
            planned(true, true, true, "ja", "engine", fonts = fonts, fontsGone = gone) as MangaPageTranslator.Plan.Run
        val here = plan(Triple(font, drawn, caption))
        val bundled = plan(Triple("", "", ""))

        val gone = plan(Triple(font, drawn, caption), gone = true)

        (gone.decision to listOf(gone.font, gone.drawnFont, gone.captionFont)) shouldBe
            (bundled.decision to listOf("", "", ""))
        gone.goneDecisions shouldBe listOf(here.decision to here.readDecision)
        (here.decision == bundled.decision) shouldBe false
        here.goneDecisions shouldBe emptyList()
    }

    private class KeptFiles : TranslationFilesStub() {
        val pages = mutableMapOf<Pair<Int, String>, Byte>()
        val unfinished = mutableMapOf<Pair<Int, String>, Byte>()

        private fun pageOf(byte: Byte?) = byte?.let { KeptPage.of(byteArrayOf(it)) } ?: KeptPage.None

        override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()
        override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true

        override suspend fun readPage(chapter: TranslatedChapter, to: String, index: Int, key: String) =
            pageOf(pages[index to key])

        override suspend fun readUnfinishedPage(chapter: TranslatedChapter, to: String, index: Int, key: String) =
            pageOf(unfinished[index to key])

        override suspend fun writePage(
            chapter: TranslatedChapter,
            to: String,
            index: Int,
            key: String,
            bytes: ByteArray,
            isCurrent: () -> Boolean,
        ): PageWrite {
            pages[index to key] = bytes.single()
            return PageWrite.KEPT
        }
    }

    // A strip's middle page, its key taking in the reads of both seams
    private fun stripPart(run: MangaPageTranslator.Plan.Run): MangaPart {
        fun slice(name: String) = Slice(name, 690 to 1600) { byteArrayOf() }
        return MangaPageTranslator.partUnder(run, 1, slice("page"), slice("above"), slice("below"))
    }

    private fun pagesOver(storage: TranslationStorage) =
        MangaPageTranslator(mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), storage, glossary, PaidRequests())

    // Kept again as the bundled font's, its pictures would be served in the gone one for good once that is picked. Kept
    // before keys were made from what is sent, it was read under another decision than today's too
    @ParameterizedTest(name = "kept under the old epoch {0}")
    @ValueSource(booleans = [false, true])
    fun `a strip page lettered in a font since gone is shown and stays under that font's name`(old: Boolean) = runTest {
        oldEpochs = SeriesEpochs("1")
        val files = KeptFiles()
        val storage = TranslationStorage(MemoryTranslationCache(), files, NoPendingCarries)
        suspend fun plan(font: String, gone: Boolean = false) =
            planned(true, true, true, "ja", "engine", fonts = Triple(font, "", ""), fontsGone = gone, storage = storage)
                as MangaPageTranslator.Plan.Run
        val here = stripPart(plan("Mine.ttf"))
        val key = if (old) here.legacyKey!! else here.key
        val seamKeys = here.seams.map { it.index to if (old) it.legacyKey!! else it.key }
        files.pages += (1 to key) to 1
        seamKeys.forEach { files.pages += it to 2 }
        val before = files.pages.toMap()
        val gone = plan("Mine.ttf", gone = true)
        val pages = pagesOver(storage)

        val part = stripPart(gone)
        val shown = pages.keptPage(gone, part).keptBytes()?.toList()
        // A page lettered now would be kept as the bundled font's with these laid on it, so it draws its own
        val patches = part.seams.map { pages.keptPatch(storage.session(), gone, it)?.toList() }

        shown shouldBe listOf<Byte>(1)
        patches shouldBe List(2) { null }
        files.pages shouldBe before
        val bundled = plan("")
        pages.keptPage(bundled, stripPart(bundled)) shouldBe KeptPage.None
    }

    @Test
    fun `an unfinished strip page lettered in a font since gone is shown until it is drawn anew`() = runTest {
        val files = KeptFiles()
        val storage = TranslationStorage(MemoryTranslationCache(), files, NoPendingCarries)
        val fonts = Triple("Mine.ttf", "", "")
        val here = planned(true, true, true, "ja", "engine", fonts = fonts) as MangaPageTranslator.Plan.Run
        files.unfinished += (1 to stripPart(here).key) to 1
        val gone = planned(true, true, true, "ja", "engine", fonts = fonts, fontsGone = true)
            as MangaPageTranslator.Plan.Run
        val pages = pagesOver(storage)

        pages.keptPage(gone, stripPart(gone)) shouldBe KeptPage.None
        pages.previousPage(gone, stripPart(gone)).keptBytes()?.toList() shouldBe listOf<Byte>(1)
    }

    // Given Translate again since, the page it held is no page kept, but shown until its replacement exists
    @Test
    fun `a strip page of a font since gone is held through Translate again`() = runTest {
        val files = KeptFiles()
        val storage = TranslationStorage(MemoryTranslationCache(), files, NoPendingCarries)
        val fonts = Triple("Mine.ttf", "", "")
        val here = planned(true, true, true, "ja", "engine", fonts = fonts) as MangaPageTranslator.Plan.Run
        files.pages += (1 to stripPart(here).key) to 1
        storage.renew(listOf(here.chapter), "en") {}
        val gone = planned(true, true, true, "ja", "engine", fonts = fonts, fontsGone = true)
            as MangaPageTranslator.Plan.Run
        val pages = pagesOver(storage)

        pages.keptPage(gone, stripPart(gone)) shouldBe KeptPage.None
        pages.previousPage(gone, stripPart(gone)).keptBytes()?.toList() shouldBe listOf<Byte>(1)
    }

    // A read kept under the series' old epoch is found still, so nothing is read or paid for again
    @Test
    fun `a gone font leaves a page's old read record found`() = runTest {
        oldEpochs = SeriesEpochs("1")
        val fonts = Triple("Mine.ttf", "", "")
        val here = planned(true, true, true, "ja", "engine", fonts = fonts) as MangaPageTranslator.Plan.Run

        val gone = planned(true, true, true, "ja", "engine", fonts = fonts, fontsGone = true)
            as MangaPageTranslator.Plan.Run

        stripPart(gone).let { part -> part.record to part.seams.map { it.record } } shouldBe
            stripPart(here).let { part -> part.record to part.seams.map { it.record } }
        gone.legacyReadDecision shouldBe here.legacyReadDecision
    }

    // Every kind lettered is how every page was kept before kinds could be left out, so its key must not move
    @Test
    fun `with every kind lettered a page's draw decision is what it was before kinds could be left out`() {
        val (read, drawn) = MangaPageTranslator.decisions(8, 15, "Serif", "", ALL_KINDS, listOf("engine", "en", "1"))

        read shouldBe "read 8\u0000engine\u0000en\u00001"
        drawn shouldBe "read 8\u0000engine\u0000en\u00001\u0000draw 15\u0000Serif"
    }

    // A cleaned page's text is all the scanlation's lettering, so the setting neither filters nor redraws it
    @ParameterizedTest(name = "{0}: left as drawn follows the setting {1}")
    @CsvSource("ja, true", "en, false")
    fun `the kinds left as drawn reach a raw chapter's draw only`(language: String, follows: Boolean) = runTest {
        val all = planned(true, true, true, language, "engine") as MangaPageTranslator.Plan.Run
        val some = planned(true, true, true, language, "engine", kinds = ALL_KINDS - RegionKind.SFX)
            as MangaPageTranslator.Plan.Run

        (some.kinds == ALL_KINDS - RegionKind.SFX) shouldBe follows
        (some.decision != all.decision) shouldBe follows
        some.readDecision shouldBe all.readDecision
    }

    /** Find text shapes only pages read after it changes, never a kept read; erase around redraws without a read. */
    @ParameterizedTest(name = "{0}")
    @CsvSource("find text, false", "erase around text, true")
    fun `a detection setting redraws a kept page only where it changes the drawing`(setting: String, redraws: Boolean) =
        runTest {
            val before = planned(true, true, true, "ja", "engine") as MangaPageTranslator.Plan.Run
            val after = if (setting == "find text") {
                planned(true, true, true, "ja", "engine", findText = 0.2f)
            } else {
                planned(true, true, true, "ja", "engine", eraseGrow = 1.5)
            } as MangaPageTranslator.Plan.Run

            (after.decision != before.decision) shouldBe redraws
            after.readDecision shouldBe before.readDecision
            (after.findText to after.eraseGrow) shouldBe (if (redraws) TextDetector.THRESHOLD to 1.5 else 0.2f to 1.0)
        }

    // The global choice leaves sound effects out; a stored name no kind has any more is skipped, not a crash
    @ParameterizedTest(name = "{0} page, own kinds [{1}]: {2}")
    @CsvSource(
        nullValues = ["null"],
        value = [
            "ja, null, 'SPEECH,CAPTION,SIGN'",
            "ja, SPEECH, SPEECH",
            "ja, '', ''",
            "ja, 'SIGN,GONE', SIGN",
            "en, SPEECH, 'SPEECH,CAPTION,SFX,SIGN'",
        ],
    )
    fun `a raw page letters the series' own kinds over the global ones`(
        language: String,
        own: String?,
        expected: String,
    ) = runTest {
        val run = planned(
            true,
            true,
            true,
            language,
            "engine",
            settingsOfSeries = EntryTranslationSettings(pageKinds = own),
            kinds = ALL_KINDS - RegionKind.SFX,
        ) as MangaPageTranslator.Plan.Run

        run.kinds.map { it.name }.toSet() shouldBe expected.split(',').filter { it.isNotEmpty() }.toSet()
    }

    @Test
    fun `a planned chapter's pages keep their reads under what decides the read alone`() = runTest {
        val run = planned(on = true, mangaDefault = true, own = null, language = "ja", reader = "engine")
            as MangaPageTranslator.Plan.Run

        run.readDecision shouldBe MangaPageTranslator.decisions(
            MangaPageTranslator.READ_VERSION,
            MangaPageTranslator.DRAW_VERSION,
            "",
            "",
            ALL_KINDS,
            listOf(vision.cacheKey, "en"),
        ).first
        run.decision shouldNotBe run.readDecision
    }

    // Pinned as stored, so an unchanged setup never pays for a page again; the read version alone may move them
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "phone, 80a13857bc68d9e1",
        "local, f639393a4d492d48",
        "engine, 799014fc018adf6b",
        "rewrite, 7b5cb38ac4f72266",
    )
    fun `what decides a page's read stays what its pages are already kept under`(reader: String, stored: String) =
        runTest {
            every { engine.takesPrompt } returns true
            val run = if (reader == "rewrite") {
                planned(true, true, true, "en", "engine", improve = TranslationPrompt.FIX)
            } else {
                planned(true, true, null, "ja", reader)
            } as MangaPageTranslator.Plan.Run

            Hash.sha256(run.readDecision.substringAfter('\u0000')).take(16) shouldBe stored
        }

    // Pages and reads kept before keys were made from what is sent are found under these, by the chapter's old epoch
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["engine", "phone"])
    fun `a planned chapter's old decisions are the ones its pages were kept under before`(reader: String) = runTest {
        oldEpochs = SeriesEpochs("1")
        val run = planned(on = true, mangaDefault = true, own = null, language = "ja", reader = reader)
            as MangaPageTranslator.Plan.Run
        val textEngine = listOf("engine", Hash.sha256(run.text.prompt.orEmpty()), "ja", "en", "1", Hash.sha256(""))
        val (read, drawn) = MangaPageTranslator.decisions(
            MangaPageTranslator.READ_VERSION,
            MangaPageTranslator.DRAW_VERSION,
            "",
            "",
            ALL_KINDS,
            if (reader == "engine") listOf(vision.cacheKey, "en", "1") else textEngine,
        )

        (run.legacyReadDecision to run.legacyDecision) shouldBe (read to drawn)
        run.legacyReadKey shouldBe listOfNotNull(run.readerKey, "1").joinToString("\u0000")
    }

    // Combine, Organize files and Relink change a series' address and old epochs; a page's key holds neither now
    @Test
    fun `a planned chapter's decision is the same under any old epochs`() = runTest {
        val before = planned(on = true, mangaDefault = true, own = null, language = "ja", reader = "engine")
            as MangaPageTranslator.Plan.Run
        oldEpochs = SeriesEpochs("other", mapOf("/c" to "renewed"))

        val after = planned(on = true, mangaDefault = true, own = null, language = "ja", reader = "engine")
            as MangaPageTranslator.Plan.Run

        (after.decision to after.readKey) shouldBe (before.decision to before.readKey)
        after.legacyDecision shouldNotBe before.legacyDecision
    }

    // A page question lists the series' names, learned ones too, which stay out of its key, so its answer is kept
    // apart by series (ruled), as an AI engine's text answers are
    @Test
    fun `a page question's answer is kept apart by series`() = runTest {
        val one = planned(on = true, mangaDefault = true, own = null, language = "ja", reader = "engine")
            as MangaPageTranslator.Plan.Run
        val other = planned(
            on = true,
            mangaDefault = true,
            own = null,
            language = "ja",
            reader = "engine",
            manga = Manga.create().copy(id = 2, source = 2, title = "U", url = "/u"),
        ) as MangaPageTranslator.Plan.Run

        other.readKey shouldNotBe one.readKey
    }

    @ParameterizedTest(name = "{0}: {4}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        the phone reads and an AI translates      | false | true  | false | text
        the phone reads, a translator without a prompt | false | false | false | none
        an engine reads and translates            | true  | true  | false | reader
        an engine reads what the phone found      | true  | true  | true  | text""",
    )
    fun `a cramped line is shortened by the engine that wrote its english, where it takes a prompt`(
        case: String,
        engineReads: Boolean,
        prompted: Boolean,
        led: Boolean,
        shortens: String,
    ) {
        val reader = mockk<TranslationEngine>(relaxed = true) { every { takesPrompt } returns true }
        val text = mockk<TranslationEngine>(relaxed = true) { every { takesPrompt } returns prompted }
        val chapter = TranslatedChapter(EntryId.Manga(1), 7, "2", "T", "C", "/c")
        val run = MangaPageTranslator.Plan.Run(
            chapter,
            "ja",
            "en",
            "Engine",
            "",
            "decision",
            ChapterJobSpec(chapter, emptyList(), text, "engine", "ja", "en"),
            reader = reader.takeIf { engineReads },
            led = led,
        )

        run.shortens shouldBe mapOf("text" to text, "reader" to reader)[shortens]
    }

    private companion object {
        const val IMAGE = "image"
        val UNREADABLE = TranslationStatus.Original(TranslationStatus.Reason.UNREADABLE_LANGUAGE)
        val NO_ENGINE = TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE)
        const val MATCHED_STAMP = 7L
        const val MB = 1024L * 1024
        val ALL_KINDS = RegionKind.entries.toSet()
    }
}
