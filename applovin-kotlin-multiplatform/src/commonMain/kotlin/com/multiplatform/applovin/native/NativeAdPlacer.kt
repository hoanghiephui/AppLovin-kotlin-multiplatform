package com.multiplatform.applovin.native

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import com.multiplatform.applovin.utils.MaxImpressionRevenue
import kotlinx.coroutines.flow.first

/**
 * Number of native ad slots prepared by [rememberNativeAdPlacer].
 *
 * Four slots cover the most common feed layouts without excessive memory usage:
 * - A vertical single-column feed typically shows ≤ 2 ads simultaneously.
 * - A 2-column grid ([LazyVerticalGrid]) shows at most 1 full-width ad at a time.
 * Four native view owners are enough for viewport-gated load or legacy sequential preload.
 */
private const val POOL_SIZE = 4

/**
 * Returns pool slots whose ad positions are inside the current viewport plus look-ahead.
 *
 * This is intentionally pure so screens can share one loading policy while
 * [NativeAdPlacerState] remains responsible for calling the native-backed ad states.
 */
internal fun nativeAdSlotsNearViewport(
    adIndices: IntArray,
    poolSize: Int,
    firstVisibleAdjustedIndex: Int,
    lastVisibleAdjustedIndex: Int,
    lookAheadItems: Int,
): List<Int> {
    if (poolSize <= 0 || adIndices.isEmpty()) return emptyList()

    val windowStart = minOf(firstVisibleAdjustedIndex, lastVisibleAdjustedIndex) - lookAheadItems
    val windowEnd = maxOf(firstVisibleAdjustedIndex, lastVisibleAdjustedIndex) + lookAheadItems
    val slots = LinkedHashSet<Int>()

    adIndices.forEachIndexed { slot, adjustedIndex ->
        if (adjustedIndex in windowStart..windowEnd) {
            slots += slot % poolSize
        }
    }

    return slots.toList()
}

/**
 * Manages a fixed pool of native ad states and calculates their insertion positions
 * in a feed ([LazyColumn] / [LazyVerticalGrid]).
 *
 * ### Position algorithm
 * Mirrors AppLovin's `MaxAdPlacer` logic:
 * 1. [fixedPositions] — explicit indices in the **combined** (content + ad) stream where
 *    ads appear first. Example: `[3]` → first ad occupies combined-stream index 3.
 * 2. [repeatingInterval] — after the last fixed position, an ad is inserted every N
 *    combined-stream slots. Must be ≥ 2.
 * 3. [maxAdCount] — hard cap on total ad insertions, further capped to [POOL_SIZE].
 *
 * ### Usage with LazyVerticalGrid
 * ```kotlin
 * val placer = rememberNativeAdPlacer(adUnitId = "...", adPlacement = "BrowseGrid")
 *
 * LazyVerticalGrid(columns = GridCells.Fixed(2)) {
 *     val totalSize = placer.adjustedSize(items.size)
 *
 *     items(
 *         count = totalSize,
 *         key = { i ->
 *             if (placer.isAdAt(i)) "ad_$i"
 *             else "content_${items[placer.contentIndexFor(i)].id}"
 *         },
 *         span = { i ->
 *             // Ads span the full row so each ad gets its own row.
 *             if (placer.isAdAt(i)) GridItemSpan(maxLineSpan) else GridItemSpan(1)
 *         },
 *     ) { i ->
 *         if (placer.isAdAt(i)) {
 *             // NativeAdSlot handles all three states automatically:
 *             //   loading  → shows a placeholder that reserves space (no layout shift)
 *             //   ready    → shows the actual ad creative
 *             //   failed   → animates to 0-height and disappears quietly
 *             NativeAdSlot(adState = placer.adStateAt(i))
 *         } else {
 *             ContentItem(items[placer.contentIndexFor(i)])
 *         }
 *     }
 * }
 * ```
 *
 * @param adPool Preloaded ad slots. Each element is a distinct [NativeAdState]; the index
 *   equals the ad-slot number (0-based).
 * @param fixedPositions Sorted list of combined-stream indices where the first ads appear.
 * @param repeatingInterval Combined-stream interval at which ads repeat after fixed positions.
 * @param maxAdCount Effective ad count (already capped to [POOL_SIZE] by [rememberNativeAdPlacer]).
 */
@Stable
class NativeAdPlacerState(
    val adPool: List<NativeAdState>,
    val fixedPositions: List<Int>,
    val repeatingInterval: Int,
    val maxAdCount: Int,
) {
    /**
     * Pre-calculated sorted array of combined-stream indices where ads appear.
     *
     * Mirrors AppLovin's `y2` internal position manager which builds a sorted position
     * list from fixedPositions then extends with repeating steps up to maxAdCount.
     *
     * Length ≤ min([maxAdCount], [adPool].size).
     *
     * Example with fixedPositions=[3], repeatingInterval=5, maxAdCount=4:
     * → [3, 8, 13, 18]
     *
     * Combined stream: C C C **A** C C C C **A** C C C C **A** …
     *                  0 1 2   3  4 5 6 7   8  9 …      13
     *
     * Using IntArray instead of List<Int> avoids boxing on every binary-search access.
     */
    private val adIndices: IntArray = buildList<Int> {
        // Phase 1: fixed positions — sorted and deduplicated, same as AppLovin's TreeSet
        // input via MaxAdPlacerSettings.getFixedPositions().
        for (pos in fixedPositions.sorted().distinct()) {
            if (size >= maxAdCount) break
            add(pos)
        }
        // Phase 2: repeating positions after the last fixed position.
        // AppLovin SDK (MaxAdPlacerSettings.setRepeatingInterval): values < 2 are set to
        // 0 (disabled) and a warning is logged. When fixedPositions is empty AppLovin seeds
        // the first position as (repeatingInterval − 1), which equals (lastOrNull() ?: -1)
        // + repeatingInterval when the list is empty — behaviour is identical.
        if (repeatingInterval >= 2) {
            var next = (lastOrNull() ?: -1) + repeatingInterval
            while (size < maxAdCount) {
                add(next)
                next += repeatingInterval
            }
        }
    }.toIntArray()

    /**
     * O(1) set-membership check for ad positions.
     *
     * Mirrors AppLovin's `o4` dual ArrayList+HashSet structure: `contains` routes through
     * the HashSet for O(1) lookup rather than a linear scan of the position list.
     */
    private val adIndexSet: Set<Int> = adIndices.toHashSet()

    /**
     * O(1) reverse-lookup map: combined-stream index → pool slot index (0-based).
     *
     * Replaces the former `adIndices.indexOf(adjustedIndex)` O(n) call in [adStateAt].
     * Built once at construction time; size ≤ [adPool].size.
     */
    private val adIndexToSlot: Map<Int, Int> = HashMap<Int, Int>(adIndices.size * 2).also { map ->
        adIndices.forEachIndexed { slot, idx -> map[idx] = slot }
    }

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Returns `true` when [adjustedIndex] (0-based index in the combined content+ad stream)
     * maps to an ad slot backed by a pool entry.
     *
     * O(1) — backed by [adIndexSet].
     */
    fun isAdAt(adjustedIndex: Int): Boolean = adjustedIndex in adIndexSet

    /**
     * Returns the [NativeAdState] for the ad at [adjustedIndex], or `null` if
     * [adjustedIndex] is not an ad position.
     *
     * Note: the returned state's [NativeAdState.isAdReady] may still be `false` if the
     * creative has not finished loading. Guard with `state?.isAdReady == true` before
     * calling [NativeAdView].
     *
     * O(1) — backed by [adIndexToSlot] HashMap, replacing the former O(n) `indexOf` call.
     */
    fun adStateAt(adjustedIndex: Int): NativeAdState? {
        val slot = adIndexToSlot[adjustedIndex] ?: return null
        if (adPool.isEmpty()) return null
        return adPool.getOrNull(slot % adPool.size)
    }

    /**
     * Converts a combined-stream [adjustedIndex] to the original 0-based content index.
     *
     * Formula: `contentIndex = adjustedIndex − (number of ad positions ≤ adjustedIndex)`
     *
     * O(log n) binary search on the sorted [adIndices] array, replacing the former O(n)
     * `count { it < adjustedIndex }` linear scan called for every content item in the feed.
     *
     * Only call this when [isAdAt] returns `false`.
     */
    fun contentIndexFor(adjustedIndex: Int): Int {
        // IntArray.binarySearch is JVM-only, so we use a manual binary search that is
        // identical in semantics: returns the insertion point when the element is absent.
        // The insertion point equals the number of ad positions strictly less than
        // adjustedIndex, which is the offset to subtract to get the content index.
        var lo = 0
        var hi = adIndices.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            when {
                adIndices[mid] < adjustedIndex -> lo = mid + 1
                adIndices[mid] > adjustedIndex -> hi = mid
                else -> return adjustedIndex - mid  // found: slot `mid` is an ad, not content
            }
        }
        // Not found (expected for content items): `lo` is the count of ad slots
        // at positions strictly less than adjustedIndex.
        return adjustedIndex - lo
    }

    /**
     * Returns the total combined-stream size for a feed with [contentCount] content items.
     *
     * An ad at slot `i` (combined index = [adIndices][i]) is valid only when enough content
     * precedes it: `adIndices[i] − i < contentCount`. This prevents phantom ad slots
     * beyond the end of the content list.
     *
     * O(log n) binary search exploiting the monotonic property of `adIndices[i] − i`:
     * since positions are strictly increasing, `adIndices[i] − i` is non-decreasing, so
     * the first invalid slot can be found with a single binary search pass. Replaces the
     * former O(n) `mapIndexed.count` with implicit boxing.
     */
    fun adjustedSize(contentCount: Int): Int {
        // Find the first slot index where adIndices[i] - i >= contentCount.
        // All slots before that index are valid (adIndices[i] - i < contentCount).
        var lo = 0
        var hi = adIndices.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            // adIndices[mid] - mid is the number of content items preceding ad slot `mid`.
            if (adIndices[mid] - mid < contentCount) lo = mid + 1 else hi = mid
        }
        // `lo` is the count of valid ad slots.
        return contentCount + lo
    }

    /**
     * `true` if at least one ad in the pool has a ready creative.
     *
     * Useful for deciding whether to show the ad feed variant or a purely content feed.
     */
    val hasAnyAdReady: Boolean get() = adPool.any { it.isAdReady }

    /**
     * Calls [NativeAdState.refresh] on every slot in the pool.
     *
     * Invoke this when the host screen performs a pull-to-refresh so loaded/requested ads
     * are refreshed alongside the content. Each slot resets its failure state and
     * re-initiates its load.
     */
    fun refreshAll() = adPool.forEach { it.refresh() }

    /**
     * Starts loading ad slots whose virtual positions are close to the visible viewport.
     *
     * Call this from the host list's scroll observer. The underlying [NativeAdState.startLoad]
     * is idempotent, so calling this repeatedly during scroll is safe.
     *
     * @param firstVisibleAdjustedIndex First visible index in the combined content+ad stream.
     * @param lastVisibleAdjustedIndex Last visible index in the combined content+ad stream.
     * @param lookAheadItems Number of combined-stream items before/after the visible range that
     *   should trigger an ad load before the slot is actually composed.
     */
    fun loadAdsNearViewport(
        firstVisibleAdjustedIndex: Int,
        lastVisibleAdjustedIndex: Int,
        lookAheadItems: Int = 2,
    ) {
        nativeAdSlotsNearViewport(
            adIndices = adIndices,
            poolSize = adPool.size,
            firstVisibleAdjustedIndex = firstVisibleAdjustedIndex,
            lastVisibleAdjustedIndex = lastVisibleAdjustedIndex,
            lookAheadItems = lookAheadItems,
        ).forEach { slot ->
            adPool.getOrNull(slot)?.startLoad()
        }
    }

    /**
     * Number of ad slots that are currently visible in the feed while preserving slot order.
     *
     * Visibility is limited to the longest ready prefix from slot 0:
     * - slot 1 cannot appear before slot 0 is ready
     * - slot 2 cannot appear before slots 0 and 1 are ready
     *
     * This prevents position jumps (e.g. first visible ad suddenly starting at a later slot)
     * and avoids odd DirectoryCard rows before the first ad in 2-column grids.
     */
    private fun readyPrefixVisibleCount(contentCount: Int): Int {
        var visible = 0
        if (adPool.isEmpty()) return 0
        for (slot in adIndices.indices) {
            val state = adPool.getOrNull(slot % adPool.size) ?: break
            if (!state.isAdReady) break
            // Valid only when enough content precedes this slot.
            if (adIndices[slot] - slot >= contentCount) break
            visible++
        }
        return visible
    }

    // -------------------------------------------------------------------------
    // Ready-aware API (preferred for feed rendering)
    //
    // The base `adjustedSize` / `isAdAt` / `contentIndexFor` include ALL pre-computed
    // ad positions regardless of pool readiness. This causes invisible full-span grid
    // rows when a slot is still loading, breaking the LazyVerticalGrid row grouping.
    //
    // The `ready*` variants below only consider slots whose creative is ready.
    // Slots that have not yet loaded are simply absent from the combined stream —
    // matching the original single-ad behaviour where ads only appeared after load.
    // -------------------------------------------------------------------------

    /**
     * Returns `true` when [adjustedIndex] maps to an ad slot whose pool entry currently
     * has a ready creative. Use this instead of [isAdAt] when building feed item spans
     * and types to avoid invisible grid rows.
     *
     * Reads [NativeAdState.isAdReady] which is backed by snapshot state, so any
     * composable reading this function will recompose when a slot finishes loading.
     */
    fun isReadyAdAt(adjustedIndex: Int): Boolean {
        val slot = adIndexToSlot[adjustedIndex] ?: return false
        if (adPool.isEmpty()) return false
        return slot < readyPrefixVisibleCount(Int.MAX_VALUE) && adPool.getOrNull(slot % adPool.size)?.isAdReady == true
    }

    /**
     * Like [adjustedSize] but counts only pool slots whose creative is currently ready.
     *
     * When no ads are ready the returned value equals [contentCount] (pure content stream).
     * As each viewport-requested slot finishes loading the value grows by 1, inserting an ad
     * position into the combined stream at the pre-calculated index.
     *
     * **Approximation note**: the validity check `adIndices[slot] − slot < contentCount`
     * uses the original slot ordinal. This is exact when slots settle
     * 0→1→2→3 and is a safe approximation (off-by-1 near the content boundary) for
     * the unlikely case where an early slot fails and a later slot is ready first.
     */
    fun readyAdjustedSize(contentCount: Int): Int {
        return contentCount + readyPrefixVisibleCount(contentCount)
    }

    /**
     * Captures the ready-ad feed mapping once for a Lazy layout pass.
     *
     * Compose LazyList calls key, content type, and item content lambdas at different
     * points in the frame. Reading [NativeAdState.isAdReady] independently from those
     * lambdas can make the same virtual index map to different content when an ad
     * finishes loading mid-pass, which can duplicate shelf keys. Build one snapshot
     * during composition and use it for every LazyList lambda in that pass.
     */
    fun readyLayoutSnapshot(contentCount: Int): NativeAdReadyLayout {
        return nativeAdReadyLayout(
            adIndices = adIndices,
            readyAdCount = readyPrefixVisibleCount(contentCount),
            contentCount = contentCount,
        )
    }

    /**
     * Like [contentIndexFor] but only subtracts **ready** ad positions that appear before
     * [adjustedIndex] in the combined stream.
     *
     * Use alongside [readyAdjustedSize] and [isReadyAdAt]: non-ready slots are absent from
     * the combined stream so they must not reduce the content index for positions after them.
     *
     * O(n) where n ≤ pool size (≤ 4), so effectively O(1) in practice.
     *
     * Only call this when [isReadyAdAt] returns `false` for [adjustedIndex].
     */
    fun readyContentIndexFor(adjustedIndex: Int): Int {
        var readyAdsBeforeIndex = 0
        val visiblePrefixCount = readyPrefixVisibleCount(Int.MAX_VALUE)
        for ((slot, idx) in adIndices.withIndex()) {
            if (slot >= visiblePrefixCount) break
            if (idx >= adjustedIndex) break
            readyAdsBeforeIndex++
        }
        return adjustedIndex - readyAdsBeforeIndex
    }
}

@Immutable
class NativeAdReadyLayout internal constructor(
    val itemCount: Int,
    private val readyAdPositions: IntArray,
) {
    private val readyAdPositionSet: Set<Int> = readyAdPositions.toHashSet()

    fun isAdAt(adjustedIndex: Int): Boolean = adjustedIndex in readyAdPositionSet

    fun contentIndexFor(adjustedIndex: Int): Int {
        var lo = 0
        var hi = readyAdPositions.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (readyAdPositions[mid] < adjustedIndex) lo = mid + 1 else hi = mid
        }
        return adjustedIndex - lo
    }
}

internal fun nativeAdReadyLayout(
    adIndices: IntArray,
    readyAdCount: Int,
    contentCount: Int,
): NativeAdReadyLayout {
    val boundedReadyAdCount = readyAdCount.coerceIn(0, adIndices.size)
    val readyPositions = IntArray(boundedReadyAdCount)
    var visibleAds = 0
    for (slot in 0 until boundedReadyAdCount) {
        if (adIndices[slot] - slot >= contentCount) break
        readyPositions[visibleAds] = adIndices[slot]
        visibleAds++
    }
    val trimmedPositions = if (visibleAds == readyPositions.size) {
        readyPositions
    } else {
        readyPositions.copyOf(visibleAds)
    }
    return NativeAdReadyLayout(
        itemCount = contentCount + visibleAds,
        readyAdPositions = trimmedPositions,
    )
}

/**
 * Creates and remembers a [NativeAdPlacerState] that prepares a pool of [POOL_SIZE]
 * native ads at the **screen level** (outside any `LazyColumn`/`LazyVerticalGrid`).
 *
 * ### Why screen-level pool preparation matters for revenue
 * - Native ad views are allocated once at screen level so they survive list item recycling.
 * - Actual ad loads are deferred until the host list calls
 *   [NativeAdPlacerState.loadAdsNearViewport], avoiding creatives that load far away from
 *   the viewport and never receive an impression opportunity.
 * - Lifecycle is tied to the screen, not to individual list items; AppLovin's viewability
 *   timer counts only when the view is on-screen.
 *
 * ### Compose rules
 * [rememberNativeAd] is called exactly [POOL_SIZE] times in fixed order — compliant with
 * the Compose composable call-order invariant. Legacy callers keep [autoLoad] as `true`
 * and use the sequential load chain. Migrated callers pass [autoLoad] as `false`, observe
 * their list viewport, and call [NativeAdPlacerState.loadAdsNearViewport].
 *
 * ### iOS note
 * On iOS each slot gets its own [MANativeAdLoader] and [MANativeAdView], matching the
 * Android pool structure. No shared state between slots.
 *
 * @param adUnitId AppLovin MAX ad unit ID for this native ad placement.
 * @param adPlacement Descriptive placement name used for AppLovin reporting (e.g. `"BrowseGrid"`).
 *   All slots share the same placement so impressions aggregate correctly in the dashboard.
 * @param isDark Whether the app is currently displaying in dark mode. Pass the app-level dark
 *   theme flag (e.g. `TwitchTheme.isDark`) rather than relying on the system setting so that
 *   in-app theme overrides (Light / Dark / Auto) are respected correctly.
 * @param layout Visual native-ad template to use for every slot in this placer.
 * @param fixedPositions Indices in the combined (content + ad) stream where ads appear first.
 *   Defaults to `[3]` — first ad after 3 content items.
 * @param repeatingInterval After the last fixed position, insert an ad every N combined-stream
 *   slots. Must be ≥ 2. Defaults to `5` (i.e., ad at every 5th position after the last fixed).
 * @param maxAdCount Hard cap on total ad slots. Values above [POOL_SIZE] are allowed and
 *   cause the pool to **cycle**: slot `i` maps to `pool[i % POOL_SIZE]`, so the same
 *   [POOL_SIZE] unique creatives are reused across multiple positions in the feed.
 *   Example: `maxAdCount = 100` with `fixedPositions=[2]`, `repeatingInterval=5` produces
 *   7 ad positions ([2,7,12,17,22,27,32]) for a 30-item feed, cycling 4 creatives.
 * @param autoLoad Whether to start the legacy sequential load chain immediately. Pass
 *   `false` for viewport-gated integrations and call
 *   [NativeAdPlacerState.loadAdsNearViewport] from the host list scroll observer.
 * @param onAdLoaded Invoked on the main thread when a slot's ad finishes loading; receives
 *   the 0-based slot index.
 * @param onAdLoadFailed Invoked on the main thread when a slot exhausts all retries; receives
 *   the slot index and an error description.
 * @param onAdLoadFailedWithCode Invoked with a failed load's slot index, MAX error code and description, together with [onAdLoadFailed].
 * @param onImpressionRevenuePaid Receives MAX impression revenue and attribution for every slot.
 * @param onAdLoadAttemptFailed Invoked with the slot index, MAX error code and description on every failed SDK load attempt, retries included.
 * @param onAdLoadStarted Invoked with the slot index right before every SDK load request that slot makes, retries included.
 */
@Composable
fun rememberNativeAdPlacer(
    adUnitId: String,
    adPlacement: String,
    isDark: Boolean,
    layout: NativeAdLayout = NativeAdLayout.Medium,
    fixedPositions: List<Int> = listOf(3),
    repeatingInterval: Int = 5,
    maxAdCount: Int = 10,
    autoLoad: Boolean = true,
    onAdLoaded: (slot: Int) -> Unit = {},
    onAdLoadFailed: (slot: Int, error: String) -> Unit = { _, _ -> },
    onAdLoadFailedWithCode: (slot: Int, code: Int, error: String) -> Unit = { _, _, _ -> },
    onImpressionRevenuePaid: ((MaxImpressionRevenue) -> Unit)? = null,
    onAdLoadStarted: (slot: Int) -> Unit,
    onAdLoadAttemptFailed: (slot: Int, code: Int, error: String) -> Unit = { _, _, _ -> },
): NativeAdPlacerState {
    // Effective pool size: capped so we never allocate more slots than needed.
    val effectiveMax = minOf(maxAdCount, POOL_SIZE)

    // All POOL_SIZE composable calls MUST appear unconditionally and in fixed order to
    // satisfy Compose's call-order invariant. Slots above effectiveMax use no-op states
    // so startup-critical callers can avoid unused native AppLovin view/loader creation.
    //
    // Slots are always prepared at screen level. Legacy callers keep autoLoad=true and use
    // the sequential chain below; migrated callers pass autoLoad=false and drive loading
    // through NativeAdPlacerState.loadAdsNearViewport().
    // Whether slot 0's current attempt was reported as started, so its failure is forwarded even if maxAdCount drops to 0 meanwhile.
    val slot0AttemptReported = remember { BooleanArray(1) }
    val slot0 = rememberNativeAd(
        adUnitId = adUnitId,
        adPlacement = adPlacement,
        isDark = isDark,
        layout = layout,
        autoLoad = autoLoad,
        onAdLoaded = {
            slot0AttemptReported[0] = false
            if (0 < effectiveMax) onAdLoaded(0)
        },
        onAdLoadFailed = { e -> if (0 < effectiveMax) onAdLoadFailed(0, e) },
        onAdLoadFailedWithCode = { code, e -> if (0 < effectiveMax) onAdLoadFailedWithCode(0, code, e) },
        onImpressionRevenuePaid = onImpressionRevenuePaid,
        onAdLoadStarted = {
            if (0 < effectiveMax) {
                slot0AttemptReported[0] = true
                onAdLoadStarted(0)
            }
        },
        onAdLoadAttemptFailed = { code, e ->
            if (slot0AttemptReported[0]) {
                slot0AttemptReported[0] = false
                onAdLoadAttemptFailed(0, code, e)
            }
        },
    )
    val slot1 = if (effectiveMax > 1) {
        rememberNativeAd(
            adUnitId = adUnitId,
            adPlacement = adPlacement,
            isDark = isDark,
            layout = layout,
            autoLoad = false,
            onAdLoaded = { onAdLoaded(1) },
            onAdLoadFailed = { e -> onAdLoadFailed(1, e) },
            onAdLoadFailedWithCode = { code, e -> onAdLoadFailedWithCode(1, code, e) },
            onImpressionRevenuePaid = onImpressionRevenuePaid,
            onAdLoadStarted = { onAdLoadStarted(1) },
            onAdLoadAttemptFailed = { code, e -> onAdLoadAttemptFailed(1, code, e) },
        )
    } else {
        rememberDisabledNativeAd()
    }
    val slot2 = if (effectiveMax > 2) {
        rememberNativeAd(
            adUnitId = adUnitId,
            adPlacement = adPlacement,
            isDark = isDark,
            layout = layout,
            autoLoad = false,
            onAdLoaded = { onAdLoaded(2) },
            onAdLoadFailed = { e -> onAdLoadFailed(2, e) },
            onAdLoadFailedWithCode = { code, e -> onAdLoadFailedWithCode(2, code, e) },
            onImpressionRevenuePaid = onImpressionRevenuePaid,
            onAdLoadStarted = { onAdLoadStarted(2) },
            onAdLoadAttemptFailed = { code, e -> onAdLoadAttemptFailed(2, code, e) },
        )
    } else {
        rememberDisabledNativeAd()
    }
    val slot3 = if (effectiveMax > 3) {
        rememberNativeAd(
            adUnitId = adUnitId,
            adPlacement = adPlacement,
            isDark = isDark,
            layout = layout,
            autoLoad = false,
            onAdLoaded = { onAdLoaded(3) },
            onAdLoadFailed = { e -> onAdLoadFailed(3, e) },
            onAdLoadFailedWithCode = { code, e -> onAdLoadFailedWithCode(3, code, e) },
            onImpressionRevenuePaid = onImpressionRevenuePaid,
            onAdLoadStarted = { onAdLoadStarted(3) },
            onAdLoadAttemptFailed = { code, e -> onAdLoadAttemptFailed(3, code, e) },
        )
    } else {
        rememberDisabledNativeAd()
    }

    // Backward-compatible sequential load chain for screens that have not migrated to
    // viewport-gated loading yet. New integrations should pass autoLoad=false and call
    // NativeAdPlacerState.loadAdsNearViewport() from their list scroll observer.
    LaunchedEffect(adUnitId, adPlacement, layout, autoLoad) {
        if (!autoLoad) return@LaunchedEffect
        if (effectiveMax > 1) {
            snapshotFlow { slot0.isAdReady || slot0.hasFailed }.first { it }
            slot1.startLoad()
        }
        if (effectiveMax > 2) {
            snapshotFlow { slot1.isAdReady || slot1.hasFailed }.first { it }
            slot2.startLoad()
        }
        if (effectiveMax > 3) {
            snapshotFlow { slot2.isAdReady || slot2.hasFailed }.first { it }
            slot3.startLoad()
        }
    }

    // Build the pool list once. Invalidates only when adUnitId or adPlacement changes,
    // which also invalidates each rememberNativeAd's internal remember blocks — so the
    // pool always references the current NativeAdState instances.
    val pool = remember(adUnitId, adPlacement, layout, effectiveMax) {
        listOf(slot0, slot1, slot2, slot3).take(effectiveMax)
    }

    // NativeAdPlacerState is cheap to recreate and only rebuilt when position parameters
    // or the pool identity changes.
    //
    // Pass the raw maxAdCount (not effectiveMax) so adIndices can contain more entries than
    // POOL_SIZE when cycling is desired. The pool only has POOL_SIZE unique creatives, but
    // adStateAt() uses `slot % adPool.size` to cycle them across multiple positions, allowing
    // e.g. 7 ad slots with 4 unique creatives in a 30-item feed.
    //
    // Crash safety: Lazy layouts should call readyLayoutSnapshot() once before their
    // items block and use that snapshot for count, keys, content types, and item bodies.
    // This prevents key/body mapping races when a native ad becomes ready mid-pass.
    return remember(adUnitId, adPlacement, layout, fixedPositions, repeatingInterval, maxAdCount, pool) {
        NativeAdPlacerState(
            adPool = pool,
            fixedPositions = fixedPositions,
            repeatingInterval = repeatingInterval,
            maxAdCount = maxAdCount,
        )
    }
}

/**
 * Entry point that predates the analytics hooks; forwards to the overload that takes them, with no-op callbacks.
 */
@Composable
fun rememberNativeAdPlacer(
    adUnitId: String,
    adPlacement: String,
    isDark: Boolean,
    layout: NativeAdLayout = NativeAdLayout.Medium,
    fixedPositions: List<Int> = listOf(3),
    repeatingInterval: Int = 5,
    maxAdCount: Int = 10,
    autoLoad: Boolean = true,
    onAdLoaded: (slot: Int) -> Unit = {},
    onAdLoadFailed: (slot: Int, error: String) -> Unit = { _, _ -> },
): NativeAdPlacerState = rememberNativeAdPlacer(
        adUnitId = adUnitId,
        adPlacement = adPlacement,
        isDark = isDark,
        layout = layout,
        fixedPositions = fixedPositions,
        repeatingInterval = repeatingInterval,
        maxAdCount = maxAdCount,
        autoLoad = autoLoad,
        onAdLoaded = onAdLoaded,
        onAdLoadFailed = onAdLoadFailed,
        onAdLoadStarted = {},
    )
