package com.airtone

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.airtone.ui.discovery.DiscoveryUiState
import com.airtone.ui.discovery.DiscoveryViewModel
import com.airtone.ui.discovery.ReceiverDetailsScreen
import com.airtone.ui.discovery.ReceiverListScreen
import com.airtone.ui.permission.LocalNetworkPermissionGate
import com.airtone.ui.theme.AirToneTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AirToneTheme {
                LocalNetworkPermissionGate {
                    AirToneApp()
                }
            }
        }
    }
}

@Composable
private fun AirToneApp(
    viewModel: DiscoveryViewModel = viewModel(factory = DiscoveryViewModel.Factory),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    // Only the id is retained: the receiver itself is re-read from the live
    // list each recomposition, so the details view tracks capability and
    // address changes, and closes by itself if the receiver disappears.
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }

    val selected = (state as? DiscoveryUiState.Receivers)
        ?.receivers
        ?.firstOrNull { it.id == selectedId }

    if (selected != null) {
        BackHandler { selectedId = null }
        ReceiverDetailsScreen(receiver = selected, onBack = { selectedId = null })
    } else {
        if (selectedId != null) selectedId = null
        ReceiverListScreen(state = state, onReceiverClick = { selectedId = it.id })
    }
}
