package reikai.presentation.reader

/** A viewport's callbacks for a test of its selection menu, everything else doing nothing. */
internal fun selectionCallbacks(
    translationOn: () -> Boolean = { true },
    onTranslate: (String) -> Unit = {},
    onSpell: (String) -> Unit = {},
    onOriginal: (Long, List<Int>) -> Unit = { _, _ -> },
) = NovelViewportCallbacks(
    volumeKeysActive = { false },
    onProgressChanged = { _, _ -> },
    onProgressSettled = { _, _ -> },
    onTopLine = { _, _ -> },
    onToggleMenu = {},
    onStepChapter = {},
    onVisibleChapter = {},
    onRetryBoundary = {},
    cutoutTopDp = { 0 },
    onChapterFits = { _, _ -> },
    onChapterEndSeen = {},
    onScrolled = { _, _ -> },
    onReaderTurned = {},
    onPageTurned = {},
    onPageShown = { _, _ -> },
    onOriginalAsked = onOriginal,
    onTranslateAsked = onTranslate,
    onSpellAsked = onSpell,
    translationOn = translationOn,
)
