package com.multiplatform.applovin.native

import com.multiplatform.applovin.utils.MaxImpressionRevenue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable

/**
 * Visual template used by MAX native ads.
 *
 * [Medium] is the existing media-forward template. [Small] is a compact 4:1
 * horizontal template intended for feed/grid rows where the full media asset would
 * consume too much vertical space.
 */
enum class NativeAdLayout {
    Medium,
    Small,
}

/**
 * Holds the state for a MAX Native ad and its native view owner.
 *
 * Create an instance via [rememberNativeAd] at the *screen* level (outside any
 * [LazyColumn]/[LazyVerticalGrid] or conditional branch) so the native view survives
 * scrolling and recomposition.
 * Pass the instance to [NativeAdView] when you want to display it.
 *
 * @property isAdReady `true` once the native ad creative has loaded and is ready to display.
 *   Only insert the list item when this is `true` to avoid reserving empty layout space
 *   while the ad is pending or when there is no fill.
 */
@Immutable
expect class NativeAdState {
    /** `true` once the native ad creative has loaded and is ready to display. */
    val isAdReady: Boolean

    /**
     * `true` when all retry attempts have been exhausted and no ad is available.
     *
     * Legacy callers that chain slot loading observe this flag to advance to the next
     * slot even when the current one permanently fails, preventing the load chain from
     * stalling.
     */
    val hasFailed: Boolean

    /**
     * Manually triggers a fresh ad load, resetting the retry counter.
     *
     * Use this to implement pull-to-refresh or to force a new creative after
     * the user dismisses an error state. Safe to call at any time; if a load
     * is already in progress it will be superseded by the new request.
     */
    fun refresh()

    /**
     * Triggers the initial ad load for slots created with `autoLoad = false`.
     *
     * This is a no-op if the load has already been started (either because
     * `autoLoad = true` or because [startLoad] was already called once).
     * Used by viewport-gated native ad placers to defer the first request until a slot
     * is close to the visible list window.
     */
    fun startLoad()
}

/**
 * Creates and remembers a [NativeAdState] for the given [adUnitId].
 *
 * The underlying native ad view is created once and lives as long as the calling
 * composable is in composition. [loadAd] is called immediately so the creative is
 * typically ready before the list item becomes visible.
 *
 * Expiry is handled automatically: when the loaded ad expires the loader transparently
 * reloads a fresh creative into the same view.
 *
 * Only show the ad container when [NativeAdState.isAdReady] is `true` to avoid
 * reserving empty layout space while the ad is pending or when there is no fill.
 *
 * @param adUnitId AppLovin MAX ad unit ID for this placement.
 * @param adPlacement Descriptive placement name used for AppLovin reporting (e.g. "BrowseCategories").
 * @param isDark Whether the app is currently displaying in dark mode. Pass the app-level dark
 *   theme flag (e.g. `TwitchTheme.isDark`) rather than relying on the system setting so that
 *   in-app theme overrides (Light / Dark / Auto) are respected correctly.
 * @param layout Visual native-ad template to inflate/build for this ad state.
 * @param onAdLoaded Invoked on the main thread when the native ad creative is ready.
 * @param onAdLoadFailed Invoked on the main thread when the ad fails to load after all
 *   retry attempts; receives an error description string.
 * @param onAdLoadFailedWithCode Invoked together with [onAdLoadFailed] after all retries, with the MAX error code
 *   (`MaxError.code` on Android, `MAError.code` on iOS) and the same description string.
 * @param onAdLoadAttemptFailed Invoked on every failed SDK load attempt, retries and the final failure included, with the MAX
 *   error code and description. Unlike [onAdLoadFailedWithCode], which is sent once retries are exhausted, it pairs one to one with
 *   [onAdLoadStarted].
 * @param onAdLoadStarted Invoked right before every SDK load request this state makes: the first load, a manual refresh,
 *   a retry after a failure and a transparent reload after expiry. Lets callers count requests.
 * @param onAdClicked Invoked on the main thread when the user taps the ad.
 * @param onAdRevenuePaid Called when MAX reports impression revenue.
 * @param onImpressionRevenuePaid Receives MAX impression revenue and attribution.
 * @param onAdRetrying Invoked before each retry attempt with the 1-based attempt number
 *   and the back-off delay in milliseconds. Useful for debug logging to confirm retries
 *   are firing (e.g. attempt 1 → 2 000 ms, attempt 2 → 4 000 ms, attempt 3 → 8 000 ms).
 */
@Composable
expect fun rememberNativeAd(
    adUnitId: String,
    adPlacement: String,
    isDark: Boolean,
    onAdLoadAttemptFailed: (code: Int, error: String) -> Unit = { _, _ -> },
    onAdLoadStarted: () -> Unit,
    layout: NativeAdLayout = NativeAdLayout.Medium,
    /**
     * When `true` (the default) the ad load starts immediately inside [DisposableEffect].
     * Pass `false` to defer loading until [NativeAdState.startLoad] is called. This is
     * used by viewport-gated native ad placers so a request starts only when the ad slot
     * is close to the visible list window.
     */
    autoLoad: Boolean = true,
    onAdLoaded: () -> Unit = {},
    onAdLoadFailed: (error: String) -> Unit = {},
    onAdLoadFailedWithCode: (code: Int, error: String) -> Unit = { _, _ -> },
    onAdClicked: () -> Unit = {},
    onAdRevenuePaid: () -> Unit = {},
    onAdRetrying: (attempt: Int, delayMs: Long) -> Unit = { _, _ -> },
    onImpressionRevenuePaid: ((MaxImpressionRevenue) -> Unit)? = null,
): NativeAdState

/**
 * Source- and positional-argument-compatible entry point that predates `onAdLoadStarted`. Prefer the overload that takes it.
 */
@Composable
fun rememberNativeAd(
    adUnitId: String,
    adPlacement: String,
    isDark: Boolean,
    layout: NativeAdLayout = NativeAdLayout.Medium,
    /**
     * When `true` (the default) the ad load starts immediately inside [DisposableEffect].
     * Pass `false` to defer loading until [NativeAdState.startLoad] is called. This is
     * used by viewport-gated native ad placers so a request starts only when the ad slot
     * is close to the visible list window.
     */
    autoLoad: Boolean = true,
    onAdLoaded: () -> Unit = {},
    onAdLoadFailed: (error: String) -> Unit = {},
    onAdLoadFailedWithCode: (code: Int, error: String) -> Unit = { _, _ -> },
    onAdClicked: () -> Unit = {},
    onAdRevenuePaid: () -> Unit = {},
    onAdRetrying: (attempt: Int, delayMs: Long) -> Unit = { _, _ -> },
    onImpressionRevenuePaid: ((MaxImpressionRevenue) -> Unit)? = null,
): NativeAdState = rememberNativeAd(
        adUnitId = adUnitId,
        adPlacement = adPlacement,
        isDark = isDark,
        layout = layout,
        autoLoad = autoLoad,
        onAdLoaded = onAdLoaded,
        onAdLoadFailed = onAdLoadFailed,
        onAdLoadFailedWithCode = onAdLoadFailedWithCode,
        onAdClicked = onAdClicked,
        onAdRevenuePaid = onAdRevenuePaid,
        onAdRetrying = onAdRetrying,
        onImpressionRevenuePaid = onImpressionRevenuePaid,
        onAdLoadStarted = {},
    )

/**
 * Creates a no-op native ad state without allocating platform AppLovin objects.
 *
 * Used by [rememberNativeAdPlacer] to preserve Compose call order while avoiding unused
 * native view/loader creation for slots above the caller's effective pool size.
 */
@Composable
internal expect fun rememberDisabledNativeAd(): NativeAdState
