package reikai.novel.export

import org.jsoup.nodes.Element

/**
 * Cuts [body] to the markup a book may hold, so nothing in it loads as it opens: only what is listed here is written,
 * whatever else a chapter holds. An element unlisted goes and its text stays, an attribute unlisted goes (`xmlns` among
 * them, which turns a chapter's tags into SVG), and a style keeps the listed properties whose value names no function
 * but a colour's or `calc()`, so no `url()` or its like can be written, however it is spelled. A note's role is kept,
 * which a reader app shows a footnote by.
 */
internal fun keepBookMarkup(body: Element) {
    body.select(NOT_TEXT).forEach { it.keepingId().remove() }
    for (element in body.getAllElements().drop(1)) {
        val name = element.tagName()
        if (name !in ELEMENTS) {
            element.keepingId().unwrap()
            continue
        }
        element.attributes().asList().map { it.key }
            .filterNot { it in ATTRIBUTES || it in OWN_ATTRIBUTES[name].orEmpty() }
            .forEach(element::removeAttr)
        for (key in ROLES) {
            val roles = element.attr(key).split(SPACE).filter { it in NOTE_ROLES }
            if (roles.isEmpty()) element.removeAttr(key) else element.attr(key, roles.joinToString(" "))
        }
        if (element.hasAttr("style")) {
            val style = bookStyle(element.attr("style"))
            if (style.isEmpty()) element.removeAttr("style") else element.attr("style", style)
        }
    }
}

/** [this], its id left on an empty span in its place, so a link to it still lands once it is gone. */
internal fun Element.keepingId(): Element = apply {
    if (id().isNotEmpty()) before(Element("span").attr("id", id()))
}

// Judged as it is written, comments and line breaks taken out first, so what a reader parses is what was judged
private fun bookStyle(css: String): String = css.replace(COMMENT, " ").replace(SPACE, " ").split(';')
    .map { it.substringBefore(':').trim().lowercase() to it.substringAfter(':', "").trim() }
    .filter { (property, value) -> isBookProperty(property) && isBookValue(value) }
    .joinToString("; ") { (property, value) -> "$property: $value" }

private fun isBookValue(value: String) = value.isNotEmpty() && value.replace(VALUE, "").isEmpty()

private fun isBookProperty(name: String) =
    PROPERTY.matches(name) && (name in PROPERTIES || PROPERTY_FAMILIES.any(name::startsWith))

private val PROPERTY = Regex("[a-z-]+")
private val COMMENT = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
private val SPACE = Regex("""\s+""")

// A name is taken whole and never where a bracket follows it, so an unlisted function leaves its name behind
private val VALUE = Regex(
    """(?:rgb|rgba|hsl|hsla|calc)\(|[\p{L}\p{N}_-]++(?!\()|'[\p{L}\p{N} ,._-]*'|"[\p{L}\p{N} ,._-]*"|[ ,/%.+*!#()]""",
    RegexOption.IGNORE_CASE,
)

/** What holds no text of the chapter's own: controls, code, and media a book cannot fetch, with its fallback text. */
private const val NOT_TEXT = "input, button, select, textarea, datalist, script, style, link, title, template, " +
    "audio, video, canvas"

private val ELEMENTS = (
    "a abbr address article aside b bdi bdo big blockquote br caption center cite code col colgroup dd del details " +
        "dfn div dl dt em figcaption figure font footer h1 h2 h3 h4 h5 h6 header hr i img ins kbd li main mark nav " +
        "ol p pre q rb rp rt rtc ruby s samp section small span strike strong sub summary sup table tbody td tfoot " +
        "th thead time tr tt u ul var wbr"
    ).split(' ').toSet()

private val ATTRIBUTES = (
    "id class style title lang xml:lang epub:type role dir hidden align valign width height color face size bgcolor " +
        "border cellpadding cellspacing colspan rowspan span scope start value reversed type open"
    ).split(' ').toSet()

private val ROLES = listOf("epub:type", "role")

private val NOTE_ROLES = (
    "noteref footnote footnotes endnote endnotes rearnote rearnotes backlink " +
        "doc-noteref doc-footnote doc-endnote doc-endnotes doc-backlink"
    ).split(' ').toSet()

private val OWN_ATTRIBUTES = mapOf("a" to setOf("href"), "img" to setOf("src", "alt"))

private val PROPERTIES = (
    "color background background-color width height min-width min-height max-width max-height inline-size block-size " +
        "line-height letter-spacing word-spacing word-break word-wrap overflow-wrap hyphens vertical-align direction " +
        "unicode-bidi writing-mode float clear display visibility opacity overflow box-sizing box-shadow position " +
        "top right bottom left caption-side empty-cells table-layout ruby-align ruby-position"
    ).split(' ').toSet()

private val PROPERTY_FAMILIES =
    listOf("text", "font", "margin", "padding", "border", "list-style", "white-space", "break", "page-break")
