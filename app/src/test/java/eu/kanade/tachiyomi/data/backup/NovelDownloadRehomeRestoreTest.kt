package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.novel.NovelPreferences
import reikai.presentation.recents.EmittingPreferenceStore

/** Restored novel rows can own titles a preview build left in a label folder, which only the re-home reads. */
class NovelDownloadRehomeRestoreTest {

    @Test
    fun `restoring library entries owes the novel download re-home`() = runTest {
        val novelPreferences = NovelPreferences(EmittingPreferenceStore())

        restoreEncoded(
            Backup(backupManga = emptyList(), backupNovels = listOf(BackupNovel(source = "s", url = "a"))),
            RestoreOptions(libraryEntries = true, categories = false, appSettings = false),
            novelPreferences = novelPreferences,
        )

        novelPreferences.novelDownloadRehomeOwed().get() shouldBe true
    }
}
