package mihon.data.extension.repository

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import mihon.data.extension.service.ExtensionStoreService
import mihon.domain.extension.model.ExtensionStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.domain.extension.RefusedStore
import reikai.network.RepositoryIndexTooLargeException
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import java.io.IOException

/**
 * Refreshing fetches every store first and then writes them together (mihon 8066b8dfc), and a store removed
 * while its index is still being fetched stays removed (mihon fc5592ff7). The service is the network
 * boundary, so it is the one mock. A fetched index signed by another key never replaces a saved store.
 */
class ExtensionStoreRefreshTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database

    @BeforeEach
    fun setUp() = runTest {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        database = DatabaseBindings.providesDatabase(driver)
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    @Test
    fun `a store removed while its refresh is in flight stays removed`() = runTest {
        val service = mockk<ExtensionStoreService> {
            coEvery { fetch(URL) } coAnswers {
                database.extension_storeQueries.delete(URL)
                Result.success(store(URL, "Store"))
            }
        }
        val repository = ExtensionStoreRepositoryImpl(backgroundScope, service, database)
        repository.insertFromPreference(URL, "Store")

        val _ = repository.refreshAll()

        database.extension_storeQueries.getAll().awaitAsList() shouldBe emptyList()
    }

    @Test
    fun `every store is fetched before any of them is written`() = runTest {
        val namesSeenWhileFetching = mutableSetOf<String>()
        val service = mockk<ExtensionStoreService> {
            coEvery { fetch(any()) } coAnswers {
                namesSeenWhileFetching += database.extension_storeQueries.getAll().awaitAsList().map { it.name }
                Result.success(store(firstArg(), "Renamed"))
            }
        }
        val repository = ExtensionStoreRepositoryImpl(backgroundScope, service, database)
        repository.insertFromPreference(URL, "Store")
        repository.insertFromPreference(OTHER_URL, "Other")

        val _ = repository.refreshAll()

        namesSeenWhileFetching shouldBe setOf("Store", "Other")
    }

    @Test
    fun `a store whose fetch fails keeps its row while the others refresh`() = runTest {
        val service = mockk<ExtensionStoreService> {
            coEvery { fetch(URL) } returns Result.failure(IllegalStateException("offline"))
            coEvery { fetch(OTHER_URL) } returns Result.success(store(OTHER_URL, "Renamed"))
        }
        val repository = ExtensionStoreRepositoryImpl(backgroundScope, service, database)
        repository.insertFromPreference(URL, "Store")
        repository.insertFromPreference(OTHER_URL, "Other")

        val _ = repository.refreshAll()

        listOf(nameOf(URL), nameOf(OTHER_URL)) shouldBe listOf("Store", "Renamed")
    }

    @Test
    fun `a size failure is reported for only the affected store`() = runTest {
        val service = mockk<ExtensionStoreService> {
            coEvery { fetch(URL) } returns Result.failure(RepositoryIndexTooLargeException())
            coEvery { fetch(OTHER_URL) } returns Result.failure(IOException("offline"))
        }
        val repository = ExtensionStoreRepositoryImpl(backgroundScope, service, database)
        repository.insertFromPreference(URL, "Store")
        repository.insertFromPreference(OTHER_URL, "Other")

        repository.refreshAll().oversized shouldBe setOf(URL)
    }

    @Test
    fun `a store whose address now serves another key keeps its record and is reported`() = runTest {
        val service = mockk<ExtensionStoreService> {
            coEvery { fetch(URL) } returns Result.success(store(URL, "Other", signingKey = "other"))
        }
        val repository = ExtensionStoreRepositoryImpl(backgroundScope, service, database)
        repository.upsert(store(URL, "Store"))

        val refused = repository.refreshAll().refused

        listOf(refused, nameOf(URL)) shouldBe listOf(listOf(RefusedStore(URL, "Store", "other", "Other")), "Store")
    }

    @Test
    fun `a missing store can be added without replacing a row or signing key already at that address`() = runTest {
        val repository = ExtensionStoreRepositoryImpl(backgroundScope, mockk(), database)
        val existing = store(URL, "Current store", signingKey = "current")
        val missing = store(OTHER_URL, "Missing store").copy(iconUrl = "https://example.org/icon.png")
        repository.upsert(existing)

        repository.insertIfMissing(store(URL, "Backup store", signingKey = "backup"))
        repository.insertIfMissing(missing)

        repository.getAll().toSet() shouldBe setOf(existing, missing)
    }

    /** A refusal is lifted only by a refresh that reached the store, so one that could not keeps it. */
    @Test
    fun `a store whose fetch failed is not reached`() = runTest {
        val service = mockk<ExtensionStoreService> {
            coEvery { fetch(URL) } returns Result.failure(IOException("timed out"))
            coEvery { fetch(OTHER_URL) } returns Result.success(store(OTHER_URL, "Other"))
        }
        val repository = ExtensionStoreRepositoryImpl(backgroundScope, service, database)
        repository.upsert(store(URL, "Store"))
        repository.upsert(store(OTHER_URL, "Other"))

        repository.refreshAll().reached shouldBe setOf(OTHER_URL)
    }

    private suspend fun nameOf(indexUrl: String): String? =
        database.extension_storeQueries.getAll().awaitAsList().firstOrNull { it.index_url == indexUrl }?.name

    private companion object {
        const val URL = "https://example.org/index.min.json"
        const val OTHER_URL = "https://example.com/index.min.json"

        fun store(indexUrl: String, name: String, signingKey: String = "key") = ExtensionStore(
            indexUrl = indexUrl,
            name = name,
            badgeLabel = name,
            signingKey = signingKey,
            contact = ExtensionStore.Contact(website = "https://example.org", discord = null),
            isLegacy = false,
            extensionListUrl = null,
            iconUrl = null,
        )
    }
}
