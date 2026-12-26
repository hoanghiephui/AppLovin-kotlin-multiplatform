package com.multiplatform.applovin.mrec

import com.multiplatform.applovin.utils.MaxImpressionRevenue
import android.content.Context
import android.view.View.MeasureSpec
import android.webkit.WebSettings
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import co.touchlab.kermit.Logger
import com.applovin.mediation.MaxAd
import com.applovin.mediation.MaxAdFormat
import com.applovin.mediation.MaxAdViewAdListener
import com.applovin.mediation.MaxAdViewConfiguration
import com.applovin.mediation.MaxError
import com.applovin.mediation.ads.MaxAdView
import com.applovin.sdk.AppLovinSdkUtils
import com.multiplatform.applovin.utils.AdRetryState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.time.Duration.Companion.milliseconds

/**
 * Android implementation of [MrecAdState].
 *
 * @param nativeAdView the underlying [MaxAdView]; `internal` so [MrecAdView] (same module)
 *   can pass it directly to [AndroidView] without an extra wrapper.
 * @param loadedAd backed by the last valid creative from this MAX view.
 * @param isTablet `true` when the ad was created with [MaxAdFormat.LEADER] (tablet layout).
 */
@Immutable
actual class MrecAdState(
    internal val nativeAdView: MaxAdView,
    private val loadedAd: MutableState<MaxAd?>,
    private val hasFailedState: MutableState<Boolean>,
    actual val isTablet: Boolean = false,
    private val onRefresh: () -> Unit,
    private val onStartLoad: () -> Unit,
) {
    actual val isAdReady: Boolean get() = loadedAd.value != null

    internal val displayHeight: Dp
        get() = if (isTablet) 90.dp else mrecCreativeHeight(loadedAd.value?.size?.height?.toDouble())

    /** `true` when all retry attempts are exhausted and no ad could be loaded. */
    actual val hasFailed: Boolean get() = hasFailedState.value

    /** Cancels any pending retry and fires a fresh ad load request. */
    actual fun refresh() = onRefresh()

    /**
     * Triggers the initial ad load for slots created with `autoLoad = false`.
     * No-op if loading has already started (guarded by [onStartLoad]'s internal flag).
     */
    actual fun startLoad() = onStartLoad()
}

/**
 * Android actual for [rememberMrecAd].
 *
 * Creates a [MaxAdView] once and loads the ad inside a [DisposableEffect] so that
 * [loadAd] fires only on the first composition, not on every recomposition.
 * [MaxAdView.destroy] is called when the calling composable leaves composition.
 *
 * When [isTablet] is `true` the ad is created with [MaxAdFormat.LEADER] (full-width × 90 dp)
 * instead of the default [MaxAdFormat.MREC] (300 × 250 dp).
 */
@Composable
actual fun rememberMrecAd(
    adUnitId: String,
    isTablet: Boolean,
    adPlacement: String,
    autoLoad: Boolean,
    onAdLoaded: () -> Unit,
    onAdLoadFailed: (error: String) -> Unit,
    onAdLoadFailedWithCode: (code: Int, error: String) -> Unit,
    onImpressionRevenuePaid: ((MaxImpressionRevenue) -> Unit)?,
    autoRefresh: Boolean,
    horizontalPadding: Dp,
    isActive: Boolean,
    slotWidthPx: Int?,
    onAdLoadStarted: () -> Unit,
    onAdLoadAttemptFailed: (code: Int, error: String) -> Unit,
): MrecAdState {
    val currentAttemptFailed = rememberUpdatedState(onAdLoadAttemptFailed)
    val currentLoadStarted = rememberUpdatedState(onAdLoadStarted)
    val currentLoadFailedWithCode = rememberUpdatedState(onAdLoadFailedWithCode)
    val deliveryLog = remember { Logger.withTag("MaxMrecDelivery") }
    val currentImpressionRevenue = rememberUpdatedState(onImpressionRevenuePaid)
    val loadAllowed = rememberUpdatedState(isActive)
    val scope = rememberCoroutineScope()
    val appContext = LocalContext.current.applicationContext

    // Create the MaxAdView once; it lives for the lifetime of the calling composable
    // (typically the full screen), not the LazyList item lifecycle.
    // We include widthDp in the remember keys to recreate and adjust configuration on configuration changes (e.g. orientation)

    val density = LocalDensity.current
    val widthPx = slotWidthPx ?: with(density) {
        maxOf(300.dp.roundToPx(), LocalWindowInfo.current.containerSize.width - 2 * horizontalPadding.roundToPx())
    }
    val widthDp = if (slotWidthPx == null) {
        with(density) { ceil(widthPx.toDp().value).toInt() }
    } else {
        // MAX validates against its own rounded conversion of the native view width.
        AppLovinSdkUtils.pxToDp(appContext, widthPx)
    }
    val heightDp = if (isTablet) 90 else DEFAULT_MREC_HEIGHT_DP
    val heightPx = with(density) { heightDp.dp.roundToPx() }
    val adFormat = if (isTablet) MaxAdFormat.LEADER else MaxAdFormat.MREC

    val loadedAd = remember(adUnitId, adPlacement, adFormat, widthPx, widthDp, heightPx) { mutableStateOf<MaxAd?>(null) }
    val hasFailed = remember(adUnitId, adPlacement, adFormat, widthPx, widthDp, heightPx) { mutableStateOf(false) }
    val retryState = remember(adUnitId, adPlacement, adFormat, widthPx, widthDp, heightPx) { AdRetryState() }
    val hasLoadStarted = remember(adUnitId, adPlacement, adFormat, widthPx, widthDp, heightPx) { mutableStateOf(false) }
    // A new slot size replaces the view while this composable stays, so a load still waiting on the WebView warm-up
    // or a retry can come back for a view that is already destroyed, which MAX answers by throwing.
    val released = remember(adUnitId, adPlacement, adFormat, widthPx, widthDp, heightPx) { mutableStateOf(false) }
    val adView = remember(adUnitId, adPlacement, adFormat, widthPx, widthDp, heightPx) {
        val config = MaxAdViewConfiguration.builder()
            .setAdaptiveType(MaxAdViewConfiguration.AdaptiveType.INLINE)
            .setAdaptiveWidth(widthDp)
            .setInlineMaximumHeight(heightDp)
            .build()
        MaxAdView(adUnitId, adFormat, config).apply {
            setListener(object : MaxAdViewAdListener {
                override fun onAdLoaded(ad: MaxAd) {
                    deliveryLog.d {
                        "loaded placement=$adPlacement format=$adFormat load_ms=${ad.requestLatencyMillis}" +
                            " adaptive_width_dp=$widthDp max_height_dp=$heightDp" +
                            " creative_dp=${ad.size.width}x${ad.size.height}"
                    }
                    retryState.reset()
                    loadedAd.value = ad
                    hasFailed.value = false
                    onAdLoaded()
                }

                override fun onAdLoadFailed(adUnitId: String, error: MaxError) {
                    val retainedCreative = loadedAd.value != null
                    deliveryLog.d {
                        "load_failed placement=$adPlacement error_code=${error.code}" +
                            " load_ms=${error.requestLatencyMillis} retained=$retainedCreative" +
                            " adaptive_width_dp=$widthDp max_height_dp=$heightDp"
                    }
                    currentAttemptFailed.value(error.code, error.message)
                    if (!loadAllowed.value) {
                        retryState.reset()
                        if (loadedAd.value == null) hasLoadStarted.value = false
                        return
                    }
                    if (retryState.canRetry) {
                        val delayMs = retryState.incrementAndGetDelayMs()
                        retryState.setJob(scope.launch {
                            delay(delayMs.milliseconds)
                            if (released.value) return@launch
                            if (loadAllowed.value) {
                                currentLoadStarted.value()
                                loadSizedAd(widthPx, heightPx)
                            } else {
                                retryState.reset()
                                hasLoadStarted.value = false
                            }
                        })
                    } else {
                        hasFailed.value = !retainedCreative
                        currentLoadFailedWithCode.value(error.code, error.message)
                        onAdLoadFailed(error.message)
                    }
                }

                // ... other overrides
                override fun onAdClicked(ad: MaxAd) {}
                override fun onAdDisplayed(ad: MaxAd) {}
                override fun onAdDisplayFailed(ad: MaxAd, error: MaxError) {
                    val invalidated = loadedAd.value === ad
                    if (invalidated) loadedAd.value = null
                    deliveryLog.d {
                        "display_failed placement=$adPlacement error_code=${error.code} invalidated=$invalidated"
                    }
                }
                override fun onAdHidden(ad: MaxAd) {}
                override fun onAdExpanded(ad: MaxAd) {}
                override fun onAdCollapsed(ad: MaxAd) {}
            })
        }
    }

    fun requestAd() {
        scope.loadAdAfterWebViewWarmup(appContext) {
            if (released.value) {
                // Nothing left to load into.
            } else if (loadAllowed.value) {
                currentLoadStarted.value()
                adView.loadSizedAd(widthPx, heightPx)
            } else {
                hasLoadStarted.value = false
            }
        }
    }

    fun startLoad() {
        if (!loadAllowed.value || hasLoadStarted.value) return
        hasLoadStarted.value = true
        hasFailed.value = false
        requestAd()
    }

    val refreshPaused = remember(adView) { mutableStateOf(false) }
    DisposableEffect(adView) {
        adView.setRevenueListener { ad ->
            currentImpressionRevenue.value?.invoke(
                MaxImpressionRevenue(ad.placement, ad.networkName, ad.revenue, ad.revenuePrecision),
            )
        }
        adView.placement = adPlacement
        if (!autoRefresh || !isActive) {
            adView.pauseRefresh()
            refreshPaused.value = true
        }
        onDispose {
            released.value = true
            adView.setRevenueListener(null)
            adView.pauseRefresh()
            retryState.reset()
            Logger.withTag("MaxMrecDelivery").d { "destroy placement=$adPlacement" }
            adView.destroy()
        }
    }

    LaunchedEffect(adView, isActive, autoRefresh, autoLoad) {
        val shouldPause = !autoRefresh || !isActive
        if (refreshPaused.value != shouldPause) {
            if (shouldPause) adView.pauseRefresh() else adView.startAutoRefresh()
            refreshPaused.value = shouldPause
            Logger.withTag("MaxMrecDelivery").d {
                "auto_refresh placement=$adPlacement paused=$shouldPause ready=${loadedAd.value != null}"
            }
        }
        if (!isActive && (hasFailed.value || retryState.job?.isActive == true)) {
            retryState.reset()
            if (loadedAd.value == null) hasLoadStarted.value = false
        }
        if (autoLoad) startLoad()
    }

    return remember(adView) {
        MrecAdState(
            nativeAdView = adView,
            loadedAd = loadedAd,
            hasFailedState = hasFailed,
            isTablet = isTablet,
            onRefresh = {
                if (loadAllowed.value) {
                    retryState.reset()
                    hasFailed.value = false
                    hasLoadStarted.value = true
                    requestAd()
                }
            },
            onStartLoad = ::startLoad,
        )
    }
}

private fun MaxAdView.pauseRefresh() {
    setExtraParameter("allow_pause_auto_refresh_immediately", "true")
    stopAutoRefresh()
}

private fun CoroutineScope.loadAdAfterWebViewWarmup(
    context: Context,
    load: () -> Unit,
) {
    launch {
        warmUpWebViewProvider(context)
        load()
    }
}

private fun MaxAdView.loadSizedAd(widthPx: Int, heightPx: Int) {
    // A preloaded view has no Compose host until fill. Give MAX real bounds
    // without attaching the ad to a window or starting viewability tracking.
    if (parent == null || width == 0 || height == 0) {
        measure(
            MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(heightPx, MeasureSpec.EXACTLY),
        )
        layout(0, 0, widthPx, heightPx)
    }
    Logger.withTag("MaxMrecDelivery").d {
        "request placement=$placement size_px=${width}x${height} attached=$isAttachedToWindow"
    }
    loadAd()
}

private suspend fun warmUpWebViewProvider(context: Context) {
    withContext(Dispatchers.IO) {
        runCatching {
            WebSettings.getDefaultUserAgent(context)
        }
    }
}
