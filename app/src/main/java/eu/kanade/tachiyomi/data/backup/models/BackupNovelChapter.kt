// Novel backup. Net-new Reikai file: novel-chapter twin of BackupChapter, pinned by BackupChapterPageClampTest.
package eu.kanade.tachiyomi.data.backup.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber
import mihon.core.common.extensions.toInstantOrNull
import reikai.domain.backup.ReleaseInfo
import reikai.domain.chapter.chapterGroups
import reikai.domain.novel.model.NovelChapter
import reikai.domain.reader.ChapterProgress
import kotlin.time.Instant

@Serializable
class BackupNovelChapter(
    @ProtoNumber(1) var url: String,
    @ProtoNumber(2) override var name: String,
    @ProtoNumber(3) var read: Boolean = false,
    @ProtoNumber(4) var bookmark: Boolean = false,
    // lastTextProgress: hundredths scroll percent (the novel reader's resume point).
    @ProtoNumber(5) var lastTextProgress: Long = 0,
    @ProtoNumber(6) var chapterNumber: Double = 0.0,
    @ProtoNumber(7) var sourceOrder: Long = 0,
    @ProtoNumber(8) var dateFetch: Long = 0,
    @ProtoNumber(9) var dateUpload: Long = 0,
    // page: volume/section label for paged sources; empty when the source doesn't expose it.
    @ProtoNumber(10) var page: String = "",
    @ProtoNumber(11) var scanlator: String? = null,
    // The source's own number when the user corrected it, as BackupChapter carries it. Null when uncorrected.
    @ProtoNumber(12) override var sourceChapterNumber: Double? = null,
    // The word count a reading pace is learned against, as BackupChapter carries manga's page count. 0
    // when the reader never counted it.
    @ProtoNumber(13) var words: Long = 0,
    // The user's correction to the duplicate rule, as BackupChapter carries it. Null when unmarked.
    @ProtoNumber(14) override var copyMark: Long? = null,
    @ProtoNumber(15) override var number: String? = null,
    @ProtoNumber(16) var scanlators: List<String> = emptyList(),
    @ProtoNumber(17) override var language: String? = null,
    // Field 14 already holds the copy mark in novel backups.
    @ProtoNumber(18) override var volume: String? = null,
    // As BackupChapter carries them (BackupChapterDetailsFields), but on the first number free here.
    @ProtoNumber(26) override var contentAccess: Int = 0,
    @ProtoNumber(703) override var release: ReleaseInfo? = null,
    // No download flag is carried: the on-disk text file isn't in the backup, so downloaded state is
    // rederived from disk by NovelDownloadCache after restore.
) : BackupChapterDetailsFields(),
    BackupReleaseChapter {
    fun toChapterImpl(novelId: Long): NovelChapter {
        val groups = chapterGroups(scanlators, scanlator)
        return NovelChapter(
            id = -1L,
            novelId = novelId,
            url = this@BackupNovelChapter.url,
            name = this@BackupNovelChapter.name,
            read = this@BackupNovelChapter.read,
            bookmark = this@BackupNovelChapter.bookmark,
            // From outside the app, so held within a chapter, as BackupChapter holds a page within an Int.
            lastTextProgress = ChapterProgress.Percent.clamped(this@BackupNovelChapter.lastTextProgress).hundredths,
            chapterNumber = this@BackupNovelChapter.chapterNumber,
            sourceOrder = this@BackupNovelChapter.sourceOrder,
            dateFetch = Instant.fromEpochMilliseconds(this@BackupNovelChapter.dateFetch),
            dateUpload = this@BackupNovelChapter.dateUpload.toInstantOrNull(),
            page = this@BackupNovelChapter.page,
            scanlator = if (groups.isEmpty()) {
                null
            } else {
                this@BackupNovelChapter.scanlator?.ifBlank { null } ?: groups.joinToString()
            },
            scanlators = groups,
            // A page sync reads a stored raw number as the plugin's, so a corrected chapter starts from
            // the source's number, never the user's; others from their stored number, as 63.sqm seeds.
            rawChapterNumber = this@BackupNovelChapter.sourceChapterNumber ?: this@BackupNovelChapter.chapterNumber,
            details = chapterDetails(),
        )
    }
}
