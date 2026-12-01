package reikai.data.backup

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import reikai.domain.backup.RestoreReviewRows
import reikai.domain.entry.EntryId
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.library.StoredType
import reikai.domain.source.SourceKey
import tachiyomi.core.common.util.lang.withIOContext
import kotlin.time.Instant

/** A series a restore added, and one already in the library that may be the same series from another source. */
data class RestoreReviewCandidate(
    val restored: EntryId,
    val existing: EntryId,
    val title: String,
)

/**
 * Lists possible duplicates a restore brought in, for the user to merge or not. Off while series merging is,
 * since there is nothing to do with one then. Null when the library is too large to compare whole, rather than
 * comparing part of it and missing the copy.
 */
@Inject
class RestoreReviewReader(
    private val rows: RestoreReviewRows,
    private val preferences: ReikaiLibraryPreferences,
) {
    /**
     * [added] is each type's range of row ids the restore inserted ([RestoreSectionOutcome.addedIds]), and [endedAt]
     * when it ended, if known. A purge can free the top ids for a series added by hand later, so a row in the range
     * that joined the library after the run ended is not one it restored.
     */
    suspend fun review(
        added: Map<StoredType, LongRange>,
        endedAt: Instant?,
    ): List<RestoreReviewCandidate>? = withIOContext {
        if (added.values.all { it.isEmpty() } || !preferences.seriesMergingEnabled.get()) {
            return@withIOContext emptyList()
        }
        val candidates = ArrayList<RestoreReviewCandidate>()
        for ((type, ids) in added.entries.filterNot { it.value.isEmpty() }.sortedBy { it.key }) {
            val favorites = rows.favorites(type, MAX_REVIEW_FAVORITES + 1, MAX_REVIEW_TEXT_BYTES)
            if (favorites.size > MAX_REVIEW_FAVORITES) return@withIOContext null
            candidates += withContext(Dispatchers.Default) {
                // A row whose text was too long to read is left out of the comparison.
                val entries = favorites.mapNotNull { row ->
                    val source = row.source ?: return@mapNotNull null
                    val title = row.title ?: return@mapNotNull null
                    RestoreReviewEntry(EntryId.of(type, row.id), source, title, row.author)
                }
                val restored = favorites.mapNotNullTo(HashSet()) { row ->
                    val addedLater = endedAt != null && row.favoriteAt?.let { it > endedAt } == true
                    EntryId.of(type, row.id).takeIf { row.id in ids && !addedLater }
                }
                val blocked = favorites.filter { it.blocked }.mapTo(HashSet()) { it.id }
                selectRestoreReviewCandidates(entries, restored, blocked)
                    .take(MAX_REVIEW_CANDIDATES - candidates.size)
                    .toList()
            }
            if (candidates.size == MAX_REVIEW_CANDIDATES) break
        }
        candidates
    }
}

internal data class RestoreReviewEntry(
    val id: EntryId,
    val source: SourceKey,
    val title: String,
    val author: String?,
)

/**
 * A pair is one restored and one existing favourite of the same content type, from different sources, with the same
 * title and author ignoring case and outer spaces. Only an exact pair counts: a third copy makes the title ambiguous,
 * a blank title or author is not enough to match, and a hidden or already merged series is never suggested.
 */
internal fun selectRestoreReviewCandidates(
    entries: List<RestoreReviewEntry>,
    restored: Set<EntryId>,
    blocked: Set<Long>,
): Sequence<RestoreReviewCandidate> {
    val byTitleAndAuthor = entries.groupBy {
        Triple(it.id.contentType, it.title.trim().lowercase(), it.author?.trim()?.lowercase().orEmpty())
    }
    return byTitleAndAuthor.asSequence().mapNotNull { (key, copies) ->
        if (key.second.isEmpty() || key.third.isEmpty() || copies.size != 2) return@mapNotNull null
        val (first, second) = copies
        if (first.source == second.source) return@mapNotNull null
        if (first.id.rawId in blocked || second.id.rawId in blocked) return@mapNotNull null

        val firstRestored = first.id in restored
        if (firstRestored == (second.id in restored)) return@mapNotNull null
        val added = if (firstRestored) first else second
        val existing = if (firstRestored) second else first
        RestoreReviewCandidate(added.id, existing.id, added.title.trim().take(MAX_REVIEW_TITLE_LENGTH))
    }
}

private const val MAX_REVIEW_FAVORITES = 5_000L
private const val MAX_REVIEW_TEXT_BYTES = 512L
private const val MAX_REVIEW_CANDIDATES = 25
private const val MAX_REVIEW_TITLE_LENGTH = 160
