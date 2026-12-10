package eu.kanade.tachiyomi.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.data.backup.models.BackupCharacter
import eu.kanade.tachiyomi.data.backup.models.BackupCharacterRelation
import eu.kanade.tachiyomi.data.backup.models.BackupGlossaryTerm
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupTranslationSettings
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.character.CharacterRepositoryImpl
import reikai.data.novel.NovelChapterRepositoryImpl
import reikai.data.novel.NovelRepositoryImpl
import reikai.data.translate.EntryTranslationSettingsRepositoryImpl
import reikai.data.translate.GlossaryRepositoryImpl
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterNumberOverrides
import reikai.domain.chapter.NoChapterTombstoneRepository
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.chapter.NoVolumePicks
import reikai.domain.db.PassThroughTransactions
import reikai.domain.library.FakeLibraryManualOrderRepository
import reikai.domain.library.StoredType
import reikai.domain.merge.RestoreMergeGroups
import reikai.domain.novel.local.NoLocalNovelLanguages
import reikai.domain.readinglog.NoReadingLog
import reikai.domain.readinglog.NoReadingPace
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.GlossaryTerm
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.category.CategoryRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import reikai.domain.translate.translationBackup as newTranslationBackup

/** Each type's restore hands a series' sheet to the carry, onto the series it restored. */
class CharacterRestoreConformanceTest {

    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    private lateinit var database: Database
    private val characters by lazy { CharacterRepositoryImpl(database) }
    private val glossary by lazy { GlossaryRepositoryImpl(database) }
    private val translationBackup by lazy {
        newTranslationBackup(glossary, EntryTranslationSettingsRepositoryImpl(database))
    }

    private val terms = listOf(BackupGlossaryTerm("레온", "Leon"))

    private val sheet = listOf(
        BackupCharacter("Leon", relations = listOf(BackupCharacterRelation(1, "brother"))),
        BackupCharacter("Mira"),
    )

    @BeforeEach
    fun setUp() = runTest {
        Database.Schema.create(driver).await()
        driver.execute(null, "PRAGMA foreign_keys=ON", 0).await()
        database = DatabaseBindings.providesDatabase(driver)
    }

    @AfterEach
    fun tearDown() {
        driver.close()
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a restored series has the sheet and glossary its backup carried`(type: StoredType) = runTest {
        val id = when (type) {
            StoredType.MANGA -> {
                mangaRestorer(database, characters = characters, translationBackup = translationBackup)
                    .restore(
                        listOf(BackupManga(source = 1L, url = "/m", title = "T", characters = sheet, glossary = terms)),
                        emptyList(),
                    )
                checkNotNull(MangaRepositoryImpl(database).getMangaByUrlAndSourceId("/m", 1L)).id
            }
            StoredType.NOVELS -> {
                novelRestorer().restore(
                    BackupNovel(source = "src", url = "/n", title = "T", characters = sheet, glossary = terms),
                    emptyList(),
                )
                checkNotNull(NovelRepositoryImpl(database).getByUrlAndSource("/n", "src")).id
            }
        }

        val restored = characters.sheet(type, id).first()
        val byId = restored.characters.associate { it.id to it.name }
        restored.relations.map { Triple(byId[it.fromId], it.label, byId[it.toId]) } shouldBe
            listOf(Triple("Leon", "brother", "Mira"))
        glossary.terms(type, id) shouldBe listOf(GlossaryTerm("레온", "Leon"))
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a series whose backup carries only translation settings has them restored`(type: StoredType) = runTest {
        val own = BackupTranslationSettings(promptId = "p", sourceLanguage = "ja")
        val id = when (type) {
            StoredType.MANGA -> {
                mangaRestorer(database, characters = characters, translationBackup = translationBackup).restore(
                    listOf(BackupManga(source = 1L, url = "/m", title = "T", translationSettings = own)),
                    emptyList(),
                )
                checkNotNull(MangaRepositoryImpl(database).getMangaByUrlAndSourceId("/m", 1L)).id
            }
            StoredType.NOVELS -> {
                novelRestorer().restore(
                    BackupNovel(source = "src", url = "/n", title = "T", translationSettings = own),
                    emptyList(),
                )
                checkNotNull(NovelRepositoryImpl(database).getByUrlAndSource("/n", "src")).id
            }
        }

        EntryTranslationSettingsRepositoryImpl(database).settingsOf(type, listOf(id))[id] shouldBe
            EntryTranslationSettings(promptId = "p", sourceLanguage = "ja")
    }

    private fun novelRestorer() = NovelRestorer(
        tombstones = NoChapterTombstoneRepository,
        characters = characters,
        translationBackup = translationBackup,
        manualOrder = FakeLibraryManualOrderRepository(),
        novelRepository = NovelRepositoryImpl(database),
        novelChapterRepository = NovelChapterRepositoryImpl(database),
        categoryRepository = CategoryRepositoryImpl(database),
        novelTrackRepository = mockk(relaxed = true),
        restoreMergeGroups = RestoreMergeGroups(mockk(relaxed = true), PassThroughTransactions),
        setCustomNovelInfo = mockk(relaxed = true),
        novelHistoryRepository = mockk(relaxed = true),
        chapterNumberOverrides = NoChapterNumberOverrides,
        copyMarks = InMemoryChapterCopyMarks(),
        localVolumes = NoLocalVolumes,
        volumePicks = NoVolumePicks,
        readingLog = NoReadingLog,
        readingPace = NoReadingPace,
        localNovelLanguages = NoLocalNovelLanguages,
    )
}
