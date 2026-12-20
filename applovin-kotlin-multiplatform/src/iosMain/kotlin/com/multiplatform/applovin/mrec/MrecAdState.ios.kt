@file:OptIn(ExperimentalForeignApi::class)

package com.multiplatform.applovin.mrec

import com.multiplatform.applovin.utils.MaxImpressionRevenue
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import co.touchlab.kermit.Logger
import swiftPMImport.twix.watch.applovin.kotlin.multiplatform.MAAdRevenueDelegateProtocol
import swiftPMImport.twix.watch.applovin.kotlin.multiplatform.MAAd
import swiftPMImport.twix.watch.applovin.kotlin.multiplatform.MAAdFormat
import swiftPMImport.twix.watch.applovin.kotlin.multiplatform.MAAdView
import swiftPMImport.twix.watch.applovin.kotlin.multiplatform.MAAdViewAdDelegateProtocol
import swiftPMImport.twix.watch.applovin.kotlin.multiplatform.MAAdViewAdaptiveType
import swiftPMImport.twix.watch.applovin.kotlin.multiplatform.MAAdViewConfiguration
import swiftPMImport.twix.watch.applovin.kotlin.multiplatform.MAError
import com.multiplatform.applovin.utils.AdRetryState
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.CoreGraphics.CGRectMake
import platform.UIKit.UIColor
import platform.darwin.NSObject
import kotlin.time.Duration.Companion.milliseconds
import kotlin.math.roundToLong
import kotlinx.cinterop.useContents

/**
 * iOS implementation of [MrecAdState].
 *
 * @param nativeAdView the underlying [MAAdView]; `internal` so [MrecAdView] (same module)
 *   can pass it directly to [UIKitView] without an extra wrapper.
 * @param loadedAd backed by the last valid creative from this MAX view.
 * @param isTablet `true` when the ad was created with [MAAdFormat.leader] (tablet layout).
 */
@Immutable
actual class MrecAdState(
    internal val nativeAdView: MAAdView,
    private val loadedAd: MutableState<MAAd?>,
    private val hasFailedState: MutableState<Boolean>,
    actual val isTablet: Boolean = false,
    private val onRefresh: () -> Unit,
    private val onStartLoad: () -> Unit,
) {
    actual val isAdReady: Boolean get() = loadedAd.value != null

    internal val displayHeight: Dp
        get() = if (isTablet) 90.dp else mrecCreativeHeight(loadedAd.value?.size?.useContents { height })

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
 * iOS actual for [rememberMrecAd].
 *
 * Creates a [MAAdView] once with an explicit frame so [ALViewabilityTimer] does not log
 * a "0 area" error. [loadAd] is called inside [DisposableEffect] to preload the creative
 * before the list item is visible.
 *
 * When [isTablet] is `true` the view is created with [MAAdFormat.leader] and a
 * full-width × 90 pt frame (suited for tablets). Otherwise [MAAdFormat.mrec] with a
 * 300 × 250 pt frame is used.
 *
 * Note: [loadAd] fires before the view is embedded in the window hierarchy, so
 * [ALViewabilityTimer] may emit a single informational warning during the preload phase.
 * This is non-fatal; the ad loads correctly and [isAdReady] transitions to `true`
 * once [didLoadAd] is called.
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
    val adaptiveWidth = with(LocalDensity.current) {
        slotWidthPx?.toDp()?.value?.toDouble() ?: maxOf(
            300.0,
            LocalWindowInfo.current.containerSize.width.toDp().value.toDouble() - 2.0 * horizontalPadding.value,
        )
    }

    // Set a maximum height, in points, for the inline adaptive MREC. Otherwise, use standard MREC height of 250 points.
    val height = DEFAULT_MREC_HEIGHT_DP.toDouble()

    // Create the MAAdView once; it lives for the lifetime of the calling composable.
    val adView = remember(adUnitId, adPlacement, isTablet, adaptiveWidth) {
        // Tablets use LEADER format (full-width × 90 pt); phones use MREC (300 × 250 pt).
        // Setting an explicit frame ensures ALViewabilityTimer sees a non-zero area even
        // before the view is embedded in the Compose UIKit hierarchy.
        Logger.d { "Creating MAAdView for placement '$adPlacement' with format ${if (isTablet) "LEADER" else "MREC"} at width $adaptiveWidth" }
        if (isTablet) {
            MAAdView(adUnitId, MAAdFormat.leader()).apply {
                setFrame(CGRectMake(0.0, 0.0, adaptiveWidth, 90.0))
                backgroundColor = UIColor.clearColor
            }
        } else {
            val config = MAAdViewConfiguration.configurationWithBuilderBlock { builder ->
                builder?.setAdaptiveType(MAAdViewAdaptiveType.MAAdViewAdaptiveTypeInline)
                builder?.setAdaptiveWidth(adaptiveWidth)
                builder?.setInlineMaximumHeight(height)
            }
            MAAdView(adUnitId, MAAdFormat.mrec(), config).apply {
                setFrame(
                    CGRectMake(
                        0.0, 0.0,
                        adaptiveWidth,
                        height
                    )
                )
                backgroundColor = UIColor.clearColor
            }
        }
    }

    val loadedAd = remember(adView) { mutableStateOf<MAAd?>(null) }
    val hasFailed = remember(adView) { mutableStateOf(false) }
    val retryState = remember(adView) { AdRetryState() }
    val hasLoadStarted = remember(adView) { mutableStateOf(false) }

    // Compose holds a strong reference to the delegate for the composable's lifetime,
    // preventing Kotlin/Native GC from collecting it before callbacks fire.
    // MAAdView.delegate is an ObjC `weak` property and does NOT retain the object.
    val delegate = remember(adView, adPlacement) {
        MrecAdDelegate(
            onRevenue = { ad ->
                currentImpressionRevenue.value?.invoke(
                    MaxImpressionRevenue(ad.placement, ad.networkName, ad.revenue, ad.revenuePrecision),
                )
            },
            onAdLoaded = { ad ->
                deliveryLog.d {
                    val creativeSize = ad.size.useContents { "${width}x${height}" }
                    "loaded placement=$adPlacement load_ms=${(ad.requestLatency * 1000).roundToLong()}" +
                        " adaptive_width_pt=$adaptiveWidth max_height_pt=${if (isTablet) 90 else height}" +
                        " creative_pt=$creativeSize"
                }
                retryState.reset()
                loadedAd.value = ad
                hasFailed.value = false
                onAdLoaded()
            },
            onAdLoadFailed = onFailure@ { error ->
                val retainedCreative = loadedAd.value != null
                deliveryLog.d {
                    "load_failed placement=$adPlacement error_code=${error.code.toInt()}" +
                        " load_ms=${(error.requestLatency * 1000).roundToLong()} retained=$retainedCreative" +
                        " adaptive_width_pt=$adaptiveWidth max_height_pt=${if (isTablet) 90 else height}"
                }
                currentAttemptFailed.value(error.code.toInt(), error.message)
                if (!loadAllowed.value) {
                    retryState.reset()
                    if (loadedAd.value == null) hasLoadStarted.value = false
                    return@onFailure
                }
                if (retryState.canRetry) {
                    // Exponential back-off: retry 1 → 2s, retry 2 → 4s, retry 3 → 8s.
                    val delayMs = retryState.incrementAndGetDelayMs()
                    retryState.setJob(scope.launch {
                        delay(delayMs.milliseconds)
                        if (loadAllowed.value) {
                            currentLoadStarted.value()
                            adView.loadAd()
                        } else {
                            retryState.reset()
                            hasLoadStarted.value = false
                        }
                    })
                } else {
                    // All retries exhausted — surface the failure to the caller.
                    hasFailed.value = !retainedCreative
                    currentLoadFailedWithCode.value(error.code.toInt(), error.message)
                    onAdLoadFailed(error.message)
                }
            },
            onAdDisplayFailed = { ad, error ->
                val invalidated = loadedAd.value == ad
                if (invalidated) loadedAd.value = null
                deliveryLog.d {
                    "display_failed placement=$adPlacement error_code=${error.code.toInt()} invalidated=$invalidated"
                }
            },
        )
    }

    fun startLoad() {
        if (!loadAllowed.value || hasLoadStarted.value) return
        hasLoadStarted.value = true
        hasFailed.value = false
        currentLoadStarted.value()
        adView.loadAd()
    }

    val refreshPaused = remember(adView) { mutableStateOf(false) }
    DisposableEffect(adView) {
        adView.setDelegate(delegate)
        adView.setRevenueDelegate(delegate)
        adView.setPlacement(adPlacement)
        if (!autoRefresh || !isActive) {
            adView.pauseRefresh()
            refreshPaused.value = true
        }

        onDispose {
            adView.pauseRefresh()
            retryState.reset()
            adView.setRevenueDelegate(null)
            adView.setDelegate(null)  // nullify delegate — any in-flight auto-refresh callbacks become no-ops
            adView.removeFromSuperview()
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
                    currentLoadStarted.value()
                    adView.loadAd()
                }
            },
            onStartLoad = ::startLoad,
        )
    }
}

private fun MAAdView.pauseRefresh() {
    setExtraParameterForKey("allow_pause_auto_refresh_immediately", "true")
    stopAutoRefresh()
}

// ---------------------------------------------------------------------------
// Private delegate
// ---------------------------------------------------------------------------

private class MrecAdDelegate(
    private val onRevenue: (MAAd) -> Unit,
    private val onAdLoaded: (MAAd) -> Unit,
    private val onAdLoadFailed: (MAError) -> Unit,
    private val onAdDisplayFailed: (MAAd, MAError) -> Unit,
) : NSObject(), MAAdViewAdDelegateProtocol, MAAdRevenueDelegateProtocol {

    override fun didPayRevenueForAd(ad: MAAd) {
        onRevenue(ad)
    }

    override fun didLoadAd(ad: MAAd) {
        onAdLoaded(ad)
    }

    override fun didFailToLoadAdForAdUnitIdentifier(
        adUnitIdentifier: String,
        withError: MAError,
    ) {
        onAdLoadFailed(withError)
    }

    override fun didClickAd(ad: MAAd) {}
    override fun didDisplayAd(ad: MAAd) {}
    override fun didFailToDisplayAd(ad: MAAd, withError: MAError) {
        onAdDisplayFailed(ad, withError)
    }
    override fun didHideAd(ad: MAAd) {}
    override fun didExpandAd(ad: MAAd) {}
    override fun didCollapseAd(ad: MAAd) {}
}
