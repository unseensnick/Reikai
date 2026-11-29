package mihon.data.extension.service

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.okio.decodeFromBufferedSource
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import mihon.data.extension.model.NetworkExtensionStore
import mihon.data.extension.model.NetworkLegacyExtension
import mihon.data.extension.model.NetworkLegacyExtensionRepo
import mihon.data.extension.model.toAvailableExtensions
import mihon.domain.extension.model.ExtensionStore
import okio.BufferedSource
import okio.buffer
import okio.gzip
import reikai.data.extension.isIReaderIndex
import reikai.data.extension.readIReaderExtensions
import reikai.data.extension.readIReaderStore
import reikai.domain.extension.StoreKeyChangedException
import reikai.domain.extension.servesAnotherStore
import reikai.network.capRepositoryIndex
import reikai.network.repositoryIndexRequest
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import kotlin.coroutines.cancellation.CancellationException

@Inject
@SingleIn(AppScope::class)
class ExtensionStoreService(
    private val network: NetworkHelper,
    private val json: Json,
    private val protoBuf: ProtoBuf,
) {
    suspend fun fetch(indexUrl: String): Result<ExtensionStore> = withIOContext { fetchStore(indexUrl) }

    private suspend fun fetchStore(indexUrl: String): Result<ExtensionStore> {
        var updatedIndexUrl: String = indexUrl
        return try {
            // RK --> bound the fetch and its transport fallback
            val response = network.client.newCall(repositoryIndexRequest(updatedIndexUrl)).awaitSuccess()
            // RK <--
            // RK: capped, so an oversized index fails the fetch
            val store = response.body.source().decompressIfGzipped().capRepositoryIndex().use { source ->
                val networkStore = when (source.peek().readByte()) {
                    // "[..."
                    0x5B.toByte() -> run {
                        if (!indexUrl.endsWith("/index.min.json")) {
                            throw IllegalArgumentException("Provided legacy store url is not valid")
                        }
                        // RK: an IReader index has no repo.json to go on to
                        readIReaderStore(indexUrl, source.peek(), json)?.let { return Result.success(it) }
                        updatedIndexUrl = indexUrl.replace("/index.min.json", "/repo.json")
                        // RK: capped
                        val repo = network.client.newCall(repositoryIndexRequest(updatedIndexUrl)).awaitSuccess()
                        repo.body.source().capRepositoryIndex().use {
                            // RK
                            json.decodeFromBufferedSource<NetworkLegacyExtensionRepo>(it)
                        }
                    }
                    // "{..."
                    0x7B.toByte() -> try {
                        json.decodeFromBufferedSource<NetworkLegacyExtensionRepo>(source.peek())
                    } catch (_: IllegalArgumentException) {
                        json.decodeFromBufferedSource<NetworkExtensionStore>(source)
                    }
                    else -> protoBuf.decodeFromByteArray<NetworkExtensionStore>(source.readByteArray())
                }

                if (networkStore is NetworkLegacyExtensionRepo && networkStore.indexV2 != null) {
                    return fetchStore(networkStore.indexV2)
                }

                networkStore.toExtensionStore(updatedIndexUrl)
            }
            Result.success(store)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) {
                "Failed to add extension store '$updatedIndexUrl'"
            }
            Result.failure(e)
        }
    }

    suspend fun getExtensions(store: ExtensionStore): Result<List<Extension.Available>> = withIOContext {
        try {
            val extensions = if (store.extensionListUrl != null) {
                // RK: bound the transport fallback for the separate listing
                val response = network.client.newCall(repositoryIndexRequest(store.extensionListUrl!!)).awaitSuccess()
                // RK: capped
                response.body.source().decompressIfGzipped().capRepositoryIndex().use { source ->
                    when (source.peek().readByte()) {
                        // "{..."
                        0x7B.toByte() -> json.decodeFromBufferedSource<NetworkExtensionStore.ExtensionList>(source)
                        else -> protoBuf.decodeFromByteArray<NetworkExtensionStore.ExtensionList>(
                            source.readByteArray(),
                        )
                    }
                        .toAvailableExtensions(store)
                }
            } else if (!store.isLegacy) {
                val response = network.client.newCall(repositoryIndexRequest(store.indexUrl)).awaitSuccess() // RK
                // RK: capped
                response.body.source().decompressIfGzipped().capRepositoryIndex().use { source ->
                    when (source.peek().readByte()) {
                        // "{..."
                        0x7B.toByte() -> json.decodeFromBufferedSource<NetworkExtensionStore>(source)
                        else -> protoBuf.decodeFromByteArray<NetworkExtensionStore>(source.readByteArray())
                    }
                        // RK --> an index signed by another key is another store, not this one's listing
                        .also { if (store.servesAnotherStore(it.signingKey)) throw StoreKeyChangedException(it.name) }
                        // RK <--
                        .extensionList!!
                        .toAvailableExtensions(store)
                }
                // RK -->
            } else if (store.isIReaderIndex) {
                network.client.newCall(
                    repositoryIndexRequest(store.indexUrl),
                ).awaitSuccess().body.source().capRepositoryIndex().use {
                    readIReaderExtensions(store, it, json)
                }
                // RK <--
            } else {
                val storeBaseUrl = store.indexUrl.removeSuffix("/repo.json")
                // RK --> bound the transport fallback for legacy listings too
                val response = network.client.newCall(
                    repositoryIndexRequest("$storeBaseUrl/index.min.json"),
                ).awaitSuccess()
                // RK <--
                // RK: capped
                response.body.source().capRepositoryIndex().use { source ->
                    json.decodeFromBufferedSource<List<NetworkLegacyExtension>>(source)
                        .map { it.toAvailableExtension(store, storeBaseUrl) }
                }
            }
            Result.success(extensions)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun BufferedSource.decompressIfGzipped(): BufferedSource {
        val isGzip = peek().use { peeked ->
            try {
                peeked.readShort().toInt() == 0x1f8b
            } catch (_: Exception) {
                false
            }
        }

        return if (isGzip) gzip().buffer() else this
    }
}
