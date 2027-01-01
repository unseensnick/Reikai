package reikai.presentation.reader

import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.manga.components.ChapterDownloadAction
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import reikai.data.novel.tts.SleepTimer
import reikai.domain.entry.EntryCustomInfo
import reikai.domain.entry.EntryId
import reikai.domain.library.ContentType
import reikai.domain.novel.model.CustomNovelInfo
import reikai.domain.novel.tts.TtsPlayback
import reikai.domain.reader.ChapterLength
import reikai.domain.reader.ChapterProgress
import reikai.domain.reader.ReadAloudProgress
import reikai.domain.reader.ReaderProgressLook
import reikai.domain.reader.ReaderTimeLeft
import reikai.domain.readinglog.NovelChapterPace
import reikai.domain.readinglog.PaceSample
import reikai.domain.readinglog.ReadingPaceRepository
import reikai.domain.translate.ImproveEnglish
import reikai.presentation.MainDispatcherExtension
import reikai.presentation.components.UndatedChapterDate
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.TranslationProgress
import reikai.translate.TranslationStatus
import reikai.util.mockIoDispatcher
import reikai.util.resetIoDispatcher
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.domain.manga.model.CustomMangaInfo
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class ReaderEngineTest {

    // Shared with runTest below, so a test can advance work the engine posted to the main thread.
    private val scheduler = TestCoroutineScheduler()

    // The engine shares the provider's flows in its own scope, which is the main one. Every engine is
    // tracked so its scope, and the pace work it runs on IO, is cancelled before Main is reset: an
    // engine left running resumed on the next test's Main, which reported the failure to that test.
    @JvmField
    @RegisterExtension
    val main = MainDispatcherExtension { UnconfinedTestDispatcher(scheduler) }

    // The pace work runs on IO, which the test's scheduler drives, so a wait on it takes no real time.
    @BeforeEach
    fun setUp() = mockIoDispatcher(UnconfinedTestDispatcher(scheduler))

    @AfterEach
    fun tearDown() = resetIoDispatcher()

    private fun engine(
        provider: FakeReaderProvider = FakeReaderProvider(),
        themeCoverBased: Boolean = true,
        customInfo: Map<EntryId, EntryCustomInfo> = emptyMap(),
    ) = ReaderEngine(
        provider,
        UiPreferences(
            InMemoryPreferenceStore(
                sequenceOf(InMemoryPreference("pref_theme_cover_based_key", themeCoverBased, true)),
            ),
        ),
        mockk { every { subscribeAll() } returns flowOf(customInfo) },
        paceRepository,
        scheduler.timeSource,
    ).also(main::track)

    private val paceRepository = FakePaceRepository()

    private fun length(type: ContentType, units: Long, recorded: Boolean = true) =
        ChapterLength(type, seriesIds = setOf(1), chapterId = 9, units = units, recorded = recorded)

    @Test
    fun `time left is the chapter's share left at the learned pace`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        // Three finished chapters at ten seconds a page, and half of a 30-page chapter left.
        paceRepository.samples[ContentType.MANGA] =
            List(3) { PaceSample(entryId = 1, durationMs = 200_000, units = 20) }
        provider.showTimeLeft.value = true
        provider.navigator.value = ReaderNavigatorState(progress = ChapterProgress.Pages(15, 30))
        val engine = engine(provider)

        provider.chapterLength.value = length(ContentType.MANGA, units = 30)

        engine.timeLeft.first { it != null } shouldBe ReaderTimeLeft.Remaining(150.seconds)
    }

    @Test
    fun `time left is learning until three chapters are finished`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        provider.showTimeLeft.value = true
        provider.navigator.value = ReaderNavigatorState(progress = ChapterProgress.Pages(0, 30))
        val engine = engine(provider)

        provider.chapterLength.value = length(ContentType.NOVELS, units = 30)

        engine.timeLeft.first { it != null } shouldBe ReaderTimeLeft.Learning(listening = false)
    }

    @Test
    fun `chapters mostly listened to do not teach the reading pace`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        paceRepository.samples[ContentType.NOVELS] =
            List(3) { PaceSample(1, durationMs = 500_000, units = 2_000, listenedMs = 400_000) }
        provider.showTimeLeft.value = true
        provider.navigator.value = ReaderNavigatorState(progress = ChapterProgress.Percent(0))
        val engine = engine(provider)

        provider.chapterLength.value = length(ContentType.NOVELS, units = 2_000)

        engine.timeLeft.first { it != null } shouldBe ReaderTimeLeft.Learning(listening = false)
    }

    @Test
    fun `while read aloud plays, time left is the voice's over what it has still to speak`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        // Three chapters listened to at 250 ms a word, and 500 words left to speak.
        paceRepository.samples[ContentType.NOVELS] =
            List(3) { PaceSample(1, durationMs = 500_000, units = 2_000, listenedMs = 400_000) }
        provider.showTimeLeft.value = true
        provider.navigator.value = ReaderNavigatorState(progress = ChapterProgress.Percent(0))
        val readAloud = FakeReadAloud()
        readAloud.state.value = ReaderReadAloudState(
            playback = TtsPlayback.Playing,
            progress = ReadAloudProgress(
                chapterId = 9,
                paragraph = 0,
                wordsSpoken = 1_500,
                words = 2_000,
                paragraphs = 10,
            ),
        )
        provider.readAloudSlot = readAloud
        val engine = engine(provider)

        provider.chapterLength.value = length(ContentType.NOVELS, units = 2_000)

        engine.timeLeft.first { it is ReaderTimeLeft.Remaining } shouldBe ReaderTimeLeft.Remaining(125.seconds)
    }

    @Test
    fun `while read aloud plays, time left runs at the voice's pace read aloud measured`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        provider.showTimeLeft.value = true
        provider.navigator.value = ReaderNavigatorState(progress = ChapterProgress.Percent(0))
        val readAloud = FakeReadAloud()
        readAloud.state.value = ReaderReadAloudState(
            playback = TtsPlayback.Playing,
            progress = ReadAloudProgress(
                chapterId = 9,
                paragraph = 0,
                wordsSpoken = 1_500,
                words = 2_000,
                paragraphs = 10,
            ),
            msPerWord = 100.0,
        )
        provider.readAloudSlot = readAloud
        val engine = engine(provider)

        provider.chapterLength.value = length(ContentType.NOVELS, units = 2_000)

        engine.timeLeft.first { it is ReaderTimeLeft.Remaining } shouldBe ReaderTimeLeft.Remaining(50.seconds)
    }

    @Test
    fun `a chapter's length is kept while time left is off, which shows nothing`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        provider.navigator.value = ReaderNavigatorState(progress = ChapterProgress.Pages(0, 30))
        val engine = engine(provider)

        provider.chapterLength.value = length(ContentType.NOVELS, units = 2_000)

        paceRepository.lengths.first { it.isNotEmpty() } shouldBe listOf(KeptLength(ContentType.NOVELS, 9, 2_000))
        engine.timeLeft.value shouldBe null
    }

    /** A full phone refuses it as the chapter opens, and that closed the reader over a number nobody asked for. */
    @Test
    fun `a length that cannot be kept leaves time left showing`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        paceRepository.samples[ContentType.NOVELS] =
            List(3) { PaceSample(entryId = 1, durationMs = 500_000, units = 2_000) }
        paceRepository.isFull = true
        provider.showTimeLeft.value = true
        provider.navigator.value = ReaderNavigatorState(progress = ChapterProgress.Percent(0))
        val engine = engine(provider)

        provider.chapterLength.value = length(ContentType.NOVELS, units = 2_000)

        engine.timeLeft.first { it != null } shouldBe ReaderTimeLeft.Remaining(500.seconds)
    }

    /** The length is kept off the test's scheduler, so the pace it learns next is what says it has run. */
    @Test
    fun `a chapter read in incognito keeps no length`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        provider.showTimeLeft.value = true
        provider.navigator.value = ReaderNavigatorState(progress = ChapterProgress.Pages(0, 30))
        val engine = engine(provider)

        provider.chapterLength.value = length(ContentType.NOVELS, units = 2_000, recorded = false)
        engine.timeLeft.first { it != null }

        paceRepository.lengths.value shouldBe emptyList()
    }

    /** Ids overlap across the two types, so the override is found by the entry's typed id. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("editedEntries")
    fun `the bar names the entry by its Edit info title`(entry: EntryId, custom: EntryCustomInfo) {
        val provider = FakeReaderProvider()
        provider.chrome.value = ReaderChromeState(entryTitle = "Source title", entry = entry)
        val other = if (entry is EntryId.Manga) EntryId.Novel(entry.rawId) else EntryId.Manga(entry.rawId)

        val engine = engine(provider, customInfo = mapOf(entry to custom, other to CustomMangaInfo(0L, title = "No")))

        engine.chrome.value.entryTitle shouldBe "Mine"
    }

    @Test
    fun `nothing is raised to begin with`() {
        engine().dialog.value shouldBe null
    }

    @Test
    fun `raising a dialog shows it`() {
        val engine = engine()

        engine.openDialog(ReaderDialog.Settings)

        engine.dialog.value shouldBe ReaderDialog.Settings
    }

    /**
     * The single slot is the mechanism: the host raises Loading while a chapter loads, and it has to
     * take over from whatever the reader had open rather than stacking on top of it.
     */
    @Test
    fun `raising a second dialog replaces the first rather than stacking`() {
        val engine = engine()
        engine.openDialog(ReaderDialog.ChapterList)

        engine.openDialog(ReaderDialog.Loading(LOADING))

        engine.dialog.value shouldBe ReaderDialog.Loading(LOADING)
    }

    @Test
    fun `dismissing clears the raised dialog`() {
        val engine = engine()
        engine.openDialog(ReaderDialog.ChapterList)

        engine.dismissDialog()

        engine.dialog.value shouldBe null
    }

    @Test
    fun `dismissing with nothing raised stays empty`() {
        val engine = engine()

        engine.dismissDialog()

        engine.dialog.value shouldBe null
    }

    /**
     * The load surface is the engine's, not the host's. The host raised it from a collector rebuilt
     * on every Activity recreation, and a failure stays Failed until the next load, so a rotation
     * reopened a failure the reader had cancelled.
     */
    // A type that opens its chapter translated counts it on the loading spinner; one that opens it at once counts the
    // chapter read on the strip, until its pages are all done
    @ParameterizedTest(name = "{0}")
    @EnumSource(ProgressMode::class)
    fun `translation progress shows where the type's progress mode says`(mode: ProgressMode) {
        val provider = FakeReaderProvider()
        // Told apart by its total: 5 for the chapter loading, 9 for the one open
        provider.translationSlot = translation(mode) { TranslationProgress(1, it.toInt()) }
        val engine = engine(provider)

        provider.loadState.value = ReaderLoadState.Loading(LOADING)
        provider.chapterLength.value = length(ContentType.MANGA, units = 3)

        (engine.translationProgress.value to engine.pagesProgress.value) shouldBe when (mode) {
            ProgressMode.BLOCKING -> TranslationProgress(1, 5) to null
            ProgressMode.PROGRESSIVE -> null to TranslationProgress(1, 9)
        }
    }

    @Test
    fun `a chapter whose pages are all translated shows no strip`() {
        val provider = FakeReaderProvider()
        provider.translationSlot = translation(ProgressMode.PROGRESSIVE) { TranslationProgress(3, 3) }
        val engine = engine(provider)

        provider.chapterLength.value = length(ContentType.MANGA, units = 3)

        engine.pagesProgress.value shouldBe null
    }

    /** The line and the settings tab show the series' translation only while the switch is on, read live. */
    @Test
    fun `turning translation on shows the translation of a reader opened with it off`() {
        val provider = FakeReaderProvider()
        val on = MutableStateFlow(false)
        provider.translationSlot = translation(ProgressMode.PROGRESSIVE, on) { TranslationProgress(1, 3) }
        val engine = engine(provider)
        val shownOff = engine.translation.value

        on.value = true

        (shownOff to engine.translation.value) shouldBe (null to provider.translationSlot)
    }

    private fun translation(
        mode: ProgressMode,
        isOn: Flow<Boolean> = flowOf(true),
        progress: (chapterId: Long) -> TranslationProgress,
    ) = object : ReaderTranslation {
        override val isOn = isOn
        override val status = flowOf(TranslationStatus.Off)
        override val own = flowOf<Boolean?>(null)
        override fun setOwn(on: Boolean?) = Unit
        override fun retry() = Unit
        override suspend fun ask(switchedOn: Boolean) = null
        override fun translate(ask: TranslateAsk, more: Int, onCountLost: () -> Unit) = Unit
        override val chaptersLeft = flowOf(0)
        override fun stopChaptersLeft() = Unit
        override fun progress(chapterId: Long) = flowOf(progress(chapterId))
        override val progressMode = mode
        override val bilingual = flowOf(false)
        override fun setBilingual(on: Boolean) = Unit
        override val targetLanguage = flowOf("")
        override fun setTargetLanguage(code: String) = Unit
        override val improveEnglish = flowOf<ImproveEnglish.Menu?>(null)
        override fun setImproveEnglish(scope: ImproveEnglish.Scope, on: Boolean?) = Unit
    }

    @Test
    fun `a failed load raises the failure it reports`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)

        provider.loadState.value =
            ReaderLoadState.Failed("no connection", canKeepReading = true, chapterId = null, attempt = 1L)

        engine.dialog.value shouldBe ReaderDialog.LoadFailed("no connection", canKeepReading = true)
    }

    /** A site challenge is solved on the page it blocked, which can be another address than the chapter's. */
    @ParameterizedTest(name = "blocked {0}")
    @CsvSource("none, https://site.example/7", "https://site.example/cdn-cgi, https://site.example/cdn-cgi")
    fun `a failure offers the page a challenge blocked, else the chapter's own`(blocked: String, page: String) {
        val provider = FakeReaderProvider()
        provider.chapterPages[7L] = "https://site.example/7"
        val engine = engine(provider)

        provider.loadState.value = ReaderLoadState.Failed(
            "blocked",
            canKeepReading = true,
            chapterId = 7L,
            blockedUrl = blocked.takeUnless { it == "none" },
        )

        (engine.dialog.value as ReaderDialog.LoadFailed).webUrl shouldBe page
    }

    @Test
    fun `a load in flight raises the loading dialog`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        provider.chapterList.currentChapterId.value = ON_SCREEN

        provider.loadState.value = ReaderLoadState.Loading(LOADING)

        engine.dialog.value shouldBe ReaderDialog.Loading(LOADING)
    }

    /** The host draws the first open's spinner and top bar off this, and clears them once the chapter is there. */
    @ParameterizedTest(name = "on screen {0}, then {1}")
    @MethodSource("firstOpenCases")
    fun `a first open is a load with no chapter on screen yet`(
        onScreen: Long,
        then: ReaderLoadState,
        firstOpen: Boolean,
    ) {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        provider.chapterList.currentChapterId.value = onScreen
        provider.loadState.value = ReaderLoadState.Loading(LOADING)

        provider.loadState.value = then

        engine.isFirstOpen.value shouldBe firstOpen
    }

    @Test
    fun `a first open raises no loading dialog`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)

        provider.loadState.value = ReaderLoadState.Loading(LOADING)

        engine.dialog.value shouldBe null
    }

    /** A novel's lookup can wait on the plugin call the load is stuck in, so the dialog and its Cancel come first. */
    @Test
    fun `the loading dialog is raised before its page is found`() {
        val provider = FakeReaderProvider()
        provider.loadingGate = CompletableDeferred()
        val engine = engine(provider)
        provider.chapterList.currentChapterId.value = ON_SCREEN

        provider.loadState.value = ReaderLoadState.Loading(LOADING)

        engine.dialog.value shouldBe ReaderDialog.Loading(LOADING)
    }

    @Test
    fun `the loading chapter's page fills in once found`() {
        val provider = FakeReaderProvider()
        provider.loadingPages[LOADING] = "https://site.example/5"
        provider.loadingGate = CompletableDeferred()
        val engine = engine(provider)
        provider.chapterList.currentChapterId.value = ON_SCREEN
        provider.loadState.value = ReaderLoadState.Loading(LOADING)

        provider.loadingGate.complete(Unit)

        engine.dialog.value shouldBe ReaderDialog.Loading(LOADING, webUrl = "https://site.example/5")
    }

    @Test
    fun `a first open offers its page once found`() {
        val provider = FakeReaderProvider()
        provider.loadingPages[LOADING] = "https://site.example/5"
        val engine = engine(provider)

        provider.loadState.value = ReaderLoadState.Loading(LOADING)

        engine.loadingWebUrl.value?.url shouldBe "https://site.example/5"
    }

    @Test
    fun `a page found after the loading dialog was dismissed raises nothing`() {
        val provider = FakeReaderProvider()
        provider.loadingPages[LOADING] = "https://site.example/5"
        provider.loadingGate = CompletableDeferred()
        val engine = engine(provider)
        provider.chapterList.currentChapterId.value = ON_SCREEN
        provider.loadState.value = ReaderLoadState.Loading(LOADING)
        engine.dismissDialog()

        provider.loadingGate.complete(Unit)

        engine.dialog.value shouldBe null
    }

    @Test
    fun `a withdrawn pick never reports opened`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        val viewport = FakeViewport()
        engine.installViewport(viewport)
        provider.chapterList.currentChapterId.value = ON_SCREEN
        engine.chapterList.open(FakeChapterList.NEVER_LOADS)
        provider.loadState.value = ReaderLoadState.Loading(FakeChapterList.NEVER_LOADS)
        advanceUntilIdle()

        engine.withdrawLoad()
        provider.chapterList.currentChapterId.value = FakeChapterList.NEVER_LOADS
        advanceUntilIdle()

        viewport.chapterOpens shouldBe 0
    }

    /**
     * A setting changed in a sheet reloads the chapter in place, and read aloud steps chapters on its
     * own, so a load can start under any sheet the reader opened. Replacing it would close it mid-use.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("sheets")
    fun `a load under a sheet the reader opened leaves the sheet open`(sheet: ReaderDialog) {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        provider.chapterList.currentChapterId.value = ON_SCREEN
        engine.openDialog(sheet)

        provider.loadState.value = ReaderLoadState.Loading(LOADING)

        engine.dialog.value shouldBe sheet
    }

    @Test
    fun `a sheet open through a load stays open once the chapter arrives`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        provider.chapterList.currentChapterId.value = ON_SCREEN
        val sleepTimer = ReaderDialog.SleepTimerSelect(FakeReadAloud())
        engine.openDialog(sleepTimer)
        provider.loadState.value = ReaderLoadState.Loading(LOADING)

        provider.loadState.value = ReaderLoadState.Idle

        engine.dialog.value shouldBe sleepTimer
    }

    /** Retrying from the failure starts a load, which shows its progress in the failure's place. */
    @Test
    fun `a load after a failure replaces it with the loading dialog`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        provider.chapterList.currentChapterId.value = ON_SCREEN
        provider.loadState.value = ReaderLoadState.Failed("no connection", canKeepReading = true, chapterId = null)

        provider.loadState.value = ReaderLoadState.Loading(LOADING)

        engine.dialog.value shouldBe ReaderDialog.Loading(LOADING)
    }

    @Test
    fun `the chapter arriving clears the loading dialog`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        provider.chapterList.currentChapterId.value = ON_SCREEN
        provider.loadState.value = ReaderLoadState.Loading(LOADING)

        provider.loadState.value = ReaderLoadState.Idle

        engine.dialog.value shouldBe null
    }

    /** The load clears only what it raised, or a chapter arriving would close the reader's own sheet. */
    @Test
    fun `the chapter arriving leaves a dialog the reader opened alone`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        provider.chapterList.currentChapterId.value = ON_SCREEN
        provider.loadState.value = ReaderLoadState.Loading(LOADING)
        engine.openDialog(ReaderDialog.ChapterList)

        provider.loadState.value = ReaderLoadState.Idle

        engine.dialog.value shouldBe ReaderDialog.ChapterList
    }

    /**
     * Page actions travel as the capability built for that page, so the engine hands back the same
     * instance it was given. Reading the page back out of the slot is what this replaces.
     */
    @Test
    fun `page actions keep the capability they were raised with`() {
        val engine = engine()
        val actions = RecordingPageActions()

        engine.openDialog(ReaderDialog.PageActions(actions))

        val raised = engine.dialog.value as ReaderDialog.PageActions
        raised.actions shouldBeSameInstanceAs actions
    }

    @Test
    fun `a page action reaches the capability it was raised with`() {
        val engine = engine()
        val actions = RecordingPageActions()
        engine.openDialog(ReaderDialog.PageActions(actions))

        (engine.dialog.value as ReaderDialog.PageActions).actions.share(copyToClipboard = true)

        actions.shared shouldBe true
    }

    /**
     * The chrome names the entry whichever content type is open, so the engine must pass the
     * provider's answer through rather than hold one of its own that could go stale.
     */
    @Test
    fun `the chrome comes from the provider`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)

        provider.chrome.value = ReaderChromeState("Some Novel", "Chapter 2")

        engine.chrome.value shouldBe ReaderChromeState("Some Novel", "Chapter 2")
    }

    /**
     * The bar used to render manga's stored selection in every session, so a novel reader offered
     * reading mode and crop borders. The engine asking the provider is what stops that.
     */
    @Test
    fun `the bottom bar buttons come from the provider`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)

        provider.bottomButtons.value = listOf(ReaderBottomButton.Theme, ReaderBottomButton.Autoscroll)

        engine.bottomButtons.value shouldBe listOf(ReaderBottomButton.Theme, ReaderBottomButton.Autoscroll)
    }

    /**
     * The bar's verbs used to act on the manga model whatever was open, so rotating in a novel
     * session wrote a flag on a manga that was not there.
     */
    @Test
    fun `rotating goes to the session rather than a model the host picked`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)

        engine.setOrientation(ReaderOrientation.PORTRAIT.flagValue)

        provider.orientation.value shouldBe ReaderOrientation.PORTRAIT.flagValue
        engine.orientation.value shouldBe ReaderOrientation.PORTRAIT.flagValue
    }

    @Test
    fun `keeping the screen on goes to the session too`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)

        engine.setKeepScreenOn(true)

        provider.keepScreenOn.value shouldBe true
        engine.keepScreenOn.value shouldBe true
    }

    /** A scroll the reader makes itself is no activity to the system, so auto-scroll holds the screen on. */
    @ParameterizedTest(name = "setting={0}, auto-scroll={1}")
    @CsvSource("false, false, false", "true, false, true", "false, true, true", "true, true, true")
    fun `the screen stays on for the setting or a running auto-scroll`(
        setting: Boolean,
        autoScroll: Boolean,
        screenOn: Boolean,
    ) {
        val provider = FakeReaderProvider()
        provider.autoScrollOnOpen.set(autoScroll)
        val engine = engine(provider)

        engine.setKeepScreenOn(setting)

        engine.holdsScreenOn.value shouldBe screenOn
    }

    /**
     * The scrub reaches the installed viewport carrying the session's own unit, so a percentage can
     * never arrive somewhere that would read it as a page number.
     */
    @Test
    fun `seeking moves the installed viewport`() {
        val engine = engine()
        val viewport = FakeViewport()
        engine.installViewport(viewport)

        engine.seek(ChapterProgress.Percent(4200L))

        viewport.sought shouldBe ChapterProgress.Percent(4200L)
    }

    @Test
    fun `scrolling to the top lands a novel at zero percent`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        val viewport = FakeViewport()
        engine.installViewport(viewport)
        provider.navigator.value = ReaderNavigatorState(progress = ChapterProgress.Percent(4200L))

        engine.seekToStart()

        viewport.sought shouldBe ChapterProgress.Percent(0L)
    }

    @Test
    fun `scrolling to the top lands manga on its first page`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        val viewport = FakeViewport()
        engine.installViewport(viewport)
        provider.navigator.value = ReaderNavigatorState(progress = ChapterProgress.Pages(7, 20))

        engine.seekToStart()

        viewport.sought shouldBe ChapterProgress.Pages(0, 20)
    }

    @Test
    fun `seeking with no viewport installed does not throw`() {
        engine().seek(ChapterProgress.Percent(4200L))
    }

    /**
     * The viewer is told after the step, not before: a viewer that keeps one long view of several
     * chapters would otherwise be pointed at the chapter it is leaving.
     */
    @Test
    fun `stepping a chapter tells the session first and then the viewport`() {
        val calls = mutableListOf<String>()
        val engine = engine(FakeReaderProvider(calls))
        engine.installViewport(FakeViewport(calls))

        engine.nextChapter()

        calls shouldBe listOf("session", "viewport")
    }

    @Test
    fun `a step that did not move leaves the viewport where it is`() {
        val calls = mutableListOf<String>()
        val engine = engine(FakeReaderProvider(calls).apply { moves = false })
        engine.installViewport(FakeViewport(calls))

        engine.nextChapter()

        calls shouldBe listOf("session")
    }

    @Test
    fun `stepping back goes back`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)

        engine.previousChapter()

        provider.stepped shouldBe -1
    }

    @Test
    fun `no viewport is installed to begin with`() {
        engine().viewport.value shouldBe null
    }

    @Test
    fun `installing puts the viewport in the slot`() {
        val engine = engine()
        val viewport = FakeViewport()

        engine.installViewport(viewport)

        engine.viewport.value shouldBeSameInstanceAs viewport
    }

    /**
     * Losing this step leaks the whole previous view tree, and nothing fails loudly when it happens,
     * which is why the engine owns it rather than the call site.
     */
    @Test
    fun `replacing destroys the outgoing viewport`() {
        val engine = engine()
        val first = FakeViewport()
        engine.installViewport(first)

        engine.installViewport(FakeViewport())

        first.destroyed shouldBe true
    }

    @Test
    fun `destroying clears the slot as well as the viewport`() {
        val engine = engine()
        val installed = FakeViewport()
        engine.installViewport(installed)

        engine.destroyViewport()

        installed.destroyed shouldBe true
        engine.viewport.value shouldBe null
    }

    /**
     * A novel session marks the renderer it reads aloud, and speech outlives the Activity, so the
     * session has to let go before the view tree does. The host no longer asks which type that is.
     */
    @Test
    fun `destroying the viewport lets the session let go of it first`() {
        val calls = mutableListOf<String>()
        val engine = engine(FakeReaderProvider(calls))
        engine.installViewport(FakeViewport(calls))

        engine.destroyViewport()

        calls shouldBe listOf("detach", "destroy")
    }

    @Test
    fun `replacing the viewport lets the session let go of the outgoing one first`() {
        val calls = mutableListOf<String>()
        val engine = engine(FakeReaderProvider(calls))
        engine.installViewport(FakeViewport(calls))

        engine.installViewport(FakeViewport())

        calls shouldBe listOf("detach", "destroy")
    }

    // Auto-scroll. These drive the main scheduler by hand instead of through runTest: a stepped loop
    // never goes idle, so runTest's closing drain would spin on one a test left running.

    private fun running(engine: ReaderEngine, auto: ViewportAutoScroll): ReaderEngine {
        engine.installViewport(FakeViewport(autoScroll = auto))
        engine.toggleAutoScroll()
        return engine
    }

    /** Runs the main scheduler [by] forward, including whatever falls due at that instant. */
    private fun advance(by: Duration = Duration.ZERO) {
        scheduler.advanceTimeBy(by)
        scheduler.runCurrent()
    }

    @Test
    fun `turns one interval after its page is ready`() {
        val stepped = FakeStepped()
        val _ = running(engine(), stepped.shape)

        advance(5.seconds)

        stepped.advances shouldBe 1
    }

    @Test
    fun `a loading page does not count down`() {
        val stepped = FakeStepped(ready = false)
        val _ = running(engine(), stepped.shape)

        advance(10.seconds)

        stepped.advances shouldBe 0
    }

    /** Three seconds loading, then ready: the full interval runs from there. */
    @Test
    fun `the countdown starts when the page is ready`() {
        val stepped = FakeStepped(ready = false)
        val _ = running(engine(), stepped.shape)
        advance(3.seconds)
        stepped.shownPage.value = ShownPage("p1", ready = true)

        advance(5.seconds)

        stepped.advances shouldBe 1
    }

    @Test
    fun `a new page restarts the countdown`() {
        val stepped = FakeStepped()
        val _ = running(engine(), stepped.shape)
        advance(3.seconds)
        stepped.shownPage.value = ShownPage("p2", ready = true)

        advance(3.seconds)

        stepped.advances shouldBe 0
    }

    /** A pan step on navigate-to-pan, or a failed turn, shows no new page, and it must still turn. */
    @Test
    fun `with no new page it keeps turning`() {
        val stepped = FakeStepped()
        val _ = running(engine(), stepped.shape)

        advance(10.seconds)

        stepped.advances shouldBe 2
    }

    /** Time in the menu is not reading, so the reader's clock is told when it opens. */
    @Test
    fun `opening the menu tells the reader`() {
        val provider = FakeReaderProvider()
        val engine = engine(provider)

        engine.setMenuVisible(true)

        provider.menuOpenTold shouldBe true
    }

    @Test
    fun `closing the menu restarts from full`() {
        val stepped = FakeStepped()
        val engine = running(engine(), stepped.shape)
        advance(3.seconds)
        engine.setMenuVisible(true)
        advance(1.seconds)
        engine.setMenuVisible(false)

        advance(4.seconds)

        stepped.advances shouldBe 0
    }

    @Test
    fun `a finger down pauses and release resumes`() {
        val continuous = FakeContinuous()
        val engine = running(engine(), continuous.shape)
        engine.setTouching(true)
        advance()
        val during = continuous.runs.lastOrNull()

        engine.setTouching(false)
        advance()

        "$during ${continuous.runs.lastOrNull()}" shouldBe "0.0 2.0"
    }

    @Test
    fun `a finger down restarts the stepped countdown`() {
        val stepped = FakeStepped()
        val engine = running(engine(), stepped.shape)
        advance(3.seconds)
        engine.setTouching(true)
        engine.setTouching(false)

        advance(3.seconds)

        stepped.advances shouldBe 0
    }

    private fun key(keyAction: Int, repeats: Int = 0): KeyEvent = mockk {
        every { keyCode } returns KeyEvent.KEYCODE_VOLUME_DOWN
        every { action } returns keyAction
        every { repeatCount } returns repeats
    }

    /** A hold: the press, two repeats, then the release. */
    private fun ReaderEngine.hold(): List<Boolean> = listOf(
        key(KeyEvent.ACTION_DOWN),
        key(KeyEvent.ACTION_DOWN, repeats = 1),
        key(KeyEvent.ACTION_DOWN, repeats = 2),
        key(KeyEvent.ACTION_UP),
    ).map(::dispatchKey)

    @ParameterizedTest(name = "direction={0}")
    @CsvSource("1", "-1")
    fun `a held key runs the scroller at its held speed until it comes up`(direction: Int) {
        val continuous = FakeContinuous()
        val engine = engine()
        engine.installViewport(FakeViewport(autoScroll = continuous.shape, keyDirection = direction))

        val _ = engine.hold()
        advance()

        continuous.runs shouldBe listOf(direction * 3f, 0f)
    }

    /** The press alone is the viewport's, as a single press is; the repeats and the release are the hold's. */
    @Test
    fun `a hold leaves only its press to the viewport`() {
        val calls = mutableListOf<String>()
        val engine = engine()
        engine.installViewport(FakeViewport(calls, FakeContinuous().shape, keyDirection = 1))

        val _ = engine.hold()

        calls shouldBe listOf("key")
    }

    @Test
    fun `a held key takes the scroller from auto-scroll and hands it back`() {
        val continuous = FakeContinuous()
        val engine = engine()
        engine.installViewport(FakeViewport(autoScroll = continuous.shape, keyDirection = 1))
        engine.toggleAutoScroll()
        advance()

        val _ = engine.hold()
        advance()

        continuous.runs shouldBe listOf(2f, 0f, 3f, 0f, 2f)
    }

    @Test
    fun `off screen pauses and coming back resumes`() {
        val stepped = FakeStepped()
        val engine = running(engine(), stepped.shape)
        engine.setOnScreen(false)
        advance(10.seconds)
        val during = stepped.advances

        engine.setOnScreen(true)
        advance(5.seconds)

        "$during ${stepped.advances}" shouldBe "0 1"
    }

    @Test
    fun `the long-press page sheet pauses and dismissing it resumes`() {
        val stepped = FakeStepped()
        val engine = running(engine(), stepped.shape)
        engine.openDialog(ReaderDialog.PageActions(NoPageActions))
        advance(10.seconds)
        val during = stepped.advances

        engine.dismissDialog()
        advance(5.seconds)

        "$during ${stepped.advances}" shouldBe "0 1"
    }

    /** The menu hides under some of them, so the dialog itself has to hold the scroll. */
    @Test
    fun `a dialog over the page pauses a continuous scroll and dismissing it resumes`() {
        val continuous = FakeContinuous()
        val engine = running(engine(), continuous.shape)
        engine.openDialog(ReaderDialog.ChapterList)
        advance()
        val during = continuous.runs.lastOrNull()

        engine.dismissDialog()
        advance()

        "$during ${continuous.runs.lastOrNull()}" shouldBe "0.0 2.0"
    }

    private object NoPageActions : ReaderPageActions {
        override fun save() = Unit

        override fun share(copyToClipboard: Boolean) = Unit

        override fun setAsCover() = Unit
    }

    @Test
    fun `read-aloud pauses and resumes when it ends`() {
        val provider = FakeReaderProvider()
        val readAloud = FakeReadAloud()
        provider.readAloudSlot = readAloud
        val continuous = FakeContinuous()
        val _ = running(engine(provider), continuous.shape)
        readAloud.play()
        advance()
        val during = continuous.runs.lastOrNull()

        readAloud.state.value = ReaderReadAloudState(playback = TtsPlayback.Stopped)
        advance()

        "$during ${continuous.runs.lastOrNull()}" shouldBe "0.0 2.0"
    }

    /** A scrub no longer stops the scroll; it only holds a continuous one for a moment. */
    @Test
    fun `seeking leaves it running`() {
        val engine = running(engine(), FakeStepped().shape)

        engine.seek(ChapterProgress.Percent(hundredths = 5000))

        engine.autoScrollRunning.value shouldBe true
    }

    @Test
    fun `seeking holds a continuous scroll then resumes`() {
        val continuous = FakeContinuous()
        val engine = running(engine(), continuous.shape)
        engine.seek(ChapterProgress.Percent(hundredths = 5000))
        advance()
        val held = continuous.runs.lastOrNull()

        advance(ReaderEngine.SEEK_HOLD)

        "$held ${continuous.runs.lastOrNull()}" shouldBe "0.0 2.0"
    }

    /** A paged scroll moves on to the page the scrub picked, which restarts its countdown anyway. */
    @Test
    fun `seeking does not hold a stepped scroll`() {
        val stepped = FakeStepped()
        val engine = running(engine(), stepped.shape)
        advance(3.seconds)
        engine.seek(ChapterProgress.Percent(hundredths = 5000))

        advance(2.seconds)

        stepped.advances shouldBe 1
    }

    @Test
    fun `the setting starts it`() {
        val provider = FakeReaderProvider()
        provider.autoScrollOnOpen.set(true)

        engine(provider).autoScrollRunning.value shouldBe true
    }

    /** Start-on-open is a Settings choice; the bar and the sheet only say whether it runs now. */
    @Test
    fun `toggling never writes the setting`() {
        val provider = FakeReaderProvider()

        engine(provider).toggleAutoScroll()

        provider.autoScrollOnOpen.get() shouldBe false
    }

    @Test
    fun `replacing the viewport stops the outgoing drive`() {
        val outgoing = FakeContinuous()
        val engine = running(engine(), outgoing.shape)
        advance()

        engine.installViewport(FakeViewport())
        advance()

        outgoing.runs.lastOrNull() shouldBe 0f
    }

    /** The manga shape again: an image has no words to bold, so the button is absent, not lit. */
    @Test
    fun `a session without bionic reading reports it off`() {
        val engine = engine()

        engine.bionicReading shouldBe null
        engine.bionicReadingEnabled.value shouldBe false
    }

    @Test
    fun `bionic reading follows the session that offers it`() {
        val provider = FakeReaderProvider()
        val bionic = FakeBionicReading()
        provider.bionicReadingSlot = bionic
        val engine = engine(provider)

        bionic.toggle()

        engine.bionicReadingEnabled.value shouldBe true
    }

    /** The novel shape, and the half the absent case cannot catch: the bar's button needs the toggle. */
    @Test
    fun `a session that offers bionic reading gets the button`() {
        val provider = FakeReaderProvider()
        val bionic = FakeBionicReading()
        provider.bionicReadingSlot = bionic

        engine(provider).bionicReading shouldBe bionic
    }

    /** The manga shape: nothing to read, so auto-scroll never pauses for speech. */
    @Test
    fun `a session without read-aloud reports it stopped`() {
        val engine = engine()

        engine.readAloud shouldBe null
        engine.readAloudState.value shouldBe ReaderReadAloudState()
    }

    /** Eager, because the auto-scroll pause reads it with nothing composed. */
    @Test
    fun `read-aloud state follows the session that offers it`() {
        val provider = FakeReaderProvider()
        val readAloud = FakeReadAloud()
        provider.readAloudSlot = readAloud
        val engine = engine(provider)

        readAloud.play()

        engine.readAloudState.value.playback shouldBe TtsPlayback.Playing
    }

    /**
     * The provider only starts the load, so without this the sheet moved the model and the app bar to
     * the picked chapter while the viewer kept rendering whatever page it was already on.
     */
    @Test
    fun `picking a chapter lands the viewport on it once the session holds it`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        val viewport = FakeViewport()
        engine.installViewport(viewport)

        engine.chapterList.open(7L)
        advanceUntilIdle()

        viewport.chapterOpens shouldBe 1
    }

    /** A chapter that never becomes current must not move the reader onto whatever is showing instead. */
    @Test
    fun `a pick the session never lands on moves nothing`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        val viewport = FakeViewport()
        engine.installViewport(viewport)

        engine.chapterList.open(FakeChapterList.NEVER_LOADS)
        advanceUntilIdle()

        viewport.chapterOpens shouldBe 0
    }

    /** A pick that failed is over: reaching that chapter later by a step must not land it like a pick. */
    @Test
    fun `a pick whose load failed does not land the chapter when it is reached later`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        val viewport = FakeViewport()
        engine.installViewport(viewport)
        engine.chapterList.open(FakeChapterList.NEVER_LOADS)
        provider.loadState.value = ReaderLoadState.Loading(LOADING)
        advanceUntilIdle()
        provider.loadState.value =
            ReaderLoadState.Failed("no connection", canKeepReading = true, chapterId = null, attempt = 1L)
        advanceUntilIdle()

        provider.chapterList.currentChapterId.value = FakeChapterList.NEVER_LOADS
        advanceUntilIdle()

        viewport.chapterOpens shouldBe 0
    }

    @Test
    fun `a failure left from an earlier load does not end a new pick`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        val viewport = FakeViewport()
        engine.installViewport(viewport)
        provider.loadState.value =
            ReaderLoadState.Failed("no connection", canKeepReading = true, chapterId = null, attempt = 1L)
        engine.chapterList.open(FakeChapterList.NEVER_LOADS)
        advanceUntilIdle()

        provider.chapterList.currentChapterId.value = FakeChapterList.NEVER_LOADS
        advanceUntilIdle()

        viewport.chapterOpens shouldBe 1
    }

    /** Retrying a pick is a pick again, so the chapter lands where it resumes when it finally loads. */
    @Test
    fun `retrying a failed pick opens it again and lands it`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        val viewport = FakeViewport()
        engine.installViewport(viewport)
        engine.chapterList.open(FakeChapterList.NEVER_LOADS)
        provider.loadState.value = ReaderLoadState.Loading(LOADING)
        advanceUntilIdle()
        provider.loadState.value =
            ReaderLoadState.Failed("no connection", canKeepReading = true, chapterId = null, attempt = 1L)
        advanceUntilIdle()

        provider.chapterList.loadsAgain = true
        provider.loadState.value = ReaderLoadState.Idle
        engine.retryLoad()
        advanceUntilIdle()

        "${provider.chapterList.opened} ${viewport.chapterOpens} ${provider.retried}" shouldBe "[99, 99] 1 0"
    }

    /** Retry answers the failure on screen, and a load since the pick is what that failure is about. */
    @Test
    fun `a load failing after a failed pick retries that load, not the pick`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        engine.chapterList.open(FakeChapterList.NEVER_LOADS)
        provider.loadState.value = ReaderLoadState.Loading(LOADING)
        advanceUntilIdle()
        provider.loadState.value =
            ReaderLoadState.Failed("no connection", canKeepReading = true, chapterId = null, attempt = 1L)
        advanceUntilIdle()
        provider.loadState.value = ReaderLoadState.Loading(LOADING)
        advanceUntilIdle()
        provider.loadState.value =
            ReaderLoadState.Failed("no connection", canKeepReading = true, chapterId = null, attempt = 2L)
        advanceUntilIdle()

        engine.retryLoad()
        advanceUntilIdle()

        "${provider.chapterList.opened} ${provider.retried}" shouldBe "[99] 1"
    }

    /**
     * The state is conflated, so the Loading between an earlier failure and the pick's own can go
     * unseen. The pick has to end on its failure all the same, or its Retry is not a pick.
     */
    @Test
    fun `a pick failing the way the failure before it did still ends`() = runTest(scheduler) {
        val provider = FakeReaderProvider()
        val engine = engine(provider)
        provider.loadState.value =
            ReaderLoadState.Failed("no connection", canKeepReading = true, chapterId = null, attempt = 1L)
        engine.chapterList.open(FakeChapterList.NEVER_LOADS)
        advanceUntilIdle()
        provider.loadState.value =
            ReaderLoadState.Failed("no connection", canKeepReading = true, chapterId = null, attempt = 2L)
        advanceUntilIdle()

        engine.retryLoad()
        advanceUntilIdle()

        "${provider.chapterList.opened} ${provider.retried}" shouldBe "[99, 99] 0"
    }

    /** Finding the colour decodes the cover, which is wasted where nothing is tinted from it. */
    @Test
    fun `with cover theming off the cover is never asked for its colour`() = runTest(scheduler) {
        val provider = FakeReaderProvider()

        engine(provider, themeCoverBased = false).coverSeed(mockk()).first()

        provider.seedAsked shouldBe false
    }

    @Test
    fun `with cover theming on the chrome tints from the cover`() = runTest(scheduler) {
        val provider = FakeReaderProvider()

        engine(provider, themeCoverBased = true).coverSeed(mockk()).first() shouldBe COVER_SEED
    }

    /** The sheet's other verbs are the provider's own, so wrapping open must not swallow them. */
    @Test
    fun `the sheet's remaining verbs still reach the provider`() {
        val provider = FakeReaderProvider()

        engine(provider).chapterList.setRead(listOf(7L), read = true)

        provider.chapterList.readMarks shouldBe listOf(7L to true)
    }

    /** A session with no auto-scroll still scrubs, rather than the engine reaching through a null. */
    @Test
    fun `scrubbing a session without auto-scroll still moves the viewport`() {
        val engine = engine()
        val viewport = FakeViewport()
        engine.installViewport(viewport)

        engine.seek(ChapterProgress.Percent(hundredths = 5000))

        viewport.sought shouldBe ChapterProgress.Percent(hundredths = 5000)
    }

    companion object {
        @JvmStatic
        fun firstOpenCases(): List<Arguments> = listOf(
            Arguments.of(-1L, ReaderLoadState.Loading(LOADING), true),
            Arguments.of(ON_SCREEN, ReaderLoadState.Loading(LOADING), false),
            Arguments.of(-1L, ReaderLoadState.Idle, false),
            Arguments.of(-1L, ReaderLoadState.Failed("no connection", canKeepReading = false, chapterId = null), false),
        )

        @JvmStatic
        fun editedEntries(): List<Arguments> = listOf(
            Arguments.of(EntryId.Manga(1L), CustomMangaInfo(mangaId = 1L, title = "Mine")),
            Arguments.of(EntryId.Novel(1L), CustomNovelInfo(novelId = 1L, title = "Mine")),
        )

        @JvmStatic
        fun sheets(): List<ReaderDialog> = listOf(
            ReaderDialog.Settings,
            ReaderDialog.ChapterList,
            ReaderDialog.SleepTimerSelect(FakeReadAloud()),
            ReaderDialog.BottomButtons(ReaderBottomButton.Scope.Novel),
        )
    }
}

private class FakeReadAloud : ReaderReadAloud {
    override val state = MutableStateFlow(ReaderReadAloudState())

    override fun play() {
        state.value = state.value.copy(playback = TtsPlayback.Playing)
    }

    override fun pause() = Unit

    override fun stop() = Unit

    override fun readFromHere() = Unit

    override fun previousParagraph() = Unit

    override fun nextParagraph() = Unit

    override fun toggleControls() = Unit

    override fun setSleepTimer(minutes: Int) = Unit

    override fun setSleepTimerEndOfChapter() = Unit

    override fun clearSleepTimer() = Unit

    override fun minutesLeft(timer: SleepTimer.At) = 0
}

private class FakeBionicReading : ReaderBionicReading {
    override val enabled = MutableStateFlow(false)

    override fun toggle() {
        enabled.value = !enabled.value
    }
}

/** A paged viewport: a 5-second interval, one page on screen, counting its turns. */
private class FakeStepped(ready: Boolean = true) {
    val shownPage = MutableStateFlow(ShownPage("p1", ready))

    var advances = 0
        private set

    val shape = ViewportAutoScroll.Stepped(EmittingPreferenceStore().getInt("interval", 5), shownPage) {
        advances++
    }
}

/** A continuous viewport at speed 2 and a held key's 3, recording every speed it was run at. */
private class FakeContinuous {
    val runs = mutableListOf<Float>()

    val shape = ViewportAutoScroll.Continuous(EmittingPreferenceStore().getFloat("speed", 2f), { 3f }) { runs += it }
}

/** The colour the fake's cover answers with, so a test can tell it from the off case's null. */
private const val COVER_SEED = 0xFF123456.toInt()

private const val ON_SCREEN = 4L

private const val LOADING = 5L

/**
 * The engine only ever holds the provider for the host to build through, and no test here builds a
 * viewport, so this never has to answer. Building is the half that needs a real Activity.
 */
private class FakeReaderProvider(
    /** Shared with [FakeViewport] so the order the engine did the two in is readable, which counting
     *  each side separately cannot show. */
    private val calls: MutableList<String> = mutableListOf(),
) : ReaderProvider {
    override val chrome = MutableStateFlow(ReaderChromeState())

    override val bottomButtons = MutableStateFlow(emptyList<ReaderBottomButton>())
    override val bottomButtonsFilled = MutableStateFlow(false)

    override val displayFilters = MangaReaderProvider(
        mockk(relaxed = true),
        ReaderPreferences(InMemoryPreferenceStore()),
        mockk(relaxed = true),
        EnglishChapterTitleWords,
    ).displayFilters

    override val flash = MangaReaderProvider(
        mockk(relaxed = true),
        ReaderPreferences(InMemoryPreferenceStore()),
        mockk(relaxed = true),
        EnglishChapterTitleWords,
    ).flash

    override val fullscreen = ReaderPreferences(InMemoryPreferenceStore()).fullscreen

    override val drawUnderCutout = ReaderPreferences(InMemoryPreferenceStore()).drawUnderCutout

    override fun onReaderMoved() = Unit

    override fun flushPosition() = Unit

    override fun detailsIntent(context: Context): Intent? = null

    override fun openChapterEntry(): EntryId? = null

    override suspend fun chapterWebViewIntent(context: Context, url: String, title: String?, chapterId: Long): Intent =
        Intent()

    val chapterPages = mutableMapOf<Long, String>()

    override suspend fun chapterWebUrl(chapterId: Long): String? = chapterPages[chapterId]

    /** A loading chapter's page, found once [loadingGate] opens. */
    val loadingPages = mutableMapOf<Long, String>()

    var loadingGate = CompletableDeferred(Unit)

    override suspend fun loadingChapterWebUrl(chapterId: Long): String? {
        loadingGate.await()
        return loadingPages[chapterId]
    }

    override val orientation = MutableStateFlow(0)

    override val resolvedOrientation = MutableStateFlow(0)

    override val keepScreenOn = MutableStateFlow(false)

    override val textSettings: ReaderTextSettings? = null

    // Switched off unless a test sets one, as translation is until asked for
    var translationSlot: ReaderTranslation = mockk(relaxed = true) { every { isOn } returns flowOf(false) }

    override val translation: ReaderTranslation get() = translationSlot

    // One instance, since the in-memory store hands out a fresh unwritten one per read.
    override val autoScrollOnOpen = InMemoryPreference("auto_scroll_on_open", null, false)

    var bionicReadingSlot: ReaderBionicReading? = null

    override val bionicReading: ReaderBionicReading? get() = bionicReadingSlot

    var readAloudSlot: ReaderReadAloud? = null

    override val readAloud: ReaderReadAloud? get() = readAloudSlot

    var seedAsked = false
        private set

    override fun seedColor(context: Context): Flow<Int?> {
        seedAsked = true
        return flowOf(COVER_SEED)
    }

    override fun pageBackground(context: Context): Flow<Int> = flowOf(0)

    override val bottomButtonScope = ReaderBottomButton.Scope.Manga

    override val navigator = MutableStateFlow(ReaderNavigatorState())

    override val showProgress = MutableStateFlow(false)

    override val showTimeLeft = MutableStateFlow(false)

    override val progressLook = MutableStateFlow(ReaderProgressLook())

    override val chapterLength = MutableStateFlow<ChapterLength?>(null)

    override val loadState = MutableStateFlow<ReaderLoadState>(ReaderLoadState.Idle)

    override fun reloadChapter(fromSource: Boolean) = Unit

    override fun retryLoad() {
        retried++
    }

    override fun withdrawLoad(chapterId: Long) = Unit

    override fun saveHistory() = Unit

    override fun restartReadTimer() = Unit

    var menuOpenTold = false

    override fun setMenuOpen(open: Boolean) {
        menuOpenTold = open
    }

    override fun onActivityFinish() = Unit

    var retried = 0
        private set

    override val bookmarked = MutableStateFlow(false)

    override val webUrl = MutableStateFlow<String?>(null)

    override fun toggleBookmark() {
        bookmarked.value = !bookmarked.value
    }

    override fun setOrientation(flagValue: Int) {
        orientation.value = flagValue
    }

    var stepped = 0
        private set

    /** Whether a step lands; false is a step with no neighbour or a load that failed. */
    var moves = true

    override suspend fun previousChapter(): Boolean {
        stepped--
        calls += "session"
        return moves
    }

    override suspend fun nextChapter(): Boolean {
        stepped++
        calls += "session"
        return moves
    }

    override fun setKeepScreenOn(enabled: Boolean) {
        keepScreenOn.value = enabled
    }

    override val chapterList = FakeChapterList()

    override fun createViewport(host: ReaderActivity): ReaderViewport =
        error("a unit test never builds a viewport")

    override fun attach(host: ReaderActivity) = error("a unit test never attaches a host")

    override fun detach(viewport: ReaderViewport) {
        calls += "detach"
    }
}

/** Opening reports the chapter as current, the way a load that finished would. */
private class FakeChapterList : ReaderChapterList {
    override val rows = MutableStateFlow(emptyList<ReaderChapterRow>())

    override val currentChapterId = MutableStateFlow(-1L)
    override val heldChapterIds = flowOf(emptySet<Long>())

    override val undatedChapterDate = UndatedChapterDate.Blank

    val readMarks = mutableListOf<Pair<Long, Boolean>>()

    val opened = mutableListOf<Long>()

    /** Set once a retry should succeed, standing in for a connection that came back. */
    var loadsAgain = false

    override fun open(chapterId: Long) {
        opened += chapterId
        if (chapterId != NEVER_LOADS || loadsAgain) currentChapterId.value = chapterId
    }

    override fun setRead(chapterIds: List<Long>, read: Boolean) {
        chapterIds.forEach { readMarks += it to read }
    }

    override fun setBookmark(chapterIds: List<Long>, bookmarked: Boolean) = Unit

    override fun download(chapterIds: List<Long>, action: ChapterDownloadAction) = Unit

    companion object {
        /** The id whose load never finishes, standing in for a chapter that failed to open. */
        const val NEVER_LOADS = 99L
    }
}

private class FakeViewport(
    private val calls: MutableList<String> = mutableListOf(),
    override val autoScroll: ViewportAutoScroll =
        ViewportAutoScroll.Continuous(EmittingPreferenceStore().getFloat("speed", 0f), { 0f }) {},
    private val keyDirection: Int = 0,
) : ReaderViewport {
    var sought: ChapterProgress? = null
        private set

    var destroyed = false
        private set

    @Composable
    override fun Content(modifier: Modifier) = Unit

    override val isRtl = false

    override fun destroy() {
        destroyed = true
        calls += "destroy"
    }

    override fun handleKeyEvent(event: KeyEvent): Boolean {
        calls += "key"
        return true
    }

    override fun keyDirection(event: KeyEvent) = keyDirection

    override fun handleGenericMotionEvent(event: MotionEvent) = false

    override fun onChapterStepped() {
        calls += "viewport"
    }

    var chapterOpens = 0
        private set

    override fun onChapterOpened() {
        chapterOpens++
    }

    override fun seekTo(progress: ChapterProgress) {
        sought = progress
    }
}

private class RecordingPageActions : ReaderPageActions {
    var shared = false
        private set

    override fun save() = Unit

    override fun share(copyToClipboard: Boolean) {
        shared = true
    }

    override fun setAsCover() = Unit
}

private data class KeptLength(val type: ContentType, val chapterId: Long, val units: Long)

/** Answers each type its own [samples], so a call for the wrong type learns nothing, and keeps each write. */
private class FakePaceRepository : ReadingPaceRepository {
    val samples = mutableMapOf<ContentType, List<PaceSample>>()

    val lengths = MutableStateFlow(emptyList<KeptLength>())

    var isFull = false

    override suspend fun samples(contentType: ContentType, limit: Int): List<PaceSample> =
        samples[contentType].orEmpty()

    override suspend fun setLength(contentType: ContentType, chapterId: Long, units: Long) {
        check(!isFull) { "database or disk is full" }
        lengths.value += KeptLength(contentType, chapterId, units)
    }

    override suspend fun addListenedTime(chapterId: Long, ms: Long) = Unit

    override suspend fun keepLength(chapterId: Long, words: Long) = Unit

    override suspend fun keepListenedTime(chapterId: Long, ms: Long) = Unit

    override suspend fun novelChapterPace(novelIds: List<Long>): List<NovelChapterPace> = emptyList()
}
