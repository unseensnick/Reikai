package eu.kanade.tachiyomi.ui.main

import android.animation.ValueAnimator
import android.app.SearchManager
import android.app.assist.AssistContent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.animation.doOnEnd
import androidx.core.net.toUri
import androidx.core.splashscreen.SplashScreen
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.util.Consumer
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.interpolator.view.animation.LinearOutSlowInInterpolator
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.runtime.result.LocalResultEventBus
import androidx.navigation3.runtime.result.ResultEventBus
import androidx.navigation3.runtime.result.rememberResultEventBusNavEntryDecorator
import dev.zacsweers.metro.HasMemberInjections
import dev.zacsweers.metro.Inject
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.presentation.components.AppStateBanners
import eu.kanade.presentation.components.DownloadedOnlyBannerBackgroundColor
import eu.kanade.presentation.components.IncognitoModeBannerBackgroundColor
import eu.kanade.presentation.components.IndexingBannerBackgroundColor
import eu.kanade.presentation.more.AppMigratingScreen
import eu.kanade.presentation.more.settings.screen.openSettings
import eu.kanade.tachiyomi.data.coil.MangaCoverMetadata
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.ui.home.TabEvent
import eu.kanade.tachiyomi.util.system.dpToPx
import eu.kanade.tachiyomi.util.system.isBenchmarkBuildType
import eu.kanade.tachiyomi.util.system.isNavigationBarNeedsScrim
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.system.updaterEnabled
import eu.kanade.tachiyomi.util.view.setComposeContent
import exh.debug.DebugModeOverlay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.core.metro.metroGraph
import mihon.core.migration.Migrator
import mihon.core.navigation.AssistContentManager
import mihon.core.navigation.DeepLinkRoute
import mihon.core.navigation.ExtensionStoresRoute
import mihon.core.navigation.HomeRoute
import mihon.core.navigation.LocalAssistContentManager
import mihon.core.navigation.LocalNavigator
import mihon.core.navigation.Navigator
import mihon.core.navigation.NavigatorDisplay
import mihon.core.navigation.NewUpdateRoute
import mihon.core.navigation.OnboardingRoute
import mihon.core.navigation.RestoreBackupRoute
import mihon.core.navigation.appEntries
import mihon.core.navigation.predictiveBackPop
import mihon.core.navigation.rememberNavigator
import mihon.core.navigation.rememberOverlaySheetSceneStrategy
import mihon.core.navigation.rememberPredictiveBackNavEntryDecorator
import mihon.core.navigation.rememberTwoPaneSettingsSceneStrategy
import mihon.data.cache.ChapterCache
import mihon.domain.database.repository.DatabaseRepository
import mihon.icons.materialsymbols.automirroredrounded.OpenInNew
import mihon.presentation.core.util.isTabletUi
import reikai.data.recovery.RecoveryStartup
import reikai.data.recovery.targetsCurrentLibrary
import reikai.data.task.AppTaskProgress
import reikai.data.task.BannerShown
import reikai.data.task.banner
import reikai.domain.chapter.RecoveryOptions
import reikai.domain.entry.EntryId
import reikai.domain.library.ContentType
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.source.SourceKey
import reikai.domain.task.TaskBannerPreferences
import reikai.navigation.reikaiEntries
import reikai.navigation.shownRoute
import reikai.novel.download.NovelDownloadCache
import reikai.presentation.browse.closesWhenIncognitoEnds
import reikai.presentation.browse.globalsearch.searchIntentRoute
import reikai.presentation.browse.incognitoSource
import reikai.presentation.browse.repos.ExtensionStoreDeepLinkEvent
import reikai.presentation.chapter.UnavailableChaptersRoute
import reikai.presentation.components.LocalShownContent
import reikai.presentation.details.ACTION_OPEN_LINK_DETAILS // RK
import reikai.presentation.details.detailsRoute // RK
import reikai.presentation.details.legacyNovelToOpen
import reikai.presentation.details.novelToOpen
import reikai.presentation.details.readerReturn // RK
import reikai.presentation.library.updateerror.UpdateErrorsRoute
import reikai.presentation.local.importFiles
import reikai.presentation.local.importedFiles
import reikai.presentation.navigation.retainAppResultEventBus
import reikai.presentation.reader.readEntryId // RK
import reikai.presentation.translate.TranslationQueueRoute
import reikai.util.LaunchIntent
import reikai.util.isHandedOver
import reikai.util.isLauncherIntent
import reikai.util.markHandedOver
import reikai.util.toOwnTask
import soup.compose.material.motion.animation.materialSharedAxisX
import soup.compose.material.motion.animation.rememberSlideDistance
import tachiyomi.core.common.Constants
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.release.interactor.GetApplicationRelease
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.util.collectAsState
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.times

@HasMemberInjections // RK: open for reikai.util.MainActivityTarget, which Metro needs told
open class MainActivity : BaseActivity() { // RK

    private val graph: AppGraph by lazy { metroGraph() }

    @Inject private lateinit var libraryPreferences: LibraryPreferences

    @Inject private lateinit var reikaiLibraryPreferences: ReikaiLibraryPreferences // RK

    // RK: moved up from the end of upstream's field list, unchanged
    @Inject private lateinit var extensionManager: ExtensionManager

    @Inject private lateinit var preferences: BasePreferences

    @Inject private lateinit var downloadCache: DownloadCache

    // RK: the novel index's first scan shows the same indexing banner
    @Inject private lateinit var novelDownloadCache: NovelDownloadCache

    // RK -->
    @Inject private lateinit var appTaskProgress: AppTaskProgress

    @Inject private lateinit var taskBannerPreferences: TaskBannerPreferences
    // RK <--

    // RK: a novel shortcut opens only a novel saved here
    @Inject private lateinit var novelRepository: NovelRepository

    @Inject private lateinit var chapterCache: ChapterCache

    @Inject private lateinit var databaseRepository: DatabaseRepository

    private val isAppMigrating = MutableStateFlow(Migrator.isRunning)

    @Inject private lateinit var getIncognitoState: GetIncognitoState

    // RK: cover-based theming; persisted on pause below
    @Inject private lateinit var mangaCoverMetadata: MangaCoverMetadata

    // To be checked by splash screen. If true then splash screen will be removed.
    var ready = false

    private var navigator: Navigator? = null

    private lateinit var launchIntent: LaunchIntent // RK

    private val assistContentManager = AssistContentManager()

    init {
        registerSecureActivity(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // RK: a launch lasts until its intent was acted on, since the library can open after a rotation
        launchIntent = LaunchIntent(savedInstanceState)

        // Prevent splash screen showing up on configuration changes
        val splashScreen = if (savedInstanceState == null) installSplashScreen() else null

        super.onCreate(savedInstanceState)
        // RK -->
        RecoveryStartup.openWhenReady(this, savedInstanceState) { openLibrary(launchIntent.isLaunch, splashScreen) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        launchIntent.save(outState)
    }

    // Kept as the activity's own until acted on: Android hands a restored activity the intent that reopened it before
    // anything composes to listen for it. Opening the app again asks for nothing, so it replaces none.
    override fun onNewIntent(intent: Intent) {
        if (!intent.isLauncherIntent()) {
            // The mark that keeps this screen in the task it was opened into, read again when it is recreated
            setIntent(if (this.intent.isHandedOver()) Intent(intent).markHandedOver() else intent)
            launchIntent.arrived()
        }
        super.onNewIntent(intent)
    }

    private fun openLibrary(isLaunch: Boolean, splashScreen: SplashScreen?) {
        graph.inject(this)
        isAppMigrating.value = Migrator.isRunning
        // RK <--

        lifecycleScope.launch {
            Migrator.awaitAndRelease()
            isAppMigrating.value = false
        }
        // Uncaught on purpose: a failed database migration otherwise leaves the migrating screen up for good,
        // while the crash screen tells what went wrong and lets the logs be shared
        lifecycleScope.launch { databaseRepository.awaitOpen() }

        // Do not let the launcher create a new activity http://stackoverflow.com/questions/16283079
        // RK --> a file or link opened from another app is handed to the app's own task with its read grant,
        // rather than running a second copy of the app in the sender's
        if (!isTaskRoot && !intent.isHandedOver()) {
            // Finished first: a single-top start goes to this very screen while it is still the top one.
            finish()
            if (!intent.isLauncherIntent()) startActivity(intent.toOwnTask())
            return
        }
        // RK <--

        setComposeContent {
            val appMigrating by isAppMigrating.collectAsState()
            val databaseMigrating by databaseRepository.isMigrating.collectAsState()
            val migrating = appMigrating || databaseMigrating
            var migratingSince by remember { mutableStateOf(if (migrating) TimeSource.Monotonic.markNow() else null) }
            LaunchedEffect(migrating) {
                val since = migratingSince
                if (migrating) {
                    if (since == null) migratingSince = TimeSource.Monotonic.markNow()
                } else if (since != null) {
                    // A migration that finishes right away would otherwise only flash the screen
                    delay(MIGRATING_SCREEN_MIN_DURATION - since.elapsedNow())
                    migratingSince = null
                }
            }
            if (migrating || migratingSince != null) {
                AppMigratingScreen()
                // Release the splash screen so the reason for the wait shows
                LaunchedEffect(Unit) { ready = true }
                return@setComposeContent
            }

            val context = LocalContext.current

            var incognito by remember { mutableStateOf(false) }
            val downloadOnly by preferences.downloadedOnly.collectAsState()
            val mangaIndexing by downloadCache.isInitializing.collectAsState() // RK
            val novelIndexing by novelDownloadCache.isInitializing.collectAsState() // RK
            val indexing = mangaIndexing || novelIndexing // RK
            // RK --> a running library update, restore, extension update or translation, on the indexing banner
            val task by remember {
                appTaskProgress.banner(
                    combine(
                        taskBannerPreferences.showUpdating.changes(),
                        taskBannerPreferences.showRestoring.changes(),
                        taskBannerPreferences.showUpdatingExtensions.changes(),
                        taskBannerPreferences.showTranslating.changes(),
                        ::BannerShown,
                    ),
                )
            }.collectAsState(initial = null)
            // RK <--

            val isSystemInDarkTheme = isSystemInDarkTheme()
            val statusBarBackgroundColor = when {
                indexing || task != null -> IndexingBannerBackgroundColor // RK
                downloadOnly -> DownloadedOnlyBannerBackgroundColor
                incognito -> IncognitoModeBannerBackgroundColor
                else -> MaterialTheme.colorScheme.surface
            }
            LaunchedEffect(isSystemInDarkTheme, statusBarBackgroundColor) {
                // Draw edge-to-edge and set system bars color to transparent
                val lightStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.BLACK)
                val darkStyle = SystemBarStyle.dark(Color.TRANSPARENT)
                enableEdgeToEdge(
                    statusBarStyle = if (statusBarBackgroundColor.luminance() > 0.5) lightStyle else darkStyle,
                    navigationBarStyle = if (isSystemInDarkTheme) darkStyle else lightStyle,
                )
            }

            val shownContent by reikaiLibraryPreferences.shownContent.collectAsState() // RK
            // RK: retained rather than remembered, so a result sent just before a rotation still arrives
            val resultEventBus = retainAppResultEventBus()

            val navigator = rememberNavigator(HomeRoute)
            val twoPaneStrategy = rememberTwoPaneSettingsSceneStrategy<NavKey>()
            val overlaySheetSceneStrategy = rememberOverlaySheetSceneStrategy<NavKey>()
            val resultEventBusNavEntryDecorator = rememberResultEventBusNavEntryDecorator<NavKey>(
                resultEventBus = resultEventBus,
            )

            CompositionLocalProvider(
                LocalNavigator provides navigator,
                LocalAssistContentManager provides assistContentManager,
                LocalResultEventBus provides resultEventBus, // RK: the retained bus, for code outside an entry
            ) {
                LaunchedEffect(navigator) {
                    this@MainActivity.navigator = navigator

                    // RK: the start screen is set by HandleIntents
                    if (isLaunch) {
                        // Reset Incognito Mode on relaunch
                        preferences.incognitoMode.set(false)
                    }
                }

                val currentRoute = navigator.current
                LaunchedEffect(currentRoute) {
                    // RK: keyed by SourceKey, so a novel catalogue shows its own per-source incognito too.
                    val source: SourceKey? = currentRoute.incognitoSource()
                    getIncognitoState.subscribe(source)
                        .collectLatest { incognito = it }
                }

                val scaffoldInsets = WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal)
                Scaffold(
                    topBar = {
                        AppStateBanners(
                            downloadedOnlyMode = downloadOnly,
                            incognitoMode = incognito,
                            indexing = indexing,
                            task = task, // RK
                            modifier = Modifier.windowInsetsPadding(scaffoldInsets),
                        )
                    },
                    contentWindowInsets = scaffoldInsets,
                ) { contentPadding ->
                    // Consume insets already used by app state banners
                    Box {
                        // RK: the Show setting, for the chips and type labels on every screen
                        CompositionLocalProvider(LocalShownContent provides shownContent) {
                            val slideDistance = rememberSlideDistance()
                            NavigatorDisplay(
                                navigator = navigator,
                                sceneStrategies = listOf(twoPaneStrategy, overlaySheetSceneStrategy),
                                transitionSpec = { materialSharedAxisX(forward = true, slideDistance = slideDistance) },
                                // RK: wrapped, since the Show provider nests it one level deeper than upstream's
                                popTransitionSpec = {
                                    materialSharedAxisX(forward = false, slideDistance = slideDistance)
                                },
                                predictivePopTransitionSpec = { predictiveBackPop() },
                                entryDecorators = listOf(
                                    rememberSaveableStateHolderNavEntryDecorator(),
                                    rememberViewModelStoreNavEntryDecorator(),
                                    resultEventBusNavEntryDecorator,
                                    rememberPredictiveBackNavEntryDecorator(navigator),
                                ),
                                entryProvider = entryProvider {
                                    appEntries()
                                    reikaiEntries() // RK
                                },
                                modifier = Modifier
                                    .padding(contentPadding)
                                    .consumeWindowInsets(contentPadding),
                            )
                        } // RK

                        // Draw navigation bar scrim when needed
                        if (remember { isNavigationBarNeedsScrim() }) {
                            Spacer(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .windowInsetsBottomHeight(WindowInsets.navigationBars)
                                    .alpha(0.8f)
                                    .background(MaterialTheme.colorScheme.surfaceContainer),
                            )
                        }
                    }
                }

                // Pop source-related routes when incognito mode is turned off
                LaunchedEffect(Unit) {
                    preferences.incognitoMode.changes()
                        .drop(1)
                        .filter { !it }
                        .onEach {
                            // RK: one rule for the catalogue and both details pages, read under the track sheet
                            if (navigator.shownRoute.closesWhenIncognitoEnds()) {
                                navigator.popToRoot()
                            }
                        }
                        .launchIn(this)
                }

                val launchHandled = remember { CompletableDeferred<Unit>() } // RK
                HandleIntents(
                    launchHandled = launchHandled,
                    navigator = navigator,
                    resultEventBus = resultEventBus,
                )

                if (!isBenchmarkBuildType) {
                    if (isLaunch) CheckForUpdates()
                    ShowOnboarding(launchHandled) // RK
                    // RK: Reikai does not run Mihon's donation campaign.
                }
            }

            DebugModeOverlay() // RK: the debug menu's overlay, over every screen
        }

        val startTime = System.currentTimeMillis()
        splashScreen?.setKeepOnScreenCondition {
            val elapsed = System.currentTimeMillis() - startTime
            elapsed <= SPLASH_MIN_DURATION || (!ready && elapsed <= SPLASH_MAX_DURATION)
        }
        setSplashScreenExitAnimation(splashScreen)

        if (isLaunch && libraryPreferences.autoClearChapterCache.get()) {
            lifecycleScope.launch { chapterCache.clear() }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Setting the attributes again after the window is added clears
        // PRIVATE_FLAG_APP_PROGRESS_GENERATION_ALLOWED. Android sets it on every activity window to
        // tell SystemUI that the app works out back gesture progress from its own touches, so
        // SystemUI sends none.
        //
        // On ColorOS 17 the app can't do that. ColorOS keeps touches at the screen edges for its
        // own gesture detection, so neither side produces any progress and the predictive back
        // animation doesn't follow the finger. With the flag gone, SystemUI tracks the finger and
        // sends the progress itself.
        window.attributes = window.attributes
    }

    override fun onProvideAssistContent(outContent: AssistContent) {
        super.onProvideAssistContent(outContent)
        val navigator = navigator ?: return
        val route = navigator.shownRoute // RK: the page under the track sheet answers
        assistContentManager.urlFor(route, navigator.routes)?.let { outContent.webUri = it.toUri() }
    }

    override fun reportFullyDrawn() {
        try {
            super.reportFullyDrawn()
        } catch (e: SecurityException) {
            // Some Samsung Android 9 to 11 builds deny the platform's fully drawn broadcast
            // and the report only feeds startup metrics, so it shouldn't crash the app
            logcat(LogPriority.WARN, e)
        }
    }

    // RK: persist cover-based theming colors
    override fun onPause() {
        super.onPause()
        // RK: no graph on a recovery redirect
        if (::mangaCoverMetadata.isInitialized) {
            val _ = mangaCoverMetadata.savePrefs()
        }
    }

    @Composable
    private fun HandleIntents(
        launchHandled: CompletableDeferred<Unit>,
        navigator: Navigator,
        resultEventBus: ResultEventBus,
    ) {
        // RK --> one at a time, since the import check suspends and a newer intent would cancel the one before it. Each
        // counts as handled only once acted on, so a rotation meanwhile has the recreated screen act on it.
        LaunchedEffect(Unit) {
            val arrivals = Channel<Intent>(Channel.UNLIMITED)
            val consumer = Consumer<Intent> { if (!it.isLauncherIntent()) arrivals.trySend(it) }
            addOnNewIntentListener(consumer)
            launchIntent.isListening = true
            try {
                if (launchIntent.isWaiting) {
                    handleIntentAction(intent, navigator, resultEventBus)
                    launchIntent.handled()
                }
                launchHandled.complete(Unit)
                for (arrival in arrivals) {
                    // Acted on sooner, it would take the onboarding away
                    if (!isBenchmarkBuildType) preferences.shownOnboardingFlow.changes().first { it }
                    handleIntentAction(arrival, navigator, resultEventBus)
                    launchIntent.handled()
                }
            } finally {
                launchIntent.isListening = false
                removeOnNewIntentListener(consumer)
            }
        }
        // RK <--
    }

    @Composable
    private fun CheckForUpdates() {
        val context = LocalContext.current
        val navigator = LocalNavigator.current

        // App updates
        LaunchedEffect(Unit) {
            if (!updaterEnabled) return@LaunchedEffect
            var lastCheck: Long? = null
            // The app can stay open for days now, so a cold start alone rarely checks.
            // Elapsed realtime keeps counting while the device sleeps, unlike the monotonic clock.
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    lastCheck?.let {
                        delay(it + APP_UPDATE_CHECK_INTERVAL.inWholeMilliseconds - SystemClock.elapsedRealtime())
                    }
                    lastCheck = SystemClock.elapsedRealtime()
                    try {
                        val result = graph.updateChecker.checkForUpdate() // RK: the activity's graph
                        if (
                            result is GetApplicationRelease.Result.NewUpdate &&
                            result.release.version != preferences.skippedAppUpdate.get() &&
                            navigator.routes.none { it is NewUpdateRoute }
                        ) {
                            val updateRoute = NewUpdateRoute(
                                versionName = result.release.version,
                                changelogInfo = result.release.info,
                                releaseLink = result.release.releaseLink,
                                downloadLink = result.release.downloadLink,
                            )
                            navigator.push(updateRoute)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logcat(LogPriority.ERROR, e)
                    }
                }
            }
        }

        // Extensions updates
        LaunchedEffect(Unit) {
            try {
                extensionManager.checkForUpdates()
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e)
            }
            // RK: plugin updates feed the same Browse badge, so they refresh at launch too
            graph.lnPluginUpdateChecker.runIfStale()
        }
    }

    @Composable
    private fun ShowOnboarding(launchHandled: CompletableDeferred<Unit>) { // RK: launchHandled
        val navigator = LocalNavigator.current

        LaunchedEffect(Unit) {
            launchHandled.await() // RK: over the screen a shared file opens, which would otherwise replace it
            if (!preferences.shownOnboardingFlow.get() && OnboardingRoute !in navigator.routes) {
                navigator.push(OnboardingRoute)
            }
        }
    }

    /**
     * Sets custom splash screen exit animation on devices prior to Android 12.
     *
     * When custom animation is used, status and navigation bar color will be set to transparent and will be restored
     * after the animation is finished.
     */
    @Suppress("Deprecation")
    private fun setSplashScreenExitAnimation(splashScreen: SplashScreen?) {
        val root = findViewById<View>(android.R.id.content)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && splashScreen != null) {
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT

            splashScreen.setOnExitAnimationListener { splashProvider ->
                // For some reason the SplashScreen applies (incorrect) Y translation to the iconView
                splashProvider.iconView.translationY = 0F

                val activityAnim = ValueAnimator.ofFloat(1F, 0F).apply {
                    interpolator = LinearOutSlowInInterpolator()
                    duration = SPLASH_EXIT_ANIM_DURATION
                    addUpdateListener { va ->
                        val value = va.animatedValue as Float
                        root.translationY = value * 16.dpToPx
                    }
                }

                val splashAnim = ValueAnimator.ofFloat(1F, 0F).apply {
                    interpolator = FastOutSlowInInterpolator()
                    duration = SPLASH_EXIT_ANIM_DURATION
                    addUpdateListener { va ->
                        val value = va.animatedValue as Float
                        splashProvider.view.alpha = value
                    }
                    doOnEnd {
                        splashProvider.remove()
                    }
                }

                activityAnim.start()
                splashAnim.start()
            }
        }
    }

    // RK: suspend, so the import check queries the providers off Main
    @IgnorableReturnValue
    private suspend fun handleIntentAction(
        intent: Intent,
        navigator: Navigator,
        resultEventBus: ResultEventBus,
    ): Boolean {
        if (!intent.targetsCurrentLibrary()) return false // RK: notification from a replaced database
        val notificationId = intent.getIntExtra("notificationId", -1)
        if (notificationId > -1) {
            NotificationReceiver.dismissNotification(
                applicationContext,
                notificationId,
                intent.getIntExtra("groupId", 0),
                intent.getStringExtra("notificationTag"), // RK: a novel's notices post under a tag
            )
        }

        // RK --> a book or comic archive opened with or shared to the app goes to the import screen, joining
        // the picks of one already open rather than replacing it
        val imported = importedFiles(intent, contentResolver)
        if (imported.isNotEmpty()) {
            navigator.importFiles(imported, resultEventBus)
            ready = true
            return true
        }
        // RK <--

        // RK --> Reader links use the same source details route as external links.
        if (intent.action == ACTION_OPEN_LINK_DETAILS) {
            val entry = intent.readEntryId() ?: return false
            navigator.push(entry.detailsRoute(fromSource = true, readerReturn = intent.readerReturn()))
            ready = true
            return true
        }
        // RK <--

        val tabToOpen = when (intent.action) {
            Constants.SHORTCUT_LIBRARY -> TabEvent.Library()
            Constants.SHORTCUT_MANGA -> {
                val idToOpen = intent.extras?.getLong(Constants.MANGA_EXTRA) ?: return false
                navigator.popToRoot()
                TabEvent.Library(EntryId.Manga(idToOpen)) // RK
            }
            // RK: open a novel's details over the library as a manga's are; an older build's intent names
            //     the novel by source and url, so only that one is looked up first, read only, before the
            //     splash goes. One with no saved row has no id to open the not-found page by, so it says so.
            Constants.SHORTCUT_NOVEL -> (intent.novelToOpen() ?: intent.legacyNovelToOpen(novelRepository))?.let {
                navigator.popToRoot()
                TabEvent.Library(it)
            } ?: run {
                toast(MR.strings.details_not_found)
                null
            }
            // RK: open the Update errors screen from a failed-update notification, on the type that
            //     failed. The extra is untrusted, so an unknown name falls back to showing everything.
            Constants.SHORTCUT_UPDATE_ERRORS -> {
                val contentType = intent.getStringExtra(Constants.CONTENT_TYPE_EXTRA)
                    ?.let { name -> ContentType.entries.firstOrNull { it.name == name } }
                    ?: ContentType.ALL
                navigator.replaceAll(UpdateErrorsRoute(contentType))
                null
            }
            // RK: open the translation queue from the notification about chapters it could not translate
            Constants.SHORTCUT_TRANSLATION_QUEUE -> {
                navigator.replaceAll(TranslationQueueRoute)
                null
            }
            // RK: notification taps only open the review list. No chapter ids or actions from the intent.
            RecoveryOptions.OPEN_RECOVERY -> {
                navigator.replaceAll(UnavailableChaptersRoute())
                null
            }
            Constants.SHORTCUT_UPDATES -> TabEvent.Updates
            Constants.SHORTCUT_HISTORY -> TabEvent.History
            Constants.SHORTCUT_SOURCES -> TabEvent.Browse(false)
            Constants.SHORTCUT_EXTENSIONS -> TabEvent.Browse(true)
            Constants.SHORTCUT_DOWNLOADS -> {
                navigator.popToRoot()
                TabEvent.More(toDownloads = true)
            }
            Intent.ACTION_APPLICATION_PREFERENCES -> {
                navigator.popToRoot()
                navigator.openSettings(twoPane = resources.configuration.isTabletUi())
                null
            }
            Intent.ACTION_SEARCH, Intent.ACTION_SEND, "com.google.android.gms.actions.SEARCH_ACTION" -> {
                // If the intent match the "standard" Android search intent
                // or the Google-specific search intent (triggered by saying or typing "search *query* on *Tachiyomi*" in Google Search/Google Assistant)

                // Get the search query provided in extras, and if not null, perform a global search with it.
                val query = intent.getStringExtra(SearchManager.QUERY) ?: intent.getStringExtra(Intent.EXTRA_TEXT)
                if (!query.isNullOrEmpty()) {
                    navigator.replaceAll(DeepLinkRoute(query))
                }
                null
            }
            INTENT_SEARCH -> {
                val query = intent.getStringExtra(INTENT_SEARCH_QUERY)
                if (!query.isNullOrEmpty()) {
                    val filter = intent.getStringExtra(INTENT_SEARCH_FILTER)
                    // RK --> a novel app's link opens like a share; a manga filter scopes a manga search
                    ready = true // extensions can take a while to load
                    navigator.replaceAll(
                        searchIntentRoute(query, filter) {
                            extensionManager.getLoadedNovelExtensions().map { it.pkgName }
                        },
                    )
                    // RK <--
                }
                null
            }
            Intent.ACTION_VIEW -> {
                // Handling opening of backup files
                if (intent.data.toString().endsWith(".tachibk")) {
                    navigator.replaceAll(RestoreBackupRoute(intent.data.toString()))
                }
                // Deep link to add extension store
                else if (intent.isAddExtensionStoreIntent()) {
                    intent.data?.getQueryParameter("url")?.let { repoUrl ->
                        navigator.replaceAll(ExtensionStoresRoute)
                        // RK: the Repos screen, which reads the address as either kind of repo
                        resultEventBus.sendResult(ExtensionStoreDeepLinkEvent(repoUrl))
                    }
                }
                null
            }
            else -> return false
        }

        if (tabToOpen != null) {
            resultEventBus.sendResult<TabEvent>(tabToOpen) // RK
        }

        ready = true
        return true
    }

    private fun Intent.isAddExtensionStoreIntent(): Boolean {
        return (scheme == "tachiyomi" && data?.host == "add-repo") ||
            (scheme == "mihon" && data?.host == "extension-store")
    }

    companion object {
        const val INTENT_SEARCH = "eu.kanade.tachiyomi.SEARCH"
        const val INTENT_SEARCH_QUERY = "query"
        const val INTENT_SEARCH_FILTER = "filter"
    }
}

// Splash screen
private const val SPLASH_MIN_DURATION = 500 // ms
private const val SPLASH_MAX_DURATION = 5000 // ms
private const val SPLASH_EXIT_ANIM_DURATION = 400L // ms

private val MIGRATING_SCREEN_MIN_DURATION = 1.seconds
private val APP_UPDATE_CHECK_INTERVAL = 6.hours
