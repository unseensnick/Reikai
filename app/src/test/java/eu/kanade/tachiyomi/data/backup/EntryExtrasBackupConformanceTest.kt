package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.create.creators.MangaBackupCreator
import eu.kanade.tachiyomi.data.backup.create.creators.NovelBackupCreator
import eu.kanade.tachiyomi.data.backup.models.BackupCharacterFields
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupTranslationFields
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoChapterNumberOverrides
import reikai.domain.chapter.NoChapterTombstoneRepository
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.chapter.NoVolumePicks
import reikai.domain.character.CharacterSheet
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.character.SheetCharacter
import reikai.domain.library.FakeLibraryHiddenRepository
import reikai.domain.library.FakeLibraryManualOrderRepository
import reikai.domain.library.StoredType
import reikai.domain.novel.local.NoLocalNovelLanguages
import reikai.domain.novel.model.Novel
import reikai.domain.readinglog.NoReadingLog
import reikai.domain.readinglog.NoReadingPace
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.translationBackup
import tachiyomi.domain.manga.model.Manga

/** Each creator writes a series' character sheet, translation glossary and translation settings with its entry. */
class EntryExtrasBackupConformanceTest {

    private val characters =
        FakeCharacterRepository(CharacterSheet(listOf(SheetCharacter(1, "Leon", "", "")), emptyList()))
    private val glossary = FakeGlossaryRepository()
    private val settings = FakeEntryTranslationSettings().apply {
        // Each type its own epoch, so a creator writing the other type's settings fails
        StoredType.entries.forEach { stored(it)[1] = EntryTranslationSettings(epoch = "e-$it") }
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `an entry's backup carries its sheet, its glossary and its own translation settings`(type: StoredType) =
        runTest {
            StoredType.entries.forEach { glossary.put(it, 1, GlossaryTerm("레온", "Leon $it")) }

            val backup = backUp(type)

            (backup as BackupCharacterFields).characters.map { it.name } shouldBe listOf("Leon")
            (backup as BackupTranslationFields).glossary.map { it.target } shouldBe listOf("Leon $type")
            backup.translationSettings?.epoch shouldBe "e-$type"
        }

    private suspend fun backUp(type: StoredType): Any = when (type) {
        StoredType.MANGA -> mangaCreator().base(listOf(Manga.create().copy(id = 1, source = 1, url = "/m"))).single()
        StoredType.NOVELS -> novelCreator().base(listOf(Novel.create().copy(id = 1, source = "s", url = "/n"))).single()
    }

    private fun mangaCreator() = MangaBackupCreator(
        libraryHides = FakeLibraryHiddenRepository(),
        tombstones = NoChapterTombstoneRepository,
        characters = characters,
        translationBackup = translationBackup(glossary, settings),
        manualOrder = FakeLibraryManualOrderRepository(),
        mangaRepository = mockk { coEvery { getExcludedScanlatorsByMangaIds(any()) } returns emptyMap() },
        chapterRepository = mockk(),
        categoryRepository = mockk(),
        historyRepository = mockk(),
        trackRepository = mockk(),
        mangaMetadataRepository = mockk { coEvery { getMetadataById(any()) } returns null },
        customMangaInfoRepository = mockk(),
        getFavorites = mockk(),
        getManga = mockk(),
        mergeGroupRepository = mockk(),
        chapterNumberOverrides = NoChapterNumberOverrides,
        copyMarks = InMemoryChapterCopyMarks(),
        localVolumes = NoLocalVolumes,
        volumePicks = NoVolumePicks,
        readingLog = NoReadingLog,
    )

    private fun novelCreator() = NovelBackupCreator(
        libraryHides = FakeLibraryHiddenRepository(),
        tombstones = NoChapterTombstoneRepository,
        characters = characters,
        translationBackup = translationBackup(glossary, settings),
        manualOrder = FakeLibraryManualOrderRepository(),
        novelRepository = mockk(),
        novelChapterRepository = mockk {
            coEvery { getExcludedScanlatorsByNovelIds(any()) } returns emptyMap()
        },
        categoryRepository = mockk(),
        novelTrackRepository = mockk(),
        mergeGroupRepository = mockk(),
        customNovelInfoRepository = mockk(),
        novelHistoryRepository = mockk(),
        novelSourceManager = mockk(),
        chapterNumberOverrides = NoChapterNumberOverrides,
        copyMarks = InMemoryChapterCopyMarks(),
        localVolumes = NoLocalVolumes,
        volumePicks = NoVolumePicks,
        readingLog = NoReadingLog,
        readingPace = NoReadingPace,
        localNovelLanguages = NoLocalNovelLanguages,
    )
}
