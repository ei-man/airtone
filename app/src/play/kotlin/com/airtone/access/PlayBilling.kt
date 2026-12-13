package com.airtone.access

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClient.ProductType
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal data class Shop(
    val prices: Map<Product, String> = emptyMap(),
    val message: String? = null,
    val busy: Boolean = false,
)

private val Purchase.productIds get() = productsList.map { it.productId }

private val BillingResult.ok get() = responseCode == BillingResponseCode.OK

/** One application-wide client. Only a successful inventory query can replace offline access. */
internal class PlayBilling(
    context: Context,
    private val scope: CoroutineScope,
    private val onInventory: (Set<String>) -> Unit,
) {
    val shop = MutableStateFlow(Shop())
    private val lock = Mutex()
    private val client = BillingClient.newBuilder(context)
        .setListener { result, _ -> scope.launch { purchaseResult(result) } }
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build()
    private var retry: Job? = null
    private var awaitingAcknowledgement = false
    private var retryDelay = 5_000L

    private suspend fun connect(): Boolean {
        if (client.isReady) return true
        return suspendCancellableCoroutine { continuation ->
            client.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(result: BillingResult) {
                    if (continuation.isActive) continuation.resume(result.ok)
                }
                override fun onBillingServiceDisconnected() = Unit
            })
        }
    }

    private fun purchaseResult(result: BillingResult) {
        when (result.responseCode) {
            BillingResponseCode.OK, BillingResponseCode.ITEM_ALREADY_OWNED -> {
                awaitingAcknowledgement = true
                refresh(showPrices = true)
            }
            BillingResponseCode.USER_CANCELED -> refresh(showPrices = true)
            else -> shop.value = Shop(message = "Google Play couldn’t complete the purchase. Try again.")
        }
    }

    fun refresh(showPrices: Boolean = false, restore: Boolean = false) {
        scope.launch {
            lock.withLock {
                val loadPrices = showPrices || shop.value.prices.isNotEmpty()
                if (loadPrices) shop.value = Shop(busy = true)
                shop.value = checkPlay { catalog ->
                    if (!loadPrices) return@checkPlay Shop()
                    val offers = details(catalog.offers) ?: return@checkPlay null
                    val message = when {
                        catalog.missingBase != null -> "An upgrade is missing its base purchase. Check your Play account and restore before buying."
                        offers.size < catalog.offers.size -> "Some prices are unavailable. Try again in Google Play."
                        !restore -> null
                        catalog.owned == Tier.FREE -> "No purchases found for this Google Play account."
                        else -> "Restored AirTone ${catalog.owned.label}."
                    }
                    Shop(offers.mapValues { it.value.price }, message)
                }
            }
        }
    }

    // Recheck both ownership and Google's current price. Never silently substitute a full-price purchase.
    suspend fun buy(activity: Activity, product: Product, price: String) {
        lock.withLock {
            if (shop.value.busy || shop.value.prices[product] != price) return
            shop.value = Shop(busy = true)
            shop.value = checkPlay { catalog ->
                if (product !in catalog.offers) return@checkPlay Shop(message = "Purchases changed. Restore to update prices.")
                val offer = details(listOf(product))?.get(product) ?: return@checkPlay null
                if (offer.price != price) return@checkPlay Shop(message = "Price changed. Check the new price before buying.")
                if (activity.isFinishing || activity.isDestroyed) return@checkPlay Shop()
                val params = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(offer.params)).build()
                val result = client.launchBillingFlow(activity, params)
                if (result.ok) Shop(busy = true) else {
                    purchaseResult(result)
                    shop.value
                }
            }
        }
    }

    private suspend fun checkPlay(action: suspend (Catalog) -> Shop?): Shop {
        val result = withTimeoutOrNull(20_000) {
            if (!connect()) return@withTimeoutOrNull null
            val params = QueryPurchasesParams.newBuilder().setProductType(ProductType.INAPP).build()
            val inventory = client.queryPurchasesAsync(params)
            if (!inventory.billingResult.ok) return@withTimeoutOrNull null
            val purchases = inventory.purchasesList.filter { purchase ->
                purchase.productIds.any { id -> Product.entries.any { it.id == id } }
            }
            val completed = purchases.filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }
            val ids = completed.flatMap { it.productIds }.toSet()
            onInventory(ids)
            if (!acknowledge(completed)) return@withTimeoutOrNull null
            if (purchases.any { it.purchaseState == Purchase.PurchaseState.PENDING }) {
                Shop(message = "Payment pending. Access starts when Google Play confirms payment.")
            } else {
                action(Catalog(ids))
            }
        }
        if (awaitingAcknowledgement) retryAcknowledgement()
        return result ?: Shop(message = "Can’t reach Google Play. Check your connection and try again.")
    }

    private suspend fun acknowledge(purchases: List<Purchase>): Boolean {
        for (purchase in purchases.filterNot { it.isAcknowledged }) {
            awaitingAcknowledgement = true
            val ack = AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchase.purchaseToken).build()
            if (!client.acknowledgePurchase(ack).ok) return false
        }
        awaitingAcknowledgement = false
        retry?.cancel()
        retryDelay = 5_000L
        return true
    }

    private fun retryAcknowledgement() {
        if (retry?.isActive == true) return
        retry = scope.launch {
            delay(retryDelay)
            retryDelay = (retryDelay * 2).coerceAtMost(15 * 60_000L)
            refresh()
        }
    }

    private class Offer(details: ProductDetails, option: ProductDetails.OneTimePurchaseOfferDetails) {
        val price = option.formattedPrice
        val params = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(details)
            .apply { option.offerToken?.takeIf { it.isNotEmpty() }?.let { setOfferToken(it) } }.build()
    }

    private suspend fun details(products: List<Product>): Map<Product, Offer>? {
        if (products.isEmpty()) return emptyMap()
        val params = QueryProductDetailsParams.newBuilder().setProductList(products.map {
            QueryProductDetailsParams.Product.newBuilder().setProductId(it.id).setProductType(ProductType.INAPP).build()
        }).build()
        val result = client.queryProductDetails(params)
        if (!result.billingResult.ok) return null
        return result.productDetailsList.orEmpty().mapNotNull { item ->
            val product = products.find { it.id == item.productId } ?: return@mapNotNull null
            val option = item.oneTimePurchaseOfferDetailsList?.singleOrNull()
                ?: item.oneTimePurchaseOfferDetails ?: return@mapNotNull null
            if (option.rentalDetails != null || option.preorderDetails != null) return@mapNotNull null
            product to Offer(item, option)
        }.toMap()
    }
}
