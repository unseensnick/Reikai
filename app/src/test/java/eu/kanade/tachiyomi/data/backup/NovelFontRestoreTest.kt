package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelFont
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.library.StoredType
import reikai.novel.font.NovelFontManager
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers

/** The reader fonts a backup carries come back through the real restore, with the App settings that name them. */
class NovelFontRestoreTest {

    private val restored = mutableListOf<Pair<String, List<Byte>>>()
    private val fonts = mockk<NovelFontManager> {
        // Slow, so a library that waited on the fonts would land after them
        coEvery { restore(any(), any()) } coAnswers {
            delay(500)
            order += "font"
            restored += firstArg<String>() to secondArg<ByteArray>().toList()
            true
        }
    }

    private val order = mutableListOf<String>()
    private val preferences = mockk<PreferenceRestorer> {
        // Slower than the font read, which shares the one virtual clock through the IO dispatcher.
        coEvery { restoreApp(any(), any(), any(), any()) } coAnswers {
            delay(200)
            order += "settings"
            emptyList()
        }
    }

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    private suspend fun restore(appSettings: Boolean) = restoreEncoded(
        Backup(emptyList(), backupNovelFonts = listOf(BackupNovelFont("Literata.ttf", byteArrayOf(0, 1, 0, 0)))),
        RestoreOptions(libraryEntries = false, categories = false, appSettings = appSettings, sourceSettings = false),
        novelFonts = fonts,
        preferenceRestorer = preferences,
    )

    /** A font restored under a cleaned name rewrites the reader setting, which a later settings restore would undo. */
    @Test
    fun `the reader fonts restore after the settings that name them`() = runTest {
        restore(appSettings = true)

        order shouldBe listOf("settings", "font")
    }

    // After the settings, since an older backup's series name a translation prompt only they may hold
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `each library restores after the app settings, without waiting on the fonts`(type: StoredType) = runTest {
        restoreEncoded(
            Backup(
                listOf(BackupManga(source = 1L, url = "/m", title = "T")).takeIf { type == StoredType.MANGA }.orEmpty(),
                backupNovels = listOf(BackupNovel(source = "s", url = "/n", title = "T"))
                    .takeIf { type == StoredType.NOVELS }.orEmpty(),
                backupNovelFonts = listOf(BackupNovelFont("Literata.ttf", byteArrayOf(0, 1, 0, 0))),
            ),
            RestoreOptions(categories = false, appSettings = true, sourceSettings = false),
            mangaRestorer = mockk<MangaRestorer>(relaxed = true) {
                coEvery { restore(any(), any(), any(), reportConflicts = any(), chapterLinks = any()) } answers {
                    order += "entry"
                }
            },
            novelRestorer = mockk<NovelRestorer>(relaxed = true) {
                coEvery { restore(any(), any(), any(), any(), reportConflicts = any(), chapterLinks = any()) } answers {
                    order += "entry"
                }
            },
            novelFonts = fonts,
            preferenceRestorer = preferences,
        )

        // The whole order, so a restore that skipped the fonts beside a library could not pass.
        order shouldBe listOf("settings", "entry", "font")
    }

    @Test
    fun `a backup's reader fonts come back with App settings`() = runTest {
        restore(appSettings = true)

        restored shouldBe listOf("Literata.ttf" to listOf<Byte>(0, 1, 0, 0))
    }

    @Test
    fun `a restore without App settings leaves the reader fonts out`() = runTest {
        restore(appSettings = false)

        restored shouldBe emptyList()
    }
}
