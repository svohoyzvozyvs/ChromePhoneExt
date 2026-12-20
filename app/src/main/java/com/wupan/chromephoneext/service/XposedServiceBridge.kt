package com.wupan.chromephoneext.service

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.wupan.chromephoneext.xposed.ModuleConfig
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.HotReloadResult
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

data class FrameworkInfo(
    val apiVersion: Int,
    val name: String,
    val version: String,
    val versionCode: Long,
) {
    companion object {
        val UNKNOWN = FrameworkInfo(
            apiVersion = -1,
            name = "unknown",
            version = "unknown",
            versionCode = -1L,
        )
    }
}

sealed interface ServiceState {
    data object Waiting : ServiceState
    data class Bound(val service: XposedService, val framework: FrameworkInfo) : ServiceState
    data object Retracted : ServiceState
}

sealed interface ScopeRequestResult {
    data class AlreadyGranted(val requested: List<String>) : ScopeRequestResult
    data class Approved(val approved: List<String>) : ScopeRequestResult
    data class Rejected(val message: String) : ScopeRequestResult
    data object NotReady : ScopeRequestResult
    data class Failed(val cause: Throwable) : ScopeRequestResult
}

object ScopePlanner {
    fun missingTargets(granted: Collection<String>, wanted: Collection<String>): List<String> {
        val grantedSet = granted.toSet()
        return wanted.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it !in grantedSet }
            .distinct()
            .toList()
    }
}

/**
 * Single owner of the libxposed API 102 service listener, modeled on xinyi-relay's
 * `XposedServiceBridge` + `ScopeRequester`.
 */
object XposedServiceBridge {

    private val registered = AtomicBoolean(false)
    private val listeners = CopyOnWriteArraySet<(ServiceState) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var state: ServiceState = ServiceState.Waiting
        private set

    val currentService: XposedService?
        get() = (state as? ServiceState.Bound)?.service

    private val serviceListener = object : XposedServiceHelper.OnServiceListener {
        override fun onServiceBind(service: XposedService) {
            val info = readFrameworkInfo(service)
            updateState(ServiceState.Bound(service, info))
        }

        override fun onServiceDied(service: XposedService) {
            val current = state
            if (current is ServiceState.Bound && current.service === service) {
                updateState(ServiceState.Retracted)
            }
        }
    }

    fun register(): Boolean {
        if (!registered.compareAndSet(false, true)) return false
        return runCatching {
            XposedServiceHelper.registerListener(serviceListener)
            true
        }.onFailure { error ->
            Log.w(ModuleConfig.LOG_TAG, "Failed to register XposedService listener", error)
            registered.set(false)
        }.getOrDefault(false)
    }

    fun addStateListener(listener: (ServiceState) -> Unit) {
        listeners += listener
        listener(state)
    }

    fun removeStateListener(listener: (ServiceState) -> Unit) {
        listeners -= listener
    }

    fun isModuleEnabled(): Boolean {
        val service = currentService ?: return ModuleConfig.DEFAULT_ENABLED
        return runCatching {
            service.getRemotePreferences(ModuleConfig.REMOTE_PREFS_GROUP)
                .getBoolean(ModuleConfig.KEY_ENABLED, ModuleConfig.DEFAULT_ENABLED)
        }.getOrDefault(ModuleConfig.DEFAULT_ENABLED)
    }

    fun setModuleEnabled(enabled: Boolean): Boolean {
        val service = currentService ?: return false
        return runCatching {
            service.getRemotePreferences(ModuleConfig.REMOTE_PREFS_GROUP)
                .edit()
                .putBoolean(ModuleConfig.KEY_ENABLED, enabled)
                .commit()
        }.onFailure { error ->
            Log.w(ModuleConfig.LOG_TAG, "Failed to save remote preference enabled=$enabled", error)
        }.getOrDefault(false)
    }

    fun isPhoneNativeToolbarEnabled(): Boolean {
        val service = currentService ?: return ModuleConfig.DEFAULT_PHONE_NATIVE_TOOLBAR
        return runCatching {
            service.getRemotePreferences(ModuleConfig.REMOTE_PREFS_GROUP)
                .getBoolean(
                    ModuleConfig.KEY_PHONE_NATIVE_TOOLBAR,
                    ModuleConfig.DEFAULT_PHONE_NATIVE_TOOLBAR,
                )
        }.getOrDefault(ModuleConfig.DEFAULT_PHONE_NATIVE_TOOLBAR)
    }

    fun setPhoneNativeToolbarEnabled(enabled: Boolean): Boolean {
        val service = currentService ?: return false
        return runCatching {
            service.getRemotePreferences(ModuleConfig.REMOTE_PREFS_GROUP)
                .edit()
                .putBoolean(ModuleConfig.KEY_PHONE_NATIVE_TOOLBAR, enabled)
                .commit()
        }.onFailure { error ->
            Log.w(
                ModuleConfig.LOG_TAG,
                "Failed to save remote preference phoneNativeToolbar=$enabled",
                error,
            )
        }.getOrDefault(false)
    }

    fun isPopupAutoScaleEnabled(): Boolean {
        val service = currentService ?: return ModuleConfig.DEFAULT_POPUP_AUTO_SCALE
        return runCatching {
            service.getRemotePreferences(ModuleConfig.REMOTE_PREFS_GROUP)
                .getBoolean(
                    ModuleConfig.KEY_POPUP_AUTO_SCALE,
                    ModuleConfig.DEFAULT_POPUP_AUTO_SCALE,
                )
        }.getOrDefault(ModuleConfig.DEFAULT_POPUP_AUTO_SCALE)
    }

    fun setPopupAutoScaleEnabled(enabled: Boolean): Boolean {
        val service = currentService ?: return false
        return runCatching {
            service.getRemotePreferences(ModuleConfig.REMOTE_PREFS_GROUP)
                .edit()
                .putBoolean(ModuleConfig.KEY_POPUP_AUTO_SCALE, enabled)
                .commit()
        }.onFailure { error ->
            Log.w(
                ModuleConfig.LOG_TAG,
                "Failed to save remote preference popupAutoScale=$enabled",
                error,
            )
        }.getOrDefault(false)
    }

    fun getPopupMaxScalePercent(): Int {
        val service = currentService ?: return ModuleConfig.DEFAULT_POPUP_MAX_SCALE_PERCENT
        return runCatching {
            ModuleConfig.clampPopupMaxScalePercent(
                service.getRemotePreferences(ModuleConfig.REMOTE_PREFS_GROUP)
                    .getInt(
                        ModuleConfig.KEY_POPUP_MAX_SCALE_PERCENT,
                        ModuleConfig.DEFAULT_POPUP_MAX_SCALE_PERCENT,
                    ),
            )
        }.getOrDefault(ModuleConfig.DEFAULT_POPUP_MAX_SCALE_PERCENT)
    }

    fun setPopupMaxScalePercent(percent: Int): Boolean {
        val service = currentService ?: return false
        val clamped = ModuleConfig.clampPopupMaxScalePercent(percent)
        return runCatching {
            service.getRemotePreferences(ModuleConfig.REMOTE_PREFS_GROUP)
                .edit()
                .putInt(ModuleConfig.KEY_POPUP_MAX_SCALE_PERCENT, clamped)
                .commit()
        }.onFailure { error ->
            Log.w(
                ModuleConfig.LOG_TAG,
                "Failed to save remote preference popupMaxScale=$clamped",
                error,
            )
        }.getOrDefault(false)
    }

    fun getScope(): List<String> {
        val service = currentService ?: return emptyList()
        return runCatching { service.scope }.getOrDefault(emptyList())
    }

    fun getRunningTargets(): List<HookedTarget> {
        val service = currentService ?: return emptyList()
        return runCatching { service.runningTargets }.getOrDefault(emptyList())
    }

    fun requestMissingScope(
        packages: Collection<String>,
        onResult: (ScopeRequestResult) -> Unit,
    ) {
        val service = currentService ?: run {
            postToMain { onResult(ScopeRequestResult.NotReady) }
            return
        }
        val granted = runCatching { service.scope }.getOrElse { error ->
            postToMain { onResult(ScopeRequestResult.Failed(error)) }
            return
        }
        val missing = ScopePlanner.missingTargets(granted, packages)
        if (missing.isEmpty()) {
            postToMain { onResult(ScopeRequestResult.AlreadyGranted(packages.toList())) }
            return
        }
        runCatching {
            service.requestScope(
                missing,
                object : XposedService.OnScopeEventListener {
                    override fun onScopeRequestApproved(approved: List<String>) {
                        postToMain { onResult(ScopeRequestResult.Approved(approved)) }
                    }

                    override fun onScopeRequestFailed(message: String) {
                        postToMain { onResult(ScopeRequestResult.Rejected(message)) }
                    }
                },
            )
        }.onFailure { error ->
            postToMain { onResult(ScopeRequestResult.Failed(error)) }
        }
    }

    fun hotReloadTarget(
        target: HookedTarget,
        onResult: (HookedTarget, HotReloadResult) -> Unit,
    ): Boolean {
        val service = currentService ?: return false
        return runCatching {
            service.hotReloadModule(target, Bundle.EMPTY) { reloadedTarget, result ->
                postToMain { onResult(reloadedTarget, result) }
            }
            true
        }.onFailure { error ->
            Log.w(ModuleConfig.LOG_TAG, "hotReloadModule failed for ${target.processName}", error)
        }.getOrDefault(false)
    }

    private fun updateState(next: ServiceState) {
        state = next
        postToMain {
            listeners.forEach { it(next) }
        }
    }

    private fun readFrameworkInfo(service: XposedService): FrameworkInfo = runCatching {
        FrameworkInfo(
            apiVersion = service.apiVersion,
            name = service.frameworkName,
            version = service.frameworkVersion,
            versionCode = service.frameworkVersionCode,
        )
    }.getOrDefault(FrameworkInfo.UNKNOWN)

    private fun postToMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
