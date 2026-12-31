package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelCategory
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource

/**
 * The categories a restore hands each entry to file it under, over the real BackupRestorer and an
 * encoded backup: the backup's own with Categories on, none with it off, so an entry is never filed
 * under a same-named category the device already had.
 */
class RestoreCategoryGateConformanceTest {

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `with Categories off an entry is filed under no category`(type: Type) = runTest {
        type.categoryNamesHanded(categories = false) shouldBe emptyList()
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `with Categories on an entry is filed under the backup's categories`(type: Type) = runTest {
        type.categoryNamesHanded(categories = true) shouldBe listOf("Reading")
    }

    @ParameterizedTest(name = "{0}, keep {1}")
    @MethodSource("keeps")
    fun `the choice to keep library categories reaches the entry's restorer`(type: Type, keep: Boolean) = runTest {
        type.restore(RestoreOptions(appSettings = false, keepLibraryCategories = keep)).second shouldBe keep
    }

    companion object {
        @JvmStatic
        fun keeps() = Type.entries.flatMap { type -> listOf(true, false).map { Arguments.of(type, it) } }
    }

    enum class Type {
        MANGA {
            override suspend fun restore(options: RestoreOptions): Pair<List<String>, Boolean> {
                var handed: Pair<List<String>, Boolean>? = null
                val restorer = mockk<MangaRestorer>(relaxed = true) {
                    coEvery { restore(any(), any(), any(), reportConflicts = any(), chapterLinks = any()) } answers {
                        handed = secondArg<List<BackupCategory>>().map { it.name } to thirdArg<Boolean>()
                    }
                }
                restoreEncoded(
                    Backup(
                        backupManga = listOf(BackupManga(source = 1, url = "a", title = "T", categories = listOf(1L))),
                        backupCategories = listOf(BackupCategory(name = "Reading", order = 1)),
                    ),
                    options,
                    mangaRestorer = restorer,
                )
                return handed!!
            }
        },
        NOVELS {
            override suspend fun restore(options: RestoreOptions): Pair<List<String>, Boolean> {
                var handed: Pair<List<String>, Boolean>? = null
                val restorer = mockk<NovelRestorer>(relaxed = true) {
                    coEvery { restore(any(), any(), any(), reportConflicts = any(), chapterLinks = any()) } answers {
                        handed = secondArg<List<BackupNovelCategory>>().map { it.name } to thirdArg<Boolean>()
                    }
                }
                restoreEncoded(
                    Backup(
                        backupManga = emptyList(),
                        backupNovels = listOf(
                            BackupNovel(source = "s", url = "a", title = "T", categories = listOf(1L)),
                        ),
                        backupNovelCategories = listOf(BackupNovelCategory(name = "Reading", order = 1)),
                    ),
                    options,
                    novelRestorer = restorer,
                )
                return handed!!
            }
        },
        ;

        /**
         * Restores one entry filed in one backed-up category; the category names and the keep choice
         * handed to its restorer.
         */
        abstract suspend fun restore(options: RestoreOptions): Pair<List<String>, Boolean>

        suspend fun categoryNamesHanded(categories: Boolean): List<String> =
            restore(RestoreOptions(libraryEntries = true, categories = categories, appSettings = false)).first
    }
}
