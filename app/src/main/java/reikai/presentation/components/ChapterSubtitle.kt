package reikai.presentation.components

import eu.kanade.tachiyomi.util.system.LocaleHelper
import reikai.domain.entry.ChapterDetails
import reikai.domain.entry.LOCKED_MARK
import reikai.domain.entry.isLocked

/**
 * The one line under a chapter's title, for both details adapters and both reader chapter sheets; null when there is
 * nothing to say. Blanks are dropped here because the row draws its separator on a null check. The symbols are the
 * ones sources put in a chapter's name before the app took them apart, and a screen reader speaks them.
 */
fun chapterSubtitle(
    sourceName: String?,
    scanlator: String?,
    details: ChapterDetails = ChapterDetails.NONE,
    language: String? = null,
): String? =
    listOfNotNull(
        subtitlePart(sourceName),
        LOCKED_MARK.takeIf { details.contentAccess.isLocked() },
        subtitlePart(language?.let(LocaleHelper::getLocalizedDisplayName)),
        subtitlePart(scanlator),
        subtitlePart(details.note),
        "♫".takeIf { details.hasMusic },
    ).joinToString(" • ").ifEmpty { null }

/**
 * One piece of that line, or nothing. Blank is nothing: the row tests each piece for null before it
 * draws a separator, so a blank one reaches the screen as a bullet with no text after it. The row
 * itself normalises through this too, so a caller that composes its subtitle some other way is still
 * safe.
 */
fun subtitlePart(value: String?): String? = value?.takeIf { it.isNotBlank() }

/**
 * The source names a chapter row's subtitle leads with, by merge group member: all of them in a merged
 * group, none for a group of one. Decided by membership, never by whose chapters a list happens to show,
 * since a stitch drawing every unit from one member, or a source-scoped reader, still reads a merged group.
 */
fun <K> mergeSourceLabels(members: Map<K, String>): Map<K, String> = if (members.size > 1) members else emptyMap()
