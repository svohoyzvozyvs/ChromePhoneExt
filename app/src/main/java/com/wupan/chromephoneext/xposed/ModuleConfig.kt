package com.wupan.chromephoneext.xposed

object ModuleConfig {
    const val LOG_TAG = "ChromePhoneExt"
    const val MIN_LIBXPOSED_API_VERSION = 102

    const val HOOK_ID_PREFIX = "chromephoneext"
    const val HOOK_KEY_RESOURCES_GET_INTEGER = "min_screen_width_bucket"
    const val HOOK_KEY_TOOLBAR_TABLET_ON_MEASURE = "toolbar_tablet_on_measure"
    const val HOOK_KEY_VIEW_ADD_LAYOUT_CHANGE_LISTENER = "view_add_layout_change_listener"
    const val HOOK_KEY_ADAPTIVE_BEHAVIOR_PREFIX = "adaptive_toolbar_behavior"
    const val HOOK_KEY_NEW_TAB_CONFIG_CHANGED = "optional_new_tab_config_changed"
    const val HOOK_KEY_POPUP_AUTO_RESIZE = "extension_popup_auto_resize"
    const val HOOK_KEY_POPUP_ON_LOADED = "extension_popup_on_loaded"
    const val HOOK_KEY_POPUP_ON_CLOSE = "extension_popup_on_close"
    const val HOOK_KEY_POPUP_DESTROY = "extension_popup_destroy"

    const val REMOTE_PREFS_GROUP = "chrome_phone_ext_prefs"
    const val KEY_ENABLED = "tablet_toolbar_enabled"
    const val KEY_MIN_BUCKET = "min_screen_width_bucket_value"
    const val KEY_PHONE_NATIVE_TOOLBAR = "phone_native_toolbar_enabled"
    const val KEY_POPUP_AUTO_SCALE = "extension_popup_auto_scale_enabled"
    const val KEY_POPUP_MAX_SCALE_PERCENT = "extension_popup_max_scale_percent"

    const val DEFAULT_ENABLED = true
    const val DEFAULT_MIN_BUCKET = 2
    const val MAX_MIN_BUCKET = 3
    const val DEFAULT_PHONE_NATIVE_TOOLBAR = true
    const val DEFAULT_POPUP_AUTO_SCALE = true
    const val POPUP_SCALE_FIT_WIDTH = 0
    const val DEFAULT_POPUP_MAX_SCALE_PERCENT = POPUP_SCALE_FIT_WIDTH
    const val MIN_POPUP_SCALE_PERCENT = 50
    const val MAX_POPUP_SCALE_PERCENT = 100
    val POPUP_SCALE_PRESETS: List<Int> = listOf(POPUP_SCALE_FIT_WIDTH, 100, 90, 85, 80)

    const val NARROW_TOOLBAR_THRESHOLD_DP = 600
    const val PHONE_MIN_LOCATION_BAR_WIDTH_DP = 120
    const val POPUP_HORIZONTAL_MARGIN_DP = 0
    const val POPUP_MIN_AUTO_SCALE = 0.25
    const val POPUP_MAX_FIT_UP_SCALE = 1.50
    const val POPUP_MIN_WIDTH_FOR_SCALE_UP_DP = 100.0
    const val POPUP_SCALE_EPSILON = 0.02
    const val POPUP_MAX_ZOOM_ADJUSTMENTS = 6
    const val CHROMIUM_ZOOM_BASE = 1.2

    // Persisted UMA enum value from Chromium's adaptive_toolbar_enums.h (kNewTab = 2).
    const val ADAPTIVE_VARIANT_NEW_TAB = 2

    const val DEVICE_FORM_FACTOR_CLASS = "org.chromium.ui.base.DeviceFormFactor"
    const val TOOLBAR_TABLET_CLASS = "org.chromium.chrome.browser.toolbar.top.ToolbarTablet"
    const val TOOLBAR_CONTROL_CONTAINER_CLASS =
        "org.chromium.chrome.browser.toolbar.top.ToolbarControlContainer"
    const val HOME_BUTTON_CLASS = "org.chromium.chrome.browser.toolbar.home_button.HomeButton"
    const val LOCATION_BAR_TABLET_CLASS = "org.chromium.chrome.browser.omnibox.LocationBarTablet"
    const val TAB_SWITCHER_BUTTON_CLASS =
        "org.chromium.chrome.browser.toolbar.top.ToggleTabStackButton"
    const val MENU_BUTTON_CLASS = "org.chromium.chrome.browser.toolbar.menu_button.MenuButton"
    const val EXTENSION_ACTION_POPUP_CONTENTS_CLASS =
        "org.chromium.chrome.browser.ui.extensions.ExtensionActionPopupContents"
    const val HOST_ZOOM_MAP_IMPL_CLASS = "org.chromium.content.browser.HostZoomMapImpl"
    const val WEB_CONTENTS_CLASS = "org.chromium.content_public.browser.WebContents"
    const val RENDER_FRAME_HOST_CLASS = "org.chromium.content_public.browser.RenderFrameHost"
    const val JAVA_SCRIPT_CALLBACK_CLASS = "org.chromium.content_public.browser.JavaScriptCallback"
    const val UNOBFUSCATED_BUCKET_RES_NAME = "min_screen_width_bucket"

    val DEFAULT_SCOPE_PACKAGES: List<String> = listOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
    )

    fun clampBucketValue(value: Int): Int = value.coerceIn(DEFAULT_MIN_BUCKET, MAX_MIN_BUCKET)

    fun clampPopupMaxScalePercent(value: Int): Int {
        if (value == POPUP_SCALE_FIT_WIDTH) return POPUP_SCALE_FIT_WIDTH
        return value.coerceIn(MIN_POPUP_SCALE_PERCENT, MAX_POPUP_SCALE_PERCENT)
    }

    fun isMainBrowserProcess(processName: String): Boolean {
        val trimmed = processName.trim()
        return trimmed.isEmpty() || !trimmed.contains(':')
    }

    fun isAppResourceNamespace(resId: Int): Boolean {
        val packageId = resId ushr 24
        return packageId >= 0x7e
    }
}

/**
 * Pure decision function for Approach A (`min_screen_width_bucket` override),
 * kept framework-free so it can be unit-tested on JVM.
 */
object BucketOverridePolicy {
    fun resolveReturnedBucket(
        enabled: Boolean,
        requestedResId: Int,
        targetResId: Int,
        originalValue: Int,
        minBucket: Int = ModuleConfig.DEFAULT_MIN_BUCKET,
        resourcePackageMatches: Boolean = true,
        suppressOverride: Boolean = false,
    ): Int {
        if (!enabled || suppressOverride) return originalValue
        if (targetResId == 0 || requestedResId != targetResId) return originalValue
        if (!resourcePackageMatches) return originalValue
        val effectiveMin = ModuleConfig.clampBucketValue(minBucket)
        return if (originalValue < effectiveMin) effectiveMin else originalValue
    }
}

enum class ConsumerSlotAction {
    KEEP,
    CAP_LOCATION_BAR_MIN,
    PASS_ZERO_KEEP_RESULT,
    SUPPRESS,
}

/**
 * Pure structural description of a `ToolbarWidthConsumer` slot on `ToolbarTablet`,
 * allowing deterministic classification and JVM unit testing without Android dependencies.
 */
data class ConsumerSlotDescriptor(
    val index: Int,
    val holdsToolbarLayout: Boolean = false,
    val referencesHomeButton: Boolean = false,
    val referencesTabSwitcher: Boolean = false,
    val referencesMenuButton: Boolean = false,
    val isSimpleToolbarTabletInner: Boolean = false,
    val isExtensionsCoordinatorInner: Boolean = false,
    val booleanFieldCount: Int = 0,
)

/**
 * Pure policy for phone-native `ToolbarTablet` layout (`[Home] [URL] [+] [Tabs] [Menu]`).
 */
object PhoneToolbarPolicy {
    fun isNarrowPhoneWidth(
        widthDp: Float,
        thresholdDp: Int = ModuleConfig.NARROW_TOOLBAR_THRESHOLD_DP,
    ): Boolean = widthDp > 0f && widthDp < thresholdDp.toFloat()

    fun computeCappedLocationBarWidthPx(
        availableWidthPx: Int,
        density: Float,
        minLocationBarWidthDp: Int = ModuleConfig.PHONE_MIN_LOCATION_BAR_WIDTH_DP,
    ): Int {
        if (availableWidthPx <= 0) return 0
        if (density <= 0f) return availableWidthPx
        val capPx = (minLocationBarWidthDp * density).toInt().coerceAtLeast(0)
        return minOf(availableWidthPx, capPx)
    }

    /**
     * Classifies each `ToolbarTablet.mToolbarWidthConsumers` slot using structural anchors rather
     * than hardcoded enum ordinals so it stays resilient across Chrome releases and R8 obfuscation.
     */
    fun classifyConsumerSlots(
        descriptors: List<ConsumerSlotDescriptor>,
    ): Map<Int, ConsumerSlotAction> {
        val sorted = descriptors.sortedBy { it.index }
        val result = linkedMapOf<Int, ConsumerSlotAction>()

        // Simple non-static ToolbarTablet inner consumers in declaration/array order:
        // 1st = LocationBarMinWidthConsumer (index 4),
        // 2nd = OptionalButtonToolbarWidthConsumer (index 12),
        // 3rd+ = Glic / AiOverlayMic / Ttc (indices 22+).
        val tabletInnerIndices = sorted
            .filter { it.isSimpleToolbarTabletInner && !it.holdsToolbarLayout }
            .map { it.index }
        val locationBarMinIndex = tabletInnerIndices.getOrNull(0)
        val optionalButtonIndex = tabletInnerIndices.getOrNull(1)

        // ExtensionsToolbarCoordinatorImpl inner consumers:
        // - MenuButtonWidthConsumer has 0 boolean fields (reads outer mCanShowMenuIcon).
        // - PoppedOutActionWidthConsumer is the lowest-index extension consumer (index 14).
        // - ActionListWidthConsumer sits right after MenuButtonWidthConsumer (index 16) and must
        //   still be invoked with width=0 so popped-out actions render while pinned icons hide.
        // - RequestAccessButtonWidthConsumer (index 21) is suppressed on narrow screens.
        val extensionSlots = sorted.filter { it.isExtensionsCoordinatorInner }
        val menuButtonExtSlot = extensionSlots.firstOrNull { it.booleanFieldCount == 0 }
        val poppedActionExtIndex = extensionSlots
            .firstOrNull { it.index != menuButtonExtSlot?.index }
            ?.index
        val actionListExtIndex = extensionSlots
            .firstOrNull { slot ->
                slot.index != menuButtonExtSlot?.index &&
                    slot.index != poppedActionExtIndex &&
                    (menuButtonExtSlot == null || slot.index > menuButtonExtSlot.index)
            }
            ?.index

        for (slot in sorted) {
            val action = when {
                slot.holdsToolbarLayout -> ConsumerSlotAction.KEEP
                slot.referencesHomeButton -> ConsumerSlotAction.KEEP
                slot.referencesTabSwitcher -> ConsumerSlotAction.KEEP
                slot.referencesMenuButton -> ConsumerSlotAction.KEEP
                slot.index == locationBarMinIndex -> ConsumerSlotAction.CAP_LOCATION_BAR_MIN
                slot.index == optionalButtonIndex -> ConsumerSlotAction.KEEP
                slot.index == poppedActionExtIndex -> ConsumerSlotAction.KEEP
                slot.index == menuButtonExtSlot?.index -> ConsumerSlotAction.PASS_ZERO_KEEP_RESULT
                slot.index == actionListExtIndex -> ConsumerSlotAction.PASS_ZERO_KEEP_RESULT
                else -> ConsumerSlotAction.SUPPRESS
            }
            result[slot.index] = action
        }
        return result
    }
}

/**
 * Pure scaling math and anti-oscillation policy for desktop Chrome extension popups on
 * narrow phone screens, kept framework-free for JVM unit testing.
 */
object ExtensionPopupScalePolicy {
    private val LN_ZOOM_BASE = kotlin.math.ln(ModuleConfig.CHROMIUM_ZOOM_BASE)

    fun computeAvailableWidthDp(
        decorWidthPx: Int,
        density: Float,
        horizontalMarginDp: Int = ModuleConfig.POPUP_HORIZONTAL_MARGIN_DP,
    ): Double {
        if (decorWidthPx <= 0 || density <= 0f) return 0.0
        val decorWidthDp = decorWidthPx / density.toDouble()
        return (decorWidthDp - horizontalMarginDp.coerceAtLeast(0)).coerceAtLeast(1.0)
    }

    fun scaleToZoomLevel(scale: Double): Double {
        val clamped = scale.coerceIn(ModuleConfig.POPUP_MIN_AUTO_SCALE, 2.0)
        return kotlin.math.ln(clamped) / LN_ZOOM_BASE
    }

    fun zoomLevelToScale(zoomLevel: Double): Double {
        return Math.pow(ModuleConfig.CHROMIUM_ZOOM_BASE, zoomLevel)
    }

    fun computeTargetScale(
        reportedWidthDip: Int,
        currentAppliedScale: Double,
        availableWidthDp: Double,
        maxScalePercent: Int = ModuleConfig.DEFAULT_POPUP_MAX_SCALE_PERCENT,
        minScale: Double = ModuleConfig.POPUP_MIN_AUTO_SCALE,
        maxFitUpScale: Double = ModuleConfig.POPUP_MAX_FIT_UP_SCALE,
        minWidthForScaleUpDp: Double = ModuleConfig.POPUP_MIN_WIDTH_FOR_SCALE_UP_DP,
    ): Double {
        val clampedSetting = ModuleConfig.clampPopupMaxScalePercent(maxScalePercent)
        val safeMin = minScale.coerceIn(0.25, 1.0)
        val safeMaxFitUp = maxFitUpScale.coerceIn(1.0, 2.0)

        if (clampedSetting == ModuleConfig.POPUP_SCALE_FIT_WIDTH) {
            if (reportedWidthDip <= 0 || availableWidthDp <= 0.0) return 1.0
            val safeCurrentScale = currentAppliedScale.coerceIn(safeMin, safeMaxFitUp)
            val estimatedCssWidth = reportedWidthDip / safeCurrentScale
            if (estimatedCssWidth < minWidthForScaleUpDp) {
                // Skip scaling up tiny initial placeholders (e.g. Chromium's 25x25dp bootstrap size).
                return 1.0
            }
            return (availableWidthDp / estimatedCssWidth).coerceIn(safeMin, safeMaxFitUp)
        }

        val maxScale = clampedSetting / 100.0
        val effectiveMin = minOf(safeMin, maxScale)
        if (reportedWidthDip <= 0 || availableWidthDp <= 0.0) return maxScale

        val safeCurrentScale = currentAppliedScale.coerceIn(effectiveMin, 2.0)
        val estimatedCssWidth = reportedWidthDip / safeCurrentScale
        val fitScale = if (estimatedCssWidth > availableWidthDp) {
            availableWidthDp / estimatedCssWidth
        } else {
            1.0
        }
        return minOf(fitScale, maxScale).coerceIn(effectiveMin, maxScale)
    }

    fun shouldApplyScaleChange(
        currentScale: Double,
        targetScale: Double,
        adjustmentCount: Int,
        maxAdjustments: Int = ModuleConfig.POPUP_MAX_ZOOM_ADJUSTMENTS,
        epsilon: Double = ModuleConfig.POPUP_SCALE_EPSILON,
    ): Boolean {
        if (adjustmentCount >= maxAdjustments) return false
        return kotlin.math.abs(targetScale - currentScale) >= epsilon
    }

    fun predictScaledDip(
        reportedDip: Int,
        currentScale: Double,
        targetScale: Double,
    ): Int {
        if (reportedDip <= 0 || currentScale <= 0.0 || targetScale <= 0.0) return reportedDip
        return kotlin.math.ceil(reportedDip * (targetScale / currentScale)).toInt().coerceAtLeast(1)
    }
}
