package reikai.data.novel

import dev.zacsweers.metro.Inject
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterNumberOverrideRepository
import reikai.domain.chapter.ChapterRecovery
import reikai.domain.chapter.HiddenChapterCarry
import reikai.domain.chapter.LocalChapterTombstones
import reikai.domain.chapter.RecoveryPreferences
import reikai.translate.TranslationLinks

/**
 * The rules every novel chapter sync applies beside the source's list, as one graph object, the way the
 * manga sync's injected class holds the same rules: a caller cannot leave one out.
 */
@Inject
data class NovelChapterSyncRules(
    val numberOverrides: ChapterNumberOverrideRepository,
    val copyMarks: ChapterCopyMarkRepository,
    val tombstones: LocalChapterTombstones,
    val hiddenCarry: HiddenChapterCarry,
    val recovery: (() -> ChapterRecovery)? = null,
    // A provider like recovery: Metro never fills a plain nullable parameter, it takes the default.
    val recoveryPreferences: (() -> RecoveryPreferences)? = null,
    val translationLinks: (() -> TranslationLinks)? = null,
)
