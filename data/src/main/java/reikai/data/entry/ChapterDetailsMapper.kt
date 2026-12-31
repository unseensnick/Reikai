package reikai.data.entry

import reikai.domain.entry.ChapterDetails
import tachiyomi.data.ChapterQueries
import tachiyomi.data.Novel_chaptersQueries
import tachiyomi.domain.chapter.model.ChapterStats
import tachiyomi.domain.chapter.model.ChapterThumbnail
import tachiyomi.domain.chapter.model.ContentAccess
import kotlin.time.Instant

/** The details columns of a chapter row, in the order both chapter tables hold them. */
internal fun mapChapterDetails(
    contentAccess: Int,
    unlockAt: Instant?,
    note: String?,
    thumbnail: ChapterThumbnail?,
    stats: ChapterStats,
    hasMusic: Boolean,
) = ChapterDetails(ContentAccess.of(contentAccess, unlockAt), note, thumbnail, stats, hasMusic)

private val ChapterDetails.unlockAt get() = (contentAccess as? ContentAccess.Scheduled)?.unlockAt

internal suspend fun ChapterQueries.storeDetails(id: Long, details: ChapterDetails, language: String?) {
    setDetails(
        remoteContentAccess = details.contentAccess.code,
        remoteUnlockAt = details.unlockAt,
        remoteNote = details.note,
        remoteThumbnail = details.thumbnail,
        remoteStats = details.stats,
        remoteHasMusic = details.hasMusic,
        id = id,
    )
    if (language != null) setLanguage(id, language)
}

internal suspend fun Novel_chaptersQueries.storeDetails(id: Long, details: ChapterDetails, language: String?) {
    setDetails(
        remoteContentAccess = details.contentAccess.code,
        remoteUnlockAt = details.unlockAt,
        remoteNote = details.note,
        remoteThumbnail = details.thumbnail,
        remoteStats = details.stats,
        remoteHasMusic = details.hasMusic,
        id = id,
    )
    if (language != null) setLanguage(id, language)
}
