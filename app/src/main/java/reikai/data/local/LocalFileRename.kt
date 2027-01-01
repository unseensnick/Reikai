package reikai.data.local

import com.hippo.unifile.UniFile
import reikai.domain.library.StoredType
import reikai.domain.local.LocalChapterMoveRepository
import reikai.domain.local.LocalFileJournalPlan.UrlRule
import reikai.domain.local.SeriesRename
import reikai.domain.local.localVolumeContainer

/**
 * The row step of [rename], the relink's path: the repository reads every chapter address the series holds, a
 * row's or a kept state's, and takes each through [organizedUrl], the rule Organize files moves them by, with each
 * renamed volume of [SeriesRename.volumes] (old name to new) as a rule of its own.
 */
internal suspend fun LocalChapterMoveRepository.renameSeries(
    type: StoredType,
    rename: SeriesRename,
) {
    val (from, to) = rename.fromSeries to rename.toSeries
    val rules = rename.volumes.map { (old, new) -> UrlRule(from, old, to, new) } + looseBookRules(type, from, to)
    rename(type, rename) { organizedUrl(type, it, rules, from, to) }
}

/**
 * The folders under this local root that hold volume [volume] of [folder], asked of the disk: a novel book named like
 * its series is a loose book in the root, unless a folder of that name is there, which then holds it as any other.
 * Null when the disk says neither, since a failed query would have a folder renamed or moved as its book.
 */
internal fun UniFile.volumeContainer(type: StoredType, folder: String, volume: String): List<String>? =
    localVolumeContainer(type, folder, volume).ifEmpty {
        val entry = findFile(folder)
        when {
            entry?.isFile == true -> emptyList()
            entry?.isDirectory == true -> listOf(folder)
            else -> null
        }
    }
