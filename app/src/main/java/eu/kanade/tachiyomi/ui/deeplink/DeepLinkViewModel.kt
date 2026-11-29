package eu.kanade.tachiyomi.ui.deeplink

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import reikai.domain.source.ResolveEntryLink // RK
import reikai.domain.source.ResolvedEntryLink // RK
import tachiyomi.core.common.util.lang.launchIO

@AssistedInject
class DeepLinkViewModel(
    @Assisted query: String,
    private val resolveEntryLink: ResolveEntryLink, // RK
) : ViewModel() {

    val state: StateFlow<DeepLinkViewModel.State>
        field = MutableStateFlow<DeepLinkViewModel.State>(State.Loading)

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(query: String): DeepLinkViewModel
    }

    init {
        // RK --> The reader and external links share the same resolution order.
        viewModelScope.launchIO {
            state.value = resolveEntryLink.await(query)?.let { State.Result(it) } ?: State.NoResults
        }
        // RK <--
    }

    sealed interface State {
        @Immutable
        data object Loading : State

        @Immutable
        data object NoResults : State

        @Immutable
        data class Result(val target: ResolvedEntryLink) : State // RK
    }
}
