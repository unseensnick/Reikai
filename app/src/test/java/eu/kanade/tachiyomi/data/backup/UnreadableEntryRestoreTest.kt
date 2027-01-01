package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.create.BackupProtoWriter
import eu.kanade.tachiyomi.data.backup.models.BackupFields
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupVolumeOwner
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.data.backup.RestoreSection
import reikai.data.backup.RestoreSectionOutcome
import reikai.data.local.CombineLocalVolumes
import reikai.domain.backup.RestoreReviewRows
import reikai.domain.library.StoredType
import reikai.domain.local.VolumeOwner
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The summary pass reads only a few fields of each entry, so an entry that is unreadable elsewhere is
 * found only when the entries are restored. The restore skips it, notes it in the error log and the report and
 * carries on with the rest, as it does for an entry that fails to restore, for both content types. Under
 * Robolectric because writing the log reaches Android's graphics classes.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class UnreadableEntryRestoreTest(private val type: Type) {

    @get:Rule
    val cache = TemporaryFolder()

    private val restored = mutableListOf<String>()
    private val report by lazy { restoreReportStore(cache.newFolder("report")) }

    // The table's highest id before the entries restore, then after.
    private val reviewRows = mockk<RestoreReviewRows> {
        coEvery { maxId(any()) } returns 0L
        coEvery { maxId(type.stored) } returnsMany listOf(5L, 9L)
    }

    private suspend fun restoreBadThenGood() {
        val file = ByteArrayOutputStream().also { out ->
            listOf("bad", "good").forEach { url ->
                // The title, a string, written as a number in the bad one.
                val entry = type.entry(url) + if (url == "bad") byteArrayOf(0x18, 0x01) else byteArrayOf()
                BackupProtoWriter.writeField(out, type.field, entry)
            }
        }.toByteArray()
        restoreFile(
            file,
            RestoreOptions(appSettings = false, sourceSettings = false),
            mangaRestorer = mockk(relaxed = true) {
                coEvery { restore(any(), any(), reportConflicts = any(), chapterLinks = any()) } answers
                    { restored += firstArg<List<BackupManga>>().map { it.url } }
            },
            novelRestorer = mockk(relaxed = true) {
                coEvery { restore(any(), any(), reportConflicts = any(), chapterLinks = any()) } answers
                    { restored += firstArg<BackupNovel>().url }
            },
            cacheDir = cache.root,
            restoreReport = report,
            restoreReviewRows = reviewRows,
        )
    }

    @Test
    fun `an unreadable entry is skipped and the rest still restore`() = runTest {
        restoreBadThenGood()

        restored shouldBe listOf("good")
    }

    @Test
    fun `an unreadable entry is named in the error log`() = runTest {
        restoreBadThenGood()

        File(cache.root, "reikai_restore_error.txt").readText() shouldContain "${type.label} entry 1 could not be read"
    }

    @Test
    fun `the restore report lists an unreadable entry under its own library`() = runTest {
        restoreBadThenGood()

        val saved = report.report.value!!
        saved.sections.single { it.section == type.section } shouldBe
            RestoreSectionOutcome(type.section, done = true, restored = 1, failed = 1, idsBefore = 5, idsAfter = 9)
        saved.failures.single().section shouldBe type.section
    }

    @Test
    fun `the restore report keeps the row ids the library's entries were added under`() = runTest {
        restoreBadThenGood()

        report.report.value!!.sections.single { it.section == type.section }.addedIds shouldBe 6L..9L
    }

    /** The report is the only place the user learns that chapters were left as the device had them. */
    @Test
    fun `the restore report counts the chapters a restore held back`() = runTest {
        val file = ByteArrayOutputStream().also { out ->
            listOf("one", "two").forEach { BackupProtoWriter.writeField(out, type.field, type.entry(it)) }
        }.toByteArray()

        restoreFile(
            file,
            RestoreOptions(appSettings = false, sourceSettings = false),
            mangaRestorer = mockk(relaxed = true) {
                coEvery { restore(any(), any(), reportConflicts = any(), chapterLinks = any()) } answers
                    { arg<(Int) -> Unit>(3).invoke(2) }
            },
            novelRestorer = mockk(relaxed = true) {
                coEvery { restore(any(), any(), reportConflicts = any(), chapterLinks = any()) } answers
                    { arg<(Int) -> Unit>(4).invoke(2) }
            },
            cacheDir = cache.root,
            restoreReport = report,
        )

        report.report.value!!.chapterConflicts shouldBe 4
    }

    /** The folder it claims is another series of this library, which the combine step would take out of it. */
    @Test
    fun `a local series that fails to restore claims no other's folder`() = runTest {
        val combine = mockk<CombineLocalVolumes>(relaxed = true)
        val file = ByteArrayOutputStream().also { out ->
            BackupProtoWriter.writeField(out, type.field, type.localOwning("bad", "Other"))
            BackupProtoWriter.writeField(out, type.field, type.localOwning("good", "Side"))
        }.toByteArray()

        restoreFile(
            file,
            RestoreOptions(appSettings = false, sourceSettings = false),
            mangaRestorer = mockk(relaxed = true) {
                coEvery { restore(any(), any(), reportConflicts = any(), chapterLinks = any()) } answers
                    { check(firstArg<List<BackupManga>>().none { it.url == "bad" }) }
            },
            novelRestorer = mockk(relaxed = true) {
                coEvery { restore(any(), any(), reportConflicts = any(), chapterLinks = any()) } answers
                    { check(firstArg<BackupNovel>().url != "bad") }
            },
            combineLocalVolumes = combine,
            cacheDir = cache.root,
        )

        coVerify {
            combine.restoreOwners(type.stored, listOf(VolumeOwner("Side", VolumeOwner.WHOLE, "good")), listOf("good"))
        }
    }

    /** The repos the user ticked were not added, which a section marked done would hide. */
    @Test
    fun `a trusted repos list that could not be read is reported and the library still restores`() = runTest {
        val file = ByteArrayOutputStream().also { BackupProtoWriter.writeField(it, type.field, type.entry("good")) }

        restoreFile(
            file.toByteArray(),
            RestoreOptions(),
            trusted = null,
            cacheDir = cache.root,
            restoreReport = report,
        )

        val saved = report.report.value!!
        saved.failures.single().section shouldBe RestoreSection.EXTENSION_REPOS
        saved.sections.single { it.section == type.section }.restored shouldBe 1
    }

    enum class Type(val field: Int, val label: String, val section: RestoreSection, val stored: StoredType) {
        MANGA(BackupFields.MANGA, "Manga", RestoreSection.MANGA, StoredType.MANGA) {
            override fun entry(url: String) =
                ProtoBuf.encodeToByteArray(BackupManga.serializer(), BackupManga(source = 1, url = url))

            override fun localOwning(url: String, folder: String) = ProtoBuf.encodeToByteArray(
                BackupManga.serializer(),
                BackupManga(source = 0, url = url, volumeOwners = listOf(BackupVolumeOwner(folder, VolumeOwner.WHOLE))),
            )
        },
        NOVEL(BackupFields.NOVELS, "Novel", RestoreSection.NOVELS, StoredType.NOVELS) {
            override fun entry(url: String) =
                ProtoBuf.encodeToByteArray(BackupNovel.serializer(), BackupNovel(source = "s", url = url))

            override fun localOwning(url: String, folder: String) = ProtoBuf.encodeToByteArray(
                BackupNovel.serializer(),
                BackupNovel(
                    source = "local",
                    url = url,
                    volumeOwners = listOf(BackupVolumeOwner(folder, VolumeOwner.WHOLE)),
                ),
            )
        },
        ;

        abstract fun entry(url: String): ByteArray

        /** A local series [url] that lists all of [folder]. */
        abstract fun localOwning(url: String, folder: String): ByteArray
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun types() = Type.entries.map { arrayOf<Any>(it) }
    }
}
