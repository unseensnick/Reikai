package reikai.data.chapter

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.coroutines.asFlow
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import mihon.core.metro.AppCoroutineScope
import reikai.data.HeldRows
import reikai.data.toDbValue
import reikai.data.toStoredType
import reikai.domain.chapter.LocalVolume
import reikai.domain.chapter.LocalVolumeRepository
import reikai.domain.chapter.LooseFiles
import reikai.domain.library.StoredType
import reikai.domain.local.VolumeOwner
import tachiyomi.data.Database

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class LocalVolumeRepositoryImpl(
    private val database: Database,
    @AppCoroutineScope scope: CoroutineScope,
) : LocalVolumeRepository {

    private val queries = database.local_volumeQueries

    private val byType = HeldRows(
        queries.getAll { type, series, key, position, label, notes ->
            Triple(type.toStoredType(), series, LocalVolume(key, position, label, notes))
        }.asFlow()
            .map { query -> query.awaitAsList().groupBy { it.first } }
            .map { rows -> rows.mapValues { (_, typed) -> typed.groupBy({ it.second }, { it.third }) } },
        scope,
        emptyMap(),
    )

    private val flows = StoredType.entries.associateWith { type ->
        byType.held.map { it[type].orEmpty() }.stateIn(scope, SharingStarted.Eagerly, emptyMap())
    }

    override fun volumes(type: StoredType): StateFlow<Map<String, List<LocalVolume>>> = flows.getValue(type)

    override suspend fun loadedVolumes(type: StoredType) = byType.loaded()[type].orEmpty()

    override suspend fun setOrder(type: StoredType, series: String, keys: List<String>) {
        database.transaction {
            keys.forEachIndexed { index, key -> queries.setPosition(type.toDbValue(), series, key, index.toLong()) }
        }
    }

    override suspend fun setLabel(type: StoredType, series: String, key: String, label: String?) {
        queries.setLabel(type.toDbValue(), series, key, label?.trim()?.ifEmpty { null })
    }

    override suspend fun setNotes(type: StoredType, series: String, key: String, notes: String) {
        queries.setNotes(type.toDbValue(), series, key, notes.ifBlank { null })
    }

    override suspend fun all(type: StoredType): List<VolumeOwner> =
        database.local_volume_ownerQueries.getAll(type.toDbValue()) { folder, volume, owner ->
            VolumeOwner(folder, volume, owner)
        }.awaitAsList()

    private val loose = HeldRows(
        database.local_manga_looseQueries.getAll().asFlow()
            .map { query -> query.awaitAsList().associate { it.series to LooseFiles.of(it.mode) } },
        scope,
        emptyMap(),
    )

    override fun looseFiles(): StateFlow<Map<String, LooseFiles>> = loose.held

    override suspend fun loadedLooseFiles() = loose.loaded()

    override suspend fun setLooseFiles(series: String, mode: LooseFiles) {
        // The default is no row, so a series left as it was carries nothing.
        if (mode == LooseFiles.ONE_VOLUME) {
            database.local_manga_looseQueries.clear(series)
        } else {
            database.local_manga_looseQueries.setMode(series, mode.stored)
        }
    }

    override suspend fun restore(type: StoredType, series: String, volumes: List<LocalVolume>) {
        if (volumes.isEmpty()) return
        database.transaction {
            // The device's own order stands; the backup orders only the volumes the device has not, after it.
            val ordered = queries.positionsOf(type.toDbValue(), series).awaitAsList()
            val placed = ordered.mapTo(HashSet()) { it.volume_key }
            val deviceEnd = ordered.mapNotNull { it.position }.maxOrNull()?.plus(1)
            volumes.filter { it.position != null && it.key !in placed }.sortedBy { it.position }
                .forEachIndexed { i, volume ->
                    queries.setPosition(type.toDbValue(), series, volume.key, deviceEnd?.plus(i) ?: volume.position)
                }
            // A name or notes set on this device stays; the backup fills only the ones it lacks.
            volumes.forEach {
                it.label?.let { label -> queries.restoreLabel(type.toDbValue(), series, it.key, label) }
                it.notes?.let { notes -> queries.restoreNotes(type.toDbValue(), series, it.key, notes) }
            }
        }
    }
}
