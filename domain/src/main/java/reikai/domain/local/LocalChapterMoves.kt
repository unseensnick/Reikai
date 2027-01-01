package reikai.domain.local

import reikai.domain.library.StoredType

/** A volume's saved order and name moving with its files, from one series' folder and key to another's. */
data class VolumeRowMove(
    val fromSeries: String,
    val fromKey: String,
    val toSeries: String,
    val toKey: String,
    val position: Long?,
)

/** Local series [id]'s folder renamed [fromSeries] to [toSeries], and each volume key in [volumes] (old to new). */
data class SeriesRename(val id: Long, val fromSeries: String, val toSeries: String, val volumes: Map<String, String>)

/** One chapter a local move carried: its series' row and address, and its own address, before and after. */
data class MovedChapter(
    val fromOwner: Long,
    val fromSeries: String,
    val fromUrl: String,
    val toOwner: Long,
    val toSeries: String,
    val toUrl: String,
)

/**
 * What lives outside the database keyed by a local chapter's owner and address, as its rows are (its stored
 * translation). The move repository hands it every chapter each move carried, once that move has committed, so no
 * verb can move the rows and leave this behind.
 */
fun interface MovedChapterFiles {
    /** True once everything [moved] names is carried, false while some could not be (a folder not readable yet). */
    suspend fun carry(type: StoredType, moved: List<MovedChapter>): Boolean

    /**
     * [moved] has committed, told before any [carry]: for what needs no folder, which a carry waiting on one would bring
     * again over whatever has since taken the old address. Told again only where this failed or the app was killed
     * before it was noted.
     */
    suspend fun landed(type: StoredType, moved: List<MovedChapter>) = Unit

    /**
     * The epoch each chapter of local series row [owner] at [address] had its old answers keyed under, by chapter
     * address, as lookups match the database's and the folder's copies (`RETIRED` where its lookup ended); null where
     * that cannot be read, and the database's alone is taken.
     */
    suspend fun keyedEpochs(type: StoredType, owner: Long, address: String): ((String) -> String)? = null
}

/** A carry a local move recorded and has not made yet; a later one has a higher [id]. */
data class PendingCarry(val id: Long, val type: StoredType, val moved: MovedChapter) {
    val from get() = ChapterAddress(type, moved.fromSeries, moved.fromUrl)
    val to get() = ChapterAddress(type, moved.toSeries, moved.toUrl)
}

/** A local chapter as what is kept for it is found: by its series' address and its own, whatever row holds either. */
data class ChapterAddress(val type: StoredType, val series: String, val url: String)

/** The carries local moves recorded and have not made yet. */
interface PendingCarries {
    /** Every one, in the order written. */
    suspend fun all(): List<PendingCarry>

    suspend fun drop(carries: List<PendingCarry>)

    /** The row id of the chapter of [type] now at [url] of series row [owner], null where none is. */
    suspend fun chapterAt(type: StoredType, owner: Long, url: String): Long?
}

/** Where what is kept for one chapter is now: [at] these addresses, with [carries] still to bring it from there. */
class KeptAt(val at: List<ChapterAddress>, val carries: List<PendingCarry>)

/**
 * Where what is kept for the chapter now at [address] is, as these pending carries tell it. What an address holds is the
 * chapter's the first carry leaving it takes, so it is this chapter's only where none leaves; and only what landed after
 * the last that left came with it, each followed back the same way from where it started, by the carries [before] it.
 */
fun List<PendingCarry>.keptBy(address: ChapterAddress, before: Long = Long.MAX_VALUE): KeptAt {
    val left = lastOrNull { it.id < before && it.from == address }
    val landed = filter { it.id < before && it.to == address && (left == null || it.id > left.id) }
    val earlier = landed.map { keptBy(it.from, it.id) }
    return KeptAt(
        at = listOfNotNull(address.takeIf { left == null }) + earlier.flatMap { it.at },
        carries = landed + earlier.flatMap { it.carries },
    )
}

interface LocalChapterMoveRepository {
    /** Carries what a move recorded but did not carry, a kill between its commit and its carry having cut it off. */
    suspend fun replayCarries()

    /**
     * Regroups local volumes without touching a file, in one transaction: the [remove] owner rows go and the [add]
     * ones are written, then every chapter of the [series] (address to id), a row's or a kept state's, read inside
     * the transaction and placed by [unitOf], goes to the one of them the table now says lists its volume, with
     * what is keyed by owner and address, its address unchanged; [volumes]' saved order and names move too.
     */
    suspend fun regroup(
        type: StoredType,
        series: Map<String, Long>,
        remove: List<VolumeOwner>,
        add: List<VolumeOwner>,
        volumes: List<VolumeRowMove>,
        unitOf: (String) -> Pair<String, String>?,
    )

    /**
     * Writes the rows of an Organize files whose files have not moved yet, in one transaction: [rename] as
     * [LocalChapterMoveRepository.rename] writes it, the [remove] owner rows gone and the [add] ones written, and
     * [inTransaction] (the journal's note that the rows landed), so a kill leaves either all of it or none.
     */
    suspend fun organize(
        type: StoredType,
        rename: SeriesRename,
        remove: List<VolumeOwner>,
        add: List<VolumeOwner>,
        inTransaction: suspend () -> Unit,
        movedUrl: (String) -> String,
    )

    /**
     * Forgets series [series]' deleted [volumes] (key to the url prefix of its chapters) in one transaction:
     * their saved order, name and picked chip, and the kept state waiting under them, since the user chose to
     * delete the files and the next thing put at those names is not these chapters. Their rows are the
     * listing's to remove, as any removed file's are; the caller forgets under the prefixes again after it.
     * The [owners] rows that let the series list them go too. A deleted chapter that was a volume of its own (a
     * loose one under Each its own) has no prefix of its own, and is forgotten at its address among [chapters].
     */
    suspend fun forgetVolumes(
        type: StoredType,
        entryId: Long,
        series: String,
        volumes: Map<String, String>,
        owners: List<VolumeOwner> = emptyList(),
        chapters: List<String> = emptyList(),
    )

    /**
     * Deletes every chapter row of local series [entryId], whose last volume the user deleted: a listing of no
     * files is refused as a failed one, so no sync would remove them.
     */
    suspend fun dropChapters(type: StoredType, entryId: Long)

    /**
     * Writes [rename] in one transaction: the series' address, every chapter address it holds (a row's or a
     * kept state's, read inside the transaction and taken through [movedUrl]) with what is keyed by it, and its
     * volumes' saved order, labels and picked chip, which are keyed by folder and file names. Saved rows already
     * at the new names are ones whose files are gone, and are replaced.
     */
    suspend fun rename(type: StoredType, rename: SeriesRename, movedUrl: (String) -> String)

    /**
     * Links the member folder [member] of series [rename] (whose own address does not change) to [to], in one
     * transaction: the owner rows naming [member], keeping their place in the group, then everything [rename]
     * writes, as Organize files' rows step writes it, with each address through [movedUrl].
     */
    suspend fun relinkMember(
        type: StoredType,
        rename: SeriesRename,
        member: String,
        to: String,
        movedUrl: (String) -> String,
    )

    /** The address of every local series of [type] in the database, in the library or not. */
    suspend fun localAddresses(type: StoredType): Set<String>

    /** The id of the local series of [type] at [address], in the library or not, or null where none is. */
    suspend fun localSeriesId(type: StoredType, address: String): Long?
}
