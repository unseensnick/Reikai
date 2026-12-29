package eu.kanade.tachiyomi.data.backup.restore.restorers

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.core.security.PrivacyPreferences
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.backup.create.BackupCreateWorker
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupNovelCategory
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.library.LibraryUpdateWorker
import eu.kanade.tachiyomi.network.NetworkPreferences
import exh.eh.EHentaiUpdateWorker
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.data.backup.AppPreferenceCarry
import reikai.data.novel.update.NovelUpdateWorker
import reikai.data.recommendation.taste.TrackerLibraryRefreshWorker
import reikai.domain.category.CategoryContentType
import reikai.domain.category.CategoryIdPreferences
import reikai.domain.category.GetNovelCategories
import reikai.domain.chapter.HiddenChapterCarry
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.manga.MangaPreferences
import reikai.domain.novel.NovelPreferences
import reikai.domain.source.ReikaiSourcePreferences
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.upcoming.service.UpcomingPreferences

/**
 * The category-id settings name categories by the id they had on the device that made the backup, so a
 * restore maps each through its category's name to the id it has here. Yōkai writes no category id, so
 * every one of its categories decodes as 0, and keying by that id sent the settings to whichever
 * category came last. 0 is the Default category in Yōkai, Mihon and Reikai alike, so it maps to itself.
 */
class CategoryPreferenceRestoreTest {

    private val store = EmittingPreferenceStore()
    private val libraryPreferences = LibraryPreferences(store)

    // The device after its categories were restored by name.
    private val deviceCategories = listOf(
        Category(id = 0, name = "Default", order = 0, flags = 0),
        Category(id = 100, name = "Reading", order = 1, flags = 0),
        Category(id = 200, name = "Completed", order = 2, flags = 0),
    )

    // What the novel side reads: one category of its own, and one named like a manga category.
    private val deviceNovelCategories = deviceCategories + listOf(
        Category(id = 300, name = "Light novels", order = 3, flags = 0, contentType = CategoryContentType.NOVEL),
        Category(id = 400, name = "Reading", order = 4, flags = 0, contentType = CategoryContentType.NOVEL),
    )

    private val categoryIdPreferences = categoryIdPreferences(store)

    private val restorer = PreferenceRestorer(
        hidden = HiddenChapterCarry(MangaPreferences(store), NovelPreferences(store)),
        releases = mockk(relaxed = true),
        lnPluginHost = { mockk(relaxed = true) },
        context = mockk(),
        getCategories = mockk<GetCategories> { coEvery { await() } returns deviceCategories },
        preferenceStore = store,
        categoryIdPreferences = categoryIdPreferences,
        getNovelCategories = mockk<GetNovelCategories> { coEvery { await() } returns deviceNovelCategories },
        appPreferenceCarry = AppPreferenceCarry(
            NovelPreferences(store),
            SourcePreferences(store),
            NetworkPreferences(store, isDebugBuild = false),
            TrackPreferences(store),
            mockk(relaxed = true),
            SecurityPreferences(store),
            PrivacyPreferences(store),
            mockk(relaxed = true),
            mockk(relaxed = true),
            ReikaiLibraryPreferences(store),
            TranslationPreferences(store),
        ),
    )

    @BeforeEach
    fun stubTheJobs() {
        mockkObject(
            LibraryUpdateWorker,
            BackupCreateWorker,
            NovelUpdateWorker,
            TrackerLibraryRefreshWorker,
            EHentaiUpdateWorker,
        )
        every { LibraryUpdateWorker.setupTask(any(), any()) } returns Unit
        every { BackupCreateWorker.setupTask(any(), any()) } returns Unit
        every { NovelUpdateWorker.setupTask(any(), any()) } returns Unit
        every { TrackerLibraryRefreshWorker.setupTask(any(), any()) } returns Unit
        every { EHentaiUpdateWorker.setupTask(any(), any()) } returns Unit
    }

    @AfterEach
    fun releaseTheJobs() {
        unmockkObject(
            LibraryUpdateWorker,
            BackupCreateWorker,
            NovelUpdateWorker,
            TrackerLibraryRefreshWorker,
            EHentaiUpdateWorker,
        )
    }

    /** Yōkai's own categories as its backup encodes them: name, order and flags, no id. */
    private fun yokaiCategories(): List<BackupCategory> {
        val bytes = ProtoBuf.encodeToByteArray(
            YokaiBackup.serializer(),
            YokaiBackup(listOf(YokaiCategory("Reading", 1), YokaiCategory("Completed", 2))),
        )
        return ProtoBuf.decodeFromByteArray(ReikaiBackup.serializer(), bytes).categories
    }

    private val reikaiCategories = listOf(
        BackupCategory(name = "Reading", order = 1, id = 11),
        BackupCategory(name = "Completed", order = 2, id = 12),
    )

    private suspend fun restore(
        categories: List<BackupCategory>,
        vararg preferences: BackupPreference,
        novelCategories: List<BackupNovelCategory> = emptyList(),
    ) = restorer.restoreApp(preferences.toList(), categories, novelCategories)

    @Test
    fun `a Yokai backup's Default category stays the Default category`() = runTest {
        val _ = restore(yokaiCategories(), BackupPreference(DEFAULT_CATEGORY, IntPreferenceValue(0)))

        libraryPreferences.defaultCategory.get() shouldBe 0
    }

    @Test
    fun `a Yokai backup's default pointing at its own category is dropped rather than guessed`() = runTest {
        val _ = restore(yokaiCategories(), BackupPreference(DEFAULT_CATEGORY, IntPreferenceValue(3)))

        libraryPreferences.defaultCategory.isSet() shouldBe false
    }

    @Test
    fun `a Yokai backup's update categories keep only the Default category`() = runTest {
        val _ = restore(
            yokaiCategories(),
            BackupPreference(libraryPreferences.updateCategories.key(), StringSetPreferenceValue(setOf("0", "3"))),
        )

        libraryPreferences.updateCategories.get() shouldBe setOf("0")
    }

    @Test
    fun `a Reikai backup's Default category stays the Default category`() = runTest {
        val _ = restore(reikaiCategories, BackupPreference(DEFAULT_CATEGORY, IntPreferenceValue(0)))

        libraryPreferences.defaultCategory.get() shouldBe 0
    }

    /**
     * The default category a restore leaves for [kind], from a backup whose two categories may [repeatIds],
     * so that id names neither of them.
     */
    private suspend fun restoredDefault(kind: String, repeatIds: Boolean, backupDefault: Int): Int? {
        val ids = if (repeatIds) listOf(12L, 12L) else listOf(11L, 12L)
        val names = listOf("Reading", "Completed")
        val preference = if (kind == "manga") categoryIdPreferences.mangaDefault else categoryIdPreferences.novelDefault
        val backupCategories = ids.zip(names) { id, name -> BackupCategory(name = name, id = id) }
        val novelCategories = ids.zip(names) { id, name -> BackupNovelCategory(name, id = id) }
        val _ = restore(
            if (kind == "manga") backupCategories else emptyList(),
            BackupPreference(preference.key(), IntPreferenceValue(backupDefault)),
            novelCategories = if (kind == "novel") novelCategories else emptyList(),
        )
        return preference.get().takeIf { preference.isSet() }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["manga", "novel"])
    fun `a default category naming a backup id that repeats is dropped rather than guessed`(kind: String) = runTest {
        restoredDefault(kind, repeatIds = true, backupDefault = 12) shouldBe null
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["manga", "novel"])
    fun `a default category maps through its name to the same category here`(kind: String) = runTest {
        restoredDefault(kind, repeatIds = false, backupDefault = 12) shouldBe 200
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["manga", "novel"])
    fun `a default category set to ask on each add is restored as asking`(kind: String) = runTest {
        restoredDefault(kind, repeatIds = false, backupDefault = -1) shouldBe -1
    }

    @Test
    fun `a novel setting the backup never carried keeps naming its live category`() = runTest {
        val novelUpdate = categoryIdPreferences.novelSets.first()
        novelUpdate.set(setOf("100"))

        val _ = restore(emptyList(), novelCategories = listOf(BackupNovelCategory("Completed", id = 100)))

        novelUpdate.get() shouldBe setOf("100")
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["manga", "novel"])
    fun `a category setting restored without its categories keeps the device's own`(kind: String) = runTest {
        val preference = if (kind ==
            "manga"
        ) {
            categoryIdPreferences.mangaSets.first()
        } else {
            categoryIdPreferences.novelSets.first()
        }
        preference.set(setOf("100"))

        val _ = restorer.restoreApp(
            listOf(BackupPreference(preference.key(), StringSetPreferenceValue(setOf("12")))),
            backupCategories = null,
            backupNovelCategories = null,
        )

        preference.get() shouldBe setOf("100")
    }

    /** A library or recents filter holds ids of both content types, which share one id space. */
    @ParameterizedTest(name = "shared set {0}")
    @MethodSource("sharedSetIndices")
    fun `a shared filter keeps its novel categories`(index: Int) = runTest {
        val filter = categoryIdPreferences.sharedSets[index]

        val _ = restore(
            reikaiCategories,
            BackupPreference(filter.key(), StringSetPreferenceValue(setOf("12", "21"))),
            novelCategories = listOf(BackupNovelCategory("Light novels", id = 21)),
        )

        filter.get() shouldBe setOf("200", "300")
    }

    @Test
    fun `a shared filter naming a manga and a novel category of one name keeps each`() = runTest {
        val filter = categoryIdPreferences.sharedSets.first()

        val _ = restore(
            reikaiCategories,
            BackupPreference(filter.key(), StringSetPreferenceValue(setOf("11", "22"))),
            novelCategories = listOf(BackupNovelCategory("Reading", id = 22)),
        )

        filter.get() shouldBe setOf("100", "400")
    }

    @Test
    fun `the Upcoming category filter maps through its names`() = runTest {
        val upcoming = UpcomingPreferences(store).filterIncludedCategories

        val _ = restore(reikaiCategories, BackupPreference(upcoming.key(), StringPreferenceValue("11,12")))

        upcoming.get() shouldBe listOf(100L, 200L)
    }

    @Test
    fun `the Upcoming category filter merges into the live one like the category sets`() = runTest {
        val upcoming = UpcomingPreferences(store).filterIncludedCategories
        upcoming.set(listOf(100L))

        val _ = restore(reikaiCategories, BackupPreference(upcoming.key(), StringPreferenceValue("12,11,99")))

        upcoming.get() shouldBe listOf(100L, 200L)
    }

    /** The Backup field 2 of each app, alone. */
    @Serializable
    class YokaiBackup(@ProtoNumber(2) val categories: List<YokaiCategory>)

    @Serializable
    class ReikaiBackup(@ProtoNumber(2) val categories: List<BackupCategory>)

    @Serializable
    class YokaiCategory(
        @ProtoNumber(1) val name: String,
        @ProtoNumber(2) val order: Int = 0,
        @ProtoNumber(100) val flags: Int = 0,
    )

    private companion object {
        // Read from the list itself, so a set added to it gets a case.
        @JvmStatic
        fun sharedSetIndices() = categoryIdPreferences(EmittingPreferenceStore()).sharedSets.indices.toList()

        const val DEFAULT_CATEGORY = LibraryPreferences.DEFAULT_CATEGORY_PREF_KEY
    }
}

private fun categoryIdPreferences(store: EmittingPreferenceStore) = CategoryIdPreferences(
    LibraryPreferences(store),
    DownloadPreferences(store),
    NovelPreferences(store),
    ReikaiLibraryPreferences(store),
    ReikaiSourcePreferences(store),
    UpcomingPreferences(store),
)
