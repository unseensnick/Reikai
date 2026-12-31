package eu.kanade.tachiyomi.data.backup.models

import eu.kanade.tachiyomi.source.model.UpdateStrategy
import eu.kanade.tachiyomi.util.lang.toLocalDate
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber
import mihon.core.common.extensions.JsonObjectEmptyBytes
import mihon.core.common.extensions.toInstantOrNull
import reikai.domain.backup.ReleaseActivity
import tachiyomi.domain.manga.model.Manga
import kotlin.time.Instant

@Suppress("DEPRECATION")
@Serializable
class BackupManga(
    // in 1.x some of these values have different names
    @ProtoNumber(1) var source: Long,
    // url is called key in 1.x
    @ProtoNumber(2) var url: String,
    @ProtoNumber(3) var title: String = "",
    @ProtoNumber(4) var artist: String? = null,
    @ProtoNumber(5) var author: String? = null,
    @ProtoNumber(6) var description: String? = null,
    @ProtoNumber(7) var genre: List<String> = emptyList(),
    @ProtoNumber(8) var status: Int = 0,
    // thumbnailUrl is called cover in 1.x
    @ProtoNumber(9) var thumbnailUrl: String? = null,
    // @ProtoNumber(10) val customCover: String = "", 1.x value, not used in 0.x
    // @ProtoNumber(11) val lastUpdate: Long = 0, 1.x value, not used in 0.x
    // @ProtoNumber(12) val lastInit: Long = 0, 1.x value, not used in 0.x
    @ProtoNumber(13) var dateAdded: Long = 0,
    @ProtoNumber(14) var viewer: Int = 0, // Replaced by viewer_flags
    // @ProtoNumber(15) val flags: Int = 0, 1.x value, not used in 0.x
    @ProtoNumber(16) override var chapters: List<BackupChapter> = emptyList(), // RK
    @ProtoNumber(17) var categories: List<Long> = emptyList(),
    @ProtoNumber(18) var tracking: List<BackupTracking> = emptyList(),
    // Bump by 100 for values that are not saved/implemented in 1.x but are used in 0.x
    @ProtoNumber(100) var favorite: Boolean = true,
    @ProtoNumber(101) var chapterFlags: Int = 0,
    // @ProtoNumber(102) var brokenHistory, legacy history model with non-compliant proto number
    @ProtoNumber(103) var viewer_flags: Int? = null,
    @ProtoNumber(104) override var history: List<BackupHistory> = emptyList(), // RK
    @ProtoNumber(105) var updateStrategy: UpdateStrategy = UpdateStrategy.ALWAYS_UPDATE,
    // @ProtoNumber(106) var lastModifiedAt: Long, artifact of the abandoned sync attempt
    @ProtoNumber(107) var favoriteModifiedAt: Long? = null,
    // Mihon values start here
    @ProtoNumber(108) var excludedScanlators: List<String> = emptyList(),
    // @ProtoNumber(109) var version: Long, artifact of the abandoned sync attempt
    @ProtoNumber(110) var notes: String = "",
    @ProtoNumber(111) var initialized: Boolean = false,
    @ProtoNumber(112) var memo: ByteArray = JsonObjectEmptyBytes,
    // RK: read for an older backup, where it is the midnight of the day below
    @ProtoNumber(113) var nextUpdateTime: Long = 0,
    @ProtoNumber(128) var nextUpdate: LocalDate? = null,
    // RK: captured adult/EXH gallery metadata (700-range stays clear of Mihon's numbers).
    @ProtoNumber(700) var searchMetadata: BackupSearchMetadata? = null,
    // RK: the reading log, one entry per session (BackupReadingSession); field 701, beside 700.
    @ProtoNumber(701) override var readingSessions: List<BackupReadingSession> = emptyList(), // RK
    // RK: the entry's places in Manual library orders (BackupManualOrderFields), beside 700 and 701.
    @ProtoNumber(702) override var manualOrder: List<BackupManualPosition> = emptyList(),
    // RK: a local series' volume order and names (BackupLocalVolume), beside 702.
    @ProtoNumber(703) override var localVolumes: List<BackupLocalVolume> = emptyList(),
    // RK: a local series' removed chapters' kept reading state (BackupChapterTombstone), beside 703.
    @ProtoNumber(704) var chapterTombstones: List<BackupChapterTombstone> = emptyList(),
    // RK: the volumes a local series lists from other folders (BackupVolumeOwner), beside 704.
    @ProtoNumber(705) override var volumeOwners: List<BackupVolumeOwner> = emptyList(),
    // RK: a local series' remembered volume chip, by its key, which a restore finds again by the series' address
    @ProtoNumber(706) override var volumePick: String? = null,
    // RK: how a local series shows its loose files (LooseFiles.stored), absent for the default
    @ProtoNumber(707) var looseFiles: Long? = null,
    // RK: hidden from the library view; false on an older backup, which leaves the device's hides alone
    @ProtoNumber(708) var libraryHidden: Boolean = false,
    // RK: the series' character sheet (BackupCharacter), beside 708.
    @ProtoNumber(709) override var characters: List<BackupCharacter> = emptyList(),
    // RK: the series' translation glossary (BackupGlossaryTerm), beside 709.
    @ProtoNumber(710) override var glossary: List<BackupGlossaryTerm> = emptyList(),
    // RK: the series' own translation settings (BackupTranslationSettings), beside 710, as BackupNovel's 711
    @ProtoNumber(711) override var translationSettings: BackupTranslationSettings? = null,
    // RK --> Older readers can only match a unique active URL. Keep the other releases out of their lists.
    @ProtoNumber(712) override var separateChapters: List<BackupChapter> = emptyList(),
    @ProtoNumber(713) override var releaseActivity: List<ReleaseActivity> = emptyList(),
    // RK <--
    // RK: gallery metadata as TachiyomiSY and Komikku write it, read only when 700 is absent
    @ProtoNumber(601) var flatMetadata: BackupFlatMetadata? = null,
    // RK --> the user's custom info, on Komikku's and Yōkai's numbers (see BackupCustomInfoFields)
    @ProtoNumber(602) override var customStatus: Int = 0,
    @ProtoNumber(603) override var customThumbnailUrl: String? = null,
    @ProtoNumber(800) override var customTitle: String? = null,
    @ProtoNumber(801) override var customArtist: String? = null,
    @ProtoNumber(802) override var customAuthor: String? = null,
    @ProtoNumber(804) override var customDescription: String? = null,
    @ProtoNumber(805) override var customGenre: List<String>? = null,
    @ProtoNumber(806) override var customAltTitles: List<String> = emptyList(),
    // RK <--
) : BackupSourceDetailsFields(), // RK
    BackupCustomInfoFields, // RK
    BackupReleaseFields<BackupChapter, BackupHistory>, // RK
    BackupManualOrderFields, // RK
    BackupLocalVolumeFields, // RK
    BackupCharacterFields, // RK
    BackupTranslationFields /* RK */ {
    fun getMangaImpl(): Manga {
        return Manga.create().copy(
            url = this@BackupManga.url,
            title = this@BackupManga.title,
            artist = this@BackupManga.artist,
            author = this@BackupManga.author,
            description = this@BackupManga.description,
            genre = this@BackupManga.genre,
            status = this@BackupManga.status.toLong(),
            thumbnailUrl = this@BackupManga.thumbnailUrl,
            source = this@BackupManga.source,
            // For libraries older than dateAdded, the favorite timestamp is the only record of when
            // an entry was added. It was written by a trigger in seconds, unlike dateAdded.
            favoriteAt = if (this@BackupManga.favorite) {
                this@BackupManga.dateAdded.toInstantOrNull()
                    ?: this@BackupManga.favoriteModifiedAt?.let { Instant.fromEpochSeconds(it) }
                    ?: Manga.UNKNOWN_FAVORITE_AT
            } else {
                null
            },
            viewerFlags = (this@BackupManga.viewer_flags ?: this@BackupManga.viewer).toLong(),
            chapterFlags = this@BackupManga.chapterFlags.toLong(),
            updateStrategy = this@BackupManga.updateStrategy,
            notes = this@BackupManga.notes,
            initialized = this@BackupManga.initialized,
            memo = this@BackupManga.memo.toBackupMemo(), // RK: Yokai writes an empty memo as zero bytes
            nextUpdate = this@BackupManga.nextUpdate ?: nextUpdateTime.toInstantOrNull()?.toLocalDate(),
            details = sourceDetails(), // RK
        )
    }
}
