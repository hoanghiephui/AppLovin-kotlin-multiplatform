package com.multiplatform.applovin.mrec

import com.multiplatform.applovin.utils.MaxImpressionRevenue
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable

/**
 * Holds the preloaded state for a MAX MREC / LEADER ad.
 *
 * Create an instance via [rememberMrecAd] at the *screen* level (outside any
 * [LazyColumn] or conditional branch) so the native view survives scrolling.
 * Pass the instance to [MrecAdView] when you want to display it.
 *
 * @property isAdReady `true` once the ad creative has loaded and is ready to display.
 * @property isTablet `true` when the ad was created with [MaxAdFormat.LEADER] (tablet layout).
 *   [MrecAdView] uses this to apply the correct dimensions (full-width × 90 dp instead of
 *   300 × 250 dp).
 */
@Immutable
expect class MrecAdState {
    val isAdReady: Boolean
    /** `true` when the underlying ad format is LEADER (tablet); `false` for MREC (phone). */
    val isTablet: Boolean

    /** `true` when all retry attempts have been exhausted. */
    val hasFailed: Boolean

    /** Manually triggers a fresh ad load, resetting the retry counter. */
    fun refresh()

    /**
     * Triggers the initial ad load for slots created with `autoLoad = false`.
     *
     * This is a no-op if the load has already been started (either because
     * `autoLoad = true` or because [startLoad] was already called once).
     */
    fun startLoad()
}

/**
 * Creates and remembers a [MrecAdState] for the given [adUnitId].
 *
 * The underlying native view ([MaxAdView] on Android, [MAAdView] on iOS) is created
 * once and lives as long as the calling composable is in composition.
 * [loadAd] is called immediately so the creative is typically ready before
 * the list item becomes visible.
 *
 * Only include the banner list item when [MrecAdState.isAdReady] is `true` to
 * avoid reserving empty layout space while the ad is pending or when there is no fill.
 *
 * @param adUnitId AppLovin MAX ad unit ID for this placement.
 * @param isTablet When `true` the ad is loaded as [MaxAdFormat.LEADER] (full-width × 90 dp,
 *   suited for tablets). When `false` (default) [MaxAdFormat.MREC] (300 × 250 dp) is used.
 *   Derive this value from [NavigationSuiteType.isTablet] so it stays consistent with the
 *   active navigation layout.
 * @param onAdLoaded Invoked on the main thread when the ad creative is ready.
 * @param onAdLoadFailed Invoked on the main thread when the ad fails to load;
 *   receives an error description string.
 * @param onAdLoadFailedWithCode Invoked together with [onAdLoadFailed] when the failure is reported, with the MAX
 *   error code (`MaxError.code` on Android, `MAError.code` on iOS) and the same description string.
 * @param onAdLoadAttemptFailed Invoked on every failed SDK load attempt, retries and the final failure included, with the MAX
 *   error code and description. Unlike [onAdLoadFailedWithCode], which is sent once retries are exhausted, it pairs one to one with
 *   [onAdLoadStarted]. For MREC it also reports failures of loads MAX starts itself (auto-refresh), which have no matching [onAdLoadStarted]; a caller that counts requests should treat a failure with no pending start as one more request.
 * @param onAdLoadStarted Invoked right before every SDK load request this state makes, including retries after a failure.
 *   Lets callers count requests.
 * @param autoRefresh Whether MAX may automatically load another creative.
 * @param onImpressionRevenuePaid Receives MAX impression revenue and attribution.
 * @param slotWidthPx Measured width of the host after padding, in Compose pixels. If omitted,
 *   the adaptive request uses the window width minus [horizontalPadding] on each side.
 */
@Composable
expect fun rememberMrecAd(
    adUnitId: String,
    isTablet: Boolean = false,
    adPlacement: String,
    autoLoad: Boolean = true,
    onAdLoaded: () -> Unit = {},
    onAdLoadFailed: (error: String) -> Unit = {},
    onAdLoadFailedWithCode: (code: Int, error: String) -> Unit = { _, _ -> },
    onImpressionRevenuePaid: ((MaxImpressionRevenue) -> Unit)? = null,
    autoRefresh: Boolean = true,
    horizontalPadding: Dp = 0.dp,
    isActive: Boolean = true,
    slotWidthPx: Int? = null,
    onAdLoadStarted: () -> Unit,
    onAdLoadAttemptFailed: (code: Int, error: String) -> Unit = { _, _ -> },
): MrecAdState

/**
 * Source- and positional-argument-compatible entry point that predates `onAdLoadStarted`. Prefer the overload that takes it.
 */
@Composable
fun rememberMrecAd(
    adUnitId: String,
    isTablet: Boolean = false,
    adPlacement: String,
    autoLoad: Boolean = true,
    onAdLoaded: () -> Unit = {},
    onAdLoadFailed: (error: String) -> Unit = {},
    onAdLoadFailedWithCode: (code: Int, error: String) -> Unit = { _, _ -> },
    onImpressionRevenuePaid: ((MaxImpressionRevenue) -> Unit)? = null,
    autoRefresh: Boolean = true,
    horizontalPadding: Dp = 0.dp,
    isActive: Boolean = true,
    slotWidthPx: Int? = null,
): MrecAdState = rememberMrecAd(
        adUnitId = adUnitId,
        isTablet = isTablet,
        adPlacement = adPlacement,
        autoLoad = autoLoad,
        onAdLoaded = onAdLoaded,
        onAdLoadFailed = onAdLoadFailed,
        onAdLoadFailedWithCode = onAdLoadFailedWithCode,
        onImpressionRevenuePaid = onImpressionRevenuePaid,
        autoRefresh = autoRefresh,
        horizontalPadding = horizontalPadding,
        isActive = isActive,
        slotWidthPx = slotWidthPx,
        onAdLoadStarted = {},
    )
