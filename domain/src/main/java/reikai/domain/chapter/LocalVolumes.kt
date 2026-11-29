package reikai.domain.chapter

import kotlinx.coroutines.flow.StateFlow
import reikai.domain.library.StoredType
import reikai.domain.local.LocalVolumeOwnerRepository
import reikai.domain.local.VolumeOwner

/** A local series' volume the user has ordered, named or written [notes] on, by its file or folder [key]. */
data class LocalVolume(val key: String, val position: Long?, val label: String?, val notes: String? = null)

/** The row the user saved for volume [key] of [series], among every series' saved volumes [this]. */
fun Map<String, List<LocalVolume>>.savedVolume(series: String, key: String): LocalVolume? =
    get(series)?.firstOrNull { it.key == key }

/**
 * How a local manga series shows the chapter files loose beside its volume folders. A novel has none, since every
 * book of a local novel is a volume.
 */
enum class LooseFiles(val stored: Long) {
    /** Together, as one volume of their own, whose label the user may rename. */
    ONE_VOLUME(0),

    /** Each file a volume of its own, with its own header. */
    EACH_ITS_OWN(1),

    /** In no volume, which leaves the whole series one flat list without headers or chips. */
    NO_VOLUME(2),
    ;

    companion object {
        fun of(stored: Long) = entries.firstOrNull { it.stored == stored } ?: ONE_VOLUME
    }
}

/** The volumes table and which series lists each volume ([LocalVolumeOwnerRepository.all]), both by folder. */
interface LocalVolumeRepository : LocalVolumeOwnerRepository {
    /** Every ordered or named volume of [type], by series folder. Held, so a source lists without a query. */
    fun volumes(type: StoredType): StateFlow<Map<String, List<LocalVolume>>>

    /** [volumes] once the table has been read, for a backup or a listing that must not take the empty seed. */
    suspend fun loadedVolumes(type: StoredType): Map<String, List<LocalVolume>>

    /** Orders [series]' volumes as [keys] lists them. */
    suspend fun setOrder(type: StoredType, series: String, keys: List<String>)

    /** Names a volume [label], or back to the name its file gives when it is null. */
    suspend fun setLabel(type: StoredType, series: String, key: String, label: String?)

    /** Sets a volume's own [notes], or clears them when blank. */
    suspend fun setNotes(type: StoredType, series: String, key: String, notes: String)

    /**
     * Stores [volumes] as a backup carried them for [series], keeping the device's own order, names and
     * notes: the backup orders only volumes the device has not, after the device's, and fills only
     * names and notes the device left unset.
     */
    suspend fun restore(type: StoredType, series: String, volumes: List<LocalVolume>)

    /** How each local manga series shows its loose files, by its folder; a series with none set reads one volume. */
    fun looseFiles(): StateFlow<Map<String, LooseFiles>>

    /** [looseFiles] once the table has been read, for a listing or a backup that must not take the empty seed. */
    suspend fun loadedLooseFiles(): Map<String, LooseFiles>

    suspend fun setLooseFiles(series: String, mode: LooseFiles)
}

/** Where an order of [this] ends: the position after the last placed volume, or null when none is placed. */
fun List<LocalVolume>.orderEnd(): Long? = mapNotNull { it.position }.maxOrNull()?.plus(1)

/** [this] volumes in the user's order: the ones [saved] places, by position, then the rest as they came. */
fun <V> List<V>.inUserOrder(keyOf: (V) -> String, saved: List<LocalVolume>?): List<V> {
    val positions = saved.orEmpty().mapNotNull { volume -> volume.position?.let { volume.key to it } }.toMap()
    if (positions.isEmpty()) return this
    val (placed, rest) = partition { keyOf(it) in positions }
    return placed.sortedBy { positions.getValue(keyOf(it)) } + rest
}
