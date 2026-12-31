package eu.kanade.tachiyomi.data.backup.models

import reikai.domain.backup.ReleaseActivity
import reikai.domain.backup.ReleaseInfo

interface BackupReleaseFields<C : BackupReleaseChapter, H> {
    var chapters: List<C>
    var separateChapters: List<C>
    var history: List<H>
    var readingSessions: List<BackupReadingSession>
    var releaseActivity: List<ReleaseActivity>
}

interface BackupReleaseChapter {
    var release: ReleaseInfo?
    var volume: String?
    var number: String?
    var language: String?
    var sourceChapterNumber: Double?
    var copyMark: Long?
}

internal fun BackupReleaseChapter.evidence(separate: Boolean = false) = (release ?: ReleaseInfo()).let {
    it.copy(
        unsafe = separate || it.unsafe,
        volume = volume ?: it.volume,
        number = number ?: it.number,
        language = language ?: it.language,
        sourceNumber = sourceChapterNumber ?: it.sourceNumber,
        copyMark = copyMark ?: it.copyMark,
    )
}

/**
 * These chapters of one series without a language Mihon filled in. It writes its series' or source's language on every
 * chapter whose source names none, which would read as the source naming it. Reikai's own rows carry a [ReleaseInfo].
 */
internal fun <C : BackupReleaseChapter> List<C>.withoutFallbackLanguage(): List<C> {
    val sameForAll = all { it.release == null && it.language == first().language }
    return if (sameForAll) onEach { it.language = null } else this
}
