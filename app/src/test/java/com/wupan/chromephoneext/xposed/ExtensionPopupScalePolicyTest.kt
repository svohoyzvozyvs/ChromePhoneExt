package com.wupan.chromephoneext.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionPopupScalePolicyTest {

    @Test
    fun computesAvailableWidthDpEdgeToEdge() {
        // 1440px @ 4.0 density = 360dp with 0dp default margin
        assertEquals(360.0, ExtensionPopupScalePolicy.computeAvailableWidthDp(1440, 4.0f), 0.001)
        assertEquals(356.0, ExtensionPopupScalePolicy.computeAvailableWidthDp(1440, 4.0f, 4), 0.001)
        assertEquals(0.0, ExtensionPopupScalePolicy.computeAvailableWidthDp(0, 4.0f), 0.001)
        assertEquals(0.0, ExtensionPopupScalePolicy.computeAvailableWidthDp(1440, 0f), 0.001)
    }

    @Test
    fun zoomLevelConversionIsInvertible() {
        listOf(0.5, 0.75, 0.85, 1.0, 1.2, 1.5).forEach { scale ->
            val level = ExtensionPopupScalePolicy.scaleToZoomLevel(scale)
            val roundTrip = ExtensionPopupScalePolicy.zoomLevelToScale(level)
            assertEquals(scale, roundTrip, 1e-6)
        }
        assertEquals(0.0, ExtensionPopupScalePolicy.scaleToZoomLevel(1.0), 1e-9)
        assertEquals(1.0, ExtensionPopupScalePolicy.scaleToZoomLevel(1.2), 1e-6)
    }

    @Test
    fun fitWidthModeScalesBothNarrowAndWidePopupsToScreenWidth() {
        // Narrow popup: Global Speed 300dp on 360dp phone -> 1.2x (fills 360dp)
        val narrowTarget = ExtensionPopupScalePolicy.computeTargetScale(
            reportedWidthDip = 300,
            currentAppliedScale = 1.0,
            availableWidthDp = 360.0,
            maxScalePercent = ModuleConfig.POPUP_SCALE_FIT_WIDTH,
        )
        assertEquals(1.2, narrowTarget, 0.0001)
        assertEquals(360, ExtensionPopupScalePolicy.predictScaledDip(300, 1.0, narrowTarget))
        assertEquals(408, ExtensionPopupScalePolicy.predictScaledDip(340, 1.0, narrowTarget))

        // Follow-up resize after zooming to 1.2x converges with no further adjustment
        val narrowFollowUp = ExtensionPopupScalePolicy.computeTargetScale(
            reportedWidthDip = 360,
            currentAppliedScale = narrowTarget,
            availableWidthDp = 360.0,
            maxScalePercent = ModuleConfig.POPUP_SCALE_FIT_WIDTH,
        )
        assertEquals(narrowTarget, narrowFollowUp, 0.005)
        assertFalse(ExtensionPopupScalePolicy.shouldApplyScaleChange(narrowTarget, narrowFollowUp, adjustmentCount = 1))

        // Wide popup: Bitwarden 480dp on 360dp phone -> 0.75x (fills 360dp)
        val wideTarget = ExtensionPopupScalePolicy.computeTargetScale(
            reportedWidthDip = 480,
            currentAppliedScale = 1.0,
            availableWidthDp = 360.0,
            maxScalePercent = ModuleConfig.POPUP_SCALE_FIT_WIDTH,
        )
        assertEquals(0.75, wideTarget, 0.0001)
        assertEquals(360, ExtensionPopupScalePolicy.predictScaledDip(480, 1.0, wideTarget))
        assertEquals(450, ExtensionPopupScalePolicy.predictScaledDip(600, 1.0, wideTarget))
    }

    @Test
    fun fitWidthModeGuardsAgainstTinyPlaceholdersAndExtremeZoom() {
        // Initial 25x25dp Chromium placeholder must not be blown up
        assertEquals(
            1.0,
            ExtensionPopupScalePolicy.computeTargetScale(
                reportedWidthDip = 25,
                currentAppliedScale = 1.0,
                availableWidthDp = 360.0,
                maxScalePercent = ModuleConfig.POPUP_SCALE_FIT_WIDTH,
            ),
            0.0001,
        )

        // Very narrow 150dp popup clamps at 1.5x upper bound
        assertEquals(
            ModuleConfig.POPUP_MAX_FIT_UP_SCALE,
            ExtensionPopupScalePolicy.computeTargetScale(
                reportedWidthDip = 150,
                currentAppliedScale = 1.0,
                availableWidthDp = 360.0,
                maxScalePercent = ModuleConfig.POPUP_SCALE_FIT_WIDTH,
            ),
            0.0001,
        )

        // Chromium max desktop popup width (800dp, e.g. Ctool) on 360dp phone scales to 0.45x
        assertEquals(
            0.45,
            ExtensionPopupScalePolicy.computeTargetScale(
                reportedWidthDip = 800,
                currentAppliedScale = 1.0,
                availableWidthDp = 360.0,
                maxScalePercent = ModuleConfig.POPUP_SCALE_FIT_WIDTH,
            ),
            0.0001,
        )

        // Pathologically wide 2000dp popup clamps at Blink's 0.25x minimum zoom floor
        assertEquals(
            ModuleConfig.POPUP_MIN_AUTO_SCALE,
            ExtensionPopupScalePolicy.computeTargetScale(
                reportedWidthDip = 2000,
                currentAppliedScale = 1.0,
                availableWidthDp = 360.0,
                maxScalePercent = ModuleConfig.POPUP_SCALE_FIT_WIDTH,
            ),
            0.0001,
        )
    }

    @Test
    fun shrinkOnlyAndCappedModesBehaveAsConfigured() {
        // Shrink-only (100%): narrow popup stays at 1.0, wide popup shrinks
        assertEquals(
            1.0,
            ExtensionPopupScalePolicy.computeTargetScale(
                reportedWidthDip = 300,
                currentAppliedScale = 1.0,
                availableWidthDp = 360.0,
                maxScalePercent = 100,
            ),
            0.0001,
        )
        assertEquals(
            0.75,
            ExtensionPopupScalePolicy.computeTargetScale(
                reportedWidthDip = 480,
                currentAppliedScale = 1.0,
                availableWidthDp = 360.0,
                maxScalePercent = 100,
            ),
            0.0001,
        )

        // Capped (85%): narrow popup caps at 0.85
        assertEquals(
            0.85,
            ExtensionPopupScalePolicy.computeTargetScale(
                reportedWidthDip = 300,
                currentAppliedScale = 1.0,
                availableWidthDp = 360.0,
                maxScalePercent = 85,
            ),
            0.0001,
        )
    }

    @Test
    fun enforcesMaxAdjustmentsGuard() {
        assertTrue(ExtensionPopupScalePolicy.shouldApplyScaleChange(1.0, 0.8, adjustmentCount = 0))
        assertFalse(ExtensionPopupScalePolicy.shouldApplyScaleChange(1.0, 0.99, adjustmentCount = 0))
        assertFalse(
            ExtensionPopupScalePolicy.shouldApplyScaleChange(
                1.0,
                0.7,
                adjustmentCount = ModuleConfig.POPUP_MAX_ZOOM_ADJUSTMENTS,
            ),
        )
    }
}
