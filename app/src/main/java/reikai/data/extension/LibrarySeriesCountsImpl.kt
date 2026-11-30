package reikai.data.extension

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.flow.first
import reikai.domain.novel.NovelRepository
import reikai.domain.source.SourceKey
import tachiyomi.domain.source.repository.SourceRepository

@Inject
@ContributesBinding(AppScope::class)
class LibrarySeriesCountsImpl(
    private val sourceRepository: SourceRepository,
    private val novelRepository: NovelRepository,
) : LibrarySeriesCounts {
    override suspend fun bySource(): Map<SourceKey, Long> =
        sourceRepository.getSourcesWithFavoriteCount().first().associate { (source, count) ->
            SourceKey.Manga(source.id) to count
        } + novelRepository.getSourcesWithLibraryNovelAsFlow().first().associate { (source, count) ->
            SourceKey.Novel(source) to count
        }
}
