package eu.kanade.tachiyomi.ui.reader

import android.annotation.SuppressLint
import android.app.assist.AssistContent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.View.LAYER_TYPE_HARDWARE
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.Insets
import androidx.core.net.toUri
import androidx.core.transition.doOnEnd
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.google.android.material.transition.platform.MaterialContainerTransform
import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metro.Inject
import eu.kanade.domain.base.BasePreferences
import eu.kanade.presentation.reader.DisplayRefreshHost
import eu.kanade.presentation.reader.ReaderContentOverlay
import eu.kanade.presentation.reader.ReaderNavigationOverlay
import eu.kanade.presentation.reader.ReaderNavigationOverlayState
import eu.kanade.presentation.reader.ReaderPageActionsDialog
import eu.kanade.presentation.reader.ReaderPageIndicator
import eu.kanade.presentation.reader.ReadingModeSelectDialog
import eu.kanade.presentation.reader.appbars.ReaderAppBars
import eu.kanade.presentation.reader.components.ChapterNavigatorType
import eu.kanade.presentation.theme.TachiyomiTheme
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderSettingsViewModel
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.LocalPageColorFilter
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderProgressIndicator
import eu.kanade.tachiyomi.ui.reader.viewer.ViewerNavigation.Action
import eu.kanade.tachiyomi.ui.reader.viewer.webgpu.WebGpuViewer
import eu.kanade.tachiyomi.util.system.openInBrowser
import eu.kanade.tachiyomi.util.system.startActivityOrToast
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.view.setComposeContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async // RK
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.app.di.appGraph
import mihon.core.metro.metroGraph
import reikai.data.notification.NovelNewChaptersNotice
import reikai.data.novel.tts.SleepTimer
import reikai.data.recovery.RecoveryStartup
import reikai.data.recovery.libraryGeneration
import reikai.domain.entry.EntryId
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.tts.TtsPlayback
import reikai.domain.reader.ChapterProgress // RK
import reikai.navigation.ReaderReturn // RK
import reikai.presentation.character.ReaderCharacterSheet
import reikai.presentation.components.copyPictureToClipboard
import reikai.presentation.components.rememberPictureSave
import reikai.presentation.details.linkedDetailsIntent // RK
import reikai.presentation.reader.ACTION_OPEN_NOVEL
import reikai.presentation.reader.EXTRA_FOLLOW_SESSION
import reikai.presentation.reader.EXTRA_LAUNCH_PAGE
import reikai.presentation.reader.EXTRA_NOVEL_SEARCH_PREVIEW
import reikai.presentation.reader.EXTRA_NOVEL_START_POSITION
import reikai.presentation.reader.EXTRA_SOURCE_SCOPED
import reikai.presentation.reader.GpuAvailability
import reikai.presentation.reader.LocalPageColorAdjust
import reikai.presentation.reader.MangaReaderProvider
import reikai.presentation.reader.MangaViewport
import reikai.presentation.reader.NO_ID
import reikai.presentation.reader.NovelReaderProvider
import reikai.presentation.reader.NovelReaderViewModel
import reikai.presentation.reader.PageColorAdjust
import reikai.presentation.reader.ReaderBottomButtonsDialog
import reikai.presentation.reader.ReaderChapterListDialog
import reikai.presentation.reader.ReaderChaptersLeft
import reikai.presentation.reader.ReaderDialog
import reikai.presentation.reader.ReaderEngine
import reikai.presentation.reader.ReaderLoadingDialog
import reikai.presentation.reader.ReaderNavigatorShape
import reikai.presentation.reader.ReaderOrientationDialog
import reikai.presentation.reader.ReaderOriginalDialog
import reikai.presentation.reader.ReaderPageLayoutDialog
import reikai.presentation.reader.ReaderPictureDialog
import reikai.presentation.reader.ReaderSleepTimerDialog
import reikai.presentation.reader.ReaderTextSizeDialog
import reikai.presentation.reader.ReaderThemeDialog
import reikai.presentation.reader.ReaderTranslationLine
import reikai.presentation.reader.ReaderTranslationStrip
import reikai.presentation.reader.ReaderViewport
import reikai.presentation.reader.TextViewport
import reikai.presentation.reader.awaitChapterLink // RK
import reikai.presentation.reader.barIcon
import reikai.presentation.reader.bindMangaViewer
import reikai.presentation.reader.brightness
import reikai.presentation.reader.chapterIntent // RK
import reikai.presentation.reader.chapterTitleWords
import reikai.presentation.reader.followsReadAloud
import reikai.presentation.reader.isSameLaunch
import reikai.presentation.reader.navigation.actionAt
import reikai.presentation.reader.openView
import reikai.presentation.reader.pageColorAdjust
import reikai.presentation.reader.putEntryId
import reikai.presentation.reader.readEntryId
import reikai.presentation.reader.rememberTranslateAsk
import reikai.presentation.reader.requestedView
import reikai.presentation.reader.setAsCoverMessage
import reikai.presentation.reader.settings.ReaderSettingsPages
import reikai.presentation.reader.settings.ReaderSettingsSheet
import reikai.presentation.reader.text.hasTravelled
import reikai.presentation.reader.translationProgressText
import reikai.presentation.translate.PassageTranslationDialog
import reikai.presentation.translate.SpellAsDialog
import reikai.translate.TranslationStatus
import reikai.util.MainActivityTarget
import reikai.util.logFailure // RK
import reikai.util.runCatchingCancellable // RK
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.toggle
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.util.collectAsState
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.Color as ComposeColor

class ReaderActivity : BaseActivity() {

    companion object {
        // RK: optional page param jumps the reader to a specific page (gallery page previews); the
        // ViewModel reads it from EXTRA_LAUNCH_PAGE, which is deliberately not the "page_index" key its
        // process-death restore uses. Null keeps Mihon's default behavior.
        // sourceScoped narrows the chapter list to the opened source's own chapters (Updates, a
        // specific source chip); default false = the whole merge group (group scope).
        fun newIntent(
            context: Context,
            mangaId: Long?,
            chapterId: Long?,
            page: Int? = null,
            sourceScoped: Boolean = false,
        ): Intent {
            return Intent(context, ReaderActivity::class.java).apply {
                putExtra("manga", mangaId)
                putExtra("chapter", chapterId)
                // RK --> the page and source scope newIntent takes, see the note above it
                if (page != null) putExtra(EXTRA_LAUNCH_PAGE, page)
                if (sourceScoped) putExtra(EXTRA_SOURCE_SCOPED, true)
                // RK: name the entry by type as well, so the host can tell a novel launch from a
                // manga one. The "manga" extra above stays for ReaderViewModel's own saved state.
                if (mangaId != null) {
                    val _ = putEntryId(EntryId.Manga(mangaId))
                }
                // RK <--
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }

        // RK -->

        /**
         * The novel entry into the same host. Deliberately not an overload of [newIntent]: a novel
         * launch writes no `"manga"` extra, so a caller that confuses the two gets a compile error
         * rather than a reader that opens the wrong entry.
         */
        fun newNovelIntent(
            context: Context,
            novelId: Long,
            chapterId: Long,
            sourceScoped: Boolean = false,
            followSession: Boolean = false,
            startPosition: ChapterProgress.Percent? = null,
            searchPreview: Boolean = false,
        ): Intent {
            return Intent(context, ReaderActivity::class.java).apply {
                putExtra("chapter", chapterId)
                if (sourceScoped) putExtra(EXTRA_SOURCE_SCOPED, true)
                // Reopens read aloud where it is speaking rather than at [chapterId], which a different
                // chapter would otherwise stop it at.
                if (followSession) putExtra(EXTRA_FOLLOW_SESSION, true)
                startPosition?.let { putExtra(EXTRA_NOVEL_START_POSITION, it.hundredths) }
                if (searchPreview) putExtra(EXTRA_NOVEL_SEARCH_PREVIEW, true)
                val _ = putEntryId(EntryId.Novel(novelId))
                action = ACTION_OPEN_NOVEL
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
        // RK <--
    }

    // RK -->

    /**
     * Which entry this launch names, or null when it names none. Falls back to the bare `"manga"`
     * extra so an intent built before the tag existed, a pending notification action for instance,
     * still opens rather than being read as a launch for nothing.
     */
    private fun Intent.entryId(): EntryId? =
        readEntryId() ?: getLongExtra("manga", -1L).takeIf { it != -1L }?.let(EntryId::Manga)
    // RK <--

    private val graph: AppGraph by lazy { metroGraph() }

    @Inject private lateinit var readerPreferences: ReaderPreferences

    @Inject private lateinit var preferences: BasePreferences

    // RK -->
    @Inject private lateinit var novelPreferences: NovelPreferences
    // RK <--

    // RK --> the host draws the viewport through Compose (mihon 00335b2a7), for both content types
    val navigationOverlayState = ReaderNavigationOverlayState()
    private var viewerInsets by mutableStateOf(ViewerInsets.SYSTEM_BARS)
    private var coverEdges: Pair<Float?, Float?>? = null
    private var obscured: Triple<ReaderViewport, Int, Int>? = null
    private var pageColorFilter by mutableStateOf<ColorFilter?>(null)
    private var pageColorAdjust by mutableStateOf(PageColorAdjust())
    private var navigationOverlayJob: Job? = null
    private var pageBackgroundColor by mutableStateOf<Int?>(null)

    // How far the progress readout reaches up from the bottom edge, which the read-aloud controls clear
    private var readoutHeight by mutableStateOf(0.dp)
    // RK <--

    val viewModel by viewModels<ReaderViewModel> { graph.viewModelFactory }

    // RK: built only when a manga viewer or the manga sheet asks, so a novel session never has one
    val settingsViewModel by viewModels<ReaderSettingsViewModel> {
        viewModelFactory {
            initializer {
                ReaderSettingsViewModel(
                    readerState = viewModel.state,
                    onChangeReadingMode = viewModel::setMangaReadingMode,
                    onChangeOrientation = viewModel::setMangaOrientationType,
                    preferences = readerPreferences,
                    // RK: resolved, so the quick menu highlights the mode actually in use
                    resolvedReadingMode = viewModel::getMangaReadingMode,
                )
            }
        }
    }

    // RK --> the engine owns dialog dispatch and the viewport, over a provider per content type.
    // The provider is held here as its own type as well, because building page actions is a manga
    // question the neutral seam does not carry. After a recreate this is a second instance beside the
    // engine's, so read only page actions through it: the provider also holds the first-open failure's
    // attempt stamp, which only the engine's instance may answer.
    private val mangaProvider by lazy {
        MangaReaderProvider(viewModel, readerPreferences, graph.downloadManager, applicationContext.chapterTitleWords())
    }

    // Resolved after viewModel so the provider has a model to wrap. Manual assisted factories are a
    // plain function rather than a ViewModelProvider.Factory, which is what the initializer wraps.

    /**
     * The novel model, resolved only for a novel launch. Reading it on a manga launch would build a
     * model for an entry that does not exist, so everything that touches it goes through
     * [novelSession], which is null for manga.
     */
    private val novelViewModel by viewModels<NovelReaderViewModel> {
        viewModelFactory {
            initializer {
                graph.viewModelFactory
                    .createManuallyAssistedFactory(NovelReaderViewModel.Factory::class)()
                    .create(
                        launchNovelId = intent.entryId()?.rawId ?: -1L,
                        initialChapterId = intent.getLongExtra("chapter", -1L),
                        launchSourceScoped = intent.getBooleanExtra(EXTRA_SOURCE_SCOPED, false),
                        // The model's own, as ReaderViewModel takes one off the graph's extras: a
                        // process kill must reopen the chapter being read, not the launch chapter.
                        savedState = createSavedStateHandle(),
                        followSession = intent.getBooleanExtra(EXTRA_FOLLOW_SESSION, false),
                        io = Dispatchers.IO,
                        startPosition = intent.novelStartPosition(),
                        opensSearchPreview = intent.getBooleanExtra(EXTRA_NOVEL_SEARCH_PREVIEW, false),
                    )
            }
        }
    }

    /** The novel half of the session, or null when this launch is a manga one. */
    private val novelSession: NovelReaderProvider? by lazy {
        (intent.entryId() as? EntryId.Novel)?.let {
            NovelReaderProvider(
                novelViewModel,
                novelPreferences,
                appGraph.novelFontManager,
                appGraph.novelImageRequests,
                applicationContext.chapterTitleWords(),
                appGraph.translationPreferences,
            )
        }
    }

    val engine by viewModels<ReaderEngine> {
        viewModelFactory {
            initializer {
                graph.viewModelFactory
                    .createManuallyAssistedFactory(ReaderEngine.Factory::class)()
                    .create(novelSession ?: mangaProvider)
            }
        }
    }

    // RK <--

    /**
     * Configuration at reader level, like background color or forced orientation.
     */
    private var config: ReaderConfig? = null

    private var menuToggleToast: Toast? = null
    private var readingModeToast: Toast? = null
    private val displayRefreshHost by lazy { DisplayRefreshHost(engine.provider.flash) } // RK: the session's own flash

    // RK: a novel's paged reading turning a page, which flashes an e-ink screen as manga's PageChanged does
    fun pageTurned() = displayRefreshHost.flash()

    private val windowInsetsController by lazy { WindowInsetsControllerCompat(window, window.decorView) }

    // RK: loadingIndicator moved to ReaderContent, drawn off the engine's isFirstOpen for both content types

    var isScrollingThroughPages = false
        private set

    // RK: callbacks must not construct a reader while its library is being selected.
    private var readerOpened = false

    /**
     * RK: which viewer implementation is running, for the settings sheet. A manga question, so it
     * unwraps the adapter rather than widening the contract, and it is shared from here rather than
     * from inside the composable, where an abandoned composition would leak the collector.
     */
    private val mangaViewerState by lazy {
        engine.viewport.map { (it as? MangaViewport)?.viewer }
            .stateIn(lifecycleScope, SharingStarted.Eagerly, null)
    }

    /**
     * Called when the activity is created. Initializes the presenter and configuration.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        // RK -->
        // Current notices validate in OpenChapterNoticeActivity. A direct notice from an older
        // build only carries ids, which may already have been reused in this library.
        if (intent.libraryGeneration() != null) {
            super.onCreate(null)
            RecoveryStartup.redirect(this)
            finish()
            return
        }
        // RK <--
        registerSecureActivity(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(
                OVERRIDE_TRANSITION_OPEN,
                R.anim.shared_axis_x_push_enter,
                R.anim.shared_axis_x_push_exit,
            )
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.shared_axis_x_push_enter, R.anim.shared_axis_x_push_exit)
        }

        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        windowInsetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        super.onCreate(savedInstanceState)
        // RK -->
        RecoveryStartup.openWhenReady(this, savedInstanceState, ::openReader)
    }

    private fun openReader() {
        restartingForLaunch = false
        graph.inject(this)
        // RK <--

        // RK --> asked of the intent rather than of the manga model, which is what lets a launch name a
        // novel, and asked before the overlay is installed, since the overlay renders against a model an
        // unusable launch never fills.
        val launchedEntry = intent.entryId()
        if (launchedEntry == null || intent.getLongExtra("chapter", -1L) == -1L) {
            finish()
            return
        }
        // The session wires itself in: a session whose viewport is ready now shows it through
        // showViewport, and manga's waits for updateViewer below, once its manga is in state.
        readerOpened = true
        engine.provider.attach(this)
        // An asynchronous check may have finished after either lifecycle callback.
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) engine.setOnScreen(true)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) engine.provider.restartReadTimer()
        // RK <--

        setComposeContent { ReaderContent() } // RK

        // RK --> the new-chapters notification of whichever entry opened. Written for manga alone, it
        // cancelled id 0 on a novel launch, which nothing posts, and left the novel's notice up.
        // Each updater posts per entry under entryId.hashCode(), novels with their own tag, summarised
        // by its own group id.
        when (launchedEntry) {
            is EntryId.Manga -> NotificationReceiver.dismissNotification(
                this,
                launchedEntry.rawId.hashCode(),
                Notifications.ID_NEW_CHAPTERS,
            )
            is EntryId.Novel -> NotificationReceiver.dismissNotification(
                this,
                NovelNewChaptersNotice.id(launchedEntry.rawId),
                NovelNewChaptersNotice.SUMMARY_ID,
                NovelNewChaptersNotice.TAG,
            )
        }
        // RK <--

        config = ReaderConfig()
        setMenuVisibility(viewModel.state.value.menuVisible)

        // Finish when incognito mode is disabled
        preferences.incognitoMode.changes()
            .drop(1)
            .onEach { if (!it) finish() }
            .launchIn(lifecycleScope)

        viewModel.state
            .map { it.initError }
            .distinctUntilChanged()
            .filterNotNull()
            .onEach(::setInitialChapterError)
            .launchIn(lifecycleScope)

        // RK -->
        lifecycleScope.launch {
            viewModel.bindMangaViewer(
                selectRenderer = {
                    useWebGpu = preferences.highQualityRenderer.get() &&
                        GpuAvailability.ready() && !GpuAvailability.lost.value
                },
                install = ::updateViewer,
                deliver = ::setChapters,
            )
        }
        GpuAvailability.lost.onEach { if (it) onGpuUnavailable() }.launchIn(lifecycleScope)
        // RK <--

        viewModel.eventFlow
            .onEach { event ->
                when (event) {
                    ReaderViewModel.Event.ReloadViewerChapters -> {
                        viewModel.state.value.viewerChapters?.let(::setChapters)
                    }
                    // RK --> a reload replaced the open chapter's pages, which only a first layout lands
                    // on by itself, so the viewer is put back on the page the reader was at
                    ReaderViewModel.Event.ReloadedChapter -> {
                        viewModel.state.value.viewerChapters?.let { chapters ->
                            setChapters(chapters)
                            engine.viewport.value?.onChapterOpened()
                        }
                    }
                    // RK <--
                    ReaderViewModel.Event.PageChanged -> {
                        displayRefreshHost.flash()
                    }
                    is ReaderViewModel.Event.SetOrientation -> {
                        setOrientation(event.orientation)
                    }
                    is ReaderViewModel.Event.SavedImage -> {
                        onSaveImageResult(event.result)
                    }
                    is ReaderViewModel.Event.ShareImage -> {
                        onShareImageResult(event.uri, event.page)
                    }
                    is ReaderViewModel.Event.CopyImage -> {
                        onCopyImageResult(event.uri)
                    }
                    is ReaderViewModel.Event.SetCoverResult -> {
                        onSetAsCoverResult(event.result)
                    }
                }
            }
            .launchIn(lifecycleScope)
    }

    // RK --> the page, the spinner and the tap zones under the chrome, in the order the layout held them
    @Composable
    private fun ReaderContent() {
        val background = pageBackgroundColor
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(if (background != null) Modifier.background(ComposeColor(background)) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            val viewport by engine.viewport.collectAsState()
            val insets = when (viewerInsets) {
                ViewerInsets.SYSTEM_BARS -> WindowInsets.systemBars
                ViewerInsets.CUTOUT -> WindowInsets.displayCutout
                ViewerInsets.NONE -> WindowInsets(0)
            }
            CompositionLocalProvider(
                LocalPageColorFilter provides pageColorFilter,
                LocalPageColorAdjust provides pageColorAdjust,
            ) {
                key(viewport) {
                    viewport?.Content(
                        Modifier.fillMaxSize().windowInsetsPadding(insets).onGloballyPositioned {
                            // The fullscreen setting moves the viewport with the chrome standing still
                            coverEdges?.let { (top, bottom) -> coverText(top, bottom) }
                        },
                    )
                }
            }
            // The first open's spinner, for both content types, tinted from the session's own cover
            val firstOpen by engine.isFirstOpen.collectAsState()
            if (firstOpen) {
                val seed by remember { engine.coverSeed(applicationContext) }.collectAsState(null)
                key(seed) { AndroidView(factory = { ReaderProgressIndicator(it, seedColor = seed) }) }
                // On a pill, since the page behind it is whatever colour the reader set
                engine.translationProgress.collectAsState().value?.let { progress ->
                    Surface(
                        modifier = Modifier.padding(top = 112.dp),
                        shape = MaterialTheme.shapes.extraLarge,
                        tonalElevation = 2.dp,
                    ) {
                        Text(
                            translationProgressText(progress),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
            ReaderNavigationOverlay(state = navigationOverlayState)
            ReaderChrome()
        }
    }
    // RK <--

    @Composable
    private fun ReaderChrome() {
        val state by viewModel.state.collectAsState()
        val engineDialog by engine.dialog.collectAsState()
        // RK: the session's own answer, so a novel gets its readout and its own setting decides it.
        val showProgress by engine.showProgress.collectAsState()
        val navigatorState by engine.navigator.collectAsState()
        val timeLeft by engine.timeLeft.collectAsState() // RK
        val progressLook by engine.progressLook.collectAsState() // RK

        // RK -->
        // Both sessions answer through one kernel, so a novel's chrome tints as a manga's does. Null while
        // cover-based theming is off, and then the cover is never decoded.
        val coverSeed by remember { engine.coverSeed(applicationContext) }.collectAsState(null)
        val seedColor = coverSeed?.let { ComposeColor(it) }
        TachiyomiTheme(seedColor = seedColor) {
            // RK <--
            Box(modifier = Modifier.fillMaxSize()) {
                // RK: both from the engine. Read off manga's preference and manga's position, the
                // readout never appeared in a novel session and its setting did nothing.
                // RK: time left shows with the position or on its own, each behind its own setting.
                if (!state.menuVisible && (showProgress || timeLeft != null)) {
                    val density = LocalDensity.current // RK
                    DisposableEffect(Unit) { onDispose { readoutHeight = 0.dp } } // RK
                    ReaderPageIndicator(
                        progress = navigatorState.progress.takeIf { showProgress },
                        timeLeft = timeLeft,
                        look = progressLook, // RK
                        pageColor = pageBackgroundColor?.let { ComposeColor(it) }, // RK
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .onSizeChanged { readoutHeight = with(density) { it.height.toDp() } } // RK
                            .navigationBarsPadding(),
                    )
                }

                ContentOverlay(state = state) // RK

                // RK: a manga chapter's pages still translating, a thin bar over the page while the menu is hidden
                val pages by engine.pagesProgress.collectAsState()
                pages?.takeIf { !state.menuVisible }?.let {
                    ReaderTranslationStrip(
                        it,
                        labelled = false,
                        Modifier.align(Alignment.TopCenter).statusBarsPadding(),
                    )
                }

                AppBars(state = state)
            }

            // RK: the dialogs are the shared engine's ReaderDialog; each case renamed from upstream is marked // RK
            val onDismissRequest = engine::dismissDialog
            // RK: here rather than in the dialog, which closes as Save is tapped
            val savePicture = rememberPictureSave()
            when (val dialog = engineDialog) {
                // RK -->
                is ReaderDialog.LoadFailed -> {
                    val giveUp = {
                        onDismissRequest()
                        if (!dialog.canKeepReading) finish()
                    }
                    AlertDialog(
                        onDismissRequest = giveUp,
                        title = { Text(stringResource(MR.strings.chapter_load_failed)) },
                        text = dialog.message?.let { { Text(it) } },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    onDismissRequest()
                                    engine.retryLoad()
                                },
                            ) {
                                Text(stringResource(MR.strings.action_retry))
                            }
                        },
                        dismissButton = {
                            // Kept open behind the browser: a page saved there reopens the chapter,
                            // and backing out without one leaves Retry where it was.
                            val webUrl = dialog.webUrl
                            val chapterId = dialog.chapterId
                            if (webUrl != null && chapterId != null) {
                                TextButton(onClick = { openChapterInWebView(webUrl, chapterId) }) {
                                    Text(stringResource(MR.strings.action_open_in_web_view))
                                }
                            }
                            TextButton(onClick = giveUp) {
                                Text(stringResource(MR.strings.action_cancel))
                            }
                        },
                    )
                }
                // RK <--
                // RK -->
                is ReaderDialog.Loading -> ReaderLoadingDialog(
                    dialog = dialog,
                    translation = engine.translationProgress.collectAsState().value,
                    onOpenInWebView = ::openChapterInWebView,
                    onCancel = engine::withdrawLoad,
                    onCloseReader = ::finish,
                )
                // RK <--
                is ReaderDialog.Settings -> { // RK
                    // RK: one sheet for both readers; a session with text settings is a novel one.
                    val filters = engine.provider.displayFilters
                    val pages = engine.textSettings?.let { text ->
                        ReaderSettingsPages.Novel(
                            novelPreferences,
                            text,
                            filters,
                            engine.orientation,
                            engine::setOrientation,
                        ) {
                            appGraph.novelFontManager.installed()
                        }
                    } ?: ReaderSettingsPages.Manga(settingsViewModel, filters, mangaViewerState)
                    // RK --> the sheet's auto-scroll rows, whose rate is whichever the viewport showing runs on
                    val autoScrollRunning by engine.autoScrollRunning.collectAsState()
                    val viewport by engine.viewport.collectAsState()
                    ReaderSettingsSheet(
                        pages = pages,
                        autoScrollRunning = autoScrollRunning,
                        onToggleAutoScroll = engine::toggleAutoScroll,
                        autoScroll = viewport?.autoScroll,
                        // RK <--
                        onDismissRequest = onDismissRequest,
                        onShowMenus = { setMenuVisibility(true) },
                        onHideMenus = { setMenuVisibility(false) },
                        translation = engine.translation.collectAsState().value, // RK
                    )
                }
                is ReaderDialog.ReadingModeSelect -> { // RK
                    ReadingModeSelectDialog(
                        onDismissRequest = onDismissRequest,
                        viewModel = settingsViewModel, // RK: upstream's settingsviewModel
                        onChange = { stringRes ->
                            menuToggleToast?.cancel()
                            if (!readerPreferences.showReadingMode.get()) {
                                menuToggleToast = toast(stringRes)
                            }
                        },
                    )
                }
                // RK --> a novel's own reading mode, named as manga's is: the rebuild that follows names
                // it when Show reading mode is on, so only an off switch toasts here.
                is ReaderDialog.PageLayoutSelect -> {
                    ReaderPageLayoutDialog(
                        settings = dialog.settings,
                        onChange = { layout ->
                            dialog.settings.setPageLayout(layout)
                            menuToggleToast?.cancel()
                            if (!novelPreferences.readerShowReadingMode().get()) {
                                menuToggleToast = toast(layout?.titleRes ?: MR.strings.label_default)
                            }
                        },
                        onDismiss = onDismissRequest,
                    )
                }
                // RK <--
                // RK: over the engine, so the flag written belongs to whichever entry is open.
                is ReaderDialog.OrientationSelect -> {
                    ReaderOrientationDialog(
                        currentOrientation = engine.orientation.collectAsState().value,
                        resolvedOrientation = engine.resolvedOrientation.collectAsState().value,
                        onChange = {
                            engine.setOrientation(it)
                            menuToggleToast?.cancel()
                            menuToggleToast = toast(ReaderOrientation.fromPreference(it).stringRes)
                        },
                        onDismiss = onDismissRequest,
                    )
                }
                is ReaderDialog.PageActions -> {
                    ReaderPageActionsDialog(
                        onDismissRequest = onDismissRequest,
                        onSetAsCover = dialog.actions::setAsCover,
                        onShare = dialog.actions::share,
                        onSave = { savePicture(dialog.actions::save) }, // RK
                    )
                }
                // RK -->
                is ReaderDialog.Picture -> ReaderPictureDialog(dialog, onDismissRequest)
                is ReaderDialog.TranslationOriginal -> ReaderOriginalDialog(dialog.markups, onDismissRequest)
                is ReaderDialog.TranslatePassage -> PassageTranslationDialog(
                    dialog.novelId,
                    dialog.text,
                    dialog.chapter,
                    onDismissRequest,
                )
                is ReaderDialog.SpellAs -> SpellAsDialog(EntryId.Novel(dialog.novelId), dialog.text, onDismissRequest)
                is ReaderDialog.TextSize -> {
                    val text by dialog.settings.state.collectAsState(null)
                    text?.let {
                        ReaderTextSizeDialog(
                            fontSize = it.fontSize,
                            onFontSize = dialog.settings::setFontSize,
                            onDismiss = onDismissRequest,
                        )
                    }
                }
                is ReaderDialog.ThemeSelect -> {
                    val text by dialog.settings.state.collectAsState(null)
                    text?.let {
                        ReaderThemeDialog(
                            followSystemTheme = it.followSystemTheme,
                            backgroundColor = it.backgroundColor,
                            textColor = it.textColor,
                            onFollowSystem = dialog.settings::followSystemTheme,
                            onPreset = { preset ->
                                dialog.settings.setThemeColors(preset.background, preset.textColor)
                            },
                            onDismiss = onDismissRequest,
                        )
                    }
                }
                is ReaderDialog.SleepTimerSelect -> {
                    val readAloud by dialog.readAloud.state.collectAsState(null)
                    readAloud?.let {
                        ReaderSleepTimerDialog(
                            timer = it.sleepTimer,
                            minutesLeft = dialog.readAloud::minutesLeft,
                            onOff = dialog.readAloud::clearSleepTimer,
                            onMinutes = dialog.readAloud::setSleepTimer,
                            onEndOfChapter = dialog.readAloud::setSleepTimerEndOfChapter,
                            onDismiss = onDismissRequest,
                        )
                    }
                }
                is ReaderDialog.BottomButtons -> ReaderBottomButtonsDialog(dialog.scope, onDismissRequest)
                is ReaderDialog.CharacterSheet -> ReaderCharacterSheet(dialog.entry, onDismissRequest)
                // RK: over the session's own chapter list, so a novel gets its chapters here too.
                is ReaderDialog.ChapterList -> {
                    val chapterList = engine.chapterList
                    val rows by chapterList.rows.collectAsState(emptyList())
                    val current by chapterList.currentChapterId.collectAsState(-1L)
                    val held by chapterList.heldChapterIds.collectAsState(emptySet())
                    ReaderChapterListDialog(
                        onDismissRequest = onDismissRequest,
                        rows = rows,
                        currentChapterId = current,
                        heldChapterIds = held,
                        undatedChapterDate = chapterList.undatedChapterDate,
                        chapterSwipeStartAction = viewModel.chapterSwipeStartAction,
                        chapterSwipeEndAction = viewModel.chapterSwipeEndAction,
                        // Closed first: the engine raises the pick's loading dialog only over an empty slot.
                        onClickChapter = {
                            onDismissRequest()
                            chapterList.open(it)
                        },
                        onMarkRead = chapterList::setRead,
                        onBookmark = chapterList::setBookmark,
                        onDownloadAction = chapterList::download,
                    )
                }
                // RK <--
                null -> {}
            }
        } // RK: end cover-based theme wrap
    }

    /**
     * Called when the activity is destroyed. Cleans up the viewer and any view.
     */
    override fun onDestroy() {
        super.onDestroy()
        // RK: a rejected launch never built the engine, and reading it here would build one (and a model
        // under it) against a store that is already cleared, for a session that never opened.
        // RK -->
        if (readerOpened) {
            // The session lets go of the viewport first, since it can outlive this Activity.
            engine.destroyViewport()
        }
        // RK <--
        config = null
        menuToggleToast?.cancel()
        readingModeToast?.cancel()
    }

    // RK --> the host side of a session that installs its own viewport: showing it under the window's
    // insets, the cutout inset and what the chrome covers of the text.

    /**
     * Shows a viewport the session built in `ReaderProvider.attach`, under the session's own insets. The
     * window stays the host's; manga's viewport goes through updateViewer instead.
     */
    internal fun showViewport(viewport: ReaderViewport) {
        engine.installViewport(viewport)
        updateViewerInset(engine.provider.fullscreen.get(), engine.provider.drawUnderCutout.get())
    }

    /**
     * The cutout inset in dp, so the first line clears a punch-hole in immersive mode. Both novel
     * viewports add it at the top of the page. The WebView one is initial-scale=1, so its CSS pixels
     * are dp.
     */
    internal fun displayCutoutTopDp(): Int {
        // RK: ReaderContent's viewport padding already keeps it clear of the cutout unless the reader
        // draws under it; a page adding the inset on top of that padding cleared the cutout twice.
        if (!engine.provider.fullscreen.get() || !engine.provider.drawUnderCutout.get()) return 0
        val insets = ViewCompat.getRootWindowInsets(window.decorView)
            ?.getInsets(WindowInsetsCompat.Type.displayCutout())
        return ((insets?.top ?: 0) / resources.displayMetrics.density).roundToInt()
    }

    /**
     * Turns the chrome's edges in the window into how far it reaches over the viewport from each of its
     * edges, which the container's inset padding makes differ. Only a text renderer hears it, since only
     * it reads aloud; an image viewer has no paragraph to choose or keep in view.
     */
    private fun coverText(topBarBottom: Float?, bottomChromeTop: Float?) {
        coverEdges = topBarBottom to bottomChromeTop
        val viewport = engine.viewport.value ?: return
        if (viewport !is TextViewport) return
        val view = viewport.view
        val viewTop = IntArray(2).also(view::getLocationInWindow)[1]
        val top = topBarBottom?.let { (it - viewTop).roundToInt().coerceAtLeast(0) } ?: 0
        val bottom = bottomChromeTop?.let { (viewTop + view.height - it).roundToInt().coerceAtLeast(0) } ?: 0
        if (obscured == Triple(viewport, top, bottom)) return
        obscured = Triple(viewport, top, bottom)
        viewport.setObscured(top, bottom)
    }
    // RK <--

    // RK --> the activity is singleTask, so a launch while it is already alive is delivered here
    // instead of building a new instance. Without this the new intent was dropped and the reader
    // stayed on whatever it was already showing, which a second content type makes far likelier to
    // hit. Restarting is the honest answer: the entry a session is for is read once, at construction.
    private var restartingForLaunch = true

    private fun Intent.novelStartPosition(): ChapterProgress.Percent? =
        getLongExtra(EXTRA_NOVEL_START_POSITION, -1L)
            .takeIf { it in 0L..ChapterProgress.Percent.FULL }
            ?.let(ChapterProgress.Percent::clamped)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.libraryGeneration() != null) return // RK: unverified legacy chapter notice
        val requested = intent.entryId() ?: return
        // A restart already under way: singleTask can deliver it here again while this one is dying.
        if (isFinishing) return
        if (!readerOpened) {
            finish()
            startActivity(intent)
            return
        }
        val requestedChapter = intent.getLongExtra("chapter", NO_ID)
        // The reader's own view, which a follow can have taken from read aloud rather than from its launch.
        val (openEntry, openSourceScoped) = openView(
            this.intent.entryId(),
            this.intent.getBooleanExtra(EXTRA_SOURCE_SCOPED, false),
            novelSession?.let { novelViewModel.novelId to novelViewModel.sourceScoped },
        )
        val readAloud = graph.readAloudSession.state.value
        val follows = intent.getBooleanExtra(EXTRA_FOLLOW_SESSION, false)
        val (requestedEntry, requestedSourceScoped) =
            requestedView(requested, intent.getBooleanExtra(EXTRA_SOURCE_SCOPED, false), follows, readAloud)
        val sameLaunch = isSameLaunch(
            requestedEntry,
            requestedChapter,
            requestedSourceScoped,
            openEntry,
            engine.currentChapterId.value,
            openSourceScoped,
            followsReadAloud(follows, requested, readAloud),
        )
        if (sameLaunch && intent.novelStartPosition() == null) return
        setIntent(intent)
        restartingForLaunch = true
        finish()
        startActivity(intent)
    }
    // RK <--

    // RK -->
    private var chapterLinkJob: Job? = null

    internal fun openNovelChapterLink(url: String) {
        chapterLinkJob?.cancel()
        chapterLinkJob = lifecycleScope.launch {
            val lookup = lifecycleScope.async(Dispatchers.IO) {
                runCatchingCancellable { graph.resolveEntryLink.await(url) }.getOrNull()
            }
            val target = lookup.awaitChapterLink()
            val chapterIntent = target?.chapterIntent(this@ReaderActivity)
            when {
                target == null -> openInBrowser(url.toUri())
                chapterIntent != null -> startActivity(chapterIntent)
                else -> {
                    // Leaving the series page reopens this chapter, with its place only where incognito or a
                    // search preview saves none.
                    val back = novelViewModel.readerReturn(engine.currentChapterId.value)
                    startActivity(linkedDetailsIntent(this@ReaderActivity, target.entry, back))
                    // Its clear-top would remove this reader without finish(), which runs the deferred deletions;
                    // a reader that is its task's root stays, and the return clears the main screen above it.
                    if (!isTaskRoot) finish()
                }
            }
        }
    }
    // RK <--

    override fun onPause() {
        if (!readerOpened) return super.onPause() // RK
        chapterLinkJob?.cancel() // RK
        // RK: a session that defers its position writes flushes them here, or being backgrounded and
        // killed loses the pending one.
        engine.provider.flushPosition()
        // RK: the session writes its own history row; the manga model was never given a novel entry.
        engine.provider.saveHistory()
        super.onPause()
    }

    // RK --> whether the reader is on screen, which pauses auto-scroll behind another app.
    override fun onStart() {
        super.onStart()
        if (readerOpened) engine.setOnScreen(true)
    }

    override fun onStop() {
        if (readerOpened) engine.setOnScreen(false)
        super.onStop()
    }
    // RK <--

    /**
     * Set menu visibility again on activity resume to apply immersive mode again if needed.
     * Helps with rotations.
     */
    override fun onResume() {
        super.onResume()
        if (!readerOpened) return // RK
        // RK: the session restarts its own clock, as onPause stamps its own history.
        engine.provider.restartReadTimer()
        setMenuVisibility(viewModel.state.value.menuVisible)
    }

    /**
     * Called when the window focus changes. It sets the menu visibility to the last known state
     * to apply immersive mode again if needed.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && readerOpened) { // RK
            setMenuVisibility(viewModel.state.value.menuVisible)
        }
    }

    override fun onProvideAssistContent(outContent: AssistContent) {
        super.onProvideAssistContent(outContent)
        if (!readerOpened) return // RK
        // RK: the session's URL, which a novel answers too; upstream's was set from manga's chapter only.
        engine.webUrl.value?.let { outContent.webUri = it.toUri() }
    }

    /**
     * Called when the user clicks the back key or the button on the toolbar. The call is
     * delegated to the presenter.
     */
    override fun finish() {
        // RK: the session runs its own deferred deletions; a rejected launch built no session to ask.
        if (readerOpened) engine.provider.onActivityFinish() // RK
        // RK --> a reader opened on its own task (the read aloud notification) leaves to the library,
        // not out of the app; a restart for a new launch is no leaving.
        if (isTaskRoot && !restartingForLaunch) startActivity(Intent(this, MainActivityTarget::class.java))
        // RK <--
        super.finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(
                OVERRIDE_TRANSITION_CLOSE,
                R.anim.shared_axis_x_pop_enter,
                R.anim.shared_axis_x_pop_exit,
            )
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.shared_axis_x_pop_enter, R.anim.shared_axis_x_pop_exit)
        }
    }

    // RK --> keys stay at the Activity's dispatch, see upstream-sync.md
    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (!readerOpened) return super.onKeyUp(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_N) {
            engine.nextChapter() // RK: through the engine
            return true
        } else if (keyCode == KeyEvent.KEYCODE_P) {
            engine.previousChapter() // RK: through the engine
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    /**
     * Dispatches a key event. If the viewer doesn't handle it, call the default implementation.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!readerOpened) return super.dispatchKeyEvent(event)
        val handled = engine.dispatchKey(event)
        // RK: a key the page takes scrolls it, which is the reader moving it.
        if (handled) engine.provider.onReaderMoved()
        return handled || super.dispatchKeyEvent(event)
    }
    // RK <--

    // RK --> the session hears when the reader moves the page, and every drag in the reader, the
    // rail's included, passes through here before any view sees it.
    private var touchDownX = 0f
    private var touchDownY = 0f
    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!readerOpened) return super.dispatchTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                engine.setTouching(true)
                touchDownX = ev.x
                touchDownY = ev.y
                navigationOverlayState.hide() // RK: the overlay hides on any touch, as its View did
            }
            // Past the slop only: a tap that opens the menu moves nothing.
            MotionEvent.ACTION_MOVE -> if (hasTravelled(ev.x - touchDownX, ev.y - touchDownY, touchSlop)) {
                engine.provider.onReaderMoved()
            }
            // A finger on the screen pauses auto-scroll, released only by the last finger up.
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> engine.setTouching(false)
        }
        return super.dispatchTouchEvent(ev)
    }
    // RK <--

    // RK --> a zone-only layout answers null outside its zones, which leaves the tap to the page

    /**
     * What a tap at [pos], given as a fraction of the viewer, asks for.
     */
    fun tapAction(pos: Offset): Action? = settingsViewModel.navigation.value?.let { it.actionAt(pos) ?: return null }
        ?: Action.MENU

    /**
     * Called from the viewer when it's tapped at [pos], given as a fraction of its size.
     */
    fun onViewerTap(pos: Offset) {
        val viewport = engine.viewport.value as? MangaViewport ?: return
        tapAction(pos)?.let(viewport::perform)
    }
    // RK <--

    /**
     * Dispatches a generic motion event. If the viewer doesn't handle it, call the default
     * implementation.
     */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (!readerOpened) return super.dispatchGenericMotionEvent(event) // RK
        val handled = engine.viewport.value?.handleGenericMotionEvent(event) ?: false // RK: the engine's viewport
        if (handled) engine.provider.onReaderMoved() // RK: a paged novel's wheel turn is the reader moving it
        return handled || super.dispatchGenericMotionEvent(event)
    }

    @Composable
    private fun ContentOverlay(state: ReaderViewModel.State) {
        val flashOnPageChange by engine.provider.flash.onPageChange.collectAsState() // RK: the session's own flash

        // RK: the open session's own filter, so a novel and a manga keep separate values.
        val filters = engine.provider.displayFilters
        val colorOverlayEnabled by filters.colorFilter.collectAsState()
        val colorOverlay by filters.colorFilterValue.collectAsState()
        val colorOverlayMode by filters.colorFilterMode.collectAsState()
        val colorOverlayBlendMode = remember(colorOverlayMode) {
            ReaderPreferences.ColorFilterMode.getOrNull(colorOverlayMode)?.second
        }

        ReaderContentOverlay(
            brightness = state.brightnessOverlayValue,
            color = colorOverlay.takeIf { colorOverlayEnabled },
            colorBlendMode = colorOverlayBlendMode,
        )

        if (flashOnPageChange) {
            DisplayRefreshHost(hostState = displayRefreshHost)
        }
    }

    @Composable
    fun AppBars(state: ReaderViewModel.State) {
        // RK: the viewport and the chrome come from the engine, which serves both content types
        val viewport by engine.viewport.collectAsState()
        val chrome by engine.chrome.collectAsState()

        val cropBorderPaged by readerPreferences.cropBorders.collectAsState()
        val cropBorderWebtoon by readerPreferences.cropBordersWebtoon.collectAsState()
        val isPagerType = ReadingMode.isPagerType(viewModel.getMangaReadingMode())
        val cropEnabled = if (isPagerType) cropBorderPaged else cropBorderWebtoon

        // RK: from the engine, so a novel session offers its own actions rather than manga's.
        val bottomButtons by engine.bottomButtons.collectAsState()
        val bottomButtonsFilled by engine.bottomButtonsFilled.collectAsState()
        val bookmarked by engine.bookmarked.collectAsState()
        val webUrl by engine.webUrl.collectAsState()
        val navigator by engine.navigator.collectAsState()
        val orientation by engine.orientation.collectAsState()
        val keepScreenOn by engine.keepScreenOn.collectAsState()
        val autoScrollActive by engine.autoScrollRunning.collectAsState()
        val bionicActive by engine.bionicReadingEnabled.collectAsState()
        val readAloudState by engine.readAloudState.collectAsState()
        val readAloud = engine.readAloud
        val firstOpen by engine.isFirstOpen.collectAsState() // RK
        val loadingPage by engine.loadingWebUrl.collectAsState() // RK
        val shownTranslation by engine.translation.collectAsState() // RK: null while translation is off
        val askTranslate = shownTranslation?.let { rememberTranslateAsk(it) } // RK
        // RK --> a novel keeps its reading mode on the text capability, which manga builds none of.
        val textSettings = engine.textSettings
        val novelLayout by remember(textSettings) { textSettings?.pageLayout ?: flowOf(null) }.collectAsState(null)
        // RK <--

        ReaderAppBars(
            visible = state.menuVisible,

            // RK: from the engine, so the bar names the entry whichever content type is open.
            mangaTitle = chrome.entryTitle,
            chapterTitle = chrome.chapterTitle,
            navigateUp = ::navigateUp,
            // RK: the entry that is open, not manga's model. A novel launch never fills that model,
            // so the whole title row rippled and did nothing.
            onClickTopAppBar = ::openEntryScreen,
            // RK: from the engine, so the control reflects the chapter this session has open. Reading
            // manga's model left it permanently empty and its tap a no-op for a novel.
            bookmarked = bookmarked,
            onToggleBookmarked = engine::toggleBookmark,
            // RK: over a first open, the loading chapter's page once found
            onOpenInWebView = if (firstOpen) {
                loadingPage?.let { page -> { openChapterInWebView(page.url, page.chapterId) } }
            } else {
                { openChapterInWebView(webUrl, engine.currentChapterId.value) }.takeIf { webUrl != null }
            },
            onOpenInBrowser = { openChapterInBrowser(webUrl) }.takeIf { webUrl != null },
            onShare = { shareChapter(webUrl) }.takeIf { webUrl != null },

            // RK --> the navigator, seek and dialog actions run on the engine, so a novel session gets its own.
            // The shape is the session's answer, and the direction is asked of the viewer
            // contract, so the host neither reads manga's preference nor instance-checks a viewer.
            chapterNavigatorType = when (navigator.shape) {
                ReaderNavigatorShape.Slider -> if (viewport?.isRtl == true) {
                    ChapterNavigatorType.HORIZONTAL_RTL
                } else {
                    ChapterNavigatorType.HORIZONTAL_LTR
                }
                ReaderNavigatorShape.Rail -> if (navigator.railOnLeft) {
                    ChapterNavigatorType.VERTICAL_LEFT
                } else {
                    ChapterNavigatorType.VERTICAL_RIGHT
                }
                ReaderNavigatorShape.None -> ChapterNavigatorType.NONE
            },
            readingRtl = viewport?.isRtl == true,
            verticalNavigatorHeight = navigator.railHeightPercent / 100f,
            onNextChapter = engine::nextChapter,
            enabledNext = navigator.hasNext,
            onPreviousChapter = engine::previousChapter,
            enabledPrevious = navigator.hasPrevious,
            progress = navigator.progress,
            onSeek = {
                isScrollingThroughPages = true
                engine.seek(it)
            },
            onSeekFinished = {
                isScrollingThroughPages = false
            },

            // A novel's button draws and edits its own reading mode.
            readingMode = if (textSettings != null) {
                novelLayout.barIcon
            } else {
                ReadingMode.fromPreference(viewModel.getMangaReadingMode(resolveDefault = false))
            },
            onClickReadingMode = {
                engine.openDialog(textSettings?.let(ReaderDialog::PageLayoutSelect) ?: ReaderDialog.ReadingModeSelect)
            },
            orientation = ReaderOrientation.fromPreference(orientation),
            onClickOrientation = { engine.openDialog(ReaderDialog.OrientationSelect) },
            cropEnabled = cropEnabled,
            onClickCropBorder = {
                val enabled = viewModel.toggleCropBorders()
                menuToggleToast?.cancel()
                menuToggleToast = toast(if (enabled) MR.strings.on else MR.strings.off)
            },
            onClickSettings = { engine.openDialog(ReaderDialog.Settings) },
            bottomButtons = bottomButtons,
            bottomButtonsFilled = bottomButtonsFilled,
            onClickChapterList = { engine.openDialog(ReaderDialog.ChapterList) },
            keepScreenOn = keepScreenOn,
            onClickKeepScreenOn = { engine.setKeepScreenOn(!keepScreenOn) },
            grayscale = pageColorAdjust.grayscale,
            onClickGrayscale = { engine.provider.displayFilters.grayscale.toggle() },
            // Null where the session renders images, which is what leaves the two typography buttons
            // off the bar for manga rather than opening a picker over nothing.
            onClickTextSize = engine.textSettings?.let { { engine.openDialog(ReaderDialog.TextSize(it)) } },
            onClickTheme = engine.textSettings?.let { { engine.openDialog(ReaderDialog.ThemeSelect(it)) } },
            onClickScrollToTop = engine::seekToStart,
            onEditBottomButtons = { engine.openDialog(ReaderDialog.BottomButtons(engine.provider.bottomButtonScope)) },
            onReloadChapter = engine::reloadChapter,
            onOpenCharacters = {
                engine.provider.openChapterEntry()?.let { engine.openDialog(ReaderDialog.CharacterSheet(it)) }
            },
            translationLine = shownTranslation?.let { translation ->
                {
                    val status by translation.status.collectAsState(TranslationStatus.Off)
                    val own by translation.own.collectAsState(null)
                    val target by translation.targetLanguage.collectAsState("")
                    val pages by engine.pagesProgress.collectAsState()
                    val improve by translation.improveEnglish.collectAsState(null)
                    Column {
                        ReaderTranslationLine(
                            status = status,
                            ownTranslation = own,
                            targetLanguage = target,
                            onPickLanguage = translation::setTargetLanguage,
                            onShowOriginal = { translation.setOwn(false) },
                            onTranslate = { askTranslate?.invoke(true) },
                            onRetry = translation::retry,
                            onAsk = { askTranslate?.invoke(false) },
                            improveEnglish = improve,
                            onImproveEnglish = translation::setImproveEnglish,
                        )
                        ReaderChaptersLeft(translation)
                        pages?.let { ReaderTranslationStrip(it, labelled = true) }
                    }
                }
            },
            autoScrollActive = autoScrollActive,
            onClickAutoScroll = engine::toggleAutoScroll,
            bionicActive = bionicActive,
            onClickBionic = engine.bionicReading?.let { bionic -> { bionic.toggle() } },
            onClickReadAloud = readAloud?.let { { it.toggleControls() } },
            onLongClickReadAloud = { readAloud?.stop() },
            readAloudControlsVisible = readAloudState.controlsVisible,
            readAloudPlaying = readAloudState.playback == TtsPlayback.Playing,
            sleepTimerActive = readAloudState.sleepTimer != SleepTimer.Off,
            onReadFromHere = { readAloud?.readFromHere() },
            onPreviousParagraph = { readAloud?.previousParagraph() },
            onPlayPause = {
                if (readAloudState.playback == TtsPlayback.Playing) readAloud?.pause() else readAloud?.play()
            },
            onNextParagraph = { readAloud?.nextParagraph() },
            onClickSleepTimer = { readAloud?.let { engine.openDialog(ReaderDialog.SleepTimerSelect(it)) } },
            readoutHeight = readoutHeight, // RK
            onCoverChanged = ::coverText,
            firstOpen = firstOpen,
            // RK <--
        )
    }

    /**
     * Sets the visibility of the menu according to [visible].
     */
    private fun setMenuVisibility(visible: Boolean) {
        viewModel.showMenus(visible)
        engine.setMenuVisible(visible) // RK: auto-scroll pauses under the chrome
        // RK: fullscreen is the open session's own setting, as the inset pair below is.
        if (visible) {
            windowInsetsController.show(WindowInsetsCompat.Type.systemBars())
        } else if (engine.provider.fullscreen.get()) {
            windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    // RK --> The saved renderer choice survives a transient failure and a process restart.
    internal var useWebGpu = false
        private set

    internal fun onGpuUnavailable() {
        if (!useWebGpu || isFinishing || isDestroyed) return
        useWebGpu = false
        viewModel.onGpuFallback()
        updateViewer()
        viewModel.state.value.viewerChapters?.let(::setChapters)
    }
    // RK <--

    /**
     * Called from the presenter when a manga is ready. Used to instantiate the appropriate viewer.
     */
    private fun updateViewer() {
        // RK: built through the provider, so this line stays the same once a second content type has
        // one; the engine owns the swap, including destroying the outgoing viewport.
        val newViewport = engine.provider.createViewport(this)
        engine.installViewport(newViewport)
        viewModel.rendererInstalled(useWebGpu) // RK
        // RK --> manga's zones. Here rather than in onCreate, so a novel session never builds this model.
        settingsViewModel.setViewerReadingMode(
            ReadingMode.fromPreference(viewModel.getMangaReadingMode()),
            (newViewport as? MangaViewport)?.viewer is WebGpuViewer,
        )
        if (navigationOverlayJob == null) {
            val forceNavigationOverlay = settingsViewModel.takeNavigationOverlayForNewUser()
            navigationOverlayJob = settingsViewModel.navigation
                .filterNotNull()
                .onEach { navigation ->
                    val showOnStart = forceNavigationOverlay || settingsViewModel.general.value.navigationOverlayOnStart
                    navigationOverlayState.setNavigation(navigation, showOnStart)
                }
                .launchIn(lifecycleScope)
        }
        // RK <--

        if (window.sharedElementEnterTransition is MaterialContainerTransform) {
            // Wait until transition is complete to avoid crash on API 26
            window.sharedElementEnterTransition.doOnEnd {
                setOrientation(viewModel.getMangaOrientation())
            }
        } else {
            setOrientation(viewModel.getMangaOrientation())
        }

        // RK: the session's own fullscreen and cutout pair.
        updateViewerInset(engine.provider.fullscreen.get(), engine.provider.drawUnderCutout.get())

        // RK --> auto-webtoon overrode the default, so say why. Deliberately not gated on
        // showReadingMode: muting the routine "here's your mode" readout shouldn't also mute the
        // one notice that explains an override the user didn't ask for. Only when it actually
        // changed something: for a reader whose default is already webtoon it overrides nothing,
        // and announcing one would be a lie on every long-strip series they open.
        val autoWebtoonMode = viewModel.autoWebtoonMode()
        if (autoWebtoonMode != null && autoWebtoonMode != readerPreferences.defaultReadingMode.get()) {
            readingModeToast?.cancel()
            readingModeToast = toast(MR.strings.auto_webtoon_snack)
        } else if (readerPreferences.showReadingMode.get()) {
            // RK <--
            showReadingModeToast(viewModel.getMangaReadingMode())
        }

        // RK: the initial loading spinner is drawn off the engine's isFirstOpen (ReaderContent)

        startPostponedEnterTransition()
    }

    private fun navigateUp() {
        if (isTaskRoot) {
            openEntryScreen() // RK: the open entry's details, whichever content type
            finish()
        } else {
            onBackPressedDispatcher.onBackPressed()
        }
    }

    // RK --> the app bar's title opens the entry's own details page, which the session addresses.
    // Upstream's openMangaScreen moved into MangaReaderProvider.detailsIntent.
    private fun openEntryScreen() {
        engine.provider.detailsIntent(this)?.let(::startActivity)
    }
    // RK <--

    // RK --> the URL and the browser are the session's answers, so a novel opens its own chapter page, where
    // a source that takes pages can save the chapter's text.
    private fun openChapterInWebView(url: String?, chapterId: Long) {
        val target = url ?: return
        val title = engine.chrome.value.entryTitle
        lifecycleScope.launch {
            startActivity(engine.provider.chapterWebViewIntent(this@ReaderActivity, target, title, chapterId))
        }
    }

    private fun openChapterInBrowser(url: String?) {
        url?.let { openInBrowser(it.toUri(), forceDefaultBrowser = false) }
    }

    private fun shareChapter(url: String?) {
        url?.let { startActivityOrToast(it.toUri().toShareIntent(this, type = "text/plain")) }
    }
    // RK <--

    private fun showReadingModeToast(mode: Int) {
        try {
            showReadingModeToast(ReadingMode.fromPreference(mode).stringRes) // RK
        } catch (_: ArrayIndexOutOfBoundsException) {
            logcat(LogPriority.ERROR) { "Unknown reading mode: $mode" }
        }
    }

    // RK --> the one reading-mode notice, which a novel session shows by its own mode's name.
    internal fun showReadingModeToast(name: StringResource) {
        readingModeToast?.cancel()
        readingModeToast = toast(name)
    }
    // RK <--

    /**
     * Called from the presenter whenever a new [viewerChapters] have been set. It delegates the
     * method to the current viewer, but also set the subtitle on the toolbar, and
     * hides or disables the reader prev/next buttons if there's a prev or next chapter
     */
    @SuppressLint("RestrictedApi") // RK
    private fun setChapters(viewerChapters: ViewerChapters) {
        // RK: ViewerChapters belongs to the manga viewport.
        (engine.viewport.value as? MangaViewport)?.setChapters(viewerChapters)
    }

    /**
     * Called from the presenter if the initial load couldn't load the pages of the chapter.
     */
    private fun setInitialChapterError(error: Throwable) {
        logFailure(error) { "Initial chapter load failed" } // RK
        // RK: reported through the engine's failure dialog, which offers Retry and the chapter's page;
        // its Cancel closes the reader, as this finish did.
    }

    /**
     * Called from the viewer whenever a [page] is marked as active. It updates the values of the
     * bottom menu and delegates the change to the presenter.
     */
    fun onPageSelected(page: ReaderPage) {
        viewModel.onPageSelected(page)
    }

    /**
     * Called from the viewer whenever a [page] is long clicked. A bottom sheet with a list of
     * actions to perform is shown.
     */
    fun onPageLongTap(page: ReaderPage) {
        // RK: the engine's dialog, over the actions the manga provider answers for this page
        engine.openDialog(ReaderDialog.PageActions(mangaProvider.pageActions(page)))
    }

    /**
     * Called from the viewer when the given [chapter] should be preloaded. It should be called when
     * the viewer is reaching the beginning or end of a chapter or the transition page is active.
     */
    fun requestPreloadChapter(chapter: ReaderChapter, userAsked: Boolean = false) { // RK: true from a Retry tap
        lifecycleScope.launchIO { viewModel.preload(chapter, userAsked) } // RK
    }

    /**
     * Called from the viewer to toggle the visibility of the menu. It's implemented on the
     * viewer because each one implements its own touch and key events.
     */
    fun toggleMenu() {
        setMenuVisibility(!viewModel.state.value.menuVisible)
    }

    // RK: for a novel viewport, which yields the volume keys to the system while the menu is up, as
    // PagerViewer and WebtoonViewer do by reading this model directly.
    val isMenuVisible: Boolean
        get() = viewModel.state.value.menuVisible

    /**
     * Called from the viewer to show the menu.
     */
    fun showMenu() {
        if (!viewModel.state.value.menuVisible) {
            setMenuVisibility(true)
        }
    }

    /**
     * Called from the viewer to hide the menu.
     */
    fun hideMenu() {
        if (viewModel.state.value.menuVisible) {
            setMenuVisibility(false)
        }
    }

    /**
     * Called from the presenter when a page is ready to be shared. It shows Android's default
     * sharing tool.
     */
    private fun onShareImageResult(uri: Uri, page: ReaderPage) {
        val manga = viewModel.manga ?: return
        val chapter = page.chapter.chapter

        val intent = uri.toShareIntent(
            context = applicationContext,
            message = stringResource(MR.strings.share_page_info, manga.title, chapter.name, page.number),
        )
        startActivityOrToast(intent)
    }

    private fun onCopyImageResult(uri: Uri) {
        copyPictureToClipboard(uri) // RK: the one copy a novel chapter's picture runs too
    }

    /**
     * Called from the presenter when a page is saved or fails. It shows a message or logs the
     * event depending on the [result].
     */
    private fun onSaveImageResult(result: ReaderViewModel.SaveImageResult) {
        when (result) {
            is ReaderViewModel.SaveImageResult.Success -> {
                toast(MR.strings.picture_saved)
            }
            is ReaderViewModel.SaveImageResult.Error -> {
                logFailure(result.error) { "Page save failed" } // RK
            }
        }
    }

    /**
     * Called from the presenter when a page is set as cover or fails. It shows a different message
     * depending on the [result].
     */
    private fun onSetAsCoverResult(result: ReaderViewModel.SetAsCoverResult) {
        toast(setAsCoverMessage(result)) // RK: the answers a novel chapter picture's Set as cover gives too
    }

    /**
     * Forces the user preferred [orientation] on the activity.
     */
    // RK: internal, so a session that installs its own viewport applies the orientation it resolves.
    internal fun setOrientation(orientation: Int) {
        val newOrientation = ReaderOrientation.fromPreference(orientation)
        if (newOrientation.flag != requestedOrientation) {
            requestedOrientation = newOrientation.flag
        }
    }

    // RK --> upstream moved these into its model; the host keeps them per session, see upstream-sync.md

    /**
     * Updates viewer inset depending on fullscreen reader preferences.
     */
    private fun updateViewerInset(fullscreen: Boolean, drawUnderCutout: Boolean) {
        // RK: drawn by ReaderContent, which pads the viewport by these
        viewerInsets = when {
            !fullscreen -> ViewerInsets.SYSTEM_BARS
            !drawUnderCutout -> ViewerInsets.CUTOUT
            else -> ViewerInsets.NONE
        }
    }

    /**
     * Class that handles the user preferences of the reader.
     */
    private inner class ReaderConfig {

        /*
         * Initializes the reader subscriptions.
         */
        init {
            // RK: the session's own page colour, since a novel's theme is not manga's reader theme.
            engine.provider.pageBackground(this@ReaderActivity)
                .onEach { pageBackgroundColor = it }
                .launchIn(lifecycleScope)

            // RK: off the engine, since each content type keeps its own flag and either can flip it
            // from the bar, and auto-scroll holds the screen on while it runs.
            engine.holdsScreenOn
                .onEach(::setKeepScreenOn)
                .launchIn(lifecycleScope)

            // brightness, grayscale and invert are the open session's own values, as the overlay is.
            engine.provider.displayFilters.brightness()
                .onEach(::setCustomBrightnessValue)
                .launchIn(lifecycleScope)

            engine.provider.displayFilters.pageColorAdjust()
                .onEach(::setLayerPaint)
                .launchIn(lifecycleScope)

            // RK: the session's own fullscreen and cutout pair.
            combine(
                engine.provider.fullscreen.changes(),
                engine.provider.drawUnderCutout.changes(),
            ) { fullscreen, drawUnderCutout -> fullscreen to drawUnderCutout }
                .onEach { (fullscreen, drawUnderCutout) ->
                    updateViewerInset(fullscreen, drawUnderCutout)
                }
                .launchIn(lifecycleScope)
        }

        /**
         * Sets the keep screen on mode according to [enabled].
         */
        private fun setKeepScreenOn(enabled: Boolean) {
            if (enabled) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        /**
         * Sets the brightness of the screen. Range is [-75, 100].
         * From -75 to -1 a semi-transparent black view is overlaid with the minimum brightness.
         * From 1 to 100 it sets that value as brightness.
         * 0 sets system brightness and hides the overlay.
         */
        private fun setCustomBrightnessValue(value: Int) {
            // Calculate and set reader brightness.
            val readerBrightness = when {
                value > 0 -> {
                    value / 100f
                }
                value < 0 -> {
                    0.01f
                }
                else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
            window.attributes = window.attributes.apply { screenBrightness = readerBrightness }

            viewModel.setBrightnessOverlayValue(value)
        }
        private fun setLayerPaint(adjust: PageColorAdjust) {
            pageColorAdjust = adjust
            pageColorFilter = adjust.colorFilter()
        }
    }
    // RK <--
}

// RK: which window insets pad the viewport
private enum class ViewerInsets { SYSTEM_BARS, CUTOUT, NONE }

// RK: viewerColorFilter is PageColorAdjust.colorFilter, which adds contrast and the high quality renderer's table
