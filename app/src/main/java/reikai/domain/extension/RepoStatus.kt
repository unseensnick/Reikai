package reikai.domain.extension

import eu.kanade.tachiyomi.extension.model.Extension
import reikai.network.RepositoryIndexTooLargeException
import reikai.novel.registry.LnRepoResult
import reikai.util.messageOrName

/**
 * What the last fetch of one repo gave, for an extension store and an LN plugin repo alike. The
 * counts come from that repo's own listing, so an extension two stores both list counts for each.
 */
sealed interface RepoStatus {
    data object Checking : RepoStatus

    data class Reached(val manga: Int, val novels: Int) : RepoStatus

    data class Unreachable(val message: String) : RepoStatus
    data object IndexTooLarge : RepoStatus

    /** The store's address now serves [servedName], signed by another key, so its listing is refused. */
    data class KeyChanged(val servedName: String) : RepoStatus
}

fun Result<List<Extension.Available>>.toRepoStatus(): RepoStatus = fold(
    onSuccess = { listing ->
        val novels = listing.count { it.kind != Extension.Kind.MANGA }
        RepoStatus.Reached(manga = listing.size - novels, novels = novels)
    },
    onFailure = {
        when (it) {
            is StoreKeyChangedException -> RepoStatus.KeyChanged(it.servedName)
            is RepositoryIndexTooLargeException -> RepoStatus.IndexTooLarge
            else -> RepoStatus.Unreachable(it.messageOrName)
        }
    },
)

/** Every LN plugin is a novel source. */
fun LnRepoResult.toRepoStatus(): RepoStatus = when (this) {
    is LnRepoResult.Reached -> RepoStatus.Reached(manga = 0, novels = entries.size)
    is LnRepoResult.Unreachable -> if (indexTooLarge) RepoStatus.IndexTooLarge else RepoStatus.Unreachable(message)
}
