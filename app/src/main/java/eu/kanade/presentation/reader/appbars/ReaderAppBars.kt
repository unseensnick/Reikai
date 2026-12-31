package eu.kanade.presentation.reader.appbars

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.reader.components.ChapterNavigator
import eu.kanade.presentation.reader.components.ChapterNavigatorType
import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import reikai.domain.reader.ChapterProgress
import reikai.presentation.reader.ReadAloudControls
import reikai.presentation.reader.ReaderActionRow
import reikai.presentation.reader.ReaderBarsFadeSpec
import reikai.presentation.reader.ReaderBarsSlideSpec
import reikai.presentation.reader.ReaderChapterStep
import reikai.presentation.reader.readAloudControlsLift
import reikai.presentation.reader.readerBarEnter
import reikai.presentation.reader.readerBarExit
import reikai.presentation.reader.readerChromeColor
import tachiyomi.presentation.core.components.material.padding

// RK: bar animation specs + scrim color moved to reikai.presentation.reader.ReaderChrome so the manga
// and novel readers share one definition. Values unchanged.

@Composable
fun ReaderAppBars(
    visible: Boolean,

    mangaTitle: String?,
    chapterTitle: String?,
    navigateUp: () -> Unit,
    onClickTopAppBar: () -> Unit,
    bookmarked: Boolean,
    onToggleBookmarked: () -> Unit,
    onOpenInWebView: (() -> Unit)?,
    onOpenInBrowser: (() -> Unit)?,
    onShare: (() -> Unit)?,

    chapterNavigatorType: ChapterNavigatorType,
    // RK: which way the chapter buttons point when the bar draws them
    readingRtl: Boolean,
    verticalNavigatorHeight: Float,
    onNextChapter: () -> Unit,
    enabledNext: Boolean,
    onPreviousChapter: () -> Unit,
    enabledPrevious: Boolean,
    // RK: a typed chapter position both readers answer, in place of page ints
    progress: ChapterProgress?,
    onSeek: (ChapterProgress) -> Unit,
    onSeekFinished: () -> Unit,

    readingMode: ReadingMode,
    onClickReadingMode: () -> Unit,
    orientation: ReaderOrientation,
    onClickOrientation: () -> Unit,
    cropEnabled: Boolean,
    onClickCropBorder: () -> Unit,
    onClickSettings: () -> Unit,
    // RK -->
    bottomButtons: List<ReaderBottomButton>,
    bottomButtonsFilled: Boolean,
    onClickChapterList: () -> Unit,
    keepScreenOn: Boolean,
    onClickKeepScreenOn: () -> Unit,
    grayscale: Boolean,
    onClickGrayscale: () -> Unit,
    onClickTextSize: (() -> Unit)?,
    onClickTheme: (() -> Unit)?,
    onClickScrollToTop: () -> Unit,
    onEditBottomButtons: () -> Unit,
    onReloadChapter: (fromSource: Boolean) -> Unit,
    onOpenCharacters: () -> Unit,
    // Drawn under the top bar, as the open chapter's translation line; null where nothing is translated
    translationLine: (@Composable () -> Unit)? = null,
    autoScrollActive: Boolean,
    onClickAutoScroll: () -> Unit,
    bionicActive: Boolean,
    onClickBionic: (() -> Unit)?,
    // Null where the session cannot read aloud, which keeps both the bar button and the controls away.
    onClickReadAloud: (() -> Unit)?,
    onLongClickReadAloud: () -> Unit,
    readAloudControlsVisible: Boolean,
    readAloudPlaying: Boolean,
    sleepTimerActive: Boolean,
    onReadFromHere: () -> Unit,
    onPreviousParagraph: () -> Unit,
    onPlayPause: () -> Unit,
    onNextParagraph: () -> Unit,
    onClickSleepTimer: () -> Unit,
    // How far the progress readout reaches up from the screen's bottom edge, 0 while it is hidden.
    readoutHeight: Dp,
    // The chrome's inner edges in window pixels, null for an end with nothing showing: the top bar's
    // bottom, and the top of the bottom bar or the read-aloud controls, whichever is higher.
    onCoverChanged: (topBarBottom: Float?, bottomChromeTop: Float?) -> Unit,
    // While the first chapter loads: the top bar shows for its WebView entry, and the bottom one, whose
    // buttons act on a chapter not there yet, stays hidden even if a tap opens the menu
    firstOpen: Boolean = false,
    // RK <--
) {
    val backgroundColor = readerChromeColor() // RK: shared scrim (see ReaderChrome)
    // RK: keeps the chapter navigator clear of a side navigation bar and a display cutout, as in landscape
    val navigatorInsets = WindowInsets.navigationBars.union(WindowInsets.displayCutout)

    // RK --> measured on the bars' slots, which take their full size as they start to enter, so a text
    // renderer gets where they settle rather than every frame of the slide. A slot sliding out is not
    // listened to and reports nothing once it is gone, so hiding clears it here.
    val topVisible = visible || firstOpen
    val bottomVisible = visible && !firstOpen
    val topShowing by rememberUpdatedState(topVisible)
    val bottomShowing by rememberUpdatedState(bottomVisible)
    var topBarBottom by remember { mutableStateOf<Float?>(null) }
    var bottomBarTop by remember { mutableStateOf<Float?>(null) }
    var controlsTop by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(topVisible) {
        if (!topVisible) topBarBottom = null
    }
    LaunchedEffect(bottomVisible) {
        if (!bottomVisible) bottomBarTop = null
    }
    val reportCover by rememberUpdatedState(onCoverChanged)
    LaunchedEffect(Unit) {
        snapshotFlow { topBarBottom to listOfNotNull(bottomBarTop, controlsTop).minOrNull() }
            .collect { (top, bottom) -> reportCover(top, bottom) }
    }
    // RK <--

    Column(modifier = Modifier.fillMaxHeight()) {
        AnimatedVisibility(
            visible = topVisible, // RK
            // RK -->
            modifier = Modifier.onGloballyPositioned {
                if (topShowing) topBarBottom = it.boundsInWindow().bottom
            },
            // RK <--
            // RK: shared top-bar transition (see ReaderChrome)
            enter = readerBarEnter(fromBottom = false),
            exit = readerBarExit(fromBottom = false),
        ) {
            Column(Modifier.background(backgroundColor)) {
                // RK: the translation line under the bar
                ReaderTopBar(
                    modifier = Modifier
                        .background(backgroundColor)
                        .clickable(onClick = onClickTopAppBar),
                    mangaTitle = mangaTitle,
                    chapterTitle = chapterTitle,
                    navigateUp = navigateUp,
                    bookmarked = bookmarked,
                    onToggleBookmarked = onToggleBookmarked,
                    onOpenInWebView = onOpenInWebView,
                    onOpenInBrowser = onOpenInBrowser,
                    onShare = onShare,
                    // RK
                    onEditBottomButtons = onEditBottomButtons,
                    onReloadChapter = onReloadChapter,
                    onOpenCharacters = onOpenCharacters,
                    firstOpen = firstOpen,
                )
                translationLine?.invoke() // RK
            }
        }

        if (chapterNavigatorType.isVertical()) { // RK: NONE draws no rail
            val sliderOnLeft = chapterNavigatorType == ChapterNavigatorType.VERTICAL_LEFT
            CompositionLocalProvider(
                LocalLayoutDirection provides if (sliderOnLeft) LayoutDirection.Ltr else LayoutDirection.Rtl,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    AnimatedVisibility(
                        visible = bottomVisible, // RK
                        // RK: shared bar animation specs (see ReaderChrome).
                        enter = slideInHorizontally(ReaderBarsSlideSpec) { if (sliderOnLeft) -it else it } +
                            fadeIn(ReaderBarsFadeSpec),
                        exit = slideOutHorizontally(ReaderBarsSlideSpec) { if (sliderOnLeft) -it else it } +
                            fadeOut(ReaderBarsFadeSpec),
                    ) {
                        // RK: Start is the rail's own edge, since the layout direction above flips with its side
                        Row(
                            modifier = Modifier.windowInsetsPadding(navigatorInsets.only(WindowInsetsSides.Start)),
                        ) {
                            Spacer(modifier = Modifier.width(MaterialTheme.padding.small))
                            Box(
                                modifier = Modifier.fillMaxHeight(),
                                contentAlignment = Alignment.BottomCenter,
                            ) {
                                ChapterNavigator(
                                    modifier = Modifier.fillMaxHeight(verticalNavigatorHeight),
                                    type = chapterNavigatorType,
                                    onNextChapter = onNextChapter,
                                    enabledNext = enabledNext,
                                    onPreviousChapter = onPreviousChapter,
                                    enabledPrevious = enabledPrevious,
                                    // RK: typed chapter position
                                    progress = progress,
                                    onSeek = onSeek,
                                    onSeekFinished = onSeekFinished,
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        } else {
            Spacer(Modifier.weight(1f))
        }

        // RK --> the read-aloud controls hang upward from a zero-height anchor on top of the bottom bar,
        // so they sit over the reader without taking layout space from it, and ride down to the screen
        // edge once the bar is gone.
        if (readAloudControlsVisible && onClickReadAloud != null) {
            DisposableEffect(Unit) { onDispose { controlsTop = null } }
            Box(
                modifier = Modifier.fillMaxWidth().height(0.dp),
                contentAlignment = Alignment.BottomCenter,
            ) {
                ReadAloudControls(
                    playing = readAloudPlaying,
                    sleepTimerActive = sleepTimerActive,
                    onReadFromHere = onReadFromHere,
                    onPreviousParagraph = onPreviousParagraph,
                    onPlayPause = onPlayPause,
                    onNextParagraph = onNextParagraph,
                    onClickSleepTimer = onClickSleepTimer,
                    modifier = Modifier
                        .wrapContentHeight(Alignment.Bottom, unbounded = true)
                        .then(
                            // Without the bar, it clears the progress readout or the system navigation bar.
                            if (bottomVisible) {
                                Modifier.padding(bottom = MaterialTheme.padding.small)
                            } else {
                                val navigationBar = WindowInsets.navigationBars.asPaddingValues()
                                Modifier.padding(
                                    bottom = readAloudControlsLift(
                                        readoutHeight,
                                        navigationBar.calculateBottomPadding(),
                                    ),
                                )
                            },
                        )
                        // Last, so the padding below the controls is not counted as covering the text.
                        .onGloballyPositioned { controlsTop = it.boundsInWindow().top },
                )
            }
        }
        // RK <--

        AnimatedVisibility(
            visible = bottomVisible, // RK
            // RK -->
            modifier = Modifier.onGloballyPositioned {
                if (bottomShowing) bottomBarTop = it.boundsInWindow().top
            },
            // RK <--
            // RK: shared bottom-bar transition (see ReaderChrome)
            enter = readerBarEnter(fromBottom = true),
            exit = readerBarExit(fromBottom = true),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small)) {
                if (chapterNavigatorType.isHorizontal()) {
                    ChapterNavigator(
                        // RK
                        modifier = Modifier.windowInsetsPadding(navigatorInsets.only(WindowInsetsSides.Horizontal)),
                        type = chapterNavigatorType,
                        onNextChapter = onNextChapter,
                        enabledNext = enabledNext,
                        onPreviousChapter = onPreviousChapter,
                        enabledPrevious = enabledPrevious,
                        // RK: typed chapter position
                        progress = progress,
                        onSeek = onSeek,
                        onSeekFinished = onSeekFinished,
                    )
                }
                // RK: the shared action row, which replaced upstream's ReaderBottomBar for both readers
                ReaderActionRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(backgroundColor)
                        .padding(horizontal = MaterialTheme.padding.small)
                        .windowInsetsPadding(WindowInsets.navigationBars),
                    // RK -->
                    enabledButtons = bottomButtons,
                    filled = bottomButtonsFilled,
                    chapterStep = ReaderChapterStep(
                        isRtl = readingRtl,
                        hasPrevious = enabledPrevious,
                        hasNext = enabledNext,
                        onPrevious = onPreviousChapter,
                        onNext = onNextChapter,
                    ).takeIf { chapterNavigatorType == ChapterNavigatorType.NONE },
                    // RK <--
                    readingMode = readingMode,
                    onClickReadingMode = onClickReadingMode,
                    orientation = orientation,
                    onClickOrientation = onClickOrientation,
                    cropEnabled = cropEnabled,
                    onClickCropBorder = onClickCropBorder,
                    onClickSettings = onClickSettings,
                    // RK -->
                    onClickChapterList = onClickChapterList,
                    onClickWebView = onOpenInWebView,
                    onClickBrowser = onOpenInBrowser,
                    onClickShare = onShare,
                    keepScreenOn = keepScreenOn,
                    onClickKeepScreenOn = onClickKeepScreenOn,
                    grayscale = grayscale,
                    onClickGrayscale = onClickGrayscale,
                    onClickTextSize = onClickTextSize,
                    onClickTheme = onClickTheme,
                    onClickScrollToTop = onClickScrollToTop,
                    onClickCharacters = onOpenCharacters,
                    autoScrollActive = autoScrollActive,
                    onClickAutoScroll = onClickAutoScroll,
                    bionicActive = bionicActive,
                    onClickBionic = onClickBionic,
                    readAloudControlsVisible = readAloudControlsVisible,
                    onClickReadAloud = onClickReadAloud,
                    onLongClickReadAloud = onLongClickReadAloud,
                    // RK <--
                )
            }
        }
    }
}
