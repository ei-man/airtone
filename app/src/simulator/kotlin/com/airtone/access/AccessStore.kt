package com.airtone.access

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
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
import com.airtone.AirToneApplication
import com.airtone.R
import com.airtone.model.SessionState
import com.airtone.ui.AirToneSheet
import com.airtone.ui.Segments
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
    fun Upgrades(required: Tier, onTrial: (() -> Unit)? = null, dismiss: () -> Unit) {
        val catalog = Catalog(receipts)
        var checkout by remember { mutableStateOf<Product?>(null) }
        var declined by remember { mutableStateOf(false) }
        val shop = when {
            pending != null -> Shop(message = "Payment pending. Open Purchase simulator to approve or decline.")
            declined -> Shop(message = "Payment declined. No charge.", retryable = true)
            else -> Shop(prices.filterKeys { it in catalog.offers }, message = "Simulator · No real charges")
        }
        UpgradeSheet(
            shop, required, dismiss, retry = { declined = false },
            activateTrial = ::activateTrial, joinWithTrial = onTrial, redeem = ::redeem,
        ) { product, _ ->
            checkout = product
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

    private enum class Trial(val label: String) {
        NOT_ACTIVATED("Not activated"), ACTIVATED("Activated"), EXPIRED("Expired")
    }

    @Composable
    internal fun Controls(dismiss: () -> Unit) {
        val access = LocalAccess.current
        val current = when {
            access.trialAvailable -> Trial.NOT_ACTIVATED
            access.trialUntil != null -> Trial.ACTIVATED
            else -> Trial.EXPIRED
        }
        AirToneSheet(onDismiss = dismiss) {
            Text("Purchase simulator", style = MaterialTheme.typography.headlineSmall)
            Text("Patron trial", Modifier.padding(top = 24.dp, bottom = 8.dp))
            Segments(
                options = Trial.entries,
                selected = current,
                label = { it.label },
                tag = { "trial_${it.name}" },
                onSelect = { choice ->
                    if (choice != current) {
                        val now = System.currentTimeMillis()
                        trial(when (choice) {
                            Trial.NOT_ACTIVATED -> null
                            Trial.ACTIVATED -> now
                            Trial.EXPIRED -> now - Duration.ofDays(8).toMillis()
                        })
                    }
                },
            )
            Text("Purchased tier", Modifier.padding(top = 20.dp, bottom = 8.dp))
            Segments(
                options = Tier.entries,
                selected = access.owned,
                label = { it.label },
                tag = { "tier_${it.name}" },
                onSelect = { tier ->
                    if (tier != access.owned) {
                        pending = null
                        val direct = Product.entries.find { it.from == Tier.FREE && it.to == tier }
                        purchases(setOfNotNull(direct?.id))
                    }
                },
            )
            pending?.let { product ->
                Text("Pending · ${product.to.label}", Modifier.padding(top = 16.dp))
                Row {
                    TextButton(onClick = { approve(product) }) { Text("Approve") }
                    TextButton(onClick = { pending = null }) { Text("Decline") }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                val last = prices.keys.find { it.id in receipts && it.to == access.owned }
                if (last != null) {
                    TextButton(onClick = {
                        pending = null
                        purchases(receipts - last.id)
                    }) { Text("Revoke ${last.to.label}") }
                } else {
                    Spacer(Modifier.weight(1f))
                }
                TextButton(onClick = dismiss) { Text("Done") }
            }
        }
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
            description = "Trial and tier · No real charges",
            tag = "setting_simulator",
            onClick = { open = true },
        )
    }
    if (open) store.Controls { open = false }
}
