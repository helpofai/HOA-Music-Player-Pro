package com.helpofai.hoa.musicplayer.billing

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.helpofai.hoa.musicplayer.BuildConfig
import com.helpofai.hoa.musicplayer.Constants
import com.helpofai.hoa.musicplayer.R
import com.helpofai.hoa.musicplayer.extensions.showToast

/**
 * BillingManager handles all Google Play Billing operations for the hoaMusicPlayer app.
 * This class manages in-app purchases for the Pro version upgrade, using Google Play Billing Library 9.1.0.
 *
 * Key Features:
 * - Connects to Google Play Billing service with automatic service reconnection
 * - Caches Pro status locally so ad gating works immediately on cold start
 * - Handles purchase flows, pending purchases, and acknowledgment (required by Google Play policy)
 * - Restores previous purchases across devices
 * - Provides LiveData and main-thread callback mechanisms for UI state management
 *
 * @param context Application context for billing operations
 */
class BillingManager(private val context: Context) : PurchasesUpdatedListener {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // Initialize billing client with purchase listener, pending purchases, and auto-reconnection (PBL 8+)
    private val billingClient: BillingClient = BillingClient.newBuilder(appContext)
        .setListener(this)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder().enableOneTimeProducts().build()
        )
        .enableAutoServiceReconnection()
        .build()

    private val _isProVersion = MutableLiveData(prefs.getBoolean(KEY_IS_PRO_VERSION, false))
    val isProVersionLiveData: LiveData<Boolean> get() = _isProVersion

    val isProVersion: Boolean get() = _isProVersion.value ?: false

    private var hasConnectedOnce = false

    init {
        startConnection(showErrors = false) {}
    }

    override fun onPurchasesUpdated(
        billingResult: BillingResult,
        purchases: List<Purchase?>?
    ) {
        when (billingResult.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                purchases?.forEach { purchase ->
                    if (purchase != null) handlePurchase(purchase, isUserAction = true)
                }
            }

            BillingClient.BillingResponseCode.USER_CANCELED -> {
                Log.d(TAG, "Purchase canceled by user")
            }

            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> {
                Log.d(TAG, "Item already owned - refreshing purchase status")
                queryPurchases(showErrors = true)
            }

            else -> {
                Log.e(
                    TAG,
                    "Purchase error (${billingResult.responseCode}): ${billingResult.debugMessage}"
                )
                showBillingErrorToast(billingResult)
            }
        }
    }

    /**
     * Establishes connection to Google Play Billing service.
     * Safe to call repeatedly; returns immediately if already connected.
     */
    fun startConnection(
        showErrors: Boolean = true,
        onFailure: (() -> Unit)? = null,
        onConnected: () -> Unit
    ) {
        if (billingClient.isReady) {
            onConnected()
            return
        }

        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(billingResult: BillingResult) {
                if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                    hasConnectedOnce = true
                    Log.d(TAG, "Billing setup finished successfully - billing client ready")
                    queryPurchases(showErrors = false)
                    runOnMain { onConnected() }
                } else {
                    Log.e(
                        TAG,
                        "Billing setup failed (${billingResult.responseCode}): ${billingResult.debugMessage}"
                    )
                    if (showErrors) {
                        showBillingErrorToast(billingResult)
                    }
                    runOnMain { onFailure?.invoke() }
                }
            }

            override fun onBillingServiceDisconnected() {
                Log.d(TAG, "Billing service disconnected - auto-reconnection is enabled")
            }
        })
    }

    private fun ensureReady(
        showErrors: Boolean = true,
        onFailure: (() -> Unit)? = null,
        onReady: () -> Unit
    ) {
        if (billingClient.isReady || hasConnectedOnce) {
            onReady()
        } else {
            startConnection(showErrors = showErrors, onFailure = onFailure, onConnected = onReady)
        }
    }

    /**
     * Queries all existing purchases to determine current Pro version ownership status.
     * Invokes [callback] on the main thread with `true` if the query succeeded, `false` otherwise.
     */
    private fun queryPurchases(
        showErrors: Boolean = false,
        callback: ((Boolean) -> Unit)? = null
    ) {
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.INAPP)
            .build()

        billingClient.queryPurchasesAsync(params) { billingResult, purchasesList ->
            if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                runOnMain {
                    val hasPurchasedPro = purchasesList.any { purchase ->
                        purchase.products.contains(Constants.PRO_VERSION_PRODUCT_ID) &&
                            purchase.purchaseState == Purchase.PurchaseState.PURCHASED &&
                            verifyValidSignature(purchase)
                    }
                    purchasesList.forEach { purchase ->
                        handlePurchase(purchase, isUserAction = false)
                    }
                    // Keep cached status in sync when Google Play returns an authoritative OK result
                    if (!hasPurchasedPro && isProVersion) {
                        setProVersion(false)
                        Log.d(TAG, "Pro purchase no longer active - cleared cached Pro status")
                    }
                    callback?.invoke(true)
                }
            } else {
                Log.e(
                    TAG,
                    "Failed to query purchases (${billingResult.responseCode}): ${billingResult.debugMessage}"
                )
                runOnMain {
                    if (showErrors) {
                        showBillingErrorToast(billingResult)
                    }
                    callback?.invoke(false)
                }
            }
        }
    }

    /**
     * Processes a purchase from Google Play.
     * Handles acknowledgment (required within 3 days to avoid refund), pending state, and Pro activation.
     */
    private fun handlePurchase(purchase: Purchase, isUserAction: Boolean) {
        when (purchase.purchaseState) {
            Purchase.PurchaseState.PURCHASED -> {
                if (!verifyValidSignature(purchase)) {
                    Log.e(TAG, "Invalid purchase signature - ignoring purchase")
                    if (isUserAction) {
                        runOnMain { appContext.showToast(R.string.billing_error) }
                    }
                    return
                }

                if (!purchase.isAcknowledged) {
                    val acknowledgePurchaseParams = AcknowledgePurchaseParams.newBuilder()
                        .setPurchaseToken(purchase.purchaseToken)
                        .build()

                    billingClient.acknowledgePurchase(acknowledgePurchaseParams) { billingResult ->
                        if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                            Log.d(TAG, "Purchase acknowledged successfully")
                        } else {
                            Log.e(
                                TAG,
                                "Failed to acknowledge purchase (${billingResult.responseCode}): ${billingResult.debugMessage}"
                            )
                        }
                    }
                }

                if (purchase.products.contains(Constants.PRO_VERSION_PRODUCT_ID) && !isProVersion) {
                    setProVersion(true)
                    runOnMain { appContext.showToast(R.string.thank_you) }
                    Log.d(TAG, "Pro version activated successfully")
                }
            }

            Purchase.PurchaseState.PENDING -> {
                Log.d(TAG, "Purchase is pending completion")
                if (isUserAction) {
                    runOnMain { appContext.showToast(R.string.purchase_pending) }
                }
            }

            else -> {
                Log.d(TAG, "Unhandled purchase state: ${purchase.purchaseState}")
            }
        }
    }

    /**
     * Initiates the purchase flow for the Pro version upgrade.
     *
     * @param activity The activity that will host the billing flow UI
     */
    fun launchBillingFlow(activity: Activity) {
        ensureReady(showErrors = true) {
            val productDetailsParams = QueryProductDetailsParams.Product.newBuilder()
                .setProductId(Constants.PRO_VERSION_PRODUCT_ID)
                .setProductType(BillingClient.ProductType.INAPP)
                .build()

            val params = QueryProductDetailsParams.newBuilder()
                .setProductList(listOf(productDetailsParams))
                .build()

            billingClient.queryProductDetailsAsync(params) { billingResult, queryResult ->
                if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                    val unfetched = queryResult.unfetchedProductList
                    if (unfetched.isNotEmpty()) {
                        Log.w(TAG, "Unfetched products: $unfetched")
                    }

                    val productDetails = queryResult.productDetailsList.firstOrNull()
                    if (productDetails != null) {
                        val productDetailsParamsList = listOf(
                            BillingFlowParams.ProductDetailsParams.newBuilder()
                                .setProductDetails(productDetails)
                                .build()
                        )

                        val billingFlowParams = BillingFlowParams.newBuilder()
                            .setProductDetailsParamsList(productDetailsParamsList)
                            .build()

                        runOnMain {
                            if (activity.isFinishing || activity.isDestroyed) {
                                Log.w(TAG, "Activity is finishing/destroyed; aborting billing flow")
                                return@runOnMain
                            }
                            val result = billingClient.launchBillingFlow(activity, billingFlowParams)
                            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                                Log.e(
                                    TAG,
                                    "Failed to launch billing flow (${result.responseCode}): ${result.debugMessage}"
                                )
                                showBillingErrorToast(result)
                            } else {
                                Log.d(TAG, "Billing flow launched successfully")
                            }
                        }
                    } else {
                        Log.e(
                            TAG,
                            "Product details not found for ${Constants.PRO_VERSION_PRODUCT_ID} - check product ID in Play Console"
                        )
                        runOnMain { appContext.showToast(R.string.billing_error) }
                    }
                } else {
                    Log.e(
                        TAG,
                        "Failed to query product details (${billingResult.responseCode}): ${billingResult.debugMessage}"
                    )
                    showBillingErrorToast(billingResult)
                }
            }
        }
    }

    /**
     * Restores previous purchases by re-querying Google Play for owned items.
     * Invokes [callback] on the main thread with `true` if the query succeeded, `false` otherwise.
     */
    fun restorePurchases(callback: (Boolean) -> Unit) {
        runOnMain { appContext.showToast(R.string.restoring_purchase) }
        Log.d(TAG, "Restoring purchases...")
        ensureReady(
            showErrors = false,
            onFailure = { callback(false) }
        ) {
            queryPurchases(showErrors = false) { success ->
                Log.d(TAG, "Restore purchases finished (success=$success)")
                callback(success)
            }
        }
    }

    /**
     * Disconnects from Google Play Billing service and cleans up resources.
     * Only call when the application-scoped BillingManager is being torn down.
     */
    fun release() {
        if (billingClient.isReady) {
            billingClient.endConnection()
            Log.d(TAG, "Billing client connection ended")
        }
    }

    private fun verifyValidSignature(purchase: Purchase): Boolean {
        val licenseKey = BuildConfig.GOOGLE_PLAY_LICENSING_KEY
        if (licenseKey.isBlank()) {
            return if (BuildConfig.DEBUG) {
                Log.w(
                    TAG,
                    "GOOGLE_PLAY_LICENSE_KEY is not set; skipping signature check in debug build"
                )
                true
            } else {
                Log.e(TAG, "GOOGLE_PLAY_LICENSE_KEY is missing in release build")
                false
            }
        }
        return Security.verifyPurchase(licenseKey, purchase.originalJson, purchase.signature)
    }

    private fun setProVersion(isPro: Boolean) {
        prefs.edit().putBoolean(KEY_IS_PRO_VERSION, isPro).apply()
        runOnMain { _isProVersion.value = isPro }
    }

    private fun showBillingErrorToast(billingResult: BillingResult) {
        val messageRes =
            if (billingResult.responseCode == BillingClient.BillingResponseCode.BILLING_UNAVAILABLE) {
                R.string.billing_unavailable
            } else {
                R.string.billing_error
            }
        runOnMain { appContext.showToast(messageRes) }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val TAG = "BillingManager"
        private const val PREFS_NAME = "billing_prefs"
        private const val KEY_IS_PRO_VERSION = "is_pro_version"
    }
}