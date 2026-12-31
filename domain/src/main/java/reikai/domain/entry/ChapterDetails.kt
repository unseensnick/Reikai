package reikai.domain.entry

import androidx.compose.runtime.Immutable
import eu.kanade.tachiyomi.source.model.SChapter
import reikai.domain.chapter.ChapterLanguage
import tachiyomi.domain.chapter.model.ChapterStats
import tachiyomi.domain.chapter.model.ChapterThumbnail
import tachiyomi.domain.chapter.model.ContentAccess
import java.io.ObjectStreamException
import java.io.Serializable
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * What a source on extension API 1.7 tells of a chapter beyond the older fields, on a manga's and a novel's alike
 * (mihon f8d0357e2). Its language is not here: matching reads that, so it is a fact of the release (ChapterMatch).
 */
@Immutable
data class ChapterDetails(
    val contentAccess: ContentAccess = ContentAccess.Open,
    val note: String? = null,
    val thumbnail: ChapterThumbnail? = null,
    val stats: ChapterStats = ChapterStats(),
    val hasMusic: Boolean = false,
) : Serializable {

    /** Whether a refresh has something to store. Counts move on every visit, so they wait for another change. */
    fun differsFrom(stored: ChapterDetails): Boolean = copy(stats = stored.stats) != stored

    @Throws(ObjectStreamException::class)
    private fun writeReplace(): Any = Saved(
        contentAccess.code,
        (contentAccess as? ContentAccess.Scheduled)?.unlockAt?.toEpochMilliseconds(),
        note,
        thumbnail?.url,
        thumbnail?.aspectRatio ?: 1.0,
        stats.views,
        stats.likes,
        hasMusic,
    )

    // The value types are not Java-serializable, which a saved screen's chapter needs
    private class Saved(
        private val access: Int,
        private val unlockAt: Long?,
        private val note: String?,
        private val thumbnail: String?,
        private val ratio: Double,
        private val views: Long?,
        private val likes: Long?,
        private val hasMusic: Boolean,
    ) : Serializable {
        @Throws(ObjectStreamException::class)
        private fun readResolve(): Any = ChapterDetails(
            ContentAccess.of(access, unlockAt?.let(Instant::fromEpochMilliseconds)),
            note,
            ChapterThumbnail.of(thumbnail, ratio),
            ChapterStats(views, likes),
            hasMusic,
        )
    }

    companion object {
        val NONE = ChapterDetails()
    }
}

/** The mark sources put on a locked chapter before the app could tell. */
const val LOCKED_MARK = "🔒"

/** A chapter's [name] where its row has no other line for the lock, as in Updates. */
fun nameWithLock(name: String, locked: Boolean): String = if (locked) "$LOCKED_MARK $name" else name

/** Whether it cannot be read yet: one set to open does so by itself, with no refresh to say it. */
fun ContentAccess.isLocked(now: Instant = Clock.System.now()): Boolean = when (this) {
    ContentAccess.Locked -> true
    is ContentAccess.Scheduled -> unlockAt > now
    ContentAccess.Open, ContentAccess.Unlocked -> false
}

/** What this source tells of the chapter beyond the older fields. */
fun SChapter.chapterDetails() = ChapterDetails(
    contentAccess = when (val access = contentAccess) {
        SChapter.ContentAccess.Open -> ContentAccess.Open
        SChapter.ContentAccess.Unlocked -> ContentAccess.Unlocked
        SChapter.ContentAccess.Locked -> ContentAccess.Locked
        // Stored in milliseconds, so a finer time would read back as a change on every refresh
        is SChapter.ContentAccess.Scheduled ->
            ContentAccess.Scheduled(Instant.fromEpochMilliseconds(access.unlockAt.toEpochMilliseconds()))
    },
    note = note?.ifBlank { null },
    thumbnail = thumbnail?.let { ChapterThumbnail.of(it.url, it.aspectRatio) },
    stats = ChapterStats(stats.views?.takeIf { it >= 0 }, stats.likes?.takeIf { it >= 0 }),
    hasMusic = hasMusic,
)

/** The language the source names for the chapter, as the app stores one; none for "several" or "unknown". */
val SChapter.namedLanguage: String?
    get() = ChapterLanguage(language).code

/** Hands a stored chapter's [details] and [language] back to its source, which may read them for its pages. */
fun SChapter.putDetails(details: ChapterDetails, language: String?) {
    this.language = language
    contentAccess = when (val access = details.contentAccess) {
        ContentAccess.Open -> SChapter.ContentAccess.Open
        ContentAccess.Unlocked -> SChapter.ContentAccess.Unlocked
        ContentAccess.Locked -> SChapter.ContentAccess.Locked
        is ContentAccess.Scheduled -> SChapter.ContentAccess.Scheduled(access.unlockAt)
    }
    note = details.note
    thumbnail = details.thumbnail?.let { SChapter.Thumbnail(it.url, it.aspectRatio) }
    stats = SChapter.Stats(details.stats.views, details.stats.likes)
    hasMusic = details.hasMusic
}
