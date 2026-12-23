package reikai.presentation.reader.text

import android.content.Context
import android.graphics.Typeface
import android.text.Layout
import android.text.Spanned
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.TextView
import logcat.LogPriority
import reikai.domain.novel.NovelTextAlign
import reikai.novel.font.NovelFontManager
import reikai.novel.font.ReaderFontSource
import reikai.novel.font.readerFontSource
import reikai.presentation.reader.NovelReaderSettings
import reikai.presentation.reader.readerTextColorInt
import tachiyomi.core.common.util.system.logcat
import kotlin.math.roundToInt

/**
 * Applies the reader's display settings to a chunk view.
 *
 * Net-new rather than ported: tsundoku's renderer styles nothing, and the equivalent lives in the
 * host viewer we deliberately did not take, reading its own preferences directly. This reads the
 * settings the session already resolved, so the native renderer and the WebView answer to one
 * source. The bundled faces are the nine files under `assets/fonts`, which the WebView mode reads too.
 */
object NovelTextStyle {

    private val typefaceCache = HashMap<String, Typeface?>()

    fun apply(view: TextView, settings: NovelReaderSettings, context: Context, fontManager: NovelFontManager) {
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, settings.fontSize.toFloat())
        // Off, as tsundoku has it, so the text sits where the WebView puts it. It also lands at every
        // chunk seam here rather than once per chapter, since a chapter is split across views.
        view.includeFontPadding = false
        view.typeface = typefaceFor(context, fontManager, settings.fontFamily)
        val lineExtra = applyLineSpacing(view, settings.lineHeight)
        (view.text as? Spanned)?.let { holdImagesOffLineSpacing(it, view.lineSpacingExtra) }
        val density = context.resources.displayMetrics.density
        // The page margin goes on the sides only; the top and bottom belong to the column, or a chapter
        // split across chunk views would repeat it at every seam. The bottom takes the line spacing the
        // framework leaves off a layout's last line, so a chunk seam spaces like any other line.
        view.setPadding(
            (settings.margins.left * density).toInt(),
            0,
            (settings.margins.right * density).toInt(),
            lineExtra.coerceAtLeast(0f).roundToInt(),
        )
        val textColor = readerTextColorInt(settings.textColor)
        view.setTextColor(textColor)
        // Underlined in the text colour, as the WebView page draws a link, not the theme's accent.
        view.setLinkTextColor(textColor)
        applyAlignment(view, settings.textAlign)
    }

    /** The ends of the page, applied once to the column that holds the chunks. [topInsetPx] clears
     *  the display cutout on top of the margin, as the WebView page's own top padding does. */
    fun applyMargins(container: View, settings: NovelReaderSettings, context: Context, topInsetPx: Int) {
        val (top, bottom) = verticalMarginsPx(settings, context, topInsetPx)
        container.setPadding(0, top, 0, bottom)
    }

    /** A chapter's top and bottom padding in pixels, which a page in paged reading keeps clear as well. */
    fun verticalMarginsPx(settings: NovelReaderSettings, context: Context, topInsetPx: Int): Pair<Int, Int> {
        val density = context.resources.displayMetrics.density
        return (settings.margins.top * density).toInt() + topInsetPx to (settings.margins.bottom * density).toInt()
    }

    /**
     * The setting is a multiple of the text size, as CSS `line-height` reads it, applied as the pixels
     * that take a line from the font's own height to that. A multiplier would scale a line holding an
     * image by the image's height. Against the font's height, which is larger, lines stood a quarter
     * further apart than the WebView page draws the same setting.
     * Requires the size and typeface to be set first. Returns the pixels added, negative when the
     * setting is tighter than the font's own height.
     */
    private fun applyLineSpacing(view: TextView, multiplier: Float): Float {
        val metrics = view.paint.fontMetricsInt
        val extra = multiplier * view.textSize - (metrics.descent - metrics.ascent)
        view.setLineSpacing(extra, 1f)
        return extra
    }

    /** A picture's line takes back the spacing its view adds under lines, as an img ignores line-height.
     *  Called on a restyle and before a render sets its text, since the span reads it at layout. */
    fun holdImagesOffLineSpacing(text: Spanned, lineSpacingExtra: Float) {
        val extra = lineSpacingExtra.roundToInt()
        text.getSpans(0, text.length, ChapterImageSpan::class.java).forEach { it.lineExtraPx = extra }
    }

    /**
     * The app theme lays text views out in the app language's direction (`textDirection` locale), which put
     * an Arabic chapter at the left with its punctuation at the wrong ends; each paragraph goes by its own
     * first letter instead. Left is where a paragraph starts, so it follows that, and Right is the right.
     * Justification is a paragraph property the framework only honours from API 26, our minimum.
     */
    private fun applyAlignment(view: TextView, align: NovelTextAlign) {
        view.textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        view.justificationMode = if (align == NovelTextAlign.JUSTIFY) {
            Layout.JUSTIFICATION_MODE_INTER_WORD
        } else {
            Layout.JUSTIFICATION_MODE_NONE
        }
        view.gravity = when (align) {
            NovelTextAlign.LEFT, NovelTextAlign.JUSTIFY -> Gravity.START
            NovelTextAlign.CENTER -> Gravity.CENTER_HORIZONTAL
            NovelTextAlign.RIGHT -> Gravity.RIGHT
        }
    }

    /** The asset cache is here because a chapter builds one view per 6000 characters. */
    private fun typefaceFor(context: Context, fontManager: NovelFontManager, family: String): Typeface =
        when (val source = readerFontSource(family)) {
            ReaderFontSource.SourceDefault -> Typeface.DEFAULT
            is ReaderFontSource.Generic -> source.family.typeface
            is ReaderFontSource.UserFile -> fontManager.typeface(source.fileName) ?: Typeface.DEFAULT
            is ReaderFontSource.Bundled -> typefaceCache.getOrPut(source.assetPath) {
                runCatching { Typeface.createFromAsset(context.assets, source.assetPath) }
                    .onFailure { logcat(LogPriority.WARN, it) { "Missing reader font asset: $family" } }
                    .getOrNull()
            } ?: Typeface.DEFAULT
        }
}
