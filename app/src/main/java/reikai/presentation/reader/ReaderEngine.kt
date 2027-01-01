package reikai.presentation.reader

import android.content.Context
import android.view.KeyEvent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import reikai.domain.entry.GetEntryCustomInfo
import reikai.domain.novel.tts.TtsPlayback
import reikai.domain.reader.ChapterLength
import reikai.domain.reader.ChapterPace
import reikai.domain.reader.ChapterProgress
import reikai.domain.reader.LiveReading
import reikai.domain.reader.ReaderProgressLook
import reikai.domain.reader.ReaderProgressWrites
import reikai.domain.reader.ReaderTimeLeft
import reikai.domain.reader.chapterTimeLeft
import reikai.domain.reader.listeningTimeLeft
import reikai.domain.reader.seekTo
import reikai.domain.readinglog.PACE_SAMPLE_LIMIT
import reikai.domain.readinglog.PaceUnit
import reikai.domain.readinglog.ReadingPace
import reikai.domain.readinglog.ReadingPaceRepository
import reikai.domain.readinglog.learnPace
import reikai.translate.TranslationProgress
import tachiyomi.core.common.util.lang.withIOContext
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The Reikai-owned reader engine, above one provider per content type. It owns dialog dispatch and
 * the viewport slot, sequences chapter steps and picks, and routes seeking to the viewport; the
 * provider performs the load and reports position. Menu visibility belongs to the host, because half
 * of it is the insets controller.
 */
@AssistedInject
class ReaderEngine(
    // Assisted: the provider wraps a model the host has already resolved, so it can only be built at
    // the call site. Public because the host builds its viewport through it, which is what keeps the
    // host from branching on content type once there is a second provider.
    @Assisted val provider: ReaderProvider,
    private val uiPreferences: UiPreferences,
    getEntryCustomInfo: GetEntryCustomInfo,
    private val paceRepository: ReadingPaceRepository,
    // Unbound in the graph, so the default is what the app runs on; a test passes its scheduler's.
    timeSource: TimeSource = TimeSource.Monotonic,
) : ViewModel() {

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(provider: ReaderProvider): ReaderEngine
    }

    // Session state, shared here rather than in the provider: this engine outlives an Activity
    // recreation, so state kept alive by the Activity's scope would freeze the first time the reader
    // is rotated. Eager, because the window's orientation and keep-screen-on follow these whether or
    // not anything is composed.

    /** What the chrome shows, answered by whichever content type this session is for, named by Edit info. */
    val chrome: StateFlow<ReaderChromeState> =
        combine(provider.chrome, getEntryCustomInfo.subscribeAll()) { chrome, custom ->
            val title = chrome.entry?.let { custom[it] }?.title ?: return@combine chrome
            chrome.copy(entryTitle = title)
        }
            .stateIn(viewModelScope, SharingStarted.Eagerly, ReaderChromeState())

    /** The bottom-bar buttons this session offers, likewise its own rather than manga's. */
    val bottomButtons: StateFlow<List<ReaderBottomButton>> =
        provider.bottomButtons.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val bottomButtonsFilled: StateFlow<Boolean> =
        provider.bottomButtonsFilled.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Where the reader is in the chapter, and which navigator shows it. */
    val navigator: StateFlow<ReaderNavigatorState> =
        provider.navigator.stateIn(viewModelScope, SharingStarted.Eagerly, ReaderNavigatorState())

    /** Whether this session wants a progress readout while the chrome is hidden. */
    val showProgress: StateFlow<Boolean> =
        provider.showProgress.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val progressLook: StateFlow<ReaderProgressLook> =
        provider.progressLook.stateIn(viewModelScope, SharingStarted.Eagerly, ReaderProgressLook())

    // Shared, since a novel's length is counted by parsing the whole chapter and each collector of the
    // provider's flow would count it again.
    private val chapterLength: StateFlow<ChapterLength?> = provider.chapterLength
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // Eager whether or not time left is shown, so a length is kept and the pace goes on learning while it
    // is off, and turning it on finds a pace already known. Asked once a chapter, since history only
    // changes when the reader moves to another one.
    private val chapterPace: StateFlow<ChapterPace?> = chapterLength
        .mapLatest { length ->
            length?.let {
                withIOContext {
                    if (it.recorded) {
                        ReaderProgressWrites.savingOrLogging {
                            paceRepository.setLength(it.contentType, it.chapterId, it.units)
                        }
                    }
                    val samples = paceRepository.samples(it.contentType, PACE_SAMPLE_LIMIT)
                    val unit = PaceUnit.of(it.contentType)
                    // A chapter mostly read aloud teaches the voice's pace, so the two are learned apart.
                    val (listened, read) = samples.partition { sample -> sample.isListened }
                    ChapterPace(
                        it.units,
                        reading = learnPace(read, it.seriesIds, unit),
                        listening = learnPace(listened, it.seriesIds, unit),
                    )
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Whether a chapter is loading or failed, which this raises as a dialog for the host to show. */
    private val loadState: StateFlow<ReaderLoadState> =
        provider.loadState.stateIn(viewModelScope, SharingStarted.Eagerly, ReaderLoadState.Idle)

    /**
     * The open series' translation while translation is switched on, null while off, which the line, the settings tab
     * and the progress follow, so the switch coming on reaches a reader opened with it off.
     */
    val translation: StateFlow<ReaderTranslation?> = provider.translation.whileOn()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** How far the loading chapter's translation has got, for a type that opens it translated, null while none runs. */
    val translationProgress: StateFlow<TranslationProgress?> = combine(loadState, translation, ::Pair)
        .flatMapLatest { (state, shown) ->
            val loading = state as? ReaderLoadState.Loading
            loading?.let { shown.inMode(ProgressMode.BLOCKING)?.progress(it.chapterId) } ?: flowOf(null)
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** How far the chapter read is translated behind its pages, for a type that opens it at once, null once done. */
    val pagesProgress: StateFlow<TranslationProgress?> =
        combine(chapterLength.map { it?.chapterId }.distinctUntilChanged(), translation, ::Pair)
            .flatMapLatest { (id, shown) ->
                val progress = id?.let { shown.inMode(ProgressMode.PROGRESSIVE)?.progress(it) } ?: flowOf(null)
                progress.map { it?.takeIf { now -> now.done < now.total } }
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private fun ReaderTranslation.whileOn() = isOn.map { on -> takeIf { on } }

    private fun ReaderTranslation?.inMode(mode: ProgressMode) = this?.takeIf { it.progressMode == mode }

    /** The chapter on screen, -1 before one opens, which is what a new launch is compared against. */
    val currentChapterId: StateFlow<Long> =
        provider.chapterList.currentChapterId.stateIn(viewModelScope, SharingStarted.Eagerly, -1L)

    /**
     * A pick that failed is retried as a pick, so the chapter still lands where it resumes. Only while
     * its failure is the latest: a load that failed since is what the raised failure is about.
     */
    fun retryLoad() {
        val pick = failedPick?.takeIf { it.attempt == latestFailure }
        if (pick != null) openChapter(pick.chapterId) else provider.retryLoad()
    }

    /** The colour the chrome tints with, from the entry's cover, while cover-based theming is on. */
    fun coverSeed(context: Context): Flow<Int?> =
        if (uiPreferences.themeCoverBased.get()) provider.seedColor(context) else flowOf(null)

    /** Whether the open chapter is bookmarked, so the bar's control reflects this session's chapter. */
    val bookmarked: StateFlow<Boolean> =
        provider.bookmarked.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun toggleBookmark() = provider.toggleBookmark()

    fun reloadChapter(fromSource: Boolean) = provider.reloadChapter(fromSource)

    /** The open chapter's page on the source site, null where it has none. */
    val webUrl: StateFlow<String?> =
        provider.webUrl.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Scrubbing goes to the viewport rather than the provider, since only it can move the reader.
     *  A continuous auto-scroll is held a moment first, so the reader sees where the scrub landed. */
    fun seek(progress: ChapterProgress) {
        holdForSeek()
        provider.onReaderMoved()
        viewport.value?.seekTo(progress)
    }

    /** Back to the open chapter's start, in whatever unit its medium counts in. */
    fun seekToStart() {
        navigator.value.progress?.let { seek(it.seekTo(0f)) }
    }

    // The step and the viewer's response to it are sequenced here, because the provider knows which
    // chapter is next and only the viewport can act on having arrived.

    /**
     * The chapter sheet's rows and verbs, for whichever content type this session is. Opening is the
     * one verb the engine wraps: the provider only starts the load, and something has to land the
     * viewport on the chapter once it arrives.
     */
    val chapterList: ReaderChapterList = object : ReaderChapterList by provider.chapterList {
        override fun open(chapterId: Long) = openChapter(chapterId)
    }

    /** One pick at a time: a chapter that never loads would otherwise leave a wait behind per tap. */
    private var openJob: Job? = null

    private class FailedPick(val chapterId: Long, val attempt: Long)

    /** The last pick, while its load has failed and nothing has been picked since. */
    private var failedPick: FailedPick? = null

    /** The attempt of the latest failure raised, which is the one a Retry answers. */
    private var latestFailure: Long? = null

    private fun openChapter(chapterId: Long) {
        openJob?.cancel()
        failedPick = null
        openJob = viewModelScope.launch {
            // A failure already showing is an earlier load's, so only a later one counts. Told apart
            // by attempt: the Loading between the two can be conflated away, and the messages match.
            val earlier = (provider.loadState.first() as? ReaderLoadState.Failed)?.attempt
            provider.chapterList.open(chapterId)
            // A failure ends the pick, or reaching that chapter later by a step would land it like one.
            val landed: Flow<ReaderLoadState.Failed?> =
                provider.chapterList.currentChapterId.filter { it == chapterId }.map { null }
            val failure = merge(
                landed,
                provider.loadState.filterIsInstance<ReaderLoadState.Failed>().filter { it.attempt != earlier },
            ).first()
            if (failure != null) {
                failedPick = FailedPick(chapterId, failure.attempt)
                return@launch
            }
            // Yielded, because the host hands the new chapters to the viewer from its own collector on
            // the same state update: a move issued before that delivery looks for a page the viewer
            // does not hold yet and is silently dropped.
            yield()
            viewport.value?.onChapterOpened()
        }
    }

    /** Typography, or null where this session's pages are images. */
    val textSettings: ReaderTextSettings? get() = provider.textSettings

    /**
     * Whether auto-scroll is running now, which the bar and the sheet flip. Seeded once from the
     * session's start-on-open setting and never written back, so the engine outliving a rotation
     * keeps it as the reader left it.
     */
    val autoScrollRunning: StateFlow<Boolean>
        field = MutableStateFlow(provider.autoScrollOnOpen.get())

    fun toggleAutoScroll() {
        autoScrollRunning.value = !autoScrollRunning.value
    }

    // What pauses it, none of which stops it: each clears on its own and the scroll carries on.
    private data class AutoScrollPause(
        val menuVisible: Boolean = false,
        val onScreen: Boolean = true,
        val touching: Boolean = false,
    )

    private val autoScrollPause = MutableStateFlow(AutoScrollPause())

    fun setMenuVisible(visible: Boolean) {
        autoScrollPause.update { it.copy(menuVisible = visible) }
        provider.setMenuOpen(visible)
    }

    /** Off screen pauses it, since nothing else stops a frame loop running behind another app. */
    fun setOnScreen(onScreen: Boolean) = autoScrollPause.update { it.copy(onScreen = onScreen) }

    /** A finger on the screen pauses it, so a drag is never fought and a stepped countdown restarts. */
    fun setTouching(touching: Boolean) = autoScrollPause.update { it.copy(touching = touching) }

    private val seekHeld = MutableStateFlow(false)
    private var seekHoldJob: Job? = null

    private fun holdForSeek() {
        seekHoldJob?.cancel()
        seekHeld.value = true
        seekHoldJob = viewModelScope.launch {
            delay(SEEK_HOLD)
            seekHeld.value = false
        }
    }

    /** Bionic reading, or null where this session's pages are images. */
    val bionicReading: ReaderBionicReading? get() = provider.bionicReading

    val bionicReadingEnabled: StateFlow<Boolean> =
        (provider.bionicReading?.enabled ?: flowOf(false))
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Read-aloud, or null where this session's pages are images. */
    val readAloud: ReaderReadAloud? get() = provider.readAloud

    /** Eager like the rest, because auto-scroll pauses off it whether or not the bar is composed. */
    val readAloudState: StateFlow<ReaderReadAloudState> =
        (provider.readAloud?.state ?: flowOf(ReaderReadAloudState()))
            .stateIn(viewModelScope, SharingStarted.Eagerly, ReaderReadAloudState())

    private val clock = timeSource.markNow()

    // The pace measured in the open chapter, which the time left shows until finished chapters teach one.
    private val reading: StateFlow<LiveReading> =
        combine(chapterLength, navigator.map { it.progress }.distinctUntilChanged(), ::Pair)
            .scan(LiveReading()) { state, (length, progress) ->
                length?.let {
                    val now = clock.elapsedNow().inWholeMilliseconds
                    state.next(it.chapterId, it.units, progress, now, PaceUnit.of(it.contentType))
                } ?: state
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, LiveReading())

    /**
     * The open chapter's time left while this session's setting asks for it, else null: while read-aloud
     * plays, at the voice's pace over what it has still to speak, otherwise at the reader's own.
     */
    val timeLeft: StateFlow<ReaderTimeLeft?> =
        combine(
            provider.showTimeLeft,
            chapterPace,
            // The position and the live pace from one step, so a page turn recomputes this once.
            reading,
            readAloudState,
        ) { show, pace, live, speech ->
            val progress = speech.progress
            when {
                !show -> null
                speech.playback == TtsPlayback.Playing && progress != null ->
                    listeningTimeLeft(progress, speech.msPerWord, pace?.listening ?: ReadingPace.Learning)
                else -> pace?.let { chapterTimeLeft(it, live.progress, live.msPerUnit) }
            }
        }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun previousChapter() = stepChapter { provider.previousChapter() }

    fun nextChapter() = stepChapter { provider.nextChapter() }

    private fun stepChapter(step: suspend () -> Boolean) {
        viewModelScope.launch {
            if (step()) viewport.value?.onChapterStepped()
        }
    }

    // The bar's own verbs, so a button acts on the entry that is open rather than on a manga model
    // the session may not have.

    val orientation: StateFlow<Int> =
        provider.orientation.stateIn(viewModelScope, SharingStarted.Eagerly, ReaderOrientation.DEFAULT.flagValue)

    /** What the window actually rotates to, which the picker highlights for an entry following the default. */
    val resolvedOrientation: StateFlow<Int> =
        provider.resolvedOrientation.stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            ReaderOrientation.DEFAULT.flagValue,
        )

    fun setOrientation(flagValue: Int) = provider.setOrientation(flagValue)

    val keepScreenOn: StateFlow<Boolean> =
        provider.keepScreenOn.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setKeepScreenOn(enabled: Boolean) = provider.setKeepScreenOn(enabled)

    /**
     * Whether the window keeps the screen on: the setting, or auto-scroll running, since a scroll the
     * reader makes itself is no activity to the system, which would time the screen out mid-read.
     */
    val holdsScreenOn: StateFlow<Boolean> =
        combine(keepScreenOn, autoScrollRunning) { setting, running -> setting || running }
            .stateIn(viewModelScope, SharingStarted.Eagerly, keepScreenOn.value || autoScrollRunning.value)

    // Dialogs: one slot, so raising a dialog is also how the previous one closes.

    val dialog: StateFlow<ReaderDialog?>
        field = MutableStateFlow<ReaderDialog?>(null)

    /** The loading chapter's page on the source site, null until found or while nothing loads. */
    val loadingWebUrl: StateFlow<ReaderLoadingPage?>
        field = MutableStateFlow<ReaderLoadingPage?>(null)

    /** Whether the first chapter is still on its way: no chapter on screen, and one loading. */
    val isFirstOpen: StateFlow<Boolean>
        field = MutableStateFlow(false)

    // Above the init block, whose collector writes both
    private var loadingPage: Pair<Long, Job>? = null

    fun openDialog(dialog: ReaderDialog) {
        this.dialog.value = dialog
    }

    fun dismissDialog() {
        dialog.value = null
    }

    // Raises the load surface as the load moves, from the engine's own scope. A failure is a one-shot
    // over state that stays Failed until the next load, so the host raising it from a collector of its
    // own reopened a dismissed failure on every Activity recreation: a rotation, a fold, a dark-mode
    // switch. Here it is raised once per failure and dismissing it sticks. The reader stays open on a
    // failure, unlike the initial-load error the host closes on.
    init {
        viewModelScope.launch {
            loadState.collect { state ->
                when (state) {
                    // Never over a sheet the reader opened: a setting changed in one reloads the chapter in
                    // place, and read aloud steps chapters by itself, so replacing it would close it mid-use.
                    // A pick from the chapter list closes that sheet before it loads.
                    is ReaderLoadState.Loading -> {
                        isFirstOpen.value = currentChapterId.value == -1L
                        findLoadingPage(state.chapterId)
                        // A first open raises no dialog: Back leaves it, and the top bar offers its page
                        if (currentChapterId.value == -1L) {
                            dismissLoadDialog()
                        } else if (dialog.value.let { it == null || it.isLoadSurface }) {
                            openDialog(
                                ReaderDialog.Loading(state.chapterId, state.canWithdraw, loadingWebUrl.value?.url),
                            )
                        }
                    }
                    is ReaderLoadState.Failed -> {
                        isFirstOpen.value = false
                        findLoadingPage(null)
                        latestFailure = state.attempt
                        // The page a site challenge blocked, where it is solved; else the failed chapter's own,
                        // where one on the page is, or, for a source that takes pages, the chapter saved from.
                        val webUrl = state.blockedUrl ?: state.chapterId?.let { provider.chapterWebUrl(it) }
                        openDialog(
                            ReaderDialog.LoadFailed(state.message, state.canKeepReading, webUrl, state.chapterId),
                        )
                    }
                    // Only what this raised: a chapter arriving must not close the sheet the reader
                    // opened while waiting for it.
                    ReaderLoadState.Idle -> {
                        isFirstOpen.value = false
                        findLoadingPage(null)
                        dismissLoadDialog()
                    }
                }
            }
        }
    }

    /**
     * Cancel on the loading dialog: withdraws the pick or step it shows, leaving the reader on the chapter on
     * screen while the fetch runs on. A pick's own wait ends too, so it never reports opened later.
     */
    fun withdrawLoad() {
        val loading = dialog.value as? ReaderDialog.Loading ?: return
        openJob?.cancel()
        failedPick = null
        provider.withdrawLoad(loading.chapterId)
    }

    // Looked up beside the collector, never in it: a novel's lookup can wait on the plugin call the load is
    // stuck in, and holding the collector would hold back the dialog and its Cancel with it.
    private fun findLoadingPage(chapterId: Long?) {
        if (chapterId != null && loadingPage?.first == chapterId) return
        loadingPage?.second?.cancel()
        loadingPage = null
        loadingWebUrl.value = null
        if (chapterId == null) return
        loadingPage = chapterId to viewModelScope.launch {
            val url = provider.loadingChapterWebUrl(chapterId) ?: return@launch
            loadingWebUrl.value = ReaderLoadingPage(chapterId, url)
            // Only into the dialog still loading this chapter: a dismissed one stays dismissed
            dialog.update { if (it is ReaderDialog.Loading && it.chapterId == chapterId) it.copy(webUrl = url) else it }
        }
    }

    private fun dismissLoadDialog() {
        if (dialog.value?.isLoadSurface == true) dismissDialog()
    }

    /** What this raises for a load, as against a sheet the reader opened. */
    private val ReaderDialog.isLoadSurface: Boolean
        get() = this is ReaderDialog.Loading || this is ReaderDialog.LoadFailed

    // Viewport: what is currently rendering the entry, whatever content type it is.

    val viewport: StateFlow<ReaderViewport?>
        field = MutableStateFlow<ReaderViewport?>(null)

    /**
     * Swaps in the viewport the host just built. Destroying the outgoing one happens here rather
     * than at the call site, because losing that step leaks the whole previous view tree and nothing
     * would fail loudly.
     *
     * Building is separate because only the host can supply itself to a viewer constructor, and
     * folding that in here would mean nothing could exercise the swap without inventing a host.
     */
    fun installViewport(viewport: ReaderViewport) {
        heldKeys.cancel { heldKey.value = 0 }
        this.viewport.value?.let(::release)
        this.viewport.value = viewport
    }

    /** Called when the host goes away, since the viewport holds its view tree. */
    fun destroyViewport() {
        heldKeys.cancel { heldKey.value = 0 }
        viewport.value?.let(::release)
        viewport.value = null
    }

    private fun release(viewport: ReaderViewport) {
        provider.detach(viewport)
        viewport.destroy()
    }

    private val heldKeys = HeldKeys()

    /** The way a held key scrolls, 1 on, -1 back, 0 while none is held. */
    private val heldKey = MutableStateFlow(0)

    /**
     * Every key the reader gets. A key held in a viewport that scrolls runs its auto-scroller at
     * [ViewportAutoScroll.Continuous.heldKeySpeed] until it comes up, for both content types; anything
     * else is the viewport's own.
     */
    fun dispatchKey(event: KeyEvent): Boolean {
        val viewport = viewport.value ?: return false
        val scrolls = viewport.autoScroll is ViewportAutoScroll.Continuous
        val direction = if (scrolls) viewport.keyDirection(event) else 0
        if (heldKeys.take(event, direction, onRepeat = { heldKey.value = it }, onRelease = { heldKey.value = 0 })) {
            return true
        }
        return viewport.handleKeyEvent(event)
    }

    // Auto-scroll's one driver, below the viewport slot it reads, since an init block runs in declaration
    // order. A new viewport, a pause or a stop cancels the running drive, which is what restarts a
    // stepped countdown from full and sends a continuous one its 0. Any dialog in the slot pauses it
    // too: the page sheet opens with the menu hidden and the settings sheet can hide it. A held key takes
    // the scroller over whatever else holds, so the hold and auto-scroll never fight over it.
    init {
        viewModelScope.launch {
            combine(
                autoScrollRunning,
                viewport,
                combine(autoScrollPause, dialog, heldKey) { pause, raised, key -> Triple(pause, raised != null, key) },
                readAloudState,
                seekHeld,
            ) { running, viewport, (pause, dialogOpen, key), readAloud, held ->
                val continuous = viewport?.autoScroll as? ViewportAutoScroll.Continuous
                if (key != 0 && continuous != null) return@combine AutoScrollDrive(continuous, false, key)
                val shape = if (running) viewport?.autoScroll else null
                val paused = pause.menuVisible || !pause.onScreen || pause.touching || dialogOpen ||
                    readAloud.playback == TtsPlayback.Playing ||
                    (held && shape is ViewportAutoScroll.Continuous)
                AutoScrollDrive(shape, paused, 0)
            }
                .distinctUntilChanged { old, new ->
                    old.shape === new.shape && old.paused == new.paused && old.heldKey == new.heldKey
                }
                .collectLatest(::drive)
        }
    }

    private class AutoScrollDrive(val shape: ViewportAutoScroll?, val paused: Boolean, val heldKey: Int)

    private suspend fun drive(drive: AutoScrollDrive) {
        if (drive.paused) return
        val shape = drive.shape
        if (drive.heldKey != 0 && shape is ViewportAutoScroll.Continuous) {
            try {
                shape.run(drive.heldKey * shape.heldKeySpeed())
                awaitCancellation()
            } finally {
                shape.run(0f)
            }
        }
        when (shape) {
            null -> Unit
            // Each new page, or the one on screen becoming ready, starts the count over.
            is ViewportAutoScroll.Stepped -> combine(
                shape.shownPage.distinctUntilChanged(),
                shape.intervalSeconds.changes(),
                ::Pair,
            ).collectLatest { (page, seconds) ->
                if (!page.ready) return@collectLatest
                while (true) {
                    delay(seconds.seconds)
                    shape.advance()
                }
            }
            is ViewportAutoScroll.Continuous -> try {
                shape.speed.changes().collect { shape.run(it) }
                awaitCancellation()
            } finally {
                shape.run(0f)
            }
        }
    }

    internal companion object {
        /** How long a scrub holds a continuous scroll, so the reader sees where it landed. */
        val SEEK_HOLD = 2.seconds
    }
}
