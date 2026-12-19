package com.wupan.chromephoneext.xposed

import com.wupan.chromephoneext.service.ScopePlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BucketOverridePolicyTest {

    private val bucketResId = 0x7f0c007d

    @Test
    fun upgradesPhoneBucketToTabletBucket() {
        val result = BucketOverridePolicy.resolveReturnedBucket(
            enabled = true,
            requestedResId = bucketResId,
            targetResId = bucketResId,
            originalValue = 1,
        )
        assertEquals(2, result)
    }

    @Test
    fun preservesLargerBucketOnWideScreens() {
        val result = BucketOverridePolicy.resolveReturnedBucket(
            enabled = true,
            requestedResId = bucketResId,
            targetResId = bucketResId,
            originalValue = 3,
            minBucket = 2,
        )
        assertEquals(3, result)
    }

    @Test
    fun passesThroughWhenDisabledOrOtherResourceOrForeignPackage() {
        assertEquals(
            1,
            BucketOverridePolicy.resolveReturnedBucket(
                enabled = false,
                requestedResId = bucketResId,
                targetResId = bucketResId,
                originalValue = 1,
            ),
        )
        assertEquals(
            1,
            BucketOverridePolicy.resolveReturnedBucket(
                enabled = true,
                requestedResId = 0x7f0c0001,
                targetResId = bucketResId,
                originalValue = 1,
            ),
        )
        assertEquals(
            1,
            BucketOverridePolicy.resolveReturnedBucket(
                enabled = true,
                requestedResId = bucketResId,
                targetResId = bucketResId,
                originalValue = 1,
                resourcePackageMatches = false,
            ),
        )
        assertEquals(
            1,
            BucketOverridePolicy.resolveReturnedBucket(
                enabled = true,
                requestedResId = bucketResId,
                targetResId = bucketResId,
                originalValue = 1,
                suppressOverride = true,
            ),
        )
    }

    @Test
    fun browserProcessAndNamespaceFiltersWorkAsExpected() {
        assertTrue(ModuleConfig.isMainBrowserProcess("com.android.chrome"))
        assertTrue(ModuleConfig.isMainBrowserProcess(""))
        assertFalse(ModuleConfig.isMainBrowserProcess("com.android.chrome:sandboxed_process0:org.chromium.content.app.SandboxedProcessService0:0"))
        assertFalse(ModuleConfig.isMainBrowserProcess("com.android.chrome:privileged_process0"))

        assertTrue(ModuleConfig.isAppResourceNamespace(0x7f0c007d))
        assertTrue(ModuleConfig.isAppResourceNamespace(0x7e0c0001))
        assertFalse(ModuleConfig.isAppResourceNamespace(0x010e0001))
    }

    @Test
    fun scopePlannerComputesOnlyMissingPackages() {
        val missing = ScopePlanner.missingTargets(
            granted = listOf("com.android.chrome"),
            wanted = listOf("com.android.chrome", "com.chrome.beta", "com.chrome.beta", " "),
        )
        assertEquals(listOf("com.chrome.beta"), missing)
    }
}
