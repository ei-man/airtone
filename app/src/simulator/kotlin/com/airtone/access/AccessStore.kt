package com.airtone.access

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.airtone.AirToneApplication
import com.airtone.R
import com.airtone.model.SessionState
import com.airtone.ui.settings.ActionRow
import com.airtone.ui.settings.Group
import java.time.Duration
import kotlinx.coroutines.flow.StateFlow

private val prices = mapOf(
    Product.PRO to "€4.99", Product.SUPPORTER to "€9.99", Product.PATRON to "€19.99",
    Product.PRO_SUPPORTER to "€5.00", Product.PRO_PATRON to "€15.00", Product.SUPPORTER_PATRON to "€10.00",
)

class AccessStore(context: Context, sessions: StateFlow<SessionState>) : Plan(context, sessions, "simulated_access") {
    private var pending by mutableStateOf<Product?>(null)

    fun resume() = update()

    private fun approve(product: Product) {
        pending = null
        purchases(receipts + product.id)
    }

    @Composable
    fun Upgrades(required: Tier, dismiss: () -> Unit) {
        val catalog = Catalog(receipts)
        var checkout by remember { mutableStateOf<Product?>(null) }
        var declined by remember { mutableStateOf(false) }
        val shop = when {
            pending != null -> Shop(message = "Payment pending. Open Purchase simulator to approve or decline.")
            declined -> Shop(message = "Payment declined. No charge.", retryable = true)
            else -> Shop(prices.filterKeys { it in catalog.offers }, message = "Simulator · No real charges")
        }
        Dialog(onDismissRequest = dismiss) {
            UpgradeContent(shop, required, dismiss, retry = { declined = false }) { product, _ ->
                checkout = product
            }
        }
        checkout?.let { product ->
            AlertDialog(
                onDismissRequest = { checkout = null },
                title = { Text("Simulate ${product.to.label} · ${prices.getValue(product)}") },
                text = {
                    Column {
                        Text("No money will be charged.")
                        TextButton(onClick = { checkout = null; pending = product }) { Text("Leave pending") }
                        TextButton(onClick = { checkout = null; declined = true }) { Text("Decline") }
                    }
                },
                confirmButton = { TextButton(onClick = { checkout = null; approve(product) }) { Text("Approve") } },
                dismissButton = { TextButton(onClick = { checkout = null }) { Text("Cancel") } },
            )
        }
    }

    @Composable
    internal fun Controls(dismiss: () -> Unit) {
        val access = LocalAccess.current
        fun reset(tier: Tier, start: Long?) {
            pending = null
            val direct = Product.entries.find { it.from == Tier.FREE && it.to == tier }
            purchases(setOfNotNull(direct?.id))
            trial(start)
            dismiss()
        }
        AlertDialog(
            onDismissRequest = dismiss,
            title = { Text("Purchase simulator") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    pending?.let { product ->
                        Text("Pending · ${product.to.label}")
                        Row {
                            TextButton(onClick = { approve(product); dismiss() }) { Text("Approve") }
                            TextButton(onClick = { pending = null; dismiss() }) { Text("Decline") }
                        }
                        HorizontalDivider()
                    }
                    Text("Replace your test plan and trial. Real purchases are unaffected.")
                    val expired = System.currentTimeMillis() - Duration.ofDays(8).toMillis()
                    for ((label, start) in listOf("Free" to null, "Trial" to System.currentTimeMillis(), "Expired" to expired)) {
                        FilledTonalButton(onClick = { reset(Tier.FREE, start) }, Modifier.fillMaxWidth()) { Text(label) }
                    }
                    HorizontalDivider()
                    for (tier in Tier.entries.drop(1)) {
                        FilledTonalButton(onClick = { reset(tier, expired) }, Modifier.fillMaxWidth()) { Text(tier.label) }
                    }
                    if (access.trialUntil != null && access.owned != Tier.FREE) {
                        TextButton(onClick = { trial(expired); dismiss() }) { Text("End trial and keep purchases") }
                    }
                    prices.keys.find { it.id in receipts && it.to == access.owned }?.let { last ->
                        HorizontalDivider()
                        TextButton(onClick = {
                            pending = null
                            purchases(receipts - last.id)
                            dismiss()
                        }) { Text("Revoke ${last.to.label}") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = dismiss) { Text("Close") } },
        )
    }
}

@Composable
internal fun BillingControls() {
    val store = (LocalContext.current.applicationContext as AirToneApplication).container.accessStore
    var open by remember { mutableStateOf(false) }
    Group("Developer tools") {
        ActionRow(
            icon = R.drawable.ic_line_flask,
            title = "Purchase simulator",
            description = "Debug build · Change your plan or resolve a test payment.",
            tag = "setting_simulator",
            onClick = { open = true },
        )
    }
    if (open) store.Controls { open = false }
}
