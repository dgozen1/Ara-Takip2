package com.ototakip.pro

import android.app.Activity
import com.android.billingclient.api.*
import com.getcapacitor.*
import com.getcapacitor.annotation.CapacitorPlugin
import kotlinx.coroutines.*

@CapacitorPlugin(name = "PlayBilling")
class PlayBillingPlugin : Plugin(), PurchasesUpdatedListener {

    private lateinit var billingClient: BillingClient
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val productDetailsCache = mutableMapOf<String, ProductDetails>()
    private var pendingPurchaseCall: PluginCall? = null

    override fun load() {
        super.load()
        val pendingParams = PendingPurchasesParams.newBuilder()
            .enableOneTimeProducts()
            .build()

        billingClient = BillingClient.newBuilder(context)
            .setListener(this)
            .enablePendingPurchases(pendingParams)
            .enableAutoServiceReconnection()
            .build()

        connectBilling { _, _ -> }
    }

    private fun connectBilling(onDone: (Int, String) -> Unit) {
        if (billingClient.isReady) {
            onDone(BillingClient.BillingResponseCode.OK, "READY")
            return
        }
        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                onDone(result.responseCode, result.debugMessage)
            }

            override fun onBillingServiceDisconnected() {
                // enableAutoServiceReconnection() aktif; gerekirse yeniden deneme tetiklenir.
            }
        })
    }

    @PluginMethod
    fun queryProducts(call: PluginCall) {
        val ids = call.getArray("productIds")?.toList<String>().orEmpty()
        val productType = call.getString("productType") ?: BillingClient.ProductType.INAPP
        if (ids.isEmpty()) {
            call.reject("productIds boş olamaz.")
            return
        }

        connectBilling { code, msg ->
            if (code != BillingClient.BillingResponseCode.OK) {
                call.reject("Billing bağlantısı başarısız: $msg")
                return@connectBilling
            }

            val products = ids.map { id ->
                QueryProductDetailsParams.Product.newBuilder()
                    .setProductId(id)
                    .setProductType(productType)
                    .build()
            }
            val params = QueryProductDetailsParams.newBuilder()
                .setProductList(products)
                .build()

            billingClient.queryProductDetailsAsync(params) { billingResult, queryResult ->
                if (billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
                    call.reject("Ürün sorgusu hatası: ${billingResult.debugMessage}")
                    return@queryProductDetailsAsync
                }

                val list = queryResult.productDetailsList
                val arr = JSArray()
                list.forEach { details ->
                    productDetailsCache[details.productId] = details
                    val obj = JSObject().apply {
                        put("productId", details.productId)
                        put("title", details.title)
                        put("price", details.oneTimePurchaseOfferDetails?.formattedPrice ?: "")
                    }
                    arr.put(obj)
                }
                call.resolve(JSObject().put("products", arr))
            }
        }
    }

    @PluginMethod
    fun purchase(call: PluginCall) {
        val productId = call.getString("productId")
        val productType = call.getString("productType") ?: BillingClient.ProductType.INAPP
        val activity: Activity? = activity

        if (productId.isNullOrBlank() || activity == null) {
            call.reject("Geçersiz ürün veya Activity.")
            return
        }
        if (pendingPurchaseCall != null) {
            call.reject("Devam eden bir satın alma işlemi var.")
            return
        }

        connectBilling { code, msg ->
            if (code != BillingClient.BillingResponseCode.OK) {
                call.reject("Billing bağlantısı başarısız: $msg")
                return@connectBilling
            }

            val cached = productDetailsCache[productId]
            val launchFlow: (ProductDetails) -> Unit = { details ->
                val paramsBuilder = BillingFlowParams.ProductDetailsParams.newBuilder()
                    .setProductDetails(details)

                if (productType == BillingClient.ProductType.SUBS) {
                    val token = details.subscriptionOfferDetails?.firstOrNull()?.offerToken
                    if (!token.isNullOrBlank()) {
                        paramsBuilder.setOfferToken(token)
                    }
                }

                val flowParams = BillingFlowParams.newBuilder()
                    .setProductDetailsParamsList(listOf(paramsBuilder.build()))
                    .build()

                pendingPurchaseCall = call
                val launchResult = billingClient.launchBillingFlow(activity, flowParams)
                if (launchResult.responseCode != BillingClient.BillingResponseCode.OK) {
                    pendingPurchaseCall = null
                    call.reject("Ödeme ekranı açılamadı: ${launchResult.debugMessage}")
                }
            }

            if (cached != null) {
                launchFlow(cached)
            } else {
                val params = QueryProductDetailsParams.newBuilder()
                    .setProductList(
                        listOf(
                            QueryProductDetailsParams.Product.newBuilder()
                                .setProductId(productId)
                                .setProductType(productType)
                                .build()
                        )
                    ).build()

                billingClient.queryProductDetailsAsync(params) { res, queryResult ->
                    val found = queryResult.productDetailsList.firstOrNull()
                    if (res.responseCode == BillingClient.BillingResponseCode.OK && found != null) {
                        productDetailsCache[productId] = found
                        launchFlow(found)
                    } else {
                        call.reject("Ürün bulunamadı: ${res.debugMessage}")
                    }
                }
            }
        }
    }

    @PluginMethod
    fun restorePurchases(call: PluginCall) {
        connectBilling { code, msg ->
            if (code != BillingClient.BillingResponseCode.OK) {
                call.reject("Geri yükleme bağlantısı başarısız: $msg")
                return@connectBilling
            }

            scope.launch {
                val inappActive = fetchAndAcknowledge(BillingClient.ProductType.INAPP)
                val subsActive = fetchAndAcknowledge(BillingClient.ProductType.SUBS)
                val allActive = (inappActive + subsActive).distinct()

                val arr = JSArray().apply { allActive.forEach { put(it) } }
                val payload = JSObject().apply {
                    put("isPro", allActive.isNotEmpty())
                    put("activeProducts", arr)
                }
                notifyListeners("billingUpdate", payload)
                call.resolve(payload)
            }
        }
    }

    override fun onPurchasesUpdated(result: BillingResult, purchases: MutableList<Purchase>?) {
        val activeCall = pendingPurchaseCall
        pendingPurchaseCall = null

        when (result.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                if (purchases.isNullOrEmpty()) {
                    activeCall?.resolve(JSObject().put("status", "EMPTY"))
                    return
                }
                scope.launch {
                    val acknowledgedIds = mutableListOf<String>()
                    var hasPending = false

                    for (purchase in purchases) {
                        when (purchase.purchaseState) {
                            Purchase.PurchaseState.PURCHASED -> {
                                if (!purchase.isAcknowledged) {
                                    val ackResult = acknowledgePurchaseSuspend(purchase.purchaseToken)
                                    if (ackResult.responseCode != BillingClient.BillingResponseCode.OK) {
                                        continue
                                    }
                                }
                                acknowledgedIds.addAll(purchase.products)
                            }
                            Purchase.PurchaseState.PENDING -> hasPending = true
                        }
                    }

                    val eventData = JSObject().apply {
                        put("status", if (acknowledgedIds.isNotEmpty()) "PURCHASED" else if (hasPending) "PENDING" else "NONE")
                        put("products", JSArray().apply { acknowledgedIds.distinct().forEach { put(it) } })
                    }
                    notifyListeners("billingUpdate", eventData)
                    activeCall?.resolve(eventData)
                }
            }
            BillingClient.BillingResponseCode.USER_CANCELED -> {
                activeCall?.resolve(JSObject().put("status", "CANCELED"))
            }
            else -> {
                activeCall?.reject("Satın alma hatası (${result.responseCode}): ${result.debugMessage}")
            }
        }
    }

    private suspend fun fetchAndAcknowledge(productType: String): List<String> {
        val params = QueryPurchasesParams.newBuilder().setProductType(productType).build()
        val (result, purchases) = queryPurchasesSuspend(params)
        if (result.responseCode != BillingClient.BillingResponseCode.OK) return emptyList()

        val active = mutableListOf<String>()
        for (p in purchases) {
            if (p.purchaseState == Purchase.PurchaseState.PURCHASED) {
                if (!p.isAcknowledged) {
                    acknowledgePurchaseSuspend(p.purchaseToken)
                }
                active.addAll(p.products)
            }
        }
        return active
    }

    private suspend fun queryPurchasesSuspend(params: QueryPurchasesParams): Pair<BillingResult, List<Purchase>> =
        suspendCancellableCoroutine { cont ->
            billingClient.queryPurchasesAsync(params) { res, list ->
                cont.resume(res to list) {}
            }
        }

    private suspend fun acknowledgePurchaseSuspend(token: String): BillingResult =
        suspendCancellableCoroutine { cont ->
            val ackParams = AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build()
            billingClient.acknowledgePurchase(ackParams) { res ->
                cont.resume(res) {}
            }
        }

    override fun handleOnDestroy() {
        scope.cancel()
        if (::billingClient.isInitialized) {
            billingClient.endConnection()
        }
        super.handleOnDestroy()
    }
}
