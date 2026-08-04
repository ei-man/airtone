package com.airtone

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.airtone.ui.theme.AirToneTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AirToneTheme {
                PlaceholderScreen()
            }
        }
    }
}

/** Replaced by the receiver list in Milestone 1. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaceholderScreen() {
    Scaffold(
        topBar = { TopAppBar(title = { Text("AirTone") }) },
    ) { insets ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(insets)
                .padding(24.dp),
        ) {
            Text(
                text = "Receiver discovery arrives in the next milestone.",
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }
}
