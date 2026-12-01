package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupManga
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.chapter.LocalVolumeRepository
import reikai.domain.chapter.LooseFiles
import reikai.domain.chapter.NoLocalVolumes

class MangaLooseFilesRestoreTest {

    // The count is the behaviour: the restore runs once per series, and the table holds every local series.
    @Test
    fun `a series with no Loose files mode reads no Loose files table`() = runTest {
        MangaRestoreHarness.create().use { harness ->
            val volumes = CountingLooseReads()

            mangaRestorer(harness.database, localVolumes = volumes)
                .restore(listOf(BackupManga(source = 1, url = "a", title = "a")), emptyList())

            volumes.looseReads shouldBe 0
        }
    }

    private class CountingLooseReads : LocalVolumeRepository by NoLocalVolumes {
        var looseReads = 0

        override suspend fun loadedLooseFiles(): Map<String, LooseFiles> {
            looseReads++
            return emptyMap()
        }
    }
}
