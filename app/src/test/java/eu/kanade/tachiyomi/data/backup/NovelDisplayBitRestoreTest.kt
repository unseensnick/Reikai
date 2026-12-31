package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelSource
import eu.kanade.tachiyomi.data.backup.models.BackupSortOverridesStored
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * A novel's chapter flags as the restorer receives them. A backup written before the title display had
 * its own local bit gets 46.sqm's remap; the literals are 46.sqm's, so the two read alike.
 */
class NovelDisplayBitRestoreTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("backups")
    fun `only an unmarked backup's local sort also sets the local display`(
        case: String,
        backup: Backup,
        flags: Long,
        expected: Long,
    ) = runTest {
        restoredFlags(backup, flags) shouldBe expected
    }

    private suspend fun restoredFlags(backup: Backup, flags: Long): Long {
        val novels = mutableListOf<BackupNovel>()
        restoreEncoded(
            backup.copy(backupNovels = listOf(BackupNovel(source = "s", url = "a", chapterFlags = flags))),
            RestoreOptions(libraryEntries = true, categories = false, appSettings = false),
            novelRestorer = mockk<NovelRestorer>(relaxed = true) {
                coEvery { restore(any(), any(), reportConflicts = any(), chapterLinks = any()) } coAnswers
                    { novels += firstArg<BackupNovel>() }
            },
        )
        return novels.single().chapterFlags
    }

    companion object {
        @JvmStatic
        fun backups() = listOf(
            Arguments.of("unmarked, local sort", Backup(backupManga = emptyList()), SORT_LOCAL, SORT_AND_DISPLAY_LOCAL),
            Arguments.of(
                "with the sort-override marker",
                Backup(backupManga = emptyList(), backupSortOverridesStored = BackupSortOverridesStored()),
                SORT_LOCAL,
                SORT_LOCAL,
            ),
            Arguments.of(
                "naming its novel sources",
                Backup(backupManga = emptyList(), backupNovelSources = listOf(BackupNovelSource("S", "s"))),
                SORT_LOCAL,
                SORT_LOCAL,
            ),
            Arguments.of("unmarked, no local sort", Backup(backupManga = emptyList()), 0x00000100L, 0x00000100L),
        )

        // 46.sqm: chapter_flags | 67108864 WHERE chapter_flags & 16777216 != 0
        const val SORT_LOCAL = 16777216L
        const val SORT_AND_DISPLAY_LOCAL = 16777216L or 67108864L
    }
}
