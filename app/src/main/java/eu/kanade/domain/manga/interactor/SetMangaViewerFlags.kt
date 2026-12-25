package eu.kanade.domain.manga.interactor

import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import reikai.domain.entry.EntryId
import reikai.domain.translate.TranslationSwitch
import tachiyomi.domain.manga.repository.MangaRepository

@Inject
class SetMangaViewerFlags(
    private val mangaRepository: MangaRepository,
) {

    // RK -->
    // A read here and a write back let two quick picks, each from its own launch, undo each other; the
    // repository writes the masked bits in one statement instead (the novel side's SetNovelViewerFlags too).
    suspend fun awaitSetReadingMode(id: Long, flag: Long) {
        val _ = mangaRepository.setViewerFlags(id, flag, ReadingMode.MASK.toLong())
    }

    suspend fun awaitSetOrientation(id: Long, flag: Long) {
        val _ = mangaRepository.setViewerFlags(id, flag, ReaderOrientation.MASK.toLong())
    }

    /** The series' own page-translation switch: on, off, or null to follow the manga default. */
    suspend fun awaitSetTranslation(id: Long, on: Boolean?) {
        val _ = TranslationSwitch.writing(listOf(EntryId.Manga(id))) {
            mangaRepository.setViewerFlags(id, TranslationSwitch.flagOf(on), TranslationSwitch.MASK)
        }
    }
    // RK <--
}
