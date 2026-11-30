package com.multiplatform.applovin.utils

/** Impression-level values reported by the MAX revenue listener. Revenue is in USD. */
data class MaxImpressionRevenue(
    val placement: String?,
    val networkName: String?,
    val revenueUsd: Double,
    val precision: String?,
)
