package com.wupan.chromephoneext.xposed

import android.content.SharedPreferences
import android.content.res.Resources
import android.os.Build
import android.os.Bundle
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.ArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * libxposed API 102 module implementing Approach A for Android PC Chrome on phones:
 *
 * Hooks `android.content.res.Resources#getInteger(int)` for Chrome's `min_screen_width_bucket`
 * resource (dynamically discovered via `org.chromium.ui.base.DeviceFormFactor`) and returns at
 * least `2` (`sw600dp` tablet bucket). This lets Chrome initialize `ToolbarTablet` and its
 * `ExtensionsToolbarCoordinator` at 100% native phone DPI/scale without modifying display density.
 */
class ChromePhoneExtModule : XposedModule {

    constructor() : super()

    // Kept for reflective compatibility with frameworks that invoke the legacy 2-arg constructor.
    @Suppress("unused", "UnusedParameter")
    constructor(xposed: XposedInterface, loadedParam: ModuleLoadedParam) : super()

    @Volatile
    private var processName: String = ""

    @Volatile
    private var primaryPackageName: String = ""

    private val enabled = AtomicBoolean(ModuleConfig.DEFAULT_ENABLED)
    private val minBucket = AtomicInteger(ModuleConfig.DEFAULT_MIN_BUCKET)
    private val phoneNativeToolbarEnabled = AtomicBoolean(ModuleConfig.DEFAULT_PHONE_NATIVE_TOOLBAR)
    private val popupAutoScaleEnabled = AtomicBoolean(ModuleConfig.DEFAULT_POPUP_AUTO_SCALE)
    private val popupMaxScalePercent = AtomicInteger(ModuleConfig.DEFAULT_POPUP_MAX_SCALE_PERCENT)
    private val resolvedBucketResId = AtomicInteger(0)
    private val lazyResolveAttempts = AtomicInteger(0)
    private val hookInstalled = AtomicBoolean(false)

    private val loadedPackages = ConcurrentHashMap<String, ClassLoader>()
    private val provisionalPackages = ConcurrentHashMap<String, Int>()
    private val dispatchedLoaders = ConcurrentHashMap<String, String>()
    private val dispatching = ThreadLocal.withInitial { false }
    private val probeState = ThreadLocal.withInitial { BucketResourceResolver.ProbeState() }
    private val suppressBucketOverride = ThreadLocal.withInitial { false }

    private var hookManager: HotReloadHookManager? = null
    private var remotePrefs: SharedPreferences? = null
    private val phoneToolbarController by lazy {
        PhoneToolbarController(
            isModuleEnabled = { enabled.get() },
            isPhoneNativeEnabled = { phoneNativeToolbarEnabled.get() },
            suppressBucketOverride = suppressBucketOverride,
            getHookManager = { hookManager ?: createHookManager().also { hookManager = it } },
            logInfo = { msg -> log(Log.INFO, ModuleConfig.LOG_TAG, msg) },
            logWarn = { msg, err ->
                if (err != null) {
                    log(Log.WARN, ModuleConfig.LOG_TAG, msg, err)
                } else {
                    log(Log.WARN, ModuleConfig.LOG_TAG, msg)
                }
            },
        )
    }
    private val extensionPopupScaleController by lazy {
        ExtensionPopupScaleController(
            isModuleEnabled = { enabled.get() },
            isPopupAutoScaleEnabled = { popupAutoScaleEnabled.get() },
            getPopupMaxScalePercent = { popupMaxScalePercent.get() },
            getHookManager = { hookManager ?: createHookManager().also { hookManager = it } },
            logInfo = { msg -> log(Log.INFO, ModuleConfig.LOG_TAG, msg) },
            logWarn = { msg, err ->
                if (err != null) {
                    log(Log.WARN, ModuleConfig.LOG_TAG, msg, err)
                } else {
                    log(Log.WARN, ModuleConfig.LOG_TAG, msg)
                }
            },
        )
    }
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        refreshPreferences(prefs, reason = "changed($key)")
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        if (apiVersion < ModuleConfig.MIN_LIBXPOSED_API_VERSION) {
            log(
                Log.WARN,
                ModuleConfig.LOG_TAG,
                "Skipping activation: framework apiVersion=$apiVersion < ${ModuleConfig.MIN_LIBXPOSED_API_VERSION}",
            )
            return
        }
        processName = if (param.isSystemServer) "android" else param.processName.orEmpty()
        hookManager = createHookManager()
        attachRemotePreferences()
        log(
            Log.INFO,
            ModuleConfig.LOG_TAG,
            "onModuleLoaded api=$apiVersion framework=$frameworkName($frameworkVersionCode) process=$processName",
        )
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        if (apiVersion < ModuleConfig.MIN_LIBXPOSED_API_VERSION) return
        if (!ModuleConfig.isMainBrowserProcess(processName)) return
        if (dispatching.get() == true) return

        runCatching {
            val classLoader = resolvePackageLoadedClassLoader(param) ?: return@runCatching
            recordLoadedPackage(param.packageName, classLoader)
            dispatchPackage(param.packageName, classLoader, phase = "packageLoaded")
        }.onFailure { error ->
            log(Log.ERROR, ModuleConfig.LOG_TAG, "onPackageLoaded failed pkg=${param.packageName}", error)
        }
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (apiVersion < ModuleConfig.MIN_LIBXPOSED_API_VERSION) return
        if (!ModuleConfig.isMainBrowserProcess(processName)) return
        if (dispatching.get() == true) return

        runCatching {
            recordLoadedPackage(param.packageName, param.classLoader, authoritative = true)
            dispatchPackage(param.packageName, param.classLoader, phase = "packageReady")
        }.onFailure { error ->
            log(Log.ERROR, ModuleConfig.LOG_TAG, "onPackageReady failed pkg=${param.packageName}", error)
        }
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        return runCatching {
            val state = Bundle().apply {
                putString(STATE_PROCESS_NAME, processName)
                putString(STATE_PRIMARY_PACKAGE, primaryPackageName)
                putInt(STATE_BUCKET_RES_ID, resolvedBucketResId.get())
                putStringArrayList(STATE_LOADED_PACKAGES, ArrayList(loadedPackages.keys.sorted()))
            }
            param.setSavedInstanceState(state)
            detachRemotePreferences()
            true
        }.getOrElse { error ->
            log(Log.ERROR, ModuleConfig.LOG_TAG, "onHotReloading rejected", error)
            false
        }
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        processName = if (param.isSystemServer) "android" else param.processName.orEmpty()
        val manager = createHookManager().also { hookManager = it }
        @Suppress("USELESS_ELVIS")
        val oldHandles = param.oldHookHandles ?: emptyList()
        manager.beginHotReload(oldHandles)

        val summary = try {
            attachRemotePreferences()
            dispatchedLoaders.clear()
            hookInstalled.set(false)
            lazyResolveAttempts.set(0)
            phoneToolbarController.resetForHotReload()
            extensionPopupScaleController.resetForHotReload()
            restoreHotReloadState(param.savedInstanceState)

            if (ModuleConfig.isMainBrowserProcess(processName)) {
                val targets = loadedPackages.toMap().ifEmpty {
                    resolveCurrentProcessPackage()?.let { (pkg, cl) -> mapOf(pkg to cl) } ?: emptyMap()
                }
                targets.forEach { (pkg, cl) ->
                    dispatchPackage(pkg, cl, phase = "hotReload")
                }
            }
            manager.finishHotReload()
        } catch (t: Throwable) {
            manager.abortHotReload()
            log(Log.ERROR, ModuleConfig.LOG_TAG, "onHotReloaded failed", t)
            throw t
        }

        log(
            Log.INFO,
            ModuleConfig.LOG_TAG,
            "onHotReloaded process=$processName pkg=$primaryPackageName " +
                "resId=0x${Integer.toHexString(resolvedBucketResId.get())} " +
                "replaced=${summary.replaced} new=${summary.newlyInstalled} stale=${summary.staleRemoved}",
        )
    }

    private fun dispatchPackage(packageName: String, classLoader: ClassLoader, phase: String) {
        val loaderKey = "$packageName|$processName#${System.identityHashCode(classLoader)}"
        if (dispatchedLoaders.putIfAbsent(loaderKey, phase) != null) {
            if (phase == "packageReady") {
                if (resolvedBucketResId.get() == 0) {
                    tryResolveBucketResId(classLoader, packageName, phase)
                }
                phoneToolbarController.installHooks(classLoader, phase)
                extensionPopupScaleController.installHooks(classLoader, phase)
            }
            return
        }

        dispatching.set(true)
        try {
            if (primaryPackageName.isEmpty()) {
                primaryPackageName = packageName
            }
            if (hookInstalled.compareAndSet(false, true)) {
                installResourcesGetIntegerHook()
            }
            if (resolvedBucketResId.get() == 0) {
                tryResolveBucketResId(classLoader, packageName, phase)
            }
            phoneToolbarController.installHooks(classLoader, phase)
            extensionPopupScaleController.installHooks(classLoader, phase)
        } finally {
            dispatching.set(false)
        }
    }

    private fun installResourcesGetIntegerHook() {
        val manager = hookManager ?: createHookManager().also { hookManager = it }
        val getIntegerMethod: Method = Resources::class.java.getDeclaredMethod(
            "getInteger",
            Int::class.javaPrimitiveType,
        )
        manager.hookOrReplace(
            executable = getIntegerMethod,
            stableKey = ModuleConfig.HOOK_KEY_RESOURCES_GET_INTEGER,
            exceptionMode = XposedInterface.ExceptionMode.PROTECTIVE,
            hooker = createResourcesGetIntegerHooker(),
        )
        log(Log.INFO, ModuleConfig.LOG_TAG, "Installed Resources#getInteger(int) hook in process=$processName")
    }

    private fun createResourcesGetIntegerHooker(): XposedInterface.Hooker {
        return XposedInterface.Hooker { chain ->
            val requestedResId = (chain.getArg(0) as? Int) ?: return@Hooker chain.proceed()

            val probe = probeState.get()
            if (probe != null && probe.active) {
                probe.capturedResId = requestedResId
                return@Hooker ModuleConfig.DEFAULT_MIN_BUCKET
            }

            if (!enabled.get() || suppressBucketOverride.get() == true || !ModuleConfig.isAppResourceNamespace(requestedResId)) {
                return@Hooker chain.proceed()
            }

            var targetId = resolvedBucketResId.get()
            if (targetId == 0) {
                val resources = chain.thisObject as? Resources
                if (resources != null) {
                    targetId = attemptLazyResolve(resources)
                }
            }
            if (targetId == 0 || requestedResId != targetId) {
                return@Hooker chain.proceed()
            }

            val original = chain.proceed()
            val originalInt = original as? Int ?: return@Hooker original
            val resources = chain.thisObject as? Resources
            val packageMatches = resources == null || isTargetResourcePackage(resources, requestedResId)

            BucketOverridePolicy.resolveReturnedBucket(
                enabled = enabled.get(),
                requestedResId = requestedResId,
                targetResId = targetId,
                originalValue = originalInt,
                minBucket = minBucket.get(),
                resourcePackageMatches = packageMatches,
                suppressOverride = suppressBucketOverride.get() == true,
            )
        }
    }

    private fun tryResolveBucketResId(classLoader: ClassLoader, packageName: String, phase: String): Int {
        val discovered = BucketResourceResolver.probeViaDeviceFormFactor(
            classLoader = classLoader,
            probeState = probeState,
        )
        if (discovered != 0 && resolvedBucketResId.compareAndSet(0, discovered)) {
            log(
                Log.INFO,
                ModuleConfig.LOG_TAG,
                "Resolved min_screen_width_bucket=0x${Integer.toHexString(discovered)} " +
                    "pkg=$packageName phase=$phase enabled=${enabled.get()} minBucket=${minBucket.get()}",
            )
            return discovered
        }
        return resolvedBucketResId.get()
    }

    private fun attemptLazyResolve(resources: Resources): Int {
        val current = resolvedBucketResId.get()
        if (current != 0) return current
        if (lazyResolveAttempts.incrementAndGet() > MAX_LAZY_RESOLVE_ATTEMPTS) return 0

        val candidates = linkedSetOf<ClassLoader>()
        loadedPackages[primaryPackageName]?.let { candidates += it }
        loadedPackages.values.forEach { candidates += it }
        Thread.currentThread().contextClassLoader?.let { candidates += it }

        for (cl in candidates) {
            val found = BucketResourceResolver.probeViaDeviceFormFactor(
                classLoader = cl,
                probeState = probeState,
                probeResources = resources,
            )
            if (found != 0 && resolvedBucketResId.compareAndSet(0, found)) {
                log(
                    Log.INFO,
                    ModuleConfig.LOG_TAG,
                    "Lazily resolved min_screen_width_bucket=0x${Integer.toHexString(found)} pkg=$primaryPackageName",
                )
                return found
            }
        }

        val byName = BucketResourceResolver.resolveByResourceName(resources, primaryPackageName)
        if (byName != 0 && resolvedBucketResId.compareAndSet(0, byName)) {
            log(
                Log.INFO,
                ModuleConfig.LOG_TAG,
                "Resolved min_screen_width_bucket by name=0x${Integer.toHexString(byName)} pkg=$primaryPackageName",
            )
            return byName
        }
        return resolvedBucketResId.get()
    }

    private fun isTargetResourcePackage(resources: Resources, resId: Int): Boolean {
        val expectedPkg = primaryPackageName
        if (expectedPkg.isBlank()) return true
        val actualPkg = runCatching { resources.getResourcePackageName(resId) }.getOrNull() ?: return true
        return actualPkg == expectedPkg || actualPkg.startsWith("org.chromium")
    }

    private fun attachRemotePreferences() {
        runCatching {
            val prefs = getRemotePreferences(ModuleConfig.REMOTE_PREFS_GROUP)
            remotePrefs = prefs
            refreshPreferences(prefs, reason = "initial")
            prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        }.onFailure { error ->
            log(Log.WARN, ModuleConfig.LOG_TAG, "RemotePreferences unavailable; using defaults", error)
        }
    }

    private fun detachRemotePreferences() {
        runCatching {
            remotePrefs?.unregisterOnSharedPreferenceChangeListener(prefsListener)
        }
        remotePrefs = null
    }

    private fun refreshPreferences(prefs: SharedPreferences, reason: String) {
        val nextEnabled = prefs.getBoolean(ModuleConfig.KEY_ENABLED, ModuleConfig.DEFAULT_ENABLED)
        val nextBucket = ModuleConfig.clampBucketValue(
            prefs.getInt(ModuleConfig.KEY_MIN_BUCKET, ModuleConfig.DEFAULT_MIN_BUCKET),
        )
        val nextPhoneToolbar = prefs.getBoolean(
            ModuleConfig.KEY_PHONE_NATIVE_TOOLBAR,
            ModuleConfig.DEFAULT_PHONE_NATIVE_TOOLBAR,
        )
        val nextPopupAutoScale = prefs.getBoolean(
            ModuleConfig.KEY_POPUP_AUTO_SCALE,
            ModuleConfig.DEFAULT_POPUP_AUTO_SCALE,
        )
        val nextPopupMaxScale = ModuleConfig.clampPopupMaxScalePercent(
            prefs.getInt(
                ModuleConfig.KEY_POPUP_MAX_SCALE_PERCENT,
                ModuleConfig.DEFAULT_POPUP_MAX_SCALE_PERCENT,
            ),
        )
        val prevEnabled = enabled.getAndSet(nextEnabled)
        minBucket.set(nextBucket)
        val prevPhoneToolbar = phoneNativeToolbarEnabled.getAndSet(nextPhoneToolbar)
        popupAutoScaleEnabled.set(nextPopupAutoScale)
        popupMaxScalePercent.set(nextPopupMaxScale)
        if (reason != "initial" && (prevEnabled != nextEnabled || prevPhoneToolbar != nextPhoneToolbar)) {
            phoneToolbarController.requestRelayoutAll()
        }
        val popupScaleDesc = if (nextPopupMaxScale == ModuleConfig.POPUP_SCALE_FIT_WIDTH) {
            "fit-width"
        } else {
            "$nextPopupMaxScale%"
        }
        log(
            Log.INFO,
            ModuleConfig.LOG_TAG,
            "Prefs synced ($reason): enabled=$nextEnabled phoneNativeToolbar=$nextPhoneToolbar " +
                "popupAutoScale=$nextPopupAutoScale popupScaleMode=$popupScaleDesc " +
                "minBucket=$nextBucket process=$processName",
        )
    }

    private fun createHookManager(): HotReloadHookManager {
        return HotReloadHookManager(
            xposed = this,
            hookIdPrefix = ModuleConfig.HOOK_ID_PREFIX,
            onWarn = { msg, err ->
                if (err != null) {
                    log(Log.WARN, ModuleConfig.LOG_TAG, msg, err)
                } else {
                    log(Log.WARN, ModuleConfig.LOG_TAG, msg)
                }
            },
        )
    }

    private fun recordLoadedPackage(
        packageName: String,
        classLoader: ClassLoader,
        authoritative: Boolean = provisionalPackages[packageName] != System.identityHashCode(classLoader),
    ) {
        if (authoritative) {
            provisionalPackages.remove(packageName)
            loadedPackages[packageName] = classLoader
        } else {
            loadedPackages.putIfAbsent(packageName, classLoader)
        }
    }

    private fun resolvePackageLoadedClassLoader(param: PackageLoadedParam): ClassLoader? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            readDefaultClassLoaderSafe(param)?.let { return it }
        }
        resolveLoadedPackageClassLoader(param.packageName)?.let { return it }
        val fallback = Thread.currentThread().contextClassLoader ?: ClassLoader.getSystemClassLoader()
        provisionalPackages[param.packageName] = System.identityHashCode(fallback)
        return fallback
    }

    // Avoid Kotlin's Intrinsics.checkNotNull on Java @NonNull getter when LoadedApk is half-built.
    private fun readDefaultClassLoaderSafe(param: PackageLoadedParam): ClassLoader? = runCatching {
        param.javaClass.getMethod("getDefaultClassLoader").invoke(param) as? ClassLoader
    }.getOrNull()

    private fun restoreHotReloadState(savedState: Any?) {
        val state = savedState as? Bundle ?: return
        processName = state.getString(STATE_PROCESS_NAME).orEmpty().ifBlank { processName }
        primaryPackageName = state.getString(STATE_PRIMARY_PACKAGE).orEmpty()
        val savedResId = state.getInt(STATE_BUCKET_RES_ID, 0)
        if (savedResId != 0) {
            resolvedBucketResId.set(savedResId)
        }
        val savedPackages = state.getStringArrayList(STATE_LOADED_PACKAGES).orEmpty()
        loadedPackages.clear()
        savedPackages.forEach { pkg ->
            val cl = resolveLoadedPackageClassLoader(pkg)
            if (cl != null) {
                loadedPackages[pkg] = cl
            }
        }
    }

    private fun resolveCurrentProcessPackage(): Pair<String, ClassLoader>? {
        val pkg = primaryPackageName.ifBlank { processName.substringBefore(':') }
        if (pkg.isBlank()) return null
        val cl = resolveLoadedPackageClassLoader(pkg) ?: return null
        return pkg to cl
    }

    private fun resolveLoadedPackageClassLoader(packageName: String): ClassLoader? {
        val resolved = runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val activityThread = activityThreadClass.getDeclaredMethod("currentActivityThread").invoke(null)
                ?: return null
            listOf("mPackages", "mResourcePackages").firstNotNullOfOrNull { fieldName ->
                val field = activityThreadClass.getDeclaredField(fieldName).apply { isAccessible = true }
                val packages = field.get(activityThread) as? Map<*, *> ?: return@firstNotNullOfOrNull null
                val loadedApkRef = packages[packageName] as? WeakReference<*> ?: return@firstNotNullOfOrNull null
                val loadedApk = loadedApkRef.get() ?: return@firstNotNullOfOrNull null
                loadedApk::class.java
                    .getDeclaredMethod("getClassLoader")
                    .apply { isAccessible = true }
                    .invoke(loadedApk) as? ClassLoader
            }
        }.getOrNull()
        if (resolved != null) return resolved

        return runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val app = activityThreadClass.getDeclaredMethod("currentApplication").invoke(null)
                as? android.app.Application
            if (app != null && app.packageName == packageName) app.classLoader else null
        }.getOrNull()
    }

    companion object {
        private const val MAX_LAZY_RESOLVE_ATTEMPTS = 8
        private const val STATE_PROCESS_NAME = "processName"
        private const val STATE_PRIMARY_PACKAGE = "primaryPackageName"
        private const val STATE_BUCKET_RES_ID = "bucketResId"
        private const val STATE_LOADED_PACKAGES = "loadedPackages"
    }
}
