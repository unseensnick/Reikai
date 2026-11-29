package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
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
import reikai.domain.library.ContentType
import reikai.domain.merge.AlignGroupCategories
import reikai.domain.merge.GatherGroupViewerFlags
import java.util.Collections

/**
 * A restore writes each entry's own backed-up categories, so once a type's groups are restored every
 * group is put back in its first library member's categories, and its members given one set of reader
 * flags, since a backup made before the upgrade that gathered them carries each member's own. Runs the
 * real BackupRestorer over an encoded backup holding one entry of each type.
 */
class RestoreGroupCategoriesConformanceTest {

    @ParameterizedTest
    @EnumSource(ContentType::class, names = ["MANGA", "NOVELS"])
    fun `a restore aligns the type's groups' categories and reader flags once its groups are restored`(
        type: ContentType,
    ) =
        runTest {
            val steps = Collections.synchronizedList(mutableListOf<String>())
            restoreEncoded(
                Backup(
                    backupManga = listOf(BackupManga(source = 1, url = "a", title = "Manga")),
                    backupNovels = listOf(BackupNovel(source = "s1", url = "a", title = "Novel")),
                ),
                RestoreOptions(libraryEntries = true, categories = true, appSettings = false),
                mangaRestorer = mockk<MangaRestorer>(relaxed = true) {
                    coEvery { restoreMerges(any(), any()) } answers { steps += "groups ${ContentType.MANGA}" }
                },
                novelRestorer = mockk<NovelRestorer>(relaxed = true) {
                    coEvery { restoreMerges(any(), any()) } answers { steps += "groups ${ContentType.NOVELS}" }
                },
                alignGroupCategories = mockk<AlignGroupCategories> {
                    coEvery { align(any(), any()) } answers { steps += "align ${firstArg<ContentType>()}" }
                },
                gatherGroupViewerFlags = mockk<GatherGroupViewerFlags> {
                    coEvery { gather(any()) } answers { steps += "flags ${firstArg<ContentType>()}" }
                },
            )

            steps.filter { it.endsWith(" $type") } shouldBe listOf("groups $type", "align $type", "flags $type")
        }

    @ParameterizedTest(name = "{0}, keep {1}")
    @MethodSource("keeps")
    fun `with Keep categories ticked the series the device had lead their groups' categories`(
        type: ContentType,
        keepLibraryCategories: Boolean,
    ) = runTest {
        val owners = mutableMapOf<ContentType, Set<Long>>()
        restoreEncoded(
            Backup(
                backupManga = listOf(BackupManga(source = 1, url = "a", title = "Manga")),
                backupNovels = listOf(BackupNovel(source = "s1", url = "a", title = "Novel")),
            ),
            RestoreOptions(appSettings = false, keepLibraryCategories = keepLibraryCategories),
            mangaRestorer = mockk<MangaRestorer>(relaxed = true) { coEvery { libraryIds() } returns setOf(MANGA_ID) },
            novelRestorer = mockk<NovelRestorer>(relaxed = true) { coEvery { libraryIds() } returns setOf(NOVEL_ID) },
            alignGroupCategories = mockk<AlignGroupCategories> {
                coEvery { align(any(), any()) } answers { owners[firstArg()] = secondArg() }
            },
        )

        val expected = if (keepLibraryCategories) {
            setOf(
                if (type ==
                    ContentType.MANGA
                ) {
                    MANGA_ID
                } else {
                    NOVEL_ID
                },
            )
        } else {
            emptySet()
        }
        owners[type] shouldBe expected
    }

    companion object {
        const val MANGA_ID = 7L
        const val NOVEL_ID = 8L

        @JvmStatic
        fun keeps() = listOf(ContentType.MANGA, ContentType.NOVELS).flatMap { type ->
            listOf(true, false).map { Arguments.of(type, it) }
        }
    }
}
