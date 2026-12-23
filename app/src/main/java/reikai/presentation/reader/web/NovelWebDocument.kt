package reikai.presentation.reader.web

import android.content.Context
import android.view.ViewConfiguration
import androidx.compose.ui.graphics.toArgb
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.theme.appColorScheme
import org.json.JSONObject
import reikai.domain.novel.NovelTextAlign
import reikai.presentation.components.toHexRgb
import reikai.presentation.reader.FrameScroller
import reikai.presentation.reader.NovelReaderSettings
import reikai.presentation.reader.NovelTextScale
import reikai.presentation.reader.readerBackgroundOrDefault
import reikai.presentation.reader.readerTextColorOrDefault
import reikai.presentation.reader.text.CHAPTER_IMAGE_WAIT_MS
import reikai.presentation.reader.text.CHAPTER_SWIPE_MIN_DP
import reikai.presentation.reader.text.CHAPTER_SWIPE_SIDEWAYS
import reikai.presentation.reader.text.MIN_PAGE_FIT_SCALE
import reikai.presentation.reader.text.NovelChapterSeamView
import reikai.presentation.reader.text.NovelPictureGesture
import reikai.presentation.reader.text.PAGE_SWIPE_MIN_DP
import reikai.translate.TranslationSegments
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import java.util.Locale

/**
 * The document the WebView rendering mode renders, assembled here because it is this renderer's own
 * format. Its stylesheet and engine are inlined from `assets/novel-web/`.
 *
 * Every settings-derived value goes through the sanitisers in `NovelReaderCssValues`, since a
 * restored backup can put any string in a preference and this block runs in a page holding the
 * app's cookies.
 */
object NovelWebDocument {

    fun build(
        context: Context,
        /** The app theme, whose scheme the page's own markers are drawn in. */
        uiPreferences: UiPreferences,
        chapterId: Long,
        /** Echoed by the page's ready report, so only this document's engine can open the host's gate. */
        documentToken: String,
        chapterHtml: String,
        initialFraction: Float,
        /** The line to land on in its place, as `LoadedChapter.topLine`. */
        initialLine: Int? = null,
        settings: NovelReaderSettings,
        statusBarHeightPx: Int,
        /** Where the chosen face loads from, from [NovelWebFonts], or null for a generic family. */
        fontSource: String?,
        useOriginalFonts: Boolean,
        sourceCssPriority: Boolean,
        textSelectable: Boolean,
        /** Paged reading, which the page's engine measures and moves the column for. */
        paged: Boolean,
        /** Two pages side by side, which halves the page the engine measures (NovelSpreadHost). */
        spread: Boolean = false,
        /** The chapter source's own stylesheet, which the page sets ahead of the user's snippets. */
        sourceStylesheet: String? = null,
        /** The trusted base the document loads under, whose address plus a fragment is a jump in the chapter. */
        baseUrl: String? = null,
    ): String {
        val css = NovelWebAssets.read(context, "reader.css")
        val js = NovelWebAssets.readWith(
            context,
            "reader.js",
            mapOf(
                "__SETTINGS__" to behaviourJson(settings).toString(),
                "__PAGED__" to paged.toString(),
                "__SPREAD__" to spread.toString(),
                "__SWIPE_MIN_PX__" to CHAPTER_SWIPE_MIN_DP.toString(),
                "__SWIPE_SIDEWAYS__" to CHAPTER_SWIPE_SIDEWAYS.toString(),
                "__PAGE_SWIPE_MIN_PX__" to PAGE_SWIPE_MIN_DP.toString(),
                "__TOUCH_SLOP_PX__" to touchSlopDp(context).toString(),
                "__LONG_PRESS_MS__" to ViewConfiguration.getLongPressTimeout().toString(),
                "__PICTURE_OPENS_ON_TAP__" to NovelPictureGesture.opensOnTap(paged).toString(),
                "__MIN_PAGE_FIT_SCALE__" to MIN_PAGE_FIT_SCALE.toString(),
                "__INITIAL_FRACTION__" to initialFraction.coerceIn(0f, 1f).toString(),
                "__INITIAL_LINE__" to (initialLine?.coerceAtLeast(0) ?: -1).toString(),
                "__IMAGE_WAIT_MS__" to CHAPTER_IMAGE_WAIT_MS.toString(),
                "__FRAMES_PER_SECOND__" to FrameScroller.FRAMES_PER_SECOND.toString(),
                "__IMAGE_ROUTE__" to NovelWebSnippets.jsLiteral(NovelWebImages.PAGE_ROUTE),
                "__RETRY_PARAM__" to NovelWebSnippets.jsLiteral(NovelWebImages.RETRY),
                "__DOCUMENT_TOKEN__" to NovelWebSnippets.jsLiteral(documentToken),
                // The seam names both chapters under these, the way TransitionText does. Resolved
                // here because the page has no resources of its own.
                "__LABEL_FINISHED__" to context.label(MR.strings.transition_finished),
                "__LABEL_NEXT__" to context.label(MR.strings.transition_next),
                "__LABEL_NO_NEXT__" to context.label(MR.strings.transition_no_next),
                "__LABEL_DOWNLOADED__" to context.label(MR.strings.label_downloaded),
                "__LABEL_IMAGE_ERROR__" to context.label(MR.strings.decode_image_error),
                "__LABEL_RETRY__" to context.label(MR.strings.action_retry),
                // Through the stylesheet's literal, which carries no underscore, so a token the address names
                // is never filled in.
                "__BASE_URL__" to (baseUrl?.let(::sourceCssLiteral) ?: "null"),
                "__SOURCE_CSS__" to sourceCssLiteral(sourceStylesheet.orEmpty()),
                // Last, because the tokens are replaced in order and a stylesheet naming one of the
                // tokens above would otherwise have it filled in, the document token included.
                "__CSS_SNIPPETS__" to NovelWebSnippets.jsLiteral(settings.webSnippets.css),
            ),
        )
        // The engine is in the head so it runs before the chapter: it holds the bridge and its token
        // before any script the chapter carries can reach them, and a chapter whose markup never
        // closes (a stray `<plaintext>`) cannot swallow the engine as text.
        // Built line by line rather than trimmed: the chapter is megabytes with its images inlined, and
        // trimming the whole document copied it for nothing, since its own lines carry no indent.
        return buildString {
            appendLine("<!DOCTYPE html>")
            appendLine("<html>")
            appendLine("<head>")
            appendLine("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, maximum-scale=1\">")
            appendLine("<style id=\"rk-font-face\">${fontFace(settings.fontFamily, fontSource)}</style>")
            appendLine("<style>")
            appendLine(":root { ${variables(settings, statusBarHeightPx)} ${chromeVariables(context, uiPreferences)} }")
            appendLine(css)
            appendLine(overrides(useOriginalFonts, sourceCssPriority))
            appendLine(if (textSelectable) "" else "body { -webkit-user-select: none; user-select: none; }")
            appendLine("</style>")
            appendLine("<style id=\"rk-source-css\"></style>")
            appendLine("<style id=\"rk-snippets\"></style>")
            append("<script>").append(js).appendLine("</script>")
            appendLine("</head>")
            appendLine("<body>")
            appendLine("<div id=\"rk-chapters\">")
            append("<div class=\"rk-chapter\" data-rk-chapter-id=\"").append(chapterId).append("\">")
            append(chapterHtml).appendLine("</div>")
            appendLine("</div>")
            appendLine("</body>")
            append("</html>")
        }
    }

    /**
     * A source's stylesheet as a page string literal. The source is untrusted, so the literal is
     * [NovelWebSnippets.jsLiteral]'s, which no `</script>` can close, and carries no underscore either:
     * the tokens are replaced in order, so one named in its text would otherwise be filled in.
     */
    fun sourceCssLiteral(css: String): String = NovelWebSnippets.jsLiteral(css).replace("_", "\\u005f")

    /**
     * The custom properties the stylesheet reads. Rewriting these is how a settings change reflows in
     * place, so every value a setting can move is one of them rather than baked into the document.
     */
    fun variables(settings: NovelReaderSettings, statusBarHeightPx: Int): String = buildString {
        append("--rk-background:").append(readerBackgroundOrDefault(settings.backgroundColor)).append(';')
        append("--rk-text:").append(readerTextColorOrDefault(settings.textColor)).append(';')
        append("--rk-font-size:").append(settings.fontSize).append("px;")
        append("--rk-line-height:").append(settings.lineHeight).append(';')
        append("--rk-text-align:").append(cssTextAlign(settings.textAlign)).append(';')
        // The Default font is the device's own, which is what the native renderer draws it as
        // (Typeface.DEFAULT) and what its summary says. A serif fallback drew a different face in
        // each rendering mode from one setting.
        append("--rk-font-family:")
            .append(cssFontFamilyValue(settings.fontFamily).ifEmpty { "sans-serif" })
            .append(';')
        append("--rk-margin-top:").append(settings.margins.top).append("px;")
        append("--rk-margin-bottom:").append(settings.margins.bottom).append("px;")
        append("--rk-margin-left:").append(settings.margins.left).append("px;")
        append("--rk-margin-right:").append(settings.margins.right).append("px;")
        append("--rk-paragraph-indent:").append(settings.paragraphIndent).append("em;")
        append("--rk-paragraph-spacing:").append(settings.paragraphSpacing).append("em;")
        append("--rk-inset-top:").append(statusBarHeightPx).append("px;")
    }

    /** Left is where a paragraph starts, as the text renderer reads it: the right of an Arabic one. */
    private fun cssTextAlign(align: NovelTextAlign) = if (align == NovelTextAlign.LEFT) "start" else align.value

    /**
     * What the page's own markers are drawn with and no setting moves, so a settings push, which
     * rewrites [variables] only, leaves them alone. The seam's padding is the text renderer's (its
     * seam view), written once; the error and primary colours are the app theme's, as the text
     * renderer's gap warning and no-next notice draw their icons in them.
     */
    internal fun chromeVariables(context: Context, uiPreferences: UiPreferences): String = buildString {
        append("--rk-seam-padding-vertical:").append(NovelChapterSeamView.PADDING_VERTICAL_DP).append("px;")
        append("--rk-seam-padding-horizontal:").append(NovelChapterSeamView.PADDING_HORIZONTAL_DP).append("px;")
        // Off the Compose scheme, not the View theme: Custom exists only in Compose, its View theme the default.
        val colors = appColorScheme(context, uiPreferences)
        append("--rk-error:").append(colors.error.toArgb().toHexRgb()).append(';')
        append("--rk-primary:").append(colors.primary.toArgb().toHexRgb()).append(';')
    }

    /**
     * How the reader's display settings hold their ground against a chapter's own CSS, which wins a tie
     * on document order, hence `!important`. Ported from tsundoku's `fontOverrideCss`: forcing
     * `font-size: inherit` everywhere flattens headings, so they are restated, and so are footnote
     * markers and ruby readings, which tsundoku left at body size. A failed picture's box keeps its own
     * look through `:where`, which adds no weight, so the sized elements below still win on weight.
     */
    private fun overrides(useOriginalFonts: Boolean, sourceCssPriority: Boolean): String {
        if (sourceCssPriority) return ""
        val family = if (useOriginalFonts) "" else "font-family: var(--rk-font-family) !important;"
        val familyInherit = if (useOriginalFonts) "" else "font-family: inherit !important;"
        return """
            .rk-chapter {
              font-size: var(--rk-font-size) !important;
              line-height: var(--rk-line-height) !important;
              color: var(--rk-text) !important;
              text-align: var(--rk-text-align) !important;
              $family
            }
            .rk-chapter *:where(:not(.rk-failure, .rk-failure *)) {
              font-size: inherit !important;
              color: inherit !important;
              background-color: transparent !important;
              $familyInherit
            }
            .rk-chapter p {
              text-indent: var(--rk-paragraph-indent) !important;
              margin-bottom: var(--rk-paragraph-spacing) !important;
            }
$sizedElements
        """.trimIndent()
    }

    /** Written from the table the native renderer sizes the same elements by. */
    private val sizedElements: String = buildString {
        NovelTextScale.headings.forEachIndexed { i, size -> appendLine("h${i + 1}" em size) }
        appendLine("sup, .rk-chapter sub" em NovelTextScale.SCRIPT)
        appendLine("small" em NovelTextScale.SMALL)
        appendLine("rt" em NovelTextScale.RUBY_READING)
        append(".${TranslationSegments.ORIGINAL_CLASS}" em NovelTextScale.BILINGUAL_ORIGINAL)
    }.prependIndent("            ")

    private infix fun String.em(size: Float) = ".rk-chapter $this { font-size: ${size.toString().removeSuffix(
        ".0",
    )}em !important; }"

    /**
     * The slop [reikai.presentation.reader.text.hasTravelled] gives the native renderer, in the page's
     * CSS pixels, which are dp at initial-scale=1.
     */
    private fun touchSlopDp(context: Context): Float =
        ViewConfiguration.get(context).scaledTouchSlop / context.resources.displayMetrics.density

    private fun Context.label(resource: StringResource): String = NovelWebSnippets.jsLiteral(stringResource(resource))

    /** The block the page's own settings object is given, for what a custom property cannot express. */
    fun behaviourJson(settings: NovelReaderSettings): JSONObject = JSONObject().apply {
        put("swipe", settings.swipeGestures)
        put("bionic", settings.bionicReading)
        put("readAloud", readAloudJson(settings))
    }

    /** How the page marks and follows the spoken paragraph. The colours are CSS built from packed ints,
     *  so nothing a preference holds reaches the page's stylesheet as text. */
    private fun readAloudJson(settings: NovelReaderSettings): JSONObject = JSONObject().apply {
        put("highlight", settings.ttsHighlight)
        put("style", settings.ttsHighlightStyle.name)
        put("color", cssRgba(settings.ttsHighlightColor))
        put("textColor", cssRgba(settings.ttsHighlightTextColor))
        put("keepInView", settings.ttsKeepInView)
        put("scrollToTop", settings.ttsScrollToTop)
    }

    private fun cssRgba(argb: Int): String = "rgba(%d,%d,%d,%.3f)".format(
        Locale.ROOT,
        (argb shr 16) and 0xFF,
        (argb shr 8) and 0xFF,
        argb and 0xFF,
        ((argb ushr 24) and 0xFF) / 255f,
    )

    /**
     * The face behind the chosen family, bundled or the user's own. None for a generic family. Its
     * own style block, so a font changed with a chapter open swaps the face without a rebuild. [source] is
     * an address from [NovelWebFonts.url], whose encoding is what keeps it inside the quoted `url('...')`.
     */
    fun fontFace(family: String, source: String?): String {
        if (source == null) return ""
        return "@font-face { font-family: '${cssFontName(family)}'; src: url('$source'); }"
    }
}
