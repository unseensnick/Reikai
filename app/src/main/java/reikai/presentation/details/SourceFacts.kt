package reikai.presentation.details

import reikai.domain.entry.SourceDetails
import java.text.NumberFormat
import java.util.Locale

/**
 * What a source tells of a series that has no place of its own on the page, as the Markdown its description ends
 * with. Sources wrote these into the description themselves until the app could take them apart, and stop once it
 * can, so leaving them out would take away what the page showed. Symbols where sources used them, which need no
 * translation.
 */
fun SourceDetails.factsMarkdown(locale: Locale = Locale.getDefault()): String? {
    val numbers = NumberFormat.getIntegerInstance(locale)
    val counts = listOfNotNull(
        rating?.let { rating ->
            val votes = rating.votes?.let { " (${numbers.format(it)})" }.orEmpty()
            "★ " + String.format(locale, "%.1f", rating.score / 10.0) + votes
        },
        stats.views?.let { "👁 " + numbers.format(it) },
        stats.likes?.let { "♥ " + numbers.format(it) },
        stats.followers?.let { "🔖 " + numbers.format(it) },
    ).joinToString(" • ")
    val info = extraInfo.filter { it.value.isNotBlank() }
        .joinToString("\n") { "**${it.label.asText()}:** ${it.value.asText()}" }
    val links = externalLinks.filter { link -> webSchemes.any { link.url.startsWith(it, ignoreCase = true) } }
        .joinToString(" • ") { "[${it.label.ifBlank { it.url }.asText()}](${it.url.asDestination()})" }
    return listOf(counts, info, links).filter { it.isNotEmpty() }.joinToString("\n\n").ifEmpty { null }
}

/** The description a page shows, over what the source tells beside it. */
fun EntryDetailsUiState.shownDescription(): String? =
    listOfNotNull((translatedDescription ?: description)?.ifBlank { null }, sourceFacts)
        .joinToString("\n\n").ifEmpty { null }

private val webSchemes = listOf("https://", "http://")

private fun String.asText() = trim().replace(lineBreaks, " ").replace(markdownMarks) { "\\" + it.value }

// A space or a bracket would end the link early
private fun String.asDestination() = trim().replace(" ", "%20").replace("(", "%28").replace(")", "%29")

private val lineBreaks = Regex("\\s*[\\r\\n]+\\s*")
private val markdownMarks = Regex("[\\\\`*_\\[\\]<>#|~]")
