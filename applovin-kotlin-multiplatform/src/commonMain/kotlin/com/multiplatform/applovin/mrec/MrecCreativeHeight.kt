package com.multiplatform.applovin.mrec

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal const val DEFAULT_MREC_HEIGHT_DP = 250

internal fun mrecCreativeHeight(reportedHeight: Double?): Dp =
    reportedHeight?.toFloat()?.takeIf { it.isFinite() && it > 0f }?.dp ?: DEFAULT_MREC_HEIGHT_DP.dp
