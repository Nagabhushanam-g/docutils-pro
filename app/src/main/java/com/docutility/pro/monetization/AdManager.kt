package com.docutility.pro.monetization

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import com.docutility.pro.BuildConfig
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Full-screen advertising is optional, and always occurs at a natural break
 * after a completed conversion, before opening its resulting PDF.
 *
 * Limit frequency to protect the editing experience and avoid repeat ads.
 * No network/ad timeout can hold the user's completed document hostage.
 */
class AdManager(private val context: Context) {
    companion object {
        // Eligible from the first completed conversion, but never repeat
        // more often than the cooldown and never delay the saved document.
        private const val MIN_COMPLETED_ACTIONS_BETWEEN_ADS = 1
        private const val MIN_INTERVAL_BETWEEN_ADS_MS = 120_000L
        private const val MAX_AD_AGE_MS = 55 * 60_000L
    }

    private val interstitialId = BuildConfig.ADMOB_INTERSTITIAL_ID
    private val _status = MutableStateFlow("Not requested")
    val status: StateFlow<String> = _status
    private var interstitialAd: InterstitialAd? = null
    private var isLoading = false
    private var adLoadedAtMs = 0L
    private var lastAdShownAtMs = 0L
    private var completedActionsSinceAd = 0

    fun afterCompletedAction(activity: Activity, onContinue: () -> Unit) {
        completedActionsSinceAd++
        _status.value = "Conversion complete; checking ad eligibility"
        val now = SystemClock.elapsedRealtime()
        if (completedActionsSinceAd < MIN_COMPLETED_ACTIONS_BETWEEN_ADS ||
            (lastAdShownAtMs > 0L && now - lastAdShownAtMs < MIN_INTERVAL_BETWEEN_ADS_MS)
        ) {
            _status.value = "Skipped by frequency limit or cooldown"
            loadInterstitial()
            onContinue()
            return
        }

        val ad = interstitialAd
        if (ad == null || now - adLoadedAtMs > MAX_AD_AGE_MS) {
            _status.value = if (ad == null) "No interstitial ready; PDF opened normally" else "Cached interstitial expired"
            interstitialAd = null
            loadInterstitial()
            onContinue()
            return
        }

        // Consume the cached ad only once, whether display succeeds or fails.
        interstitialAd = null
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdShowedFullScreenContent() {
                _status.value = "Interstitial shown"
                lastAdShownAtMs = SystemClock.elapsedRealtime()
                completedActionsSinceAd = 0
            }

            override fun onAdDismissedFullScreenContent() {
                _status.value = "Interstitial dismissed; document opened"
                loadInterstitial()
                onContinue()
            }

            override fun onAdFailedToShowFullScreenContent(error: AdError) {
                _status.value = "Interstitial failed to display (code ${error.code})"
                loadInterstitial()
                onContinue()
            }
        }
        ad.show(activity)
    }

    fun loadInterstitial() {
        if (isLoading || interstitialAd != null) return
        isLoading = true
        _status.value = "Loading interstitial"
        InterstitialAd.load(
            context,
            interstitialId,
            AdRequest.Builder().build(),
            object : InterstitialAdLoadCallback() {
                override fun onAdLoaded(ad: InterstitialAd) {
                    isLoading = false
                    interstitialAd = ad
                    adLoadedAtMs = SystemClock.elapsedRealtime()
                    _status.value = "Interstitial loaded; ready after conversion"
                }

                override fun onAdFailedToLoad(error: LoadAdError) {
                    isLoading = false
                    interstitialAd = null
                    _status.value = "Interstitial request failed (code ${error.code})"
                    android.util.Log.w("DocUtilsAds", "Interstitial load failed with code " + error.code)
                }
            }
        )
    }
}
