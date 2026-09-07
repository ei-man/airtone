package com.airtone.ui.discovery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.airtone.AirToneApplication
import com.airtone.discovery.ReceiverDiscovery
import com.airtone.model.Receiver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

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

class DiscoveryViewModel(private val discovery: ReceiverDiscovery) : ViewModel() {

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

    private val _refreshing = MutableStateFlow(false)

    /** Whether a scan asked for by hand is still running. */
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    /**
     * Scans now, on the user's say-so.
     *
     * Discovery is already continuous, so this changes what is on screen only
     * when something arrived or left inside the last interval. It is here
     * because a list that refreshes itself invisibly gives no way to tell
     * "nothing has changed" from "nothing is happening", and pulling answers
     * that in the one way people already try.
     */
    fun refresh() {
        if (_refreshing.getAndUpdate { true }) return
        viewModelScope.launch {
            try {
                discovery.refresh()
            } finally {
                _refreshing.value = false
            }
        }
    }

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
