package reikai.presentation.migrate.flow

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import reikai.domain.entry.EntryId
import reikai.domain.library.ContentType
import reikai.presentation.migrate.PickMember
import tachiyomi.domain.manga.model.Manga

/**
 * An adapter whose search always finds a target and whose migrate is recorded. [failFor] makes that
 * entry's commit throw, which is how the failure paths are reached. Shared by both flow routes: the
 * batch list and the single-entry search screen run the same seam, and a second copy of this is how
 * the two came to be tested against different contracts.
 */
class FakeMigrationFlowAdapter(
    private val entries: List<MigrationEntry>,
    private val failFor: Set<EntryId> = emptySet(),
    /** Migrating this entry hangs until the test cancels the batch, so the rows after it in the
     *  batch are left accepted and un-run, which is the state a cancelled batch really produces. */
    private val blockOn: EntryId? = null,
    /** These entries find nothing, the state the hide-unmatched toggle acts on. */
    private val matchless: Set<EntryId> = emptySet(),
    private val tuning: MigrationTuning = MigrationTuning(),
    /** The suggestion's chapter number. Null is the real starting point for a search hit: the count
     *  arrives later, from the peek. */
    private val suggestionLatestChapter: Double? = 2.0,
    /** What the count peek fills in, or null for a peek that answers nothing. */
    private val peekLatestChapter: Double? = null,
    /** The library entries the favorites picker lists for any source. */
    private val favorites: List<MigrationFavorite> = emptyList(),
    /** The rows a browsed pick can be read back from; each reads back as this entry's candidate, keyed
     *  `stored:<id>` so a test can tell two picks apart. */
    private val storedIds: Set<Long> = emptySet(),
    /** Runs before a browsed pick is read back, so a test can hold one read back. */
    private val beforeStored: suspend (id: Long) -> Unit = {},
    /** What resolving a candidate answers: by default the candidate as it stands, freshly synced. */
    private val onResolve: suspend (MigrationCandidate) -> ResolvedTarget? = { ResolvedTarget(it, syncedNow = true) },
    /** Runs before a manual search answers, so a test can hold one back or make it throw. */
    private val beforeCandidates: suspend (query: String) -> Unit = {},
    /** The options the entries are offered. */
    private val offered: Set<MigrationDataFlag> = MigrationDataFlag.entries.toSet(),
    /** Runs before the automatic search answers, so a test can make it throw. */
    private val beforeSuggest: suspend (entry: MigrationEntry) -> Unit = {},
    /** Runs before a migration, so a test can make it throw. */
    private val beforeMigrate: suspend (entry: MigrationEntry) -> Unit = {},
) : MigrationFlowAdapter {
    val migrated = mutableListOf<EntryId>()
    val blocked = CompletableDeferred<Unit>()

    /** The entries as they were handed to [migrate]. */
    val migratedEntries = mutableListOf<MigrationEntry>()

    /** The options each migration ran with. */
    val migratedWith = mutableListOf<Set<MigrationDataFlag>>()

    /** What the automatic per-row search was asked to run under. */
    val suggestedWith = mutableListOf<MigrationTuning>()

    /** The query strings the manual searches sent to a source. */
    val candidateQueries = mutableListOf<String>()

    override val contentType = ContentType.MANGA

    override suspend fun enabledSources() = listOf(
        MigrationSourceUi("target", "Target", "en", MigrationSourceIcon.NovelUrl(null)),
    )

    override fun savedSelection() = listOf("target")
    override fun persistSelection(keys: List<String>) = Unit
    override fun pinnedKeys(): Set<String> = emptySet()
    override suspend fun mergeGroupMembers(ids: List<Long>): List<PickMember> = emptyList()
    override suspend fun sourceDisplayName(sourceKey: String) = sourceKey
    override fun favorites(sourceKey: String): Flow<List<MigrationFavorite>> = flowOf(favorites)
    override fun readTuning() = tuning
    override fun persistTuning(tuning: MigrationTuning) = Unit

    @IgnorableReturnValue
    override suspend fun loadEntries(ids: List<Long>) = entries.filter { it.id.rawId in ids }

    override suspend fun suggest(
        entry: MigrationEntry,
        sourceKey: String,
        tuning: MigrationTuning,
    ): MigrationCandidate? {
        suggestedWith += tuning
        beforeSuggest(entry)
        return candidateFor(entry).takeUnless { entry.id in matchless }
    }

    @IgnorableReturnValue
    override suspend fun candidates(entry: MigrationEntry, query: String, sourceKey: String): List<MigrationCandidate> {
        candidateQueries += query
        beforeCandidates(query)
        return listOf(candidateFor(entry))
    }

    @IgnorableReturnValue
    override suspend fun resolve(candidate: MigrationCandidate) = onResolve(candidate)
    override suspend fun peekCounts(candidate: MigrationCandidate): MigrationCandidate? =
        peekLatestChapter?.let { candidate.copy(latestChapter = it) }
    override suspend fun storedCandidate(id: Long): MigrationCandidate? {
        beforeStored(id)
        return entries.firstOrNull()?.takeIf { id in storedIds }?.let(::candidateFor)?.copy(key = "stored:$id")
    }
    override suspend fun previewChapters(pairs: List<Pair<MigrationEntry, MigrationCandidate>>) =
        MigrationChapterPreview(pairs.size, 0)

    override fun savedFlags(): Set<MigrationDataFlag> = emptySet()
    override fun persistFlags(flags: Set<MigrationDataFlag>) = Unit

    @IgnorableReturnValue
    override suspend fun applicableFlags(entries: List<MigrationEntry>): Set<MigrationDataFlag> = offered

    @IgnorableReturnValue
    override suspend fun migrate(
        entry: MigrationEntry,
        target: MigrationCandidate,
        replace: Boolean,
        flags: Set<MigrationDataFlag>,
        targetJustSynced: Boolean,
    ) {
        if (entry.id == blockOn) blocked.await()
        beforeMigrate(entry)
        if (entry.id in failFor) error("migrate failed for ${entry.id}")
        migrated += entry.id
        migratedEntries += entry
        migratedWith += flags
    }

    private fun candidateFor(entry: MigrationEntry) = MigrationCandidate(
        sourceKey = "target",
        title = "Target for ${entry.title}",
        // The two counts arrive together, as they do from a real source, and the peek is skipped
        // for a candidate that already carries either one.
        chapterCount = suggestionLatestChapter?.let { 2 },
        latestChapter = suggestionLatestChapter,
        key = "target:${entry.id}",
        handle = MangaCandidateHandle(Manga.create()),
    )
}

/** A migratable entry, with the fields both routes read off it. */
fun migrationEntry(id: Long) = MigrationEntry(
    id = EntryId.Manga(id),
    title = "Entry $id",
    sourceKey = "src",
    sourceName = "Source",
    chapterCount = 1,
    latestChapter = 1.0,
    cover = null,
    payload = MigrationPayload.OfManga(Manga.create().copy(id = id)),
)
