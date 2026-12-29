package reikai.presentation.reader

import android.content.Context
import android.content.Intent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import dev.icerock.moko.resources.StringResource
import eu.kanade.presentation.manga.components.ChapterDownloadAction
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.util.system.isNightMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import logcat.LogPriority
import reikai.data.coil.extractCoverColor
import reikai.data.coil.seedColor
import reikai.data.novel.tts.NovelTtsSession
import reikai.data.novel.tts.SleepTimer
import reikai.domain.entry.EntryId
import reikai.domain.library.ContentType
import reikai.domain.novel.NovelPageLayout
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRenderingMode
import reikai.domain.novel.text.NovelWords
import reikai.domain.reader.ChapterLength
import reikai.domain.reader.ChapterProgress
import reikai.domain.reader.ReaderProgressLook
import reikai.domain.translate.ImproveEnglish
import reikai.domain.translate.TranslationPreferences
import reikai.novel.font.NovelFontManager
import reikai.novel.network.NovelImageRequests
import reikai.presentation.components.UndatedChapterDate
import reikai.presentation.details.novelDetailsIntent
import reikai.presentation.reader.settings.sheetDualPageRowsShown
import reikai.presentation.reader.text.NovelWindowDiff
import reikai.translate.TranslationStatus
import reikai.util.snapshotOnChange
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat

/**
 * The light-novel half of the reader's provider seam, over the live [NovelReaderViewModel] the host
 * resolved. The twin of `MangaReaderProvider`, pinned by ReaderProviderConformanceTest, and thin for the
 * same reason: everything that decides behaviour belongs to the model, so this only adapts.
 */
class NovelReaderProvider(
    val viewModel: NovelReaderViewModel,
    private val novelPreferences: NovelPreferences,
    private val fontManager: NovelFontManager,
    private val imageRequests: NovelImageRequests,
    private val titleWords: ChapterTitleWords,
    private val translationPreferences: TranslationPreferences,
) : ReaderProvider {

    /** The tap zones as the host's overlay draws them. Distinct, since every reader setting arrives in one
     *  value and the overlay shows on each call. */
    internal val tapZoneChanges: Flow<NovelTapZones> = viewModel.settings.map { it.tapZones }.distinctUntilChanged()

    override val chrome: Flow<ReaderChromeState> = combine(
        viewModel.entryTitle,
        viewModel.chapter,
        novelPreferences.readerChapterTitleFormat().changes(),
    ) { title, chapter, format ->
        ReaderChromeState(
            title,
            chapter?.let { format.chapterTitle(it.title, it.chapterNumber, titleWords) },
            EntryId.Novel(viewModel.novelId),
        )
    }

    override val bottomButtons: Flow<List<ReaderBottomButton>> =
        ReaderBottomButton.orderedChanges(ReaderBottomButton.BarPreferences.novel(novelPreferences))

    override val bottomButtonsFilled: Flow<Boolean> = novelPreferences.readerBottomButtonsFilled().changes()

    override val bottomButtonScope = ReaderBottomButton.Scope.Novel

    override fun seedColor(context: Context): Flow<Int?> = viewModel.cover
        .filterNotNull()
        .distinctUntilChanged()
        .map { cover ->
            EntryId.Novel(cover.novelId).seedColor(cover.url, cover.lastModified, cover.isNovelFavorite) {
                context.extractCoverColor(cover)
            }
        }

    override val displayFilters = ReaderDisplayFilters(
        customBrightness = novelPreferences.readerCustomBrightness(),
        customBrightnessValue = novelPreferences.readerCustomBrightnessValue(),
        colorFilter = novelPreferences.readerColorFilter(),
        colorFilterValue = novelPreferences.readerColorFilterValue(),
        colorFilterMode = novelPreferences.readerColorFilterMode(),
        grayscale = novelPreferences.readerGrayscale(),
        invertedColors = novelPreferences.readerInvertedColors(),
        contrastPercent = novelPreferences.readerContrast(),
    )

    override val flash = ReaderFlash.novel(novelPreferences)

    override val fullscreen = novelPreferences.readerFullscreen()

    override val drawUnderCutout = novelPreferences.readerDrawUnderCutout()

    override fun onReaderMoved() = viewModel.readerMoved()

    override fun flushPosition() = viewModel.flushProgress()

    // The ids let a source that takes pages save the chapter's text from it.
    // Two row reads, and the host asks from the main thread.
    override suspend fun chapterWebViewIntent(context: Context, url: String, title: String?, chapterId: Long): Intent =
        withIOContext {
            viewModel.novelIdOf(chapterId)?.let { it to viewModel.sourceIdOf(it) }
        }?.let { (novelId, sourceId) ->
            WebViewActivity.newNovelChapterIntent(context, url, title, novelId, chapterId, sourceId)
        } ?: WebViewActivity.newIntent(context, url, title = title)

    // The source builds the URL, and a tachiyomi-format extension may override that, as on manga.
    override suspend fun chapterWebUrl(chapterId: Long): String? = withIOContext { viewModel.webUrlOf(chapterId) }

    override suspend fun loadingChapterWebUrl(chapterId: Long): String? =
        withIOContext { viewModel.loadingWebUrlOf(chapterId) }

    override fun openChapterEntry(): EntryId? = viewModel.chapter.value?.novelId?.let(EntryId::Novel)

    override fun detailsIntent(context: Context): Intent? = viewModel.detailsNovelId.value?.let { novelId ->
        novelDetailsIntent(context, novelId).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

    // The colour filter goes over the whole renderer, so the colour painted around it and behind the readout
    // takes it too, or a filtered page would sit in an unfiltered band. Manga's filter reaches only its images.
    override fun pageBackground(context: Context): Flow<Int> = combine(
        viewModel.settings.map {
            readerBackgroundColorInt(it.resolvedForSystemTheme(context.isNightMode()).backgroundColor)
        },
        displayFilters.pageColorAdjust(),
    ) { color, adjust -> adjust.applyTo(color) }

    /** The page on screen and the chapter's page count, as the paged viewport last reported them. */
    private val shownPage = MutableStateFlow<ChapterProgress.Pages?>(null)

    override val navigator: Flow<ReaderNavigatorState> = combine(
        // In whole percents, as the navigator labels them, rather than a state on every scroll frame.
        viewModel.progress.map { it.wholePercent.toInt() }.distinctUntilChanged(),
        viewModel.settings,
        viewModel.chapterNeighbours,
        novelPreferences.readerShowNavigator().changes(),
        combine(viewModel.effectivePageLayout, shownPage) { layout, page ->
            layout to page.takeIf { layout.isPaged }
        },
    ) { percent, settings, neighbours, show, (layout, page) ->
        novelNavigatorState(percent, page, layout, settings, show).copy(
            hasPrevious = neighbours.previous != null,
            hasNext = neighbours.next != null,
        )
    }

    override val showProgress: Flow<Boolean> = viewModel.settings.map { it.showProgressPercentage }

    override val showTimeLeft: Flow<Boolean> = novelPreferences.readerShowTimeLeft().changes()

    override val progressLook: Flow<ReaderProgressLook> = combine(
        novelPreferences.readerProgressSize().changes(),
        novelPreferences.readerProgressBacked().changes(),
        ::ReaderProgressLook,
    )

    // Counted once a chapter, off the main thread: a chapter's text is parsed whole to count it.
    override val chapterLength: Flow<ChapterLength?> = viewModel.chapter
        .filterNotNull()
        .distinctUntilChangedBy { it.chapterId }
        .map { chapter ->
            val words = NovelWords.ofHtml(chapter.html)
            ChapterLength(
                ContentType.NOVELS,
                viewModel.memberIds.toSet(),
                chapter.chapterId,
                words,
                recorded = viewModel.isRecorded(chapter.novelId),
            ).takeIf { words > 0 }
        }
        .flowOn(Dispatchers.Default)

    override val loadState: Flow<ReaderLoadState> = viewModel.loadState

    override fun retryLoad() = viewModel.retryLoad()

    override fun reloadChapter(fromSource: Boolean) = viewModel.reloadChapter(fromSource)

    override fun withdrawLoad(chapterId: Long) = viewModel.withdrawLoad(chapterId)

    override val bookmarked: Flow<Boolean> = viewModel.bookmarked

    override fun toggleBookmark() = viewModel.toggleBookmark()

    override val webUrl: Flow<String?> = viewModel.chapter
        .map { chapter -> chapter?.let { viewModel.webUrlFor(it) } }
        // Off the main thread for the reason chapterWebUrl gives.
        .flowOn(Dispatchers.IO)

    override fun saveHistory() = viewModel.saveHistory()

    override fun restartReadTimer() = viewModel.restartReadTimer()

    override fun setMenuOpen(open: Boolean) = viewModel.setMenuOpen(open)

    override fun onActivityFinish() = viewModel.onActivityFinish()

    override suspend fun previousChapter() = viewModel.previousChapter()

    override suspend fun nextChapter() = viewModel.nextChapter()

    override val chapterList: ReaderChapterList = object : ReaderChapterList {
        override val rows: Flow<List<ReaderChapterRow>> = viewModel.chapterRows(titleWords)

        override val currentChapterId: Flow<Long> = viewModel.chapter.map { it?.chapterId ?: -1L }

        override val heldChapterIds: Flow<Set<Long>> = viewModel.heldChapterIds

        override val undatedChapterDate = UndatedChapterDate.Blank

        override fun open(chapterId: Long) = viewModel.open(chapterId)

        override fun setRead(chapterIds: List<Long>, read: Boolean) = viewModel.setChapterRead(chapterIds, read)

        override fun setBookmark(chapterIds: List<Long>, bookmarked: Boolean) =
            viewModel.setChapterBookmark(chapterIds, bookmarked)

        override fun download(chapterIds: List<Long>, action: ChapterDownloadAction) =
            viewModel.downloadChapter(chapterIds, action)
    }

    override val textSettings: ReaderTextSettings = object : ReaderTextSettings {
        override val state: Flow<ReaderTextState> = viewModel.settings.map {
            // The stored colours, not the resolved ones: the picker marks what was chosen, and "Auto"
            // is a choice of its own rather than whichever preset it resolves to right now.
            ReaderTextState(it.fontSize, it.followSystemTheme, it.backgroundColor, it.textColor)
        }

        override fun setFontSize(size: Int) = viewModel.setFontSize(size)

        override fun followSystemTheme() = viewModel.setFollowSystemTheme()

        override fun setThemeColors(background: String, textColor: String) =
            viewModel.setThemeColors(background, textColor)

        override val renderingMode: Flow<NovelRenderingMode?> = viewModel.renderingMode

        override fun setRenderingMode(mode: NovelRenderingMode?) = viewModel.setRenderingMode(mode)

        override val pageLayout: Flow<NovelPageLayout?> = viewModel.pageLayout

        override val effectivePageLayout: StateFlow<NovelPageLayout> = viewModel.effectivePageLayout

        override fun setPageLayout(layout: NovelPageLayout?) = viewModel.setPageLayout(layout)
    }

    override val translation: ReaderTranslation =
        object : ReaderTranslation {
            override val isOn: Flow<Boolean> by lazy { translationPreferences.enabled().changes() }

            override val status: Flow<TranslationStatus> =
                viewModel.chapter.map { it?.translation ?: TranslationStatus.Off }.distinctUntilChanged()

            override val own: Flow<Boolean?> = viewModel.ownTranslation

            override fun setOwn(on: Boolean?) = viewModel.setTranslation(on)

            override fun retry() = viewModel.retryTranslation()

            override suspend fun ask(switchedOn: Boolean) = viewModel.translateAsk(switchedOn)

            override fun translate(ask: TranslateAsk, more: Int, onCountLost: () -> Unit) =
                viewModel.translate(ask, more, onCountLost)

            override val chaptersLeft: Flow<Int> = viewModel.chaptersLeft

            override fun stopChaptersLeft() = viewModel.stopChaptersLeft()

            override fun progress(chapterId: Long) = viewModel.translationProgress(chapterId)

            override val progressMode = ProgressMode.BLOCKING

            override val bilingual: Flow<Boolean> by lazy { translationPreferences.bilingual().changes() }

            override fun setBilingual(on: Boolean) = translationPreferences.bilingual().set(on)

            override val targetLanguage: Flow<String> by lazy { translationPreferences.targetLanguage().changes() }

            override fun setTargetLanguage(code: String) = translationPreferences.targetLanguage().set(code)

            override val improveEnglish: Flow<ImproveEnglish.Menu?> = viewModel.improveEnglish

            override fun setImproveEnglish(scope: ImproveEnglish.Scope, on: Boolean?) =
                viewModel.setImproveEnglish(scope, on)
        }

    override val autoScrollOnOpen = novelPreferences.readerAutoScrollOnOpen()

    override val bionicReading: ReaderBionicReading = object : ReaderBionicReading {
        override val enabled: Flow<Boolean> = viewModel.settings.map { it.bionicReading }

        override fun toggle() = viewModel.setBionicReading(!viewModel.settings.value.bionicReading)
    }

    override val readAloud: ReaderReadAloud = object : ReaderReadAloud {
        private val controller = viewModel.readAloud
        private val controlsVisible = novelPreferences.readerTtsControlsVisible()
        private val sleepTimer = NovelTtsSession.sleepTimer

        override val state: Flow<ReaderReadAloudState> = combine(
            controller.state,
            controlsVisible.changes(),
            sleepTimer.timer,
        ) { session, visible, timer ->
            ReaderReadAloudState(session.speech.playback, visible, timer, session.speech.progress, session.msPerWord)
        }

        override fun play() = controller.play()

        override fun pause() = controller.pause()

        override fun stop() = controller.stop()

        override fun readFromHere() = controller.readFromHere()

        override fun previousParagraph() = controller.previousParagraph()

        override fun nextParagraph() = controller.nextParagraph()

        override fun toggleControls() = controlsVisible.set(!controlsVisible.get())

        override fun setSleepTimer(minutes: Int) = sleepTimer.setMinutes(minutes)

        override fun setSleepTimerEndOfChapter() = sleepTimer.setEndOfChapter()

        override fun clearSleepTimer() = sleepTimer.clear()

        override fun minutesLeft(timer: SleepTimer.At) = sleepTimer.minutesLeft(timer)
    }

    override val orientation: Flow<Int> = viewModel.settings.map { it.orientation }

    override val resolvedOrientation: Flow<Int> =
        combine(orientation, novelPreferences.readerDefaultOrientation().changes(), ::resolveOrientation)

    override val keepScreenOn: Flow<Boolean> = viewModel.settings.map { it.keepScreenOn }

    override fun setOrientation(flagValue: Int) = viewModel.setOrientation(flagValue)

    override fun setKeepScreenOn(enabled: Boolean) = viewModel.setKeepScreenOn(enabled)

    /**
     * A change to a setting [createViewport] reads once, after the one it was built with: the
     * [NovelViewportSettings] and the novel's own renderer and reading mode. The sheet reaches them, so the
     * host rebuilds the viewport around the live session, as a rotation does.
     */
    private val viewportRebuilds: Flow<Unit> = (
        NovelViewportSettings.watched(novelPreferences) +
            viewModel.renderingMode +
            viewModel.pageLayout
        )
        .snapshotOnChange(::viewportSettings)
        .drop(1)
        .map { }

    private fun viewportSettings() =
        NovelViewportSettings.read(novelPreferences, viewModel.renderingMode.value, viewModel.pageLayout.value)

    /**
     * The [NovelViewportSettings] are read once here, because the viewport takes them as plain values so
     * it can be built without the graph; a change rebuilds it through [viewportRebuilds]. The volume keys
     * are live without one: the switch is read each press and the rest arrives with every settings push.
     */
    override fun createViewport(host: ReaderActivity): ReaderViewport {
        val built = viewportSettings()
        // One rule for both renderers, as the long-strip manga viewer hides the menu: read once per
        // viewport, so a changed threshold takes effect on the next open, as manga's does.
        val menuHide = MenuHideOnScroll(novelPreferences.readerHideThreshold().get().threshold)
        val callbacks = NovelViewportCallbacks(
            // The keys are the reader's only while the menu is down, as they are for manga. Read from the
            // host each press, since the menu opens and closes mid-session.
            volumeKeysActive = { volumeKeysActive(viewModel.settings.value.useVolumeButtons, host.isMenuVisible) },
            // Both persist: the live percent debounced, since an auto-scrolled or scrubbed read never
            // settles, and the settled one at once. Either one finishing a chapter marks it read.
            onProgressChanged = viewModel::reportProgress,
            onProgressSettled = viewModel::saveProgress,
            onTopLine = viewModel::reportTopLine,
            // Taken from the host being built against rather than held, so a reader rebuilt after a
            // rotation toggles the live Activity's menu instead of the destroyed one's.
            onToggleMenu = host::toggleMenu,
            // Through the engine rather than the model, so a swipe is sequenced with the viewport the
            // same way the bar's step buttons are.
            onStepChapter = { forward -> if (forward) host.engine.nextChapter() else host.engine.previousChapter() },
            onVisibleChapter = viewModel::reportVisibleChapter,
            onRetryBoundary = viewModel::retryBoundary,
            cutoutTopDp = host::displayCutoutTopDp,
            onChapterFits = viewModel::reportFitsOnScreen,
            onChapterEndSeen = viewModel::reportChapterEndSeen,
            onScrolled = { dy, touching -> if (menuHide.hides(dy.toFloat(), touching)) host.hideMenu() },
            // A turn is the reader moving, as a drag or a key is, which lets an earlier chapter be read.
            onReaderTurned = viewModel::readerMoved,
            onAutoScrolled = viewModel::autoScrolled,
            onPageTurned = host::pageTurned,
            onWebLink = host::openNovelChapterLink,
            onPageShown = { page, count -> shownPage.value = ChapterProgress.Pages(page, count) },
            onPictureOpened = { model, chapterTitle ->
                val chapter = chapterTitle ?: viewModel.chapter.value?.title
                val name = chapterPictureName(viewModel.entryTitle.value, chapter, model)
                val picture = ReaderDialog.Picture(model, name, viewModel.pictureFolder(), viewModel::setPictureAsCover)
                host.engine.openDialog(picture)
            },
            onOriginalAsked = { chapterId, indices ->
                val originals = viewModel.window.value.chapters.firstOrNull { it.chapterId == chapterId }?.originals
                val shown = indices.mapNotNull { originals?.getOrNull(it) }
                if (shown.isNotEmpty()) host.engine.openDialog(ReaderDialog.TranslationOriginal(shown))
            },
            onTranslateAsked = { text ->
                viewModel.passageOrigin()?.let { novelId ->
                    host.engine.openDialog(ReaderDialog.TranslatePassage(text, novelId, viewModel.chapter.value?.html))
                }
            },
            onSpellAsked = { text ->
                viewModel.passageOrigin()?.let { novelId ->
                    host.engine.openDialog(ReaderDialog.SpellAs(text, novelId))
                }
            },
            translationOn = { translationPreferences.enabled().get() },
        )
        // A new viewport reports its own page, and one scrolling reports none.
        shownPage.value = null
        val autoScrollSpeed = novelPreferences.readerAutoScrollSpeed()
        val autoScrollInterval = novelPreferences.readerAutoScrollInterval()
        // Read once, since a rotation, where When wide changes its answer, builds the viewport again. The
        // sheet hides Text selectable by the same call, so it is hidden exactly where a spread ignores it.
        val spread = host.resources.configuration.let {
            sheetDualPageRowsShown(built.pageLayout.isPaged, built.dualPageView, it.screenWidthDp, it.screenHeightDp)
        }
        if (built.renderingMode == NovelRenderingMode.NATIVE) {
            return NovelTextViewport(
                context = host,
                fontManager = fontManager,
                textSelectable = built.selectsText(spread),
                pageLayout = built.pageLayout,
                callbacks = callbacks,
                autoScrollSpeed = autoScrollSpeed,
                autoScrollInterval = autoScrollInterval,
                spread = spread,
            )
        }
        return NovelWebViewport(
            context = host,
            fontManager = fontManager,
            imageRequests = imageRequests,
            textSelectable = built.selectsText(spread),
            pageLayout = built.pageLayout,
            callbacks = callbacks,
            useOriginalFonts = built.useOriginalFonts,
            sourceCssPriority = built.sourceCssPriority,
            devTools = novelPreferences.readerWebViewDevTools().get(),
            autoScrollSpeed = autoScrollSpeed,
            autoScrollInterval = autoScrollInterval,
            spread = spread,
        )
    }

    // Built here rather than from the host's manga collector, which is what updateViewer hangs off and
    // which never fires without a Manga in state.
    override fun attach(host: ReaderActivity) {
        // The novel's own renderer and reading mode are read off the main thread at open. Built before they land,
        // the viewport took the defaults and was rebuilt, Activity and chapter both, once the novel's differed.
        if (viewModel.viewerFlagsLoaded.isCompleted) {
            attachViewport(host)
        } else {
            host.lifecycleScope.launch {
                viewModel.viewerFlagsLoaded.await()
                attachViewport(host)
            }
        }
    }

    private fun attachViewport(host: ReaderActivity) {
        val builtLayout = viewportSettings().pageLayout
        // The session and its position outlive the Activity, so a rebuild lands where the reader is.
        viewportRebuilds.onEach {
            viewModel.viewportRebuiltFrom = builtLayout
            host.recreate()
        }.launchIn(host.lifecycleScope)
        val viewport = createViewport(host)
        host.showViewport(viewport)
        val rebuiltFrom = viewModel.viewportRebuiltFrom.also { viewModel.viewportRebuiltFrom = null }
        readingModeNotice(rebuiltFrom)?.let(host::showReadingModeToast)
        // Asked for rather than cast: which text renderer is running is the provider's choice.
        // A novel viewport that does not answer would render an empty reader in silence, so say so.
        when (viewport) {
            is TextViewport -> {
                // Before the first load, which is what reports the renderer landing to read-aloud.
                viewModel.readAloud.attach(viewport.readAloud)
                // Lent only while the reader is started, so read aloud never waits on a stopped page to answer.
                host.lifecycle.addObserver(
                    LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_START -> viewModel.readAloud.attach(viewport.readAloud)
                            Lifecycle.Event.ON_STOP -> viewModel.readAloud.detach(viewport.readAloud)
                            else -> Unit
                        }
                    },
                )
                loadChapters(host, viewport)
            }
            else -> logcat(LogPriority.ERROR) { "Novel viewport renders no text: ${viewport::class}" }
        }
        // Manga locks the window from updateViewer, deferred behind the shared-element transition; a
        // novel launch runs neither, so it follows its own resolved orientation from here.
        resolvedOrientation
            .distinctUntilChanged()
            .onEach(host::setOrientation)
            .launchIn(host.lifecycleScope)
        // The shared overlay owns when to show, as it does for manga's viewers: on every change after
        // the first, and on the first only when the reader asked to see the zones on start.
        val showOnStart = novelPreferences.readerShowTapZonesOnStart().get()
        tapZoneChanges
            .onEach { host.navigationOverlayState.setNavigation(it.navigation, showOnStart) }
            .launchIn(host.lifecycleScope)
    }

    /** The reading mode the viewport is built in, named on each build as manga's `updateViewer` names its
     *  own, except a rebuild for a sheet setting that left the mode as it was [rebuiltFrom]; null while Show
     *  reading mode is off. */
    internal fun readingModeNotice(rebuiltFrom: NovelPageLayout? = null): StringResource? {
        val layout = viewportSettings().pageLayout
        return layout.titleRes.takeIf { novelPreferences.readerShowReadingMode().get() && layout != rebuiltFrom }
    }

    // Speech outlives the Activity, so the renderer it marks is let go of before it is destroyed.
    override fun detach(viewport: ReaderViewport) {
        (viewport as? TextViewport)?.let { viewModel.readAloud.detach(it.readAloud) }
    }

    /**
     * Hands each chapter the model loads to the installed text renderer, for as long as [host] lives. How
     * that becomes pixels is the viewport's business; the theme is resolved here, because "Auto" reads
     * the host's own night mode.
     */
    private fun loadChapters(host: ReaderActivity, viewport: TextViewport) {
        val scope = host.lifecycleScope
        // "Auto" resolves to a preset here; the stored colours are only what a manual choice left
        // behind, so a document built from them would show the wrong shade.
        val resolvedSettings = viewModel.settings.map { it.resolvedForSystemTheme(host.isNightMode()) }
        // One collector for the load and the window verbs, so an arriving neighbour can never overtake
        // the open that invalidated it.
        val window = viewport.window
        var rendered = emptyList<Long>()
        // What each held chapter's translation was when drawn, so one translated since is drawn again.
        var drawnTranslation = emptyMap<Long, TranslationStatus>()
        var redrawAsked: Pair<Int, Long>? = null
        // Starts unseen, so an Activity rebuilt around a live session renders its window again, at
        // where the reader is rather than where the chapter was opened (landingOf).
        var renderedGeneration = -1
        viewModel.window
            // A mode switch rebuilds the viewport before the reload replaces the window, whose text was then
            // processed for the other renderer: the native one keeps event handlers the WebView would run.
            .filter { state ->
                state.chapters.isNotEmpty() &&
                    state.chapters.all { it.renderingMode == viewport.renderingMode }
            }
            .onEach { state ->
                val settings = resolvedSettings.first()
                val opened = state.generation != renderedGeneration
                if (opened) {
                    renderedGeneration = state.generation
                    val anchor = viewModel.landingOf(state)
                    viewport.load(anchor, settings)
                    // The renderer has let go of the window it had, so its reports count again.
                    viewModel.rendererLanded(state.generation)
                    viewModel.readAloud.onRendererLanded()
                    rendered = listOf(anchor.chapterId)
                    drawnTranslation = mapOf(anchor.chapterId to anchor.translation)
                }
                val wanted = state.chapters.map { it.chapterId }
                val byId = state.chapters.associateBy { it.chapterId }
                // Not the chapter holding the screen's top line, which neither renderer can keep across an evict
                val onScreen = viewModel.chapterOnScreen()
                val changed = rendered.filterTo(HashSet()) { id ->
                    id != onScreen && byId[id]?.let { it.translation != drawnTranslation[id] } == true
                }
                val drawn = HashSet<Long>()
                NovelWindowDiff.plan(rendered, wanted, state.anchorId, changed).forEach { step ->
                    when (step) {
                        is NovelWindowDiff.Step.Evict -> window.evict(step.chapterId)
                        is NovelWindowDiff.Step.Append -> window.append(byId.getValue(step.chapterId))
                        is NovelWindowDiff.Step.Prepend -> window.prepend(byId.getValue(step.chapterId))
                    }
                    if (step !is NovelWindowDiff.Step.Evict) drawn += step.chapterId
                }
                rendered = wanted
                drawnTranslation = state.chapters.associate { chapter ->
                    val id = chapter.chapterId
                    id to if (id in drawn) chapter.translation else drawnTranslation[id] ?: chapter.translation
                }
                // The chapter being read, crossed into after its translation landed, opens again from its cache
                // where the reader is, once a generation per chapter, as the diff never draws it again.
                val anchor = byId[state.anchorId]
                if (anchor != null && anchor.translation != drawnTranslation[anchor.chapterId] &&
                    redrawAsked != (state.generation to anchor.chapterId)
                ) {
                    redrawAsked = state.generation to anchor.chapterId
                    viewModel.reloadChapter(fromSource = false, keepCached = true)
                }
                // After the verbs, since the chapter being read aloud may be one they just added.
                viewModel.readAloud.onWindowChanged()
                // After the verbs, so an edge is never marked failed on a window that is one append
                // away from reaching past it.
                window.setBoundaryFailures(state.failedPrevious, state.failedNext)
                window.setPreviousJoining(state.previousJoining)
            }
            .launchIn(scope)

        // Changing a display setting reflows the open chapter in place. The first emission is what the
        // document was just built with, so it is dropped rather than pushed straight back.
        resolvedSettings
            .distinctUntilChanged()
            .drop(1)
            .onEach(viewport::applySettings)
            .launchIn(scope)
    }
}

/** The settings a novel viewport is built with, which a change applies only by building it again. */
internal data class NovelViewportSettings(
    val renderingMode: NovelRenderingMode,
    val pageLayout: NovelPageLayout,
    val dualPageView: ReaderPreferences.DualPageView,
    val textSelectable: Boolean,
    val useOriginalFonts: Boolean,
    val sourceCssPriority: Boolean,
) {
    /** Never in a [spread], which draws its column where the column is not: selection's handles and toolbar are
     *  placed where it is, a page away from the text they belong to. */
    fun selectsText(spread: Boolean): Boolean = textSelectable && !spread

    companion object {
        /** [own] and [ownLayout] are the novel's own rendering and reading modes, which win over the settings. */
        fun read(
            preferences: NovelPreferences,
            own: NovelRenderingMode? = null,
            ownLayout: NovelPageLayout? = null,
        ) = NovelViewportSettings(
            renderingMode = NovelRenderingMode.resolve(own, preferences),
            pageLayout = NovelPageLayout.resolve(ownLayout, preferences),
            dualPageView = preferences.readerDualPageView().get(),
            textSelectable = preferences.readerTextSelectable().get(),
            useOriginalFonts = preferences.readerUseOriginalFonts().get(),
            sourceCssPriority = preferences.readerSourceCssPriority().get(),
        )

        // Must name every preference [read] reads; NovelViewportSettingsTest compares the two.
        fun watched(preferences: NovelPreferences): List<Flow<*>> = listOf(
            preferences.readerRenderingMode().changes(),
            preferences.readerPageLayout().changes(),
            preferences.readerDualPageView().changes(),
            preferences.readerTextSelectable().changes(),
            preferences.readerUseOriginalFonts().changes(),
            preferences.readerSourceCssPriority().changes(),
        )
    }
}

/**
 * The navigator for a novel: whole percents while scrolling, the stored hundredths rounded down, on the rail or
 * slider the setting picks. Paged, the page and count on a horizontal slider, as manga's pager draws them,
 * the rail being for a scrolled column. By [layout] as well as [page], since a paged viewport has reported
 * no page until its first one is shown, and the rail must not flash up meanwhile.
 */
internal fun novelNavigatorState(
    percent: Int,
    page: ChapterProgress.Pages?,
    layout: NovelPageLayout,
    settings: NovelReaderSettings,
    show: Boolean,
) = ReaderNavigatorState(
    progress = page ?: ChapterProgress.Percent.ofWhole(percent),
    shape = when {
        !show -> ReaderNavigatorShape.None
        page != null || !layout.offersRail -> ReaderNavigatorShape.Slider
        settings.useRail -> ReaderNavigatorShape.Rail
        else -> ReaderNavigatorShape.Slider
    },
    railOnLeft = settings.railOnLeft,
    railHeightPercent = settings.railHeightPercent,
)
