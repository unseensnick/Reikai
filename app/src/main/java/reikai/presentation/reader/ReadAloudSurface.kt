package reikai.presentation.reader

import reikai.novel.translate.TranslationStatus

/** A paragraph of a chapter, counted as [ReadAloudSurface.paragraphs] counts them. */
data class ReadAloudPosition(val chapterId: Long, val paragraph: Int)

/**
 * What read-aloud needs from a text renderer: the chapter as paragraphs, where the reader is, and a
 * mark on the paragraph being spoken. Both renderers count paragraphs by one rule, so a position saved
 * in one names the same text in the other: a non-blank line of the text as shown, with whitespace runs
 * collapsed to one space, trimmed, object-replacement characters removed, ruby readings and a bilingual
 * original left out. `TextViewportContractTest` holds both renderers to it. Every question is answered,
 * with null once the document it was asked of is replaced or destroyed, so a caller waits on none with a timeout.
 */
interface ReadAloudSurface {

    /** The chapter's paragraphs as this renderer shows them, or null when it does not hold the chapter. */
    suspend fun paragraphs(chapterId: Long): List<String>?

    /** Whether a chapter this renderer holds was translated, or null when it does not hold the chapter. */
    fun translationOf(chapterId: Long): TranslationStatus? = null

    /** The first paragraph at least partly on screen and clear of the chrome ([TextViewport.setObscured]),
     *  or null while nothing is rendered. */
    suspend fun firstVisibleParagraph(): ReadAloudPosition?

    /**
     * Marks [position] as the one being spoken, clearing any earlier mark, or only clears for null.
     * [range] narrows the mark to part of the paragraph, in offsets of its text as [paragraphs] gives it,
     * and the whole paragraph is marked for null. With "keep in view" on, what is marked is scrolled to
     * when not fully on screen, which is never a drag: it steps no chapter. [follows] false only marks,
     * for a pause, where the reader may have scrolled away. The position is kept with highlighting off,
     * so following still works, and it is dropped with its chapter.
     */
    fun highlight(position: ReadAloudPosition?, range: IntRange? = null, follows: Boolean = true)
}
