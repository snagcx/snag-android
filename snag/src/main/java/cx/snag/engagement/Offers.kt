package cx.snag

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.ProductDetailsResponseListener
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import cx.snag.internal.PurchaseSource
import cx.snag.internal.StorePurchase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Default offer purchase through Google Play Billing (used when Snag.purchaseHandler isn't set). */
internal object PlayBilling {
    val available: Boolean = try { Class.forName("com.android.billingclient.api.BillingClient"); true } catch (_: Throwable) { false }

    /**
     * What came back from the purchase sheet. [bought]: in PURCHASED state. [unfinished]: tokens that still need
     * work later, because the payment is pending or the acknowledgement didn't go through.
     */
    class Outcome(val bought: List<StorePurchase>, val unfinished: List<String>)

    /** Buys [offer]. Nothing bought when the user cancelled or the payment is pending. */
    suspend fun purchase(activity: Activity, offer: SnagOffer, obfuscatedAccountId: String?): Outcome {
        if (!available) throw SnagError.Api(501, "billing_unavailable",
            "Add com.android.billingclient:billing-ktx to your app, or set Snag.purchaseHandler (e.g. to buy through RevenueCat).")
        val result = CompletableDeferred<Pair<BillingResult, List<Purchase>?>>()
        val client = BillingClient.newBuilder(activity.applicationContext)
            .setListener { r, p -> result.complete(r to p) }
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build()).build()
        try {
            connect(client)
            val details = queryDetails(client, offer.productId) ?: run {
                cx.snag.internal.Log.w { "Product ${offer.productId} isn't in Google Play for this app (check the Play Console)" }
                throw SnagError.Api(404, "product_not_found", "This offer isn't available right now.")
            }
            val offers = details.subscriptionOfferDetails.orEmpty()
            val basePlan = offer.androidBasePlanId.ifEmpty { offers.firstOrNull()?.basePlanId ?: "" }
            val pick = offers.firstOrNull { it.basePlanId == basePlan && (if (offer.androidOfferId.isEmpty()) it.offerId == null else it.offerId == offer.androidOfferId) }
                ?: throw SnagError.Api(400, "offer_unavailable", "This offer isn't available for this account")
            val params = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(listOf(BillingFlowParams.ProductDetailsParams.newBuilder()
                    .setProductDetails(details).setOfferToken(pick.offerToken).build()))
                .apply { obfuscatedAccountId?.let { setObfuscatedAccountId(it) } }.build()
            val launch = client.launchBillingFlow(activity, params)
            if (launch.responseCode != BillingClient.BillingResponseCode.OK) throw unavailable(launch)
            val (r, purchases) = result.await()
            return when (r.responseCode) {
                BillingClient.BillingResponseCode.OK -> {
                    val bought = purchases.orEmpty().filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }
                    val unfinished = purchases.orEmpty().filter { it.purchaseState == Purchase.PurchaseState.PENDING }
                        .map { it.purchaseToken }.toMutableList()
                    bought.filter { !it.isAcknowledged }.forEach { p ->
                        // Not acknowledged within three days, Google refunds it: a failure here is tried again later.
                        if (!acknowledge(client, p.purchaseToken)) unfinished += p.purchaseToken
                    }
                    Outcome(bought.map { it.toStorePurchase() }, unfinished)
                }
                BillingClient.BillingResponseCode.USER_CANCELED -> Outcome(emptyList(), emptyList())
                else -> throw unavailable(r)
            }
        } finally {
            client.endConnection()
        }
    }

    internal suspend fun acknowledge(client: BillingClient, purchaseToken: String): Boolean = suspendCancellableCoroutine { c ->
        client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchaseToken).build()) { r ->
            if (!c.isActive) return@acknowledgePurchase
            if (r.responseCode != BillingClient.BillingResponseCode.OK) {
                cx.snag.internal.Log.w { "Google Play didn't acknowledge the purchase (${r.responseCode}: ${r.debugMessage}); it's tried again" }
            }
            c.resume(r.responseCode == BillingClient.BillingResponseCode.OK)
        }
    }

    /** User-facing message; Play's debugMessage goes to the log only. */
    private fun unavailable(r: BillingResult): SnagError.Api {
        cx.snag.internal.Log.w { "Google Play Billing error ${r.responseCode}: ${r.debugMessage}" }
        val msg = when (r.responseCode) {
            BillingClient.BillingResponseCode.BILLING_UNAVAILABLE, BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
            BillingClient.BillingResponseCode.SERVICE_DISCONNECTED ->
                "Google Play isn't available right now. Make sure you're signed in to the Play Store, then try again."
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> "You already have this subscription."
            BillingClient.BillingResponseCode.ITEM_UNAVAILABLE, BillingClient.BillingResponseCode.DEVELOPER_ERROR ->
                "This offer isn't available right now."
            BillingClient.BillingResponseCode.NETWORK_ERROR -> "Couldn't reach Google Play. Check your connection and try again."
            else -> "Something went wrong with Google Play. Please try again."
        }
        return SnagError.Api(400, "billing_${r.responseCode}", msg)
    }

    internal suspend fun connect(client: BillingClient) = suspendCancellableCoroutine { c ->
        client.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(r: BillingResult) {
                if (!c.isActive) return
                if (r.responseCode == BillingClient.BillingResponseCode.OK) c.resume(Unit)
                else c.resumeWith(Result.failure(unavailable(r)))
            }
            override fun onBillingServiceDisconnected() {}
        })
    }

    private suspend fun queryDetails(client: BillingClient, productId: String): ProductDetails? = suspendCancellableCoroutine { c ->
        val params = QueryProductDetailsParams.newBuilder().setProductList(listOf(
            QueryProductDetailsParams.Product.newBuilder().setProductId(productId).setProductType(BillingClient.ProductType.SUBS).build())).build()
        client.queryProductDetailsAsync(params, productDetailsListener { list -> if (c.isActive) c.resume(list.firstOrNull()) })
    }

    /**
     * Play Billing 8 changed this listener's second argument from `List<ProductDetails>` to a
     * `QueryProductDetailsResult`. A lambda compiled against one version fails on the other with
     * AbstractMethodError, so this answers whichever the app's Billing library sends.
     */
    private fun productDetailsListener(done: (List<ProductDetails>) -> Unit): ProductDetailsResponseListener {
        val type = ProductDetailsResponseListener::class.java
        return java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
            if (method.declaringClass == Any::class.java) when (method.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> "SnagProductDetailsListener"
            } else {
                done(productDetailsIn(args?.getOrNull(1)).filterIsInstance<ProductDetails>())
                null
            }
        } as ProductDetailsResponseListener
    }

    /** The product list from either form of the listener's second argument (see [productDetailsListener]). */
    internal fun productDetailsIn(arg: Any?): List<*> = when (arg) {
        null -> emptyList<Any>()
        is List<*> -> arg
        else -> try { arg.javaClass.getMethod("getProductDetailsList").invoke(arg) as? List<*> ?: emptyList<Any>() }
        catch (e: Exception) {
            cx.snag.internal.Log.w { "Couldn't read Google Play's product details (${e.javaClass.simpleName}). Set Snag.purchaseHandler to buy offers yourself." }
            emptyList<Any>()
        }
    }
}

internal fun Purchase.toStorePurchase() = StorePurchase(
    purchaseToken = purchaseToken, productId = products.firstOrNull() ?: "", orderId = orderId,
    purchased = purchaseState == Purchase.PurchaseState.PURCHASED, acknowledged = isAcknowledged,
)

/** Current Play purchases (subscriptions and one-time products). Only constructed when Play Billing is on the classpath. */
internal class PlayPurchaseSource(context: Context) : PurchaseSource {
    private val context = context.applicationContext

    override suspend fun purchases(): List<StorePurchase> {
        val client = BillingClient.newBuilder(context)
            .setListener { _, _ -> } // purchases made elsewhere in the app are picked up on the next sync
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build()).build()
        try {
            PlayBilling.connect(client)
            return listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP).flatMap { query(client, it) }
        } finally {
            client.endConnection()
        }
    }

    override suspend fun acknowledge(purchaseToken: String): Boolean {
        val client = BillingClient.newBuilder(context).setListener { _, _ -> }
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build()).build()
        try {
            PlayBilling.connect(client)
            return PlayBilling.acknowledge(client, purchaseToken)
        } finally {
            client.endConnection()
        }
    }

    private suspend fun query(client: BillingClient, type: String): List<StorePurchase> = suspendCancellableCoroutine { c ->
        client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(type).build()) { r, list ->
            if (!c.isActive) return@queryPurchasesAsync
            if (r.responseCode != BillingClient.BillingResponseCode.OK) {
                cx.snag.internal.Log.w { "Google Play purchase query ($type) failed ${r.responseCode}: ${r.debugMessage}" }
                c.resume(emptyList())
            } else c.resume(list.map { it.toStorePurchase() })
        }
    }
}
