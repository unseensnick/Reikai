package reikai.domain.chapter

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import reikai.domain.library.StoredType

/** Copy marks held in memory, empty unless a test sets some. */
class InMemoryChapterCopyMarks : ChapterCopyMarkRepository {
    private val byType = StoredType.entries.associateWith { MutableStateFlow(emptyMap<Long, Map<String, CopyMark>>()) }

    override fun marks(type: StoredType) = byType.getValue(type)

    override suspend fun loadedMarks(type: StoredType) = byType.getValue(type).value

    override suspend fun loadedMarks(type: StoredType, ownerId: Long) = loadedMarks(type)[ownerId].orEmpty()

    override suspend fun set(type: StoredType, marks: List<ChapterCopyMark>) {
        byType.getValue(type).update { current ->
            marks.fold(current) { acc, m -> acc + (m.ownerId to (acc[m.ownerId].orEmpty() + (m.url to m.mark))) }
        }
    }

    @IgnorableReturnValue
    override suspend fun restore(type: StoredType, marks: List<ChapterCopyMark>) {
        byType.getValue(type).update { current ->
            marks.fold(current) { acc, m ->
                val owned = acc[m.ownerId].orEmpty()
                if (m.url in owned) acc else acc + (m.ownerId to (owned + (m.url to m.mark)))
            }
        }
    }

    override suspend fun clear(type: StoredType, ownerId: Long, urls: List<String>) {
        byType.getValue(type).update { it + (ownerId to (it[ownerId].orEmpty() - urls.toSet())) }
    }

    private val edits = mutableMapOf<Pair<StoredType, Long>, CoverageEdit>()

    override suspend fun coverage(type: StoredType, ownerId: Long, chapterId: Long, url: String): CoverageEdit =
        edits.getOrPut(type to chapterId) {
            CoverageEdit(type, ownerId, chapterId, url, "Chapter", chapterId.toString(), null, null, null)
        }

    override suspend fun setCoverage(expected: CoverageEdit, coverage: ChapterCoverage?): CoverageEdit? {
        val key = expected.type to expected.chapterId
        if (edits[key] != expected) return null
        return expected.copy(origin = "test", revision = (expected.revision ?: 0) + 1, coverage = coverage)
            .also { edits[key] = it }
    }

    override suspend fun report(type: StoredType) = emptyList<CopyMarkReport>()
}
