package reikai.presentation.reader

import android.content.Context
import android.content.Intent
import eu.kanade.domain.manga.model.readerOrientation
import eu.kanade.presentation.manga.components.ChapterDownloadAction
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.network.interceptor.cloudflareBlockedUrl
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.chapter.ReaderChapterItem
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.util.system.readerBackgroundColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onStart
import reikai.data.coil.extractCoverColor
import reikai.data.coil.seedColor
import reikai.domain.download.downloadStateOf
import reikai.domain.download.offersDownload
import reikai.domain.download.queuedDownloadChanges
import reikai.domain.entry.EntryId
import reikai.domain.library.ContentType
import reikai.domain.merge.DownloadTargets
import reikai.domain.merge.GroupChapterFlags
import reikai.domain.reader.ChapterLength
import reikai.domain.reader.ChapterProgress
import reikai.domain.reader.ReaderProgressLook
import reikai.domain.reader.pageIndex
import reikai.domain.translate.ImproveEnglish
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.components.UndatedChapterDate
import reikai.presentation.components.chapterSubtitle
import reikai.presentation.details.mangaDetailsIntent
import reikai.translate.TranslationProgress
import reikai.translate.TranslationStatus
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.asMangaCover

/**
 * Manga's answers, over the live [ReaderViewModel] the host already resolved. It stays Mihon's and
 * stays synced; this only adapts it.
 */
class MangaReaderProvider(
    private val viewModel: ReaderViewModel,
    private val readerPreferences: ReaderPreferences,
    private val downloadManager: DownloadManager,
    private val titleWords: ChapterTitleWords,
) : ReaderProvider {

    private val translationPreferences get() = viewModel.translationPreferences

    // The visible chapter rather than the active one: they differ mid-scroll across a boundary, and
    // pairing a title from one with a page count from the other is the chrome tear.
    override val chrome: Flow<ReaderChromeState> = combine(
        viewModel.state,
        readerPreferences.chapterTitleFormat.changes(),
    ) { state, format ->
        val chapter = state.visibleChapter?.chapter
        ReaderChromeState(
            state.manga?.title,
            chapter?.let { format.chapterTitle(it.name, it.chapterNumber, titleWords) },
            state.manga?.let { EntryId.Manga(it.id) },
        )
    }

    override val bottomButtons: Flow<List<ReaderBottomButton>> =
        ReaderBottomButton.orderedChanges(ReaderBottomButton.BarPreferences.manga(readerPreferences))

    override val bottomButtonsFilled: Flow<Boolean> = readerPreferences.readerBottomButtonsFilled.changes()

    override val bottomButtonScope = ReaderBottomButton.Scope.Manga

    override fun seedColor(context: Context): Flow<Int?> = viewModel.state
        .mapNotNull { it.manga?.asMangaCover() }
        .distinctUntilChanged()
        .map { cover ->
            EntryId.Manga(cover.mangaId).seedColor(cover.url, cover.lastModified, cover.isMangaFavorite) {
                context.extractCoverColor(cover)
            }
        }

    override val displayFilters = ReaderDisplayFilters(
        customBrightness = readerPreferences.customBrightness,
        customBrightnessValue = readerPreferences.customBrightnessValue,
        colorFilter = readerPreferences.colorFilter,
        colorFilterValue = readerPreferences.colorFilterValue,
        colorFilterMode = readerPreferences.colorFilterMode,
        grayscale = readerPreferences.grayscale,
        invertedColors = readerPreferences.invertedColors,
        contrastPercent = readerPreferences.contrast,
    )

    override val flash = ReaderFlash.manga(readerPreferences)

    override val fullscreen = readerPreferences.fullscreen

    override val drawUnderCutout = readerPreferences.drawUnderCutout

    override fun onReaderMoved() = Unit

    override fun flushPosition() = viewModel.flushProgress()

    // The source id lets the browser reuse that source's headers.
    override suspend fun chapterWebViewIntent(context: Context, url: String, title: String?, chapterId: Long): Intent =
        WebViewActivity.newIntent(context, url, viewModel.getSource(chapterId)?.id, title)

    // The source builds the URL and an extension may override that, so it is not main-thread work.
    override suspend fun chapterWebUrl(chapterId: Long): String? = withIOContext { viewModel.getChapterUrl(chapterId) }

    // The lists a first open reads its chapter from are built after it reports Loading, and nothing in the state
    // changes when they are, so the lookup waits for them; the engine cancels it with the load
    override suspend fun loadingChapterWebUrl(chapterId: Long): String? {
        viewModel.awaitChapterLists()
        return chapterWebUrl(chapterId)
    }

    // Upstream's ReaderActivity.openMangaScreen, moved here so the host asks the session.
    override fun openChapterEntry(): EntryId? = viewModel.state.value.currentChapter?.chapter?.mangaId?.let(
        EntryId::Manga,
    )

    override fun detailsIntent(context: Context): Intent? = viewModel.manga?.id?.let { id ->
        mangaDetailsIntent(context, id).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

    override fun pageBackground(context: Context): Flow<Int> =
        readerPreferences.readerTheme.changes()
            .map { context.readerBackgroundColor(ReaderPreferences.ReaderTheme.fromValue(it)) }

    override val navigator: Flow<ReaderNavigatorState> = combine(
        viewModel.state,
        readerPreferences.verticalNavigator.changes(),
        readerPreferences.verticalNavigatorOnLeft.changes(),
        readerPreferences.verticalNavigatorHeight.changes(),
        readerPreferences.showNavigator.changes(),
    ) { state, railModes, onLeft, height, show ->
        ReaderNavigatorState(
            progress = state.position?.progress,
            shape = when {
                !show -> ReaderNavigatorShape.None
                // The resolved mode, so a series on auto-webtoon gets the rail its actual mode asks for.
                ReadingMode.fromPreference(viewModel.getMangaReadingMode()) in railModes -> ReaderNavigatorShape.Rail
                else -> ReaderNavigatorShape.Slider
            },
            railOnLeft = onLeft,
            railHeightPercent = height,
            hasPrevious = state.viewerChapters?.prevChapter != null,
            hasNext = state.viewerChapters?.nextChapter != null,
        )
    }

    override val showProgress: Flow<Boolean> = readerPreferences.showPageNumber.changes()

    override val showTimeLeft: Flow<Boolean> = readerPreferences.showTimeLeft.changes()

    override val progressLook: Flow<ReaderProgressLook> =
        combine(
            readerPreferences.progressSize.changes(),
            readerPreferences.progressBacked.changes(),
            ::ReaderProgressLook,
        )

    // The chapter the position is on, as the readout counts it, rather than the active one.
    override val chapterLength: Flow<ChapterLength?> = viewModel.state.map { state ->
        val position = state.position ?: return@map null
        val pages = (position.progress as? ChapterProgress.Pages)?.pageCount?.takeIf { it > 0 } ?: return@map null
        val mangaId = state.manga?.id ?: return@map null
        val owner = state.visibleChapter?.chapter?.takeIf { it.id == position.chapterId }?.mangaId ?: mangaId
        ChapterLength(
            ContentType.MANGA,
            viewModel.seriesIds ?: setOf(mangaId),
            position.chapterId,
            pages.toLong(),
            recorded = viewModel.isRecorded(owner),
        )
    }.distinctUntilChanged()

    // A step, a pick or a reload that failed is reported, and stays so until the next one starts. A
    // first open that failed is upstream's initError, reported the same way with nothing to keep
    // reading, as a novel's is, so it gets the chapter's page and Retry rather than closing on a toast.
    // A neighbour failing to preload keeps upstream's retry on its transition page and reports nothing.
    override val loadState: Flow<ReaderLoadState> = viewModel.state.map { state ->
        val failure = state.adjacentLoadFailure
        val initError = state.initError
        when {
            initError != null -> ReaderLoadState.Failed(
                viewModel.describeFailure(initError),
                canKeepReading = false,
                // No chapter without the series, which is also what resolves the chapter's page.
                chapterId = viewModel.openingChapterId.takeIf { state.manga != null },
                attempt = attemptOf(initError),
                blockedUrl = initError.cloudflareBlockedUrl(),
            )
            state.isLoadingAdjacentChapter -> ReaderLoadState.Loading(
                state.loadingChapterId ?: viewModel.openingChapterId,
                canWithdraw = !state.isReloading,
            )
            // A failed reload has already emptied the chapter on screen, so giving up closes the reader
            failure != null -> ReaderLoadState.Failed(
                failure.message,
                canKeepReading = state.currentChapter != null && !failure.isReload,
                chapterId = failure.chapterId,
                attempt = failure.attempt,
                blockedUrl = failure.blockedUrl,
            )
            // A first open reports Loading as a novel's does, so the host shows its first-open surface
            state.viewerChapters == null -> ReaderLoadState.Loading(viewModel.openingChapterId)
            else -> ReaderLoadState.Idle
        }
    }

    // The chapter that failed, re-opened through the sheet's own path, which resolves against the live
    // chapter list rather than the reader's copy. Retrying a pick goes through the engine instead, and
    // a reload from the source is retried as one, since the sheet's path would serve a downloaded copy.
    override fun retryLoad() {
        val state = viewModel.state.value
        if (state.initError != null) return viewModel.retryInit()
        state.adjacentLoadFailure?.takeIf { it.isReload }?.let { return viewModel.reloadChapter(it.fromSource) }
        val id = state.adjacentLoadFailure?.chapterId ?: state.currentChapter?.chapter?.id ?: return
        chapterList.open(id)
    }

    override fun reloadChapter(fromSource: Boolean) = viewModel.reloadChapter(fromSource)

    override fun withdrawLoad(chapterId: Long) = viewModel.withdrawLoad(chapterId)

    // One attempt per error: the state re-emits for unrelated changes, and a fresh stamp each time
    // would raise a dismissed failure again.
    private var initFailure: Pair<Throwable, Long>? = null

    private fun attemptOf(error: Throwable): Long = initFailure?.takeIf { it.first === error }?.second
        ?: ReaderLoadState.Failed.nextAttempt().also { initFailure = error to it }

    override val bookmarked: Flow<Boolean> = viewModel.state.map { it.bookmarked }

    override fun toggleBookmark() = viewModel.toggleChapterBookmark()

    // Re-read per chapter rather than per state emission: the source builds the URL, and the chapter
    // is the only thing about it that changes while a session runs.
    override val webUrl: Flow<String?> = viewModel.state
        .map { it.viewerChapters?.currChapter?.chapter?.id }
        .distinctUntilChanged()
        .map { id -> id?.let(viewModel::getChapterUrl) }
        // The source builds the URL and an extension may override that, so it is not main-thread work.
        // Upstream resolves it in launchIO for the same reason (ReaderActivity, assistUrl).
        .flowOn(Dispatchers.IO)

    override fun saveHistory() = viewModel.saveHistory()

    override fun restartReadTimer() = viewModel.restartReadTimer()

    override fun setMenuOpen(open: Boolean) = viewModel.holdReadTimer(open)

    override fun onActivityFinish() = viewModel.onActivityFinish()

    override suspend fun previousChapter() = viewModel.loadPreviousChapter()

    override suspend fun nextChapter() = viewModel.loadNextChapter()

    override val chapterList: ReaderChapterList = object : ReaderChapterList {

        /**
         * The disk check is the expensive half (a folder-name hash per chapter), so it runs once per
         * queue change, which is also when a finished download leaves the queue. A queued download's
         * status and progress refresh on their own tick, read off the live queue entries. A row
         * shows the merge group's read, bookmarked and on-disk state, as the details list does.
         */
        override val rows: Flow<List<ReaderChapterRow>> = downloadManager.queueState
            .flatMapLatest { queue ->
                viewModel.awaitChapterLists()
                val pageCounts = viewModel.sheetPageCounts()
                val chapters = viewModel.getChapters()
                    .map { it.copy(chapter = it.chapter.copy(pageCount = pageCounts[it.chapter.id] ?: 0)) }
                val queued = queue.associateBy { it.chapter.id }
                val flags = viewModel.sheetFlags(chapters.map { it.chapter })
                val numberOnly = viewModel.chapterSettings?.displayMode == Manga.CHAPTER_DISPLAY_NUMBER
                val targets = viewModel.downloadTargets
                val build = {
                    chapters.map {
                        it.toReaderChapterRow(queued, flags, numberOnly, titleWords, targets)
                            .copy(volume = viewModel.chapterVolume(it.chapter))
                    }
                }
                if (queued.isEmpty()) {
                    flowOf(build())
                } else {
                    downloadManager.queuedDownloadChanges().map { build() }.onStart { emit(build()) }
                }
            }
            .flowOn(Dispatchers.IO)

        override val currentChapterId: Flow<Long> =
            viewModel.state.map { it.currentChapter?.chapter?.id ?: -1L }

        override val heldChapterIds: Flow<Set<Long>> =
            viewModel.state.map(viewModel::heldChapterIds).distinctUntilChanged()

        override val undatedChapterDate = UndatedChapterDate.NotApplicable

        override fun open(chapterId: Long) {
            viewModel.getChapters().find { it.chapter.id == chapterId }
                ?.let { viewModel.loadNewChapterFromDialog(it.chapter) }
        }

        override fun setRead(chapterIds: List<Long>, read: Boolean) {
            chaptersOf(chapterIds).takeIf { it.isNotEmpty() }?.let { viewModel.setChapterReadStatus(it, read) }
        }

        override fun setBookmark(chapterIds: List<Long>, bookmarked: Boolean) =
            viewModel.toggleBookmark(chapterIds, bookmarked)

        override fun download(chapterIds: List<Long>, action: ChapterDownloadAction) {
            chaptersOf(chapterIds).takeIf { it.isNotEmpty() }?.let { viewModel.handleChapterDownload(it, action) }
        }

        private fun chaptersOf(chapterIds: List<Long>): List<Chapter> {
            val wanted = chapterIds.toSet()
            return viewModel.getChapters().map { it.chapter }.filter { it.id in wanted }
        }
    }

    // A manga page is an image the source ships, so there is no text for a size or a page colour to
    // act on. The buttons are absent rather than shown doing nothing.
    override val textSettings: ReaderTextSettings? = null

    // The pages' lettering, read and translated on the phone behind the pages shown
    override val translation: ReaderTranslation by lazy {
        object : ReaderTranslation {
            override val isOn: Flow<Boolean> by lazy { translationPreferences.enabled().changes() }

            private val visible = viewModel.state.map { it.visibleChapter?.chapter?.id }.distinctUntilChanged()

            override val status: Flow<TranslationStatus> = visible.flatMapLatest { id ->
                id?.let(viewModel.pageTranslation::statusOf) ?: flowOf(TranslationStatus.Off)
            }

            override fun progress(chapterId: Long): Flow<TranslationProgress?> =
                viewModel.pageTranslation.progress(chapterId)

            // A chapter opens at once, its pages drawn as originals until their translations land
            override val progressMode = ProgressMode.PROGRESSIVE

            override val own: Flow<Boolean?> = viewModel.ownPageTranslation

            override fun setOwn(on: Boolean?) = viewModel.setPageTranslation(on)

            override fun retry() = viewModel.retryPageTranslation()

            override suspend fun ask(switchedOn: Boolean) = viewModel.pageTranslateAsk(switchedOn)

            override fun translate(ask: TranslateAsk, more: Int, onCountLost: () -> Unit) =
                viewModel.translatePages(ask, more, onCountLost)

            override val chaptersLeft: Flow<Int> = viewModel.chaptersLeft

            override fun stopChaptersLeft() = viewModel.stopChaptersLeft()

            override val bilingual: Flow<Boolean>? = null

            override fun setBilingual(on: Boolean) = Unit

            override val targetLanguage: Flow<String> by lazy { translationPreferences.targetLanguage().changes() }

            override fun setTargetLanguage(code: String) = translationPreferences.targetLanguage().set(code)

            override val improveEnglish: Flow<ImproveEnglish.Menu?> = viewModel.improveEnglish

            override fun setImproveEnglish(scope: ImproveEnglish.Scope, on: Boolean?) =
                viewModel.setImproveEnglish(scope, on)
        }
    }

    override val autoScrollOnOpen = readerPreferences.autoScrollOnOpen

    // Same reason as the typography above: an image has no words whose openings could be bolded.
    override val bionicReading: ReaderBionicReading? = null

    // A manga page is an image, so there is no text to read aloud.
    override val readAloud: ReaderReadAloud? = null

    // Unresolved, because the picker's "use default" action has to be able to tell a series following
    // the default from one pinned to the same value the default happens to be.
    override val orientation: Flow<Int> = viewModel.state
        .map { it.manga?.readerOrientation?.toInt() ?: ReaderOrientation.DEFAULT.flagValue }

    override val resolvedOrientation: Flow<Int> =
        combine(orientation, readerPreferences.defaultOrientationType.changes(), ::resolveOrientation)

    override val keepScreenOn: Flow<Boolean> = readerPreferences.keepScreenOn.changes()

    override fun setOrientation(flagValue: Int) =
        viewModel.setMangaOrientationType(ReaderOrientation.fromPreference(flagValue))

    override fun setKeepScreenOn(enabled: Boolean) = readerPreferences.keepScreenOn.set(enabled)

    // Resolved rather than read off the stored flag, because auto-webtoon overrides a series to long
    // strip at open time without writing the preference.
    override fun createViewport(host: ReaderActivity): ReaderViewport =
        MangaViewport(
            viewer = ReadingMode.toViewer(viewModel.getMangaReadingMode(), host),
            // A scrub is drawn from the visible chapter's page count, so it resolves its target there
            // too. Resolving it against the active chapter paired one chapter's index with another's
            // list for as long as the model took to swap, which is the tear the chrome comment names.
            visibleChapter = { viewModel.state.value.visibleChapter },
            activeChapter = { viewModel.state.value.currentChapter },
            interval = readerPreferences.autoScrollInterval,
            speed = readerPreferences.autoScrollSpeed,
            shownPage = shownPage,
            input = object : MangaViewportInput {
                override val navigation get() = host.settingsViewModel.navigation.value
                override val volumeKeysEnabled get() = host.settingsViewModel.general.value.volumeKeysEnabled
                override val volumeKeysInverted get() = host.settingsViewModel.general.value.volumeKeysInverted
                override val menuVisible get() = viewModel.state.value.menuVisible

                override fun toggleMenu() = host.toggleMenu()
            },
        )

    /**
     * The page a paged auto-scroll counts on, ready once its image is. Keyed by the page object rather
     * than its index, so a reloaded chapter's page counts as a new one and its countdown starts over.
     */
    internal val shownPage: Flow<ShownPage> = viewModel.state
        .map { state -> state.position?.progress?.pageIndex?.let { state.visibleChapter?.pages?.getOrNull(it) } }
        .distinctUntilChanged { old, new -> old === new }
        .flatMapLatest { page ->
            page?.statusFlow?.map { ShownPage(page, it == Page.State.Ready) } ?: flowOf(ShownPage(Unit, ready = false))
        }

    // Nothing to wire at creation: Mihon's updateViewer builds manga's viewport once the manga arrives in
    // state, and setChapters feeds it, which the host keeps as upstream has them.
    override fun attach(host: ReaderActivity) = Unit

    // The image viewers hold nothing of the session's beyond the host, which goes with them.
    override fun detach(viewport: ReaderViewport) = Unit

    /**
     * Binds the page-action verbs to one page, so the dialog carries a capability rather than a
     * manga type and the verbs need no argument. Novels build no equivalent, which is what makes
     * that dialog unreachable for them instead of present and dead.
     */
    fun pageActions(page: ReaderPage): ReaderPageActions = object : ReaderPageActions {
        override fun save() = viewModel.saveImage(page)

        override fun share(copyToClipboard: Boolean) = viewModel.shareImage(page, copyToClipboard)

        override fun setAsCover() = viewModel.setAsCover(page)
    }
}

/** A chapter sheet's row, as the merge group's [flags] answer for it. */
internal fun ReaderChapterItem.toReaderChapterRow(
    queued: Map<Long, Download>,
    flags: GroupChapterFlags<Chapter>,
    numberOnly: Boolean,
    words: ChapterTitleWords,
    targets: DownloadTargets,
): ReaderChapterRow {
    // A row whose download fetches another source's copy follows that copy through the queue.
    val active = targets.queuedFor(chapter.id, queued::get)
    val downloadState = downloadStateOf(active?.status) { flags.isDownloaded(chapter) }
    return ReaderChapterRow(
        id = chapter.id,
        title = chapterRowTitle(chapter.name, chapter.chapterNumber, numberOnly, words),
        subtitle = chapterSubtitle(sourceName, chapter.scanlator, chapter.details, chapter.match.language),
        dateUpload = chapter.dateUpload,
        // Mihon has no reader chapter sheet; this follows its details list, which shows the page.
        progress = ChapterProgress.Pages(chapter.lastPageRead, chapter.pageCount),
        read = flags.isRead(chapter),
        bookmark = flags.isBookmarked(chapter),
        downloadState = downloadState,
        downloadProgress = active?.progress ?: 0,
        offersDownload = targets.offersDownload(chapter.id, downloadState),
    )
}
