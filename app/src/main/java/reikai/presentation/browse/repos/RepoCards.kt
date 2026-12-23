package reikai.presentation.browse.repos

import mihon.domain.extension.model.ExtensionStore
import reikai.domain.extension.RepoStatus
import reikai.domain.extension.shownSigningKey
import reikai.domain.extension.toRepoStatus
import reikai.domain.library.ContentType
import reikai.domain.library.includes
import reikai.domain.library.mixesContentTypes
import reikai.network.RepositoryIndexTooLargeException
import reikai.novel.registry.LnRepoResult
import reikai.novel.registry.repoNameAndWebsite
import java.io.IOException

enum class RepoFormat { STORE, PLUGINS }

/** One card on the Repos screen: an extension store or an LN plugin repo, and how its last fetch went. */
data class RepoCardUi(
    val address: String,
    val format: RepoFormat,
    val name: String,
    val website: String?,
    val discord: String?,
    val signingKey: String?,
    val status: RepoStatus,
    /** The icon a store names in its index, or a plugin repo in its own details. */
    val iconUrl: String? = null,
) {
    /** What the repo serves, as far as its last fetch showed; a plugin repo only ever serves novels. */
    val contentTypes: List<ContentType>
        get() = when {
            format == RepoFormat.PLUGINS -> listOf(ContentType.NOVELS)
            status is RepoStatus.Reached -> buildList {
                if (status.manga > 0) add(ContentType.MANGA)
                if (status.novels > 0) add(ContentType.NOVELS)
            }
            else -> emptyList()
        }
}

/** A card names its content type only when the list holds both, as the download queue's cards do. */
fun showTypeBadges(cards: List<RepoCardUi>): Boolean = mixesContentTypes(cards.flatMap { it.contentTypes })

/** Under the Show setting a repo stays while it serves a shown type, or its contents are not known yet. */
fun List<RepoCardUi>.shownIn(shown: ContentType): List<RepoCardUi> =
    filter { card -> card.contentTypes.isEmpty() || card.contentTypes.any(shown::includes) }

/** A repo not fetched yet, or added since the last fetch, reads as still checking. */
fun repoCards(
    stores: List<ExtensionStore>,
    storeStatuses: Map<String, RepoStatus>?,
    pluginRepos: Set<String>,
    pluginResults: Map<String, LnRepoResult>?,
    oversizedStoreMetadata: Set<String> = emptySet(),
): List<RepoCardUi> {
    val storeCards = stores.map { store ->
        RepoCardUi(
            address = store.indexUrl,
            format = RepoFormat.STORE,
            name = store.name,
            website = store.contact.website,
            discord = store.contact.discord,
            iconUrl = store.iconUrl,
            signingKey = shownSigningKey(store.signingKey),
            status = when (val status = storeStatuses?.get(store.indexUrl)) {
                is RepoStatus.KeyChanged -> status
                else -> if (store.indexUrl in oversizedStoreMetadata) {
                    RepoStatus.IndexTooLarge
                } else {
                    status ?: RepoStatus.Checking
                }
            },
        )
    }
    val pluginCards = pluginRepos.map { url ->
        val result = pluginResults?.get(url)
        val (name, website) = repoNameAndWebsite(url, result?.info)
        RepoCardUi(
            address = url,
            format = RepoFormat.PLUGINS,
            name = name,
            website = website,
            discord = null,
            signingKey = null,
            status = result?.toRepoStatus() ?: RepoStatus.Checking,
            iconUrl = result?.info?.iconUrl,
        )
    }
    return (storeCards + pluginCards).sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
}

/**
 * Adds an address as whichever kind of repo it reads as. The plugin repo is tried first because that
 * fetch can finish reading the body, which the HTTP cache then serves to the store attempt; the other way
 * round, the store attempt stops at the first byte, so nothing is cached and the address downloads twice.
 * Both failing to connect means the address was not reached, which reads differently from one that holds no repo.
 */
suspend fun addRepoOfEitherKind(
    addPluginRepo: suspend () -> Result<Unit>,
    addStore: suspend () -> Result<Unit>,
): AddRepoOutcome {
    val plugin = addPluginRepo()
    if (plugin.isSuccess) return AddRepoOutcome.ADDED
    val store = addStore()
    if (store.isSuccess) return AddRepoOutcome.ADDED
    val pluginFailure = plugin.exceptionOrNull()
    val storeFailure = store.exceptionOrNull()
    if (pluginFailure is RepositoryIndexTooLargeException || storeFailure is RepositoryIndexTooLargeException) {
        return AddRepoOutcome.INDEX_TOO_LARGE
    }
    return when {
        pluginFailure is IOException && storeFailure is IOException -> AddRepoOutcome.UNREACHABLE
        else -> AddRepoOutcome.NOT_A_REPO
    }
}

enum class AddRepoOutcome { ADDED, INDEX_TOO_LARGE, UNREACHABLE, NOT_A_REPO }
