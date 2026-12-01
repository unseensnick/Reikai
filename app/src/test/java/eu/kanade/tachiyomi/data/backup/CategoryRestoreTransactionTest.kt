package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.backup.restore.restorers.CategoriesRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.data.backup.RestoreCategoryOrder
import reikai.domain.db.Transactions

/**
 * A restore creates both libraries' categories and puts them in the backup's order in one transaction, so a
 * stop between the two creates none, and a rerun never reads the rows it made as the device's own.
 */
class CategoryRestoreTransactionTest {

    private var depth = 0
    private var runs = 0

    // Which outermost transaction each step ran in, null outside one, so four separate commits cannot pass.
    private val runOf = mutableMapOf<String, Int?>()

    private fun runNow() = runs.takeIf { depth > 0 }

    private val transactions = object : Transactions {
        override suspend fun <T> run(block: suspend () -> T): T {
            if (depth++ == 0) runs++
            return try {
                block()
            } finally {
                depth--
            }
        }
    }

    @Test
    fun `creating the categories and ordering them commit together`() = runTest {
        restoreEncoded(
            Backup(emptyList(), backupCategories = listOf(BackupCategory(name = "Reading", order = 1))),
            RestoreOptions(libraryEntries = false, appSettings = false, sourceSettings = false),
            categoriesRestorer = mockk<CategoriesRestorer>(relaxed = true) {
                coEvery { this@mockk.invoke(any(), any(), any(), any()) } answers { runOf["manga"] = runNow() }
            },
            novelRestorer = mockk<NovelRestorer>(relaxed = true) {
                coEvery { restoreCategories(any(), any()) } answers { runOf["novel"] = runNow() }
            },
            restoreCategoryOrder = mockk<RestoreCategoryOrder>(relaxed = true) {
                coEvery { existing() } answers {
                    runOf["existing"] = runNow()
                    emptySet()
                }
                coEvery { restore(any(), any(), any()) } answers { runOf["order"] = runNow() }
            },
            transactions = transactions,
        )

        runOf shouldBe mapOf("existing" to 1, "manga" to 1, "novel" to 1, "order" to 1)
    }
}
