package reikai.presentation.details

import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import reikai.domain.chapter.InMemoryChapterCopyMarks
import reikai.domain.chapter.NoLocalVolumes
import reikai.domain.chapter.NoVolumePicks
import reikai.domain.library.StoredType
import reikai.domain.library.TagAliases
import reikai.domain.merge.ReconcileMergedChapters
import tachiyomi.core.common.preference.InMemoryPreferenceStore

/** A marking with duplicates switched off, for a details test whose subject is not them. */
fun noDuplicateMarking(): DuplicateMarking {
    val store = InMemoryPreferenceStore()
    val scope = CoroutineScope(Dispatchers.Unconfined)
    return DuplicateMarking(
        StoredType.MANGA,
        InMemoryChapterCopyMarks(),
        store.getBoolean("show_skipped_duplicates", false),
        store.getBoolean("skip_dupe", false),
        scope,
        scope,
        ReconcileMergedChapters(mockk(relaxed = true), emptySet()),
        reread = {},
        offerUndo = { false },
    )
}

/** Volume picks held in memory, for a details test whose subject is not volumes. */
fun noVolumePicking() = VolumePicking(
    NoVolumePicks,
    NoLocalVolumes,
    object : VolumeFiles {
        override suspend fun cover(type: StoredType, series: String, key: String): Any? = null

        override suspend fun description(type: StoredType, series: String, key: String): String? = null
    },
    mockk(relaxed = true),
    mockk(relaxed = true),
    CoroutineScope(Dispatchers.Unconfined),
)

/** No tag aliases, for a details test whose subject is not them. */
fun noTagAliases(): Flow<TagAliases> = flowOf(TagAliases.NONE)
