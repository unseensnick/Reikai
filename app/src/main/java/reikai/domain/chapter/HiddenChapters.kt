package reikai.domain.chapter

import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.MergeScope
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import kotlin.time.Instant

private const val AT = "at:"

internal fun Set<String>.hasSourceMark(key: String?): Boolean = key != null && contains(key)

/**
 * The key a chapter the user hid is stored under, for manga and novels alike: the source of the entry
 * that owns the copy and the chapter's url, because a backup restore keeps those where row ids change.
 * Every reader of the hidden set builds its key here, so a site cannot drift to a key nothing stores.
 */
fun hiddenChapterKey(source: String, url: String): String = "$source|$url"

/**
 * A manga chapter's hidden key. [owner] is the manga holding this copy, which in a merge group is the
 * member it came from rather than the entry the screen opened.
 */
fun Chapter.hiddenKey(owner: Manga): String = hiddenChapterKey(owner.source.toString(), url)

/** The key an entry of the hidden set is about: itself, or the one an `at:<millis>|<key>` entry dates. */
private fun String.hiddenEntryKey(): String = if (startsWith(AT)) substringAfter('|') else this

/** This hidden set with [keys] hidden, dated [at] when they are every copy the user could see. */
fun Set<String>.hiding(keys: Set<String>, at: Instant?): Set<String> =
    if (at == null) this + keys else unhiding(keys) + keys + keys.map { "$AT${at.toEpochMilliseconds()}|$it" }

/** This hidden set without [keys] and their times. */
fun Set<String>.unhiding(keys: Set<String>): Set<String> = filterNotTo(HashSet()) { it.hiddenEntryKey() in keys }

/** Copy each verified hide and its original time. A target that already has its own mark keeps it. */
fun Set<String>.hidingAs(replacements: Map<String, String>): Set<String> {
    val copies = replacements.filter { (from, to) -> hasSourceMark(from) && !hasSourceMark(to) }
    if (copies.isEmpty()) return this
    val times = hiddenTimes()
    return unhiding(copies.values.toSet()) + copies.values + copies.mapNotNull { (from, to) ->
        times[from]?.let { "$AT$it|$to" }
    }
}

/** This hidden set with each key in [moved], and its time, under the key it moved to. */
fun Set<String>.movingHidden(moved: Map<String, String>): Set<String> = mapTo(HashSet()) { entry ->
    val key = entry.hiddenEntryKey()
    moved[key]?.let { entry.removeSuffix(key) + it } ?: entry
}

/** Only the marks of the keys in [links], and their times, under every key each one links to. */
internal fun Set<String>.hiddenAt(links: Map<String, Set<String>>): Set<String> = flatMapTo(HashSet()) { entry ->
    val key = entry.hiddenEntryKey()
    links[key].orEmpty().map { entry.removeSuffix(key) + it }
}

/** When each hidden key was hidden. A time without its key is an older version's unhide, and counts for nothing. */
private fun Set<String>.hiddenTimes(): Map<String, Long> = asSequence()
    .filter { it.startsWith(AT) && it.hiddenEntryKey() in this }
    .mapNotNull { entry ->
        entry.removePrefix(AT).substringBefore('|').toLongOrNull()?.let { entry.hiddenEntryKey() to it }
    }
    .toMap()

/**
 * From when a copy could be seen in a merged list: fetched, and its entry in the library. [addedAt] is stored anew
 * each time an entry is added, so one taken out and added back keeps its chapters' old [fetchedAt] but not this.
 */
internal fun seenFrom(fetchedAt: Instant, addedAt: Instant?): Instant = maxOf(fetchedAt, addedAt ?: fetchedAt)

/**
 * Which chapters this hidden set hides, the one rule every surface asks. In source scope, or outside [stitch], a
 * chapter answers for itself. A merged chapter is one row, judged by its copies in [listed], those the caller may
 * show: one hidden under All stays hidden unless a copy the user did not hide was already there, which they could
 * see ([seenFrom]), so a copy that came later does not bring it back. With no time to tell by, the copy the list shows
 * decides.
 */
fun <T> Set<String>.hiddenRows(
    scope: MergeScope,
    listed: List<T>,
    stitch: List<ChapterUnit>,
    id: (T) -> Long,
    key: (T) -> String?,
    seenFrom: (T) -> Instant,
): (T) -> Boolean {
    if (isEmpty()) return { false }
    val isKeyHidden = { copy: T -> hasSourceMark(key(copy)) }
    val copies = scope.copiesIn(stitch)
    if (copies.isEmpty()) return isKeyHidden
    val times = hiddenTimes()
    val byId = listed.associateBy(id)
    val unitOf = copies.associate { it.chapterId to it.unit }
    val hiddenUnits = copies.filter { it.chapterId in byId }.groupBy { it.unit }.mapValues { (_, units) ->
        val row = units.sortedBy { it.copyOrder }.map { byId.getValue(it.chapterId) }
        val hiddenAt = row.mapNotNull { copy -> key(copy)?.let(times::get) }.maxOrNull()
        if (hiddenAt == null) {
            isKeyHidden(row.first())
        } else {
            row.all { isKeyHidden(it) || seenFrom(it).toEpochMilliseconds() > hiddenAt }
        }
    }
    return { chapter -> unitOf[id(chapter)]?.let(hiddenUnits::get) ?: isKeyHidden(chapter) }
}

/** [hiddenRows] of manga chapters, each keyed by the manga [ownerOf] says holds it. */
fun Set<String>.hiddenRows(
    scope: MergeScope,
    listed: List<Chapter>,
    stitch: List<ChapterUnit>,
    ownerOf: (Chapter) -> Manga?,
): (Chapter) -> Boolean =
    hiddenRows(scope, listed, stitch, {
        it.id
    }, { chapter -> ownerOf(chapter)?.let(chapter::hiddenKey) }) { seenFrom(it.dateFetch, ownerOf(it)?.favoriteAt) }
