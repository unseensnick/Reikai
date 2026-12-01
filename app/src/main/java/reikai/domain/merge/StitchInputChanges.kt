package reikai.domain.merge

import exh.pref.DelegateSourcePreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import reikai.domain.library.ContentType
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.manga.GallerySources
import tachiyomi.domain.source.service.SourceManager

/**
 * Emits whenever something the stored stitch is built from changes while a library is open: a group
 * gaining or losing a member, a member leaving or rejoining the library (the stitch counts only the
 * library's), [contentType]'s own preferred-source list, which picks each group's trunk, or [installedSources],
 * the type's installed sources as its stitch reads them (manga's gallery check). Nothing else
 * rewrites the stitch between library updates, so a library reconciles on this rather than on
 * membership alone, which left every merged badge on the old trunk after a Preferred sources edit.
 */
fun stitchInputChanges(
    contentType: ContentType,
    repository: MergeGroupRepository,
    preferences: ReikaiLibraryPreferences,
    installedSources: Flow<Any>,
): Flow<Unit> {
    val preferredSources: Flow<List<Any>> = when (contentType) {
        ContentType.ALL -> error("A stitch belongs to one content type")
        ContentType.MANGA -> preferences.preferredMangaSources.changes()
        ContentType.NOVELS -> preferences.preferredNovelSources.changes()
    }
    return combine(
        repository.getLibraryMembershipsAsFlow(contentType),
        preferredSources,
        installedSources,
    ) { memberships, sources, installed -> Triple(memberships, sources, installed) }
        .distinctUntilChanged()
        .map { }
}

/**
 * Manga's [stitchInputChanges] `installedSources`: the installed source ids and the delegated-sources switch,
 * since a delegated source answers [GallerySources.isGallerySource] only while that switch is on.
 */
fun mangaStitchSources(sourceManager: SourceManager, delegate: DelegateSourcePreferences): Flow<Any> = combine(
    sourceManager.sources.map { sources -> sources.mapTo(HashSet()) { it.id } },
    delegate.delegateSources().changes(),
    ::Pair,
)

/**
 * Reconciles [contentType]'s merged groups each time [stitchInputChanges] emits, for as long as it is collected:
 * a newly grouped entry's chapters have no cross-source identities until a reconcile writes them. Each library
 * runs it for its own type, so a change to one type's inputs leaves the other type's groups unread.
 */
suspend fun ReconcileMergedChapters.reconcileOnStitchInputChanges(
    contentType: ContentType,
    repository: MergeGroupRepository,
    preferences: ReikaiLibraryPreferences,
    installedSources: Flow<Any>,
) = stitchInputChanges(contentType, repository, preferences, installedSources).collectLatest { await(contentType) }
