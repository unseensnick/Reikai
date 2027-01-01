package eu.kanade.tachiyomi.data.backup.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber
import mihon.core.common.extensions.JsonObjectEmptyBytes
import mihon.core.common.extensions.toByteArray
import mihon.core.common.extensions.toEpochMillisOrZero
import mihon.core.common.extensions.toInstantOrNull
import reikai.domain.backup.ReleaseInfo
import reikai.domain.chapter.chapterGroups
import tachiyomi.domain.chapter.model.Chapter
import kotlin.time.Instant

@Serializable
class BackupChapter(
    // in 1.x some of these values have different names
    // url is called key in 1.x
    @ProtoNumber(1) var url: String,
    @ProtoNumber(2) override var name: String,
    @ProtoNumber(3) var scanlator: String? = null,
    @ProtoNumber(4) var read: Boolean = false,
    @ProtoNumber(5) var bookmark: Boolean = false,
    // lastPageRead is called progress in 1.x
    @ProtoNumber(6) var lastPageRead: Long = 0,
    @ProtoNumber(7) var dateFetch: Long = 0,
    @ProtoNumber(8) var dateUpload: Long = 0,
    // chapterNumber is called number is 1.x
    @ProtoNumber(9) var chapterNumber: Float = 0F,
    @ProtoNumber(10) var sourceOrder: Long = 0,
    // @ProtoNumber(11) var lastModifiedAt: Long, artifact of the abandoned sync attempt
    // @ProtoNumber(12) var version: Long, artifact of the abandoned sync attempt
    @ProtoNumber(13) var memo: ByteArray = JsonObjectEmptyBytes,
    // RK -->
    @ProtoNumber(14) override var volume: String? = null,
    @ProtoNumber(15) override var number: String? = null,
    @ProtoNumber(16) var scanlators: List<String> = emptyList(),
    @ProtoNumber(17) override var language: String? = null,
    @ProtoNumber(18) override var contentAccess: Int = 0,
    // RK <--
    // RK: the chapter's page count, so a restored library keeps "Page: 5/38" instead of falling back
    // to "Page: 5" until every chapter is opened again. 700-range stays clear of Mihon's numbers.
    @ProtoNumber(700) var pageCount: Long = 0,
    // RK: the source's own number when the user corrected it, the corrected one being chapterNumber, so
    // a restore keeps the correction and clearing it still finds the source's number. Null when uncorrected.
    @ProtoNumber(701) override var sourceChapterNumber: Double? = null,
    // RK: the user's correction to the duplicate rule (CopyMark.toStoredValue), null when unmarked.
    @ProtoNumber(702) override var copyMark: Long? = null,
    // RK --> Field 9 must stay a Float for older readers.
    @ProtoNumber(703) override var release: ReleaseInfo? = null,
    @ProtoNumber(704) var preciseChapterNumber: Double? = null,
    // RK <--
) : BackupChapterDetailsFields(), // RK
    BackupReleaseChapter /* RK */ {
    fun toChapterImpl(): Chapter {
        val groups = chapterGroups(scanlators, scanlator) // RK: never split legacy names
        return Chapter.create().copy(
            url = this@BackupChapter.url,
            name = this@BackupChapter.name,
            // RK --> Ignore stale precision if another writer changed the legacy field.
            chapterNumber = preciseChapterNumber?.takeIf { it.isFinite() && it.toFloat() == chapterNumber }
                // By way of text, or 10.1 reads back a little above itself and a tracker refuses it
                ?: chapterNumber.toString().toDouble(),
            // RK <--
            scanlator = this@BackupChapter.scanlator?.ifBlank { null } ?: groups.joinToString().ifEmpty { null }, // RK
            scanlators = groups, // RK
            read = this@BackupChapter.read,
            bookmark = this@BackupChapter.bookmark,
            // Only untrusted source of this value, and a truncating narrow can land negative
            lastPageRead = this@BackupChapter.lastPageRead.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
            dateFetch = Instant.fromEpochMilliseconds(this@BackupChapter.dateFetch),
            dateUpload = this@BackupChapter.dateUpload.toInstantOrNull(),
            sourceOrder = this@BackupChapter.sourceOrder,
            memo = this@BackupChapter.memo.toBackupMemo(), // RK: Yokai writes an empty memo as zero bytes
            pageCount = this@BackupChapter.pageCount.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(), // RK: as above
            details = chapterDetails(), // RK
        )
    }
}

fun Chapter.toBackupChapter() = BackupChapter(
    url = url,
    name = name,
    chapterNumber = chapterNumber.toFloat(),
    preciseChapterNumber = chapterNumber.takeIf { it.toFloat().toDouble() != it }, // RK
    scanlator = scanlator,
    scanlators = chapterGroups(scanlators, scanlator), // RK
    read = read,
    bookmark = bookmark,
    lastPageRead = lastPageRead.toLong(),
    dateFetch = dateFetch.toEpochMilliseconds(),
    dateUpload = dateUpload.toEpochMillisOrZero(),
    sourceOrder = sourceOrder,
    memo = memo.toByteArray(),
    pageCount = pageCount.toLong(), // RK
).also {
    it.putDetails(details) /* RK */
}
