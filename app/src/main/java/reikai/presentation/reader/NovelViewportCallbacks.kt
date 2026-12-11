package reikai.presentation.reader

import reikai.domain.reader.ChapterProgress

/**
 * What a novel viewport reports to its session and asks of its host, one contract for both renderers.
 * The provider builds one value and hands it to whichever viewport the rendering mode picks, so the two
 * cannot be wired differently.
 */
class NovelViewportCallbacks(
    /** Whether a volume key scrolls right now: the setting, and the menu being down. Which way and how
     *  far a press scrolls come from the settings pushed last. */
    val volumeKeysActive: () -> Boolean,
    /** Both carry the chapter measured, not just the number: at a boundary the reader is already in
     *  the next chapter while the model still has the previous one, and an unnamed percentage lands
     *  on whichever the model happens to hold. */
    val onProgressChanged: (chapterId: Long, progress: ChapterProgress.Percent) -> Unit,
    val onProgressSettled: (chapterId: Long, progress: ChapterProgress.Percent) -> Unit,
    /** The line at the top of the screen as characters into its chapter (`shownCharPrefix`), null while
     *  the chapter's text starts on screen. Sent when it changes. */
    val onTopLine: (chapterId: Long, line: Int?) -> Unit,
    val onToggleMenu: () -> Unit,
    /** Swipe-between-chapters, forward or back. */
    val onStepChapter: (forward: Boolean) -> Unit,
    /** Which chapter the reader is in, whenever that changes. The window is the only reason it can
     *  differ from the one the model last opened. */
    val onVisibleChapter: (chapterId: Long) -> Unit,
    /** The reader asking again for the chapter beyond an edge that would not load. */
    val onRetryBoundary: (forward: Boolean) -> Unit,
    /** The cutout inset in dp, which the WebView page's CSS pixels are, zero when the host already pads
     *  clear of it. Read per load and again when insets arrive, since only the window knows it. */
    val cutoutTopDp: () -> Int,
    /** Whether a chapter fits on one screen, whenever that answer changes. Such a chapter has no
     *  scroll room, so the model reads it when the reader steps forward from it. */
    val onChapterFits: (chapterId: Long, fits: Boolean) -> Unit,
    /** A chapter's last line reached the screen, once its images had landed. The model reads the
     *  novel's last chapter on it, since nothing follows that one to be left into. */
    val onChapterEndSeen: (chapterId: Long) -> Unit,
    /** Every frame the page scrolled, in pixels, with whether a finger is on it: the viewport's own scrolls
     *  (seek, keys, read aloud, auto-scroll) are never [touching]. The provider hides the menu by MenuHideOnScroll. */
    val onScrolled: (dyPx: Int, touching: Boolean) -> Unit,
    /** The reader asked for a page turn (a tap, a swipe, a key), said before the turn reports where it went.
     *  Auto-scroll's turns are not the reader's and never say it. */
    val onReaderTurned: () -> Unit,
    /** A new page is on screen in paged reading, drawn, which is when an e-ink screen is flashed clean. */
    val onPageTurned: () -> Unit,
    /** The page on screen and how many the chapter has, whenever either changes in paged reading. */
    val onPageShown: (page: Int, count: Int) -> Unit,
    /**
     * The reader asked to see a chapter's picture full screen ([NovelPictureGesture]); [model] is what coil
     * loads. [chapterTitle] is the chapter the picture is in, which a window spanning chapters need not have current.
     */
    val onPictureOpened: (model: Any, chapterTitle: String?) -> Unit = { _, _ -> },
    /** A long press on a translated stretch, or Show original on a selection: [indices] are the `data-rk-src` of the
     *  stretches, in chapter [chapterId]. */
    val onOriginalAsked: (chapterId: Long, indices: List<Int>) -> Unit = { _, _ -> },
    /** Translate on selected text, with the text; null hides the item, as does [translationOn] answering false. */
    val onTranslateAsked: ((text: String) -> Unit)? = null,
    /** Spell as on selected text, with the text; null hides the item, as does [translationOn] answering false. */
    val onSpellAsked: ((text: String) -> Unit)? = null,
    /** Whether translation is switched on, read as each selection menu opens, since it can come on with a viewport
     *  built; while off no menu offers Translate or Spell as, nor the WebView page's Show original. */
    val translationOn: () -> Boolean = { false },
    val onWebLink: ((String) -> Unit)? = null,
)
