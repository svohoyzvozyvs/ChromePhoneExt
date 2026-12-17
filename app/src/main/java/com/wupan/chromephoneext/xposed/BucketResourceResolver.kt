package com.wupan.chromephoneext.xposed

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Dynamically discovers Chrome's `min_screen_width_bucket` integer resource ID without hardcoding
 * version-specific R.integer constants.
 *
 * Chrome obfuscates `resources.arsc` entry names (`_0_resource_name_obfuscated_res_0x7f0c007d`),
 * but retains `org.chromium.ui.base.DeviceFormFactor` with static helpers whose first
 * `Resources.getInteger(int)` call reads `min_screen_width_bucket`.
 *
 * By invoking the `(Context) -> int` (or `(Context) -> boolean`) static helper with a minimal
 * [ProbeContext] while our `Resources.getInteger(int)` hook is active and marked as probing on the
 * current thread, we capture the exact resource ID cleanly across any Chrome release or channel.
 */
internal object BucketResourceResolver {

    data class ProbeState(
        var active: Boolean = false,
        var capturedResId: Int = 0,
    )

    private class ProbeContext(private val resources: Resources) : ContextWrapper(null) {
        override fun getResources(): Resources = resources
    }

    fun probeViaDeviceFormFactor(
        classLoader: ClassLoader,
        probeState: ThreadLocal<ProbeState>,
        probeResources: Resources = Resources.getSystem(),
    ): Int {
        val formFactorClass = runCatching {
            Class.forName(ModuleConfig.DEVICE_FORM_FACTOR_CLASS, false, classLoader)
        }.getOrNull() ?: return 0

        val candidateMethods = selectProbeMethods(formFactorClass)
        if (candidateMethods.isEmpty()) return 0

        val probeContext = ProbeContext(probeResources)
        for (method in candidateMethods) {
            val state = probeState.get() ?: ProbeState().also { probeState.set(it) }
            state.active = true
            state.capturedResId = 0
            try {
                method.isAccessible = true
                method.invoke(null, probeContext)
            } catch (_: Throwable) {
                // Ignore downstream failures after getInteger(id) was captured.
            } finally {
                state.active = false
            }
            if (state.capturedResId != 0) {
                return state.capturedResId
            }
        }
        return 0
    }

    /**
     * Fallback for unobfuscated Chromium builds where `min_screen_width_bucket` keeps its name.
     */
    fun resolveByResourceName(resources: Resources, packageName: String): Int {
        if (packageName.isBlank()) return 0
        return runCatching {
            @Suppress("DiscouragedApi")
            resources.getIdentifier(
                ModuleConfig.UNOBFUSCATED_BUCKET_RES_NAME,
                "integer",
                packageName,
            )
        }.getOrDefault(0)
    }

    internal fun selectProbeMethods(formFactorClass: Class<*>): List<Method> {
        val contextMethods = formFactorClass.declaredMethods.filter { method ->
            Modifier.isStatic(method.modifiers) &&
                method.parameterTypes.size == 1 &&
                method.parameterTypes[0] == Context::class.java
        }
        val intReturning = contextMethods.filter { it.returnType == Int::class.javaPrimitiveType }
        val boolReturning = contextMethods.filter { it.returnType == Boolean::class.javaPrimitiveType }
        return intReturning + boolReturning
    }
}
