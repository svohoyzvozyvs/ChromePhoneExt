package com.wupan.chromephoneext.xposed

object ModuleConfig {
    const val LOG_TAG = "ChromePhoneExt"
    const val MIN_LIBXPOSED_API_VERSION = 102

    const val HOOK_ID_PREFIX = "chromephoneext"
    const val HOOK_KEY_RESOURCES_GET_INTEGER = "min_screen_width_bucket"

    const val REMOTE_PREFS_GROUP = "chrome_phone_ext_prefs"
    const val KEY_ENABLED = "tablet_toolbar_enabled"
    const val KEY_MIN_BUCKET = "min_screen_width_bucket_value"

    const val DEFAULT_ENABLED = true
    const val DEFAULT_MIN_BUCKET = 2
    const val MAX_MIN_BUCKET = 3

    const val DEVICE_FORM_FACTOR_CLASS = "org.chromium.ui.base.DeviceFormFactor"
    const val UNOBFUSCATED_BUCKET_RES_NAME = "min_screen_width_bucket"

    val DEFAULT_SCOPE_PACKAGES: List<String> = listOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
    )

    fun clampBucketValue(value: Int): Int = value.coerceIn(DEFAULT_MIN_BUCKET, MAX_MIN_BUCKET)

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
    ): Int {
        if (!enabled) return originalValue
        if (targetResId == 0 || requestedResId != targetResId) return originalValue
        if (!resourcePackageMatches) return originalValue
        val effectiveMin = ModuleConfig.clampBucketValue(minBucket)
        return if (originalValue < effectiveMin) effectiveMin else originalValue
    }
}
