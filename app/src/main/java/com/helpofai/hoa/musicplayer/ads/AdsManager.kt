/*
 * Copyright (c) 2026 HOA Music Player Pro contributors.
 *
 * Licensed under the GNU General Public License v3
 */
package com.helpofai.hoa.musicplayer.ads

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdLoader
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import com.google.android.gms.ads.nativead.MediaView
import com.google.android.gms.ads.nativead.NativeAd
import com.google.android.gms.ads.nativead.NativeAdOptions
import com.google.android.gms.ads.nativead.NativeAdView
import com.google.android.gms.ads.rewarded.RewardItem
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import com.google.android.ump.ConsentRequestParameters
import com.google.android.ump.UserMessagingPlatform
import com.helpofai.hoa.musicplayer.App
import com.helpofai.hoa.musicplayer.BuildConfig
import com.helpofai.hoa.musicplayer.R
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Professional Ads Manager to handle dynamic ad display.
 *
 * Supports Banner (adaptive & standard), Interstitial, Native, and Rewarded formats.
 * - Debug builds ALWAYS use official Google test ad unit IDs to protect against invalid traffic.
 * - Release builds use production IDs from BuildConfig (never silently falling back to test IDs).
 * - Gathers UMP (GDPR/EEA) consent before initializing MobileAds.
 * - Pro users (and users with an active rewarded trial) see zero ads.
 */
object AdsManager {
    private const val TAG = "AdsManager"

    // Production IDs are injected via BuildConfig from local.properties
    private val PROD_BANNER_AD_UNIT_ID = BuildConfig.ADMOB_BANNER_ID
    private val PROD_INTERSTITIAL_AD_UNIT_ID = BuildConfig.ADMOB_INTERSTITIAL_ID
    private val PROD_NATIVE_AD_UNIT_ID = BuildConfig.ADMOB_NATIVE_ID
    private val PROD_REWARDED_AD_UNIT_ID = BuildConfig.ADMOB_REWARDED_ID

    // Official Google Test IDs (used ONLY in debug builds)
    private const val TEST_BANNER_AD_UNIT_ID = "ca-app-pub-3940256099942544/6300978111"
    private const val TEST_INTERSTITIAL_AD_UNIT_ID = "ca-app-pub-3940256099942544/1033173712"
    private const val TEST_NATIVE_AD_UNIT_ID = "ca-app-pub-3940256099942544/2247696110"
    private const val TEST_REWARDED_AD_UNIT_ID = "ca-app-pub-3940256099942544/5224354917"

    private const val BANNER_RETRY_DELAY_MS = 25_000L
    private const val NATIVE_FAILURE_COOLDOWN_MS = 15_000L
    private const val AD_LOADED_TAG = "ad_loaded"

    private const val ADS_PREFS_NAME = "ads_prefs"
    private const val KEY_PRO_TRIAL_UNTIL_MS = "pro_trial_until_ms"
    private const val PRO_TRIAL_DURATION_MS = 24L * 60L * 60L * 1000L // 24 hours

    // Default to enabled; runtime pro & trial checks in shouldShowAds() gate display.
    private var isAdsEnabled = true
    private val isMobileAdsInitialized = AtomicBoolean(false)
    private val isInitializingMobileAds = AtomicBoolean(false)

    private var mInterstitialAd: InterstitialAd? = null
    private var isLoadingInterstitial = false

    private var mRewardedAd: RewardedAd? = null
    private var isLoadingRewarded = false

    private var preloadedNativeAd: NativeAd? = null
    private var isPreloadingNative = false
    private var lastNativeFailureTimestamp = 0L

    // Track pending retry Runnables keyed by container identity so we can cancel them on success/detach.
    private val pendingBannerRetries = HashMap<Int, Runnable>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun getBannerId(): String =
        if (BuildConfig.DEBUG) TEST_BANNER_AD_UNIT_ID else PROD_BANNER_AD_UNIT_ID

    fun getInterstitialId(): String =
        if (BuildConfig.DEBUG) TEST_INTERSTITIAL_AD_UNIT_ID else PROD_INTERSTITIAL_AD_UNIT_ID

    fun getNativeId(): String =
        if (BuildConfig.DEBUG) TEST_NATIVE_AD_UNIT_ID else PROD_NATIVE_AD_UNIT_ID

    fun getRewardedId(): String =
        if (BuildConfig.DEBUG) TEST_REWARDED_AD_UNIT_ID else PROD_REWARDED_AD_UNIT_ID

    fun hasRewardedAdUnit(): Boolean = getRewardedId().isNotEmpty()

    fun isRewardedAdReady(): Boolean = mRewardedAd != null

    /**
     * Grants a temporary ad-free Pro trial (used as the reward for completing a rewarded ad).
     */
    fun grantProTrial(context: Context, durationMs: Long = PRO_TRIAL_DURATION_MS) {
        val until = System.currentTimeMillis() + durationMs
        context.applicationContext
            .getSharedPreferences(ADS_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_PRO_TRIAL_UNTIL_MS, until)
            .apply()
        Log.i(TAG, "Pro trial granted until $until")
    }

    fun isProTrialActive(): Boolean {
        val context = runCatching { App.getContext() }.getOrNull() ?: return false
        val until = context
            .getSharedPreferences(ADS_PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_PRO_TRIAL_UNTIL_MS, 0L)
        return System.currentTimeMillis() < until
    }

    /**
     * Check if ads should be shown.
     */
    fun shouldShowAds(): Boolean {
        return isAdsEnabled && !App.isProVersion() && !isProTrialActive()
    }

    /**
     * Set dynamic ad visibility (e.g. from remote config).
     */
    fun setAdsEnabled(enabled: Boolean) {
        isAdsEnabled = enabled
    }

    /**
     * Gathers UMP consent (GDPR/EEA/etc.) and initializes MobileAds once permitted.
     * Safe to call from MainActivity.onCreate(). Skips entirely for Pro / F-Droid builds.
     */
    fun gatherConsentAndInitialize(activity: Activity, onReady: (() -> Unit)? = null) {
        if (!shouldShowAds()) {
            Log.d(TAG, "Skipping UMP/MobileAds initialization (Pro user or ads disabled)")
            return
        }

        val consentInformation = UserMessagingPlatform.getConsentInformation(activity)
        val params = ConsentRequestParameters.Builder().build()

        consentInformation.requestConsentInfoUpdate(
            activity,
            params,
            {
                if (activity.isFinishing || activity.isDestroyed) return@requestConsentInfoUpdate
                UserMessagingPlatform.loadAndShowConsentFormIfRequired(activity) { formError ->
                    if (formError != null) {
                        Log.w(TAG, "UMP consent form error (${formError.errorCode}): ${formError.message}")
                    }
                    if (consentInformation.canRequestAds()) {
                        initializeMobileAds(activity.applicationContext, onReady)
                    }
                }
            },
            { requestConsentError ->
                Log.w(
                    TAG,
                    "UMP consent update failed (${requestConsentError.errorCode}): ${requestConsentError.message}"
                )
                if (consentInformation.canRequestAds()) {
                    initializeMobileAds(activity.applicationContext, onReady)
                }
            }
        )

        // For returning users who already granted consent, initialize immediately.
        if (consentInformation.canRequestAds()) {
            initializeMobileAds(activity.applicationContext, onReady)
        }
    }

    private fun initializeMobileAds(context: Context, onReady: (() -> Unit)? = null) {
        if (!shouldShowAds()) return
        if (isMobileAdsInitialized.get()) {
            onReady?.invoke()
            return
        }
        if (!isInitializingMobileAds.compareAndSet(false, true)) return

        MobileAds.initialize(context.applicationContext) {
            isMobileAdsInitialized.set(true)
            isInitializingMobileAds.set(false)
            logDiagnostics()
            if (shouldShowAds()) {
                preloadNativeAd(context.applicationContext)
                loadInterstitialAd(context.applicationContext)
                if (hasRewardedAdUnit()) {
                    loadRewardedAd(context.applicationContext)
                }
            }
            mainHandler.post { onReady?.invoke() }
        }
    }

    /**
     * Configures a [GridLayoutManager] attached to [recyclerView] so items with [adViewType]
     * span the full width of the grid (required so banners are never squeezed below 320dp).
     */
    fun attachFullWidthAdSpan(recyclerView: RecyclerView, adViewType: Int) {
        val layoutManager = recyclerView.layoutManager as? GridLayoutManager ?: return
        if (layoutManager.orientation != GridLayoutManager.VERTICAL) return
        val existingLookup = layoutManager.spanSizeLookup
        layoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                val adapter = recyclerView.adapter ?: return 1
                return if (position in 0 until adapter.itemCount &&
                    adapter.getItemViewType(position) == adViewType
                ) {
                    layoutManager.spanCount
                } else {
                    existingLookup?.getSpanSize(position) ?: 1
                }
            }
        }
    }

    /**
     * Helper to compute Anchored Adaptive Banner size for highest fill rate.
     */
    private fun getAdaptiveBannerSize(context: Context, container: ViewGroup): AdSize {
        val displayMetrics = context.resources.displayMetrics
        var widthPixels = container.width.toFloat()
        if (widthPixels <= 0f) {
            widthPixels = displayMetrics.widthPixels.toFloat()
        }
        val density = displayMetrics.density
        val adWidth = (widthPixels / density).toInt().coerceAtLeast(320)
        return AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(context, adWidth)
    }

    /**
     * Format AdMob LoadAdError into clear actionable developer details.
     */
    fun formatAdError(error: LoadAdError): String {
        val codeDescription = when (error.code) {
            AdRequest.ERROR_CODE_NO_FILL -> "ERROR_CODE_NO_FILL (3): AdMob has no ad to serve right now. Causes: account-level temporary ad limits, missing/unverified app-ads.txt, unlinked Play Store listing, or low regional advertiser demand."
            AdRequest.ERROR_CODE_NETWORK_ERROR -> "ERROR_CODE_NETWORK_ERROR (2): Device network connection or timeout issue."
            AdRequest.ERROR_CODE_INVALID_REQUEST -> "ERROR_CODE_INVALID_REQUEST (1): Invalid Ad Unit ID or App ID mismatch in AndroidManifest."
            AdRequest.ERROR_CODE_INTERNAL_ERROR -> "ERROR_CODE_INTERNAL_ERROR (0): Internal AdMob server error or user consent missing."
            else -> "UNKNOWN (${error.code})"
        }
        return "[$codeDescription] Message: ${error.message} | Domain: ${error.domain}"
    }

    private fun cancelBannerRetry(containerKey: Int) {
        pendingBannerRetries.remove(containerKey)?.let { mainHandler.removeCallbacks(it) }
    }

    /**
     * Binds an `item_list_ad.xml` ViewHolder item: keeps the entire row wrapper
     * (`ad_item_wrapper` + badge) collapsed (`View.GONE`) until the adaptive banner loads.
     */
    fun bindListBannerAd(itemView: View) {
        val wrapper = itemView.findViewById<View>(R.id.ad_item_wrapper)
        val container = itemView.findViewById<ViewGroup>(R.id.ad_container) ?: return
        loadBannerAd(container, adaptive = true) { visible ->
            wrapper?.visibility = if (visible) View.VISIBLE else View.GONE
        }
    }

    /**
     * Load and show a banner ad in the provided container.
     * The container stays hidden (`View.GONE`) until an ad actually loads to avoid empty blank gaps.
     *
     * @param container ViewGroup where the AdView should be placed
     * @param adaptive Whether to use Anchored Adaptive Banner (full screen width) or standard BANNER
     * @param onAdVisibilityChanged Optional callback fired with `true` when loaded, `false` on failure
     */
    fun loadBannerAd(
        container: ViewGroup,
        adaptive: Boolean = true,
        onAdVisibilityChanged: ((Boolean) -> Unit)? = null
    ) {
        if (!shouldShowAds() || getBannerId().isEmpty()) {
            container.visibility = View.GONE
            onAdVisibilityChanged?.invoke(false)
            return
        }

        // Avoid destroying already attached or in-flight AdViews when scrolling RecyclerView
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            if (child is AdView) {
                val loaded = child.tag == AD_LOADED_TAG
                container.visibility = if (loaded) View.VISIBLE else View.GONE
                onAdVisibilityChanged?.invoke(loaded)
                return
            }
        }

        if (!isMobileAdsInitialized.get()) {
            container.visibility = View.GONE
            onAdVisibilityChanged?.invoke(false)
            return
        }

        val containerKey = System.identityHashCode(container)
        cancelBannerRetry(containerKey)

        // Keep container collapsed until the ad actually loads
        container.visibility = View.GONE
        onAdVisibilityChanged?.invoke(false)

        val adView = AdView(container.context).apply {
            adUnitId = getBannerId()
            try {
                if (adaptive) {
                    setAdSize(getAdaptiveBannerSize(container.context, container))
                } else {
                    setAdSize(AdSize.BANNER)
                }
            } catch (_: Exception) {
                setAdSize(AdSize.BANNER)
            }
        }

        container.removeAllViews()
        container.addView(adView)

        // Cancel pending retries when the container detaches to avoid leaking Views/AdViews
        container.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                cancelBannerRetry(containerKey)
                v.removeOnAttachStateChangeListener(this)
            }
        })

        val adRequest = AdRequest.Builder().build()
        var retryAttempts = 0
        val maxRetries = 3

        adView.adListener = object : AdListener() {
            override fun onAdFailedToLoad(error: LoadAdError) {
                adView.tag = null
                container.visibility = View.GONE
                onAdVisibilityChanged?.invoke(false)
                Log.w(TAG, "Banner failed to load: ${formatAdError(error)} (attempt ${retryAttempts + 1})")
                if (retryAttempts < maxRetries && container.isAttachedToWindow && shouldShowAds()) {
                    retryAttempts++
                    val delay = BANNER_RETRY_DELAY_MS * retryAttempts
                    val retryTask = Runnable {
                        pendingBannerRetries.remove(containerKey)
                        if (container.isAttachedToWindow && container.indexOfChild(adView) >= 0 && shouldShowAds()) {
                            adView.loadAd(adRequest)
                        }
                    }
                    pendingBannerRetries[containerKey] = retryTask
                    mainHandler.postDelayed(retryTask, delay)
                }
            }

            override fun onAdLoaded() {
                retryAttempts = 0
                adView.tag = AD_LOADED_TAG
                cancelBannerRetry(containerKey)
                if (shouldShowAds()) {
                    container.visibility = View.VISIBLE
                    onAdVisibilityChanged?.invoke(true)
                }
                Log.d(TAG, "Banner successfully loaded and displayed.")
            }

            override fun onAdImpression() {
                retryAttempts = 0
            }
        }

        adView.loadAd(adRequest)
    }

    /**
     * Preload Interstitial Ad.
     */
    fun loadInterstitialAd(context: Context) {
        val adUnitId = getInterstitialId()
        if (!shouldShowAds() || !isMobileAdsInitialized.get() || adUnitId.isEmpty()) return
        if (mInterstitialAd != null || isLoadingInterstitial) return

        isLoadingInterstitial = true
        val adRequest = AdRequest.Builder().build()
        InterstitialAd.load(
            context.applicationContext,
            adUnitId,
            adRequest,
            object : InterstitialAdLoadCallback() {
                override fun onAdFailedToLoad(adError: LoadAdError) {
                    isLoadingInterstitial = false
                    Log.w(TAG, "Interstitial failed to load: ${formatAdError(adError)}")
                    mInterstitialAd = null
                }

                override fun onAdLoaded(interstitialAd: InterstitialAd) {
                    isLoadingInterstitial = false
                    Log.d(TAG, "Interstitial loaded.")
                    mInterstitialAd = interstitialAd
                }
            }
        )
    }

    /**
     * Show Interstitial Ad if loaded.
     */
    fun showInterstitialAd(activity: Activity) {
        if (!shouldShowAds()) return

        mInterstitialAd?.let { ad ->
            ad.show(activity)
            mInterstitialAd = null
            loadInterstitialAd(activity)
        } ?: run {
            Log.d(TAG, "The interstitial ad wasn't ready yet.")
            loadInterstitialAd(activity)
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    //  Native Ads
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Destroy a NativeAd and release its resources. Safe to call with null.
     */
    fun destroyNativeAd(nativeAd: NativeAd?) {
        nativeAd?.destroy()
    }

    /**
     * Preload a NativeAd in the background for instant display later.
     */
    fun preloadNativeAd(context: Context) {
        val adUnitId = getNativeId()
        if (!shouldShowAds() || !isMobileAdsInitialized.get() || adUnitId.isEmpty()) return
        if (preloadedNativeAd != null || isPreloadingNative) return
        if (System.currentTimeMillis() - lastNativeFailureTimestamp < NATIVE_FAILURE_COOLDOWN_MS) return

        isPreloadingNative = true
        val adLoader = AdLoader.Builder(context.applicationContext, adUnitId)
            .forNativeAd { nativeAd ->
                preloadedNativeAd?.destroy()
                preloadedNativeAd = nativeAd
                isPreloadingNative = false
                Log.d(TAG, "Native ad preloaded and cached.")
            }
            .withAdListener(object : AdListener() {
                override fun onAdFailedToLoad(adError: LoadAdError) {
                    isPreloadingNative = false
                    lastNativeFailureTimestamp = System.currentTimeMillis()
                    Log.w(TAG, "Native ad preload failed: ${formatAdError(adError)}")
                }
            })
            .withNativeAdOptions(NativeAdOptions.Builder().build())
            .build()

        adLoader.loadAd(AdRequest.Builder().build())
    }

    /**
     * Get a cached (preloaded) NativeAd, or load fresh if none cached.
     */
    fun getNativeAd(context: Context, callback: (NativeAd?) -> Unit) {
        val adUnitId = getNativeId()
        if (!shouldShowAds() || !isMobileAdsInitialized.get() || adUnitId.isEmpty()) {
            callback(null)
            return
        }

        val cached = preloadedNativeAd
        if (cached != null) {
            preloadedNativeAd = null
            callback(cached)
            preloadNativeAd(context)
            return
        }

        if (System.currentTimeMillis() - lastNativeFailureTimestamp < NATIVE_FAILURE_COOLDOWN_MS) {
            callback(null)
            return
        }

        val adLoader = AdLoader.Builder(context.applicationContext, adUnitId)
            .forNativeAd { nativeAd ->
                callback(nativeAd)
            }
            .withAdListener(object : AdListener() {
                override fun onAdFailedToLoad(adError: LoadAdError) {
                    lastNativeFailureTimestamp = System.currentTimeMillis()
                    Log.w(TAG, "Native ad failed to load: ${formatAdError(adError)}")
                    callback(null)
                }
            })
            .withNativeAdOptions(NativeAdOptions.Builder().build())
            .build()

        adLoader.loadAd(AdRequest.Builder().build())
    }

    /**
     * Populate Native Ad View with data.
     */
    fun populateNativeAdView(nativeAd: NativeAd, adView: NativeAdView) {
        adView.headlineView = adView.findViewById(R.id.ad_headline)
        adView.bodyView = adView.findViewById(R.id.ad_body)
        adView.callToActionView = adView.findViewById(R.id.ad_call_to_action)
        adView.iconView = adView.findViewById(R.id.ad_app_icon)
        adView.mediaView = adView.findViewById(R.id.ad_media)
        adView.advertiserView = adView.findViewById(R.id.ad_advertiser)

        (adView.headlineView as TextView).text = nativeAd.headline
        nativeAd.mediaContent?.let { (adView.mediaView as MediaView).mediaContent = it }

        if (nativeAd.body == null) {
            adView.bodyView?.visibility = View.INVISIBLE
        } else {
            adView.bodyView?.visibility = View.VISIBLE
            (adView.bodyView as TextView).text = nativeAd.body
        }

        if (nativeAd.callToAction == null) {
            adView.callToActionView?.visibility = View.INVISIBLE
        } else {
            adView.callToActionView?.visibility = View.VISIBLE
            (adView.callToActionView as Button).text = nativeAd.callToAction
        }

        if (nativeAd.icon == null) {
            adView.iconView?.visibility = View.GONE
        } else {
            (adView.iconView as ImageView).setImageDrawable(nativeAd.icon?.drawable)
            adView.iconView?.visibility = View.VISIBLE
        }

        if (nativeAd.advertiser == null) {
            adView.advertiserView?.visibility = View.INVISIBLE
        } else {
            (adView.advertiserView as TextView).text = nativeAd.advertiser
            adView.advertiserView?.visibility = View.VISIBLE
        }

        adView.setNativeAd(nativeAd)
    }

    // ──────────────────────────────────────────────────────────────────────────
    //  Rewarded Ads (Pro Feature Trials)
    // ──────────────────────────────────────────────────────────────────────────

    /**
     * Preload a RewardedAd for pro feature trials.
     */
    fun loadRewardedAd(context: Context) {
        val adUnitId = getRewardedId()
        if (!shouldShowAds() || !isMobileAdsInitialized.get() || adUnitId.isEmpty()) return
        if (mRewardedAd != null || isLoadingRewarded) return

        isLoadingRewarded = true
        val adRequest = AdRequest.Builder().build()
        RewardedAd.load(
            context.applicationContext,
            adUnitId,
            adRequest,
            object : RewardedAdLoadCallback() {
                override fun onAdFailedToLoad(adError: LoadAdError) {
                    isLoadingRewarded = false
                    Log.w(TAG, "Rewarded ad failed to load: ${formatAdError(adError)}")
                    mRewardedAd = null
                }

                override fun onAdLoaded(rewardedAd: RewardedAd) {
                    isLoadingRewarded = false
                    Log.d(TAG, "Rewarded ad loaded.")
                    mRewardedAd = rewardedAd
                }
            }
        )
    }

    /**
     * Show a RewardedAd if loaded. Grants a temporary ad-free Pro trial on reward completion.
     */
    fun showRewardedAd(
        activity: Activity,
        onReward: (rewardAmount: Int, rewardType: String) -> Unit,
        onError: (() -> Unit)? = null
    ) {
        if (!shouldShowAds()) return

        mRewardedAd?.let { ad ->
            ad.show(activity) { rewardItem: RewardItem ->
                val amount = rewardItem.amount
                val type = rewardItem.type
                grantProTrial(activity)
                Log.d(TAG, "User earned reward: $amount $type")
                onReward(amount, type)
            }
            mRewardedAd = null
            loadRewardedAd(activity)
        } ?: run {
            Log.d(TAG, "Rewarded ad wasn't ready yet.")
            onError?.invoke()
            loadRewardedAd(activity)
        }
    }

    /**
     * Print diagnostic info to Logcat — useful for debugging ad fill issues.
     */
    fun logDiagnostics() {
        val mode = if (BuildConfig.DEBUG) "TEST" else "PROD"
        fun describe(id: String) = if (id.isNotEmpty()) "$mode ($id)" else "NOT CONFIGURED"

        Log.i(TAG, "===== Ad Diagnostics =====")
        Log.i(TAG, "Debug build: ${BuildConfig.DEBUG}")
        Log.i(TAG, "Pro version: ${App.isProVersion()}")
        Log.i(TAG, "Pro trial active: ${isProTrialActive()}")
        Log.i(TAG, "Ads enabled: $isAdsEnabled")
        Log.i(TAG, "shouldShowAds(): ${shouldShowAds()}")
        Log.i(TAG, "MobileAds initialized: ${isMobileAdsInitialized.get()}")
        Log.i(TAG, "Native ad unit:       ${describe(getNativeId())}")
        Log.i(TAG, "Banner ad unit:       ${describe(getBannerId())}")
        Log.i(TAG, "Interstitial ad unit: ${describe(getInterstitialId())}")
        Log.i(TAG, "Rewarded ad unit:     ${describe(getRewardedId())}")
        Log.i(TAG, "Native preloaded: ${preloadedNativeAd != null}")
        Log.i(TAG, "Interstitial loaded: ${mInterstitialAd != null}")
        Log.i(TAG, "Rewarded loaded: ${mRewardedAd != null}")
        Log.i(TAG, "==========================")
    }

    fun release() {
        mInterstitialAd = null
        mRewardedAd = null
        preloadedNativeAd?.destroy()
        preloadedNativeAd = null
        pendingBannerRetries.values.forEach { mainHandler.removeCallbacks(it) }
        pendingBannerRetries.clear()
        mainHandler.removeCallbacksAndMessages(null)
    }
}
