package com.multiplatform.applovin.mrec

import com.multiplatform.applovin.utils.MaxImpressionRevenue
import android.content.Context
import android.view.View.MeasureSpec
import android.webkit.WebSettings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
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
import com.multiplatform.applovin.utils.AdRetryState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

/**
 * Android implementation of [MrecAdState].
 *
 * @param nativeAdView the underlying [MaxAdView]; `internal` so [MrecAdView] (same module)
 *   can pass it directly to [AndroidView] without an extra wrapper.
 * @param isAdReadyState mutable backing state for [isAdReady].
 * @param isTablet `true` when the ad was created with [MaxAdFormat.LEADER] (tablet layout).
 */
@Immutable
actual class MrecAdState(
    internal val nativeAdView: MaxAdView,
    private val isAdReadyState: MutableState<Boolean>,
    private val hasFailedState: MutableState<Boolean>,
    actual val isTablet: Boolean = false,
    private val onRefresh: () -> Unit,
    private val onStartLoad: () -> Unit,
) {
    actual val isAdReady: Boolean get() = isAdReadyState.value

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
    onImpressionRevenuePaid: ((MaxImpressionRevenue) -> Unit)?,
    autoRefresh: Boolean,
): MrecAdState {
    val currentImpressionRevenue = rememberUpdatedState(onImpressionRevenuePaid)
    val scope = rememberCoroutineScope()
    val appContext = LocalContext.current.applicationContext

    // Create the MaxAdView once; it lives for the lifetime of the calling composable
    // (typically the full screen), not the LazyList item lifecycle.
    // We include widthDp in the remember keys to recreate and adjust configuration on configuration changes (e.g. orientation)

    val density = LocalDensity.current
    val containerSize = LocalWindowInfo.current.containerSize
    val screenWidthDp = with(density) { containerSize.width.toDp().value.toInt() }
    // Ensure width is at least 300dp for MREC to avoid "smaller than required adaptive size" errors.
    val widthDp = maxOf(300, screenWidthDp)
    val heightDp = if (isTablet) 90 else 250
    // MAX rounds the measured width up to dp. Avoid rounding past the requested width.
    val widthPx = with(density) { widthDp.dp.toPx().toInt() }
    val heightPx = with(density) { heightDp.dp.roundToPx() }
    val adFormat = if (isTablet) MaxAdFormat.LEADER else MaxAdFormat.MREC

    val isAdReady = remember(adUnitId, adPlacement, adFormat, widthPx, heightPx) { mutableStateOf(false) }
    val hasFailed = remember(adUnitId, adPlacement, adFormat, widthPx, heightPx) { mutableStateOf(false) }
    val retryState = remember(adUnitId, adPlacement, adFormat, widthPx, heightPx) { AdRetryState() }
    val adView = remember(adUnitId, adPlacement, adFormat, widthPx, heightPx) {
        val config = MaxAdViewConfiguration.builder()
            .setAdaptiveType(MaxAdViewConfiguration.AdaptiveType.INLINE)
            .setAdaptiveWidth(widthDp)
            .setInlineMaximumHeight(heightDp)
            .build()
        MaxAdView(adUnitId, adFormat, config).apply {
            setListener(object : MaxAdViewAdListener {
                override fun onAdLoaded(ad: MaxAd) {
                    retryState.reset()
                    isAdReady.value = true
                    hasFailed.value = false
                    onAdLoaded()
                }

                override fun onAdLoadFailed(adUnitId: String, error: MaxError) {
                    if (retryState.canRetry) {
                        val delayMs = retryState.incrementAndGetDelayMs()
                        retryState.setJob(scope.launch {
                            delay(delayMs.milliseconds)
                            loadSizedAd(widthPx, heightPx)
                        })
                    } else {
                        hasFailed.value = true
                        onAdLoadFailed(error.message)
                    }
                    isAdReady.value = false
                }

                // ... other overrides
                override fun onAdClicked(ad: MaxAd) {}
                override fun onAdDisplayed(ad: MaxAd) {}
                override fun onAdDisplayFailed(ad: MaxAd, error: MaxError) {}
                override fun onAdHidden(ad: MaxAd) {}
                override fun onAdExpanded(ad: MaxAd) {}
                override fun onAdCollapsed(ad: MaxAd) {}
            })
        }
    }

    val hasLoadStarted = remember(adView) { mutableStateOf(autoLoad) }
    DisposableEffect(adView) {
        adView.setRevenueListener { ad ->
            currentImpressionRevenue.value?.invoke(
                MaxImpressionRevenue(ad.placement, ad.networkName, ad.revenue, ad.revenuePrecision),
            )
        }
        adView.placement = adPlacement
        if (!autoRefresh) {
            adView.setExtraParameter("allow_pause_auto_refresh_immediately", "true")
            adView.stopAutoRefresh()
        }
        if (autoLoad) {
            scope.loadAdAfterWebViewWarmup(appContext) { adView.loadSizedAd(widthPx, heightPx) }
        }
        onDispose {
            adView.setRevenueListener(null)
            adView.setExtraParameter("allow_pause_auto_refresh_immediately", "true")
            adView.stopAutoRefresh()
            retryState.reset()
            adView.destroy()
        }
    }

    return remember(adView) {
        MrecAdState(
            nativeAdView = adView,
            isAdReadyState = isAdReady,
            hasFailedState = hasFailed,
            isTablet = isTablet,
            onRefresh = {
                retryState.reset()
                isAdReady.value = false
                hasFailed.value = false
                hasLoadStarted.value = true
                scope.loadAdAfterWebViewWarmup(appContext) { adView.loadSizedAd(widthPx, heightPx) }
            },
            onStartLoad = {
                if (!hasLoadStarted.value) {
                    hasLoadStarted.value = true
                    scope.loadAdAfterWebViewWarmup(appContext) { adView.loadSizedAd(widthPx, heightPx) }
                }
            }
        )
    }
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
