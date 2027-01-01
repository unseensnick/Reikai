package tachiyomi.domain.history.interactor

import dev.zacsweers.metro.Inject
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.history.repository.HistoryRepository

@Inject
class UpsertHistory(
    private val historyRepository: HistoryRepository,
) {

    val activity get() = historyRepository.activity // RK

    suspend fun await(historyUpdate: HistoryUpdate) {
        historyRepository.upsertHistory(historyUpdate)
    }

    // RK: [updates] carry on the reading of the rows [from], which are reset with them
    suspend fun awaitMoved(updates: List<HistoryUpdate>, from: List<Long>) {
        historyRepository.moveHistory(updates, from)
    }
}
