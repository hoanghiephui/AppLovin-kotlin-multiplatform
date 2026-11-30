package com.multiplatform.applovin.mrec

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

class MrecCreativeHeightTest {
    @Test
    fun usesTheHeightReportedByMax() {
        assertEquals(180.dp, mrecCreativeHeight(180.0))
        assertEquals(217.5.dp, mrecCreativeHeight(217.5))
    }

    @Test
    fun fallsBackToStandardMrecHeightWhenMaxHasNoValidHeight() {
        for (height in listOf(null, 0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals(250.dp, mrecCreativeHeight(height))
        }
    }
}
