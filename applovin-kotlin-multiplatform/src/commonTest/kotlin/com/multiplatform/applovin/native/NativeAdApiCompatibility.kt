package com.multiplatform.applovin.native

import androidx.compose.runtime.Composable

// Compile-only coverage: running these composables would create SDK ad state.
@Suppress("unused")
@Composable
private fun nativeAdCallbackOverloads() {
    rememberNativeAd("unit", "placement", false) {}
    rememberNativeAd("unit", "placement", false, NativeAdLayout.Medium) { _ -> }
    rememberNativeAd("unit", "placement", false, onAdLoadStarted = {}) { _ -> }
}
