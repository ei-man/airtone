package com.airtone.ui.discovery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.airtone.AirToneApplication
import com.airtone.discovery.ReceiverDiscovery
import com.airtone.model.Receiver
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

sealed interface DiscoveryUiState {
    /** Discovery has started but the platform has not reported anything yet. */
    data object Starting : DiscoveryUiState

    /**
     * Current receivers. An empty list is a normal steady state, not an error:
     * discovery never "finishes", so the UI keeps showing that it is looking.
     */
    data class Receivers(val receivers: List<Receiver>) : DiscoveryUiState

    data class Failed(val message: String) : DiscoveryUiState
}

class DiscoveryViewModel(discovery: ReceiverDiscovery) : ViewModel() {

    val state: StateFlow<DiscoveryUiState> = discovery.receivers
        .map<List<Receiver>, DiscoveryUiState> { DiscoveryUiState.Receivers(it) }
        .catch { emit(DiscoveryUiState.Failed(it.message ?: "Discovery failed")) }
        .stateIn(
            scope = viewModelScope,
            // Keep scanning briefly across configuration changes, but stop
            // when the user actually leaves -- discovery costs radio wakeups.
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = DiscoveryUiState.Starting,
        )

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]
                    as AirToneApplication
                DiscoveryViewModel(app.container.discovery)
            }
        }
    }
}
