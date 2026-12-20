package com.wupan.chromephoneext.xposed

import android.app.Activity
import android.graphics.Rect
import android.util.TypedValue
import android.view.View
import android.view.ViewTreeObserver
import android.widget.PopupWindow
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Automatically scales desktop Chrome extension popups that overflow narrow phone screens
 * (`< 600dp`), and refreshes `AnchoredPopupWindow` bounds when the soft keyboard hides/shows.
 *
 * All hooks attach to unobfuscated JNI methods on
 * `org.chromium.chrome.browser.ui.extensions.ExtensionActionPopupContents`:
 * - `resizeDueToAutoResize(int, int)`
 * - `onLoaded()`
 * - `onClose()`
 * - `destroy()`
 *
 * Primary zoom uses Chromium's native `HostZoomMap` (identical to desktop Ctrl +/-) discovered
 * dynamically by signature, with a 100%-unobfuscated fallback via
 * `RenderFrameHost#executeJavaScriptInIsolatedWorld` CSS `zoom`.
 */
internal class ExtensionPopupScaleController(
    private val isModuleEnabled: () -> Boolean,
    private val isPopupAutoScaleEnabled: () -> Boolean,
    private val getPopupMaxScalePercent: () -> Int,
    private val getHookManager: () -> HotReloadHookManager,
    private val logInfo: (String) -> Unit,
    private val logWarn: (String, Throwable?) -> Unit,
) {
    private class PopupState {
        var appliedScale: Double = 1.0
        var zoomModified: Boolean = false
        var usedHostZoomMap: Boolean = false
        var adjustmentCount: Int = 0
        var lastDesiredWidthPx: Int = 0
        var lastDesiredHeightPx: Int = 0
        val lastVisibleRect: Rect = Rect()
        var globalLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
        var observedDecorView: WeakReference<View>? = null
    }

    private class ZoomBridge(
        val unobfuscatedSetZoom: Method?,
        val jniSetZoom: Method?,
        val getAdjustedZoomLevel: Method?,
        val webContentsIsDestroyed: Method?,
        val webContentsGetMainFrame: Method?,
        val executeJsInIsolatedWorld: Method?,
    ) {
        val backendSummary: String
            get() = when {
                unobfuscatedSetZoom != null -> "HostZoomMapImpl#setZoomLevel"
                jniSetZoom != null -> "J.N#${jniSetZoom.name}(HostZoomMap)"
                executeJsInIsolatedWorld != null -> "RenderFrameHost#executeJavaScriptInIsolatedWorld"
                else -> "none"
            }
    }

    private class PopupWindowHandles(
        val activity: Activity,
        val anchoredPopupWindow: Any?,
        val popupWindow: PopupWindow?,
        val rectProvider: View.OnLayoutChangeListener?,
        val setDesiredSizeMethod: Method?,
    )

    private val hooksInstalled = AtomicBoolean(false)
    private val popupStates = Collections.synchronizedMap(WeakHashMap<Any, PopupState>())

    @Volatile
    private var cachedWebContentsField: Field? = null

    @Volatile
    private var cachedZoomBridge: ZoomBridge? = null

    fun resetForHotReload() {
        hooksInstalled.set(false)
        cachedWebContentsField = null
        cachedZoomBridge = null
        detachAllObservers()
    }

    fun installHooks(classLoader: ClassLoader, phase: String) {
        val popupContentsClass = runCatching {
            Class.forName(ModuleConfig.EXTENSION_ACTION_POPUP_CONTENTS_CLASS, false, classLoader)
        }.getOrNull() ?: return

        if (!hooksInstalled.compareAndSet(false, true)) return

        val bridge = resolveZoomBridge(classLoader)
        cachedZoomBridge = bridge
        cachedWebContentsField = findWebContentsField(popupContentsClass, classLoader)

        val manager = getHookManager()
        var hookedCount = 0

        runCatching {
            val resizeMethod = popupContentsClass.getDeclaredMethod(
                "resizeDueToAutoResize",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            manager.hookOrReplace(
                executable = resizeMethod,
                stableKey = ModuleConfig.HOOK_KEY_POPUP_AUTO_RESIZE,
                exceptionMode = XposedInterface.ExceptionMode.PROTECTIVE,
                hooker = XposedInterface.Hooker { chain ->
                    handleAutoResize(chain)
                },
            )
            hookedCount += 1
        }.onFailure { err ->
            logWarn("Failed to hook ExtensionActionPopupContents#resizeDueToAutoResize", err)
        }

        runCatching {
            val onLoadedMethod = popupContentsClass.getDeclaredMethod("onLoaded")
            manager.hookOrReplace(
                executable = onLoadedMethod,
                stableKey = ModuleConfig.HOOK_KEY_POPUP_ON_LOADED,
                exceptionMode = XposedInterface.ExceptionMode.PROTECTIVE,
                hooker = XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val instance = chain.thisObject
                    if (instance != null) {
                        runCatching { onPopupLoaded(instance) }
                            .onFailure { err -> logWarn("Extension popup onLoaded hook failed", err) }
                    }
                    result
                },
            )
            hookedCount += 1
        }.onFailure { err ->
            logWarn("Failed to hook ExtensionActionPopupContents#onLoaded", err)
        }

        runCatching {
            val onCloseMethod = popupContentsClass.getDeclaredMethod("onClose")
            manager.hookOrReplace(
                executable = onCloseMethod,
                stableKey = ModuleConfig.HOOK_KEY_POPUP_ON_CLOSE,
                exceptionMode = XposedInterface.ExceptionMode.PROTECTIVE,
                hooker = XposedInterface.Hooker { chain ->
                    val instance = chain.thisObject
                    if (instance != null) {
                        runCatching { cleanupPopup(instance, removeState = false) }
                            .onFailure { err -> logWarn("Extension popup onClose cleanup failed", err) }
                    }
                    chain.proceed()
                },
            )
            hookedCount += 1
        }.onFailure { err ->
            logWarn("Failed to hook ExtensionActionPopupContents#onClose", err)
        }

        runCatching {
            val destroyMethod = popupContentsClass.getDeclaredMethod("destroy")
            manager.hookOrReplace(
                executable = destroyMethod,
                stableKey = ModuleConfig.HOOK_KEY_POPUP_DESTROY,
                exceptionMode = XposedInterface.ExceptionMode.PROTECTIVE,
                hooker = XposedInterface.Hooker { chain ->
                    val instance = chain.thisObject
                    if (instance != null) {
                        runCatching { cleanupPopup(instance, removeState = true) }
                            .onFailure { err -> logWarn("Extension popup destroy cleanup failed", err) }
                    }
                    chain.proceed()
                },
            )
            hookedCount += 1
        }.onFailure { err ->
            logWarn("Failed to hook ExtensionActionPopupContents#destroy", err)
        }

        if (hookedCount == 0) {
            hooksInstalled.set(false)
        } else {
            logInfo(
                "Installed $hookedCount ExtensionActionPopupContents hooks " +
                    "(phase=$phase, backend=${bridge.backendSummary})",
            )
        }
    }

    private fun handleAutoResize(chain: XposedInterface.Chain): Any? {
        val popupContents = chain.thisObject ?: return chain.proceed()
        val widthDip = chain.getArg(0) as? Int ?: return chain.proceed()
        val heightDip = chain.getArg(1) as? Int ?: return chain.proceed()

        if (!isModuleEnabled() || !isPopupAutoScaleEnabled()) {
            return chain.proceed()
        }

        val handles = runCatching { resolvePopupWindowHandles(popupContents) }.getOrNull()
            ?: return chain.proceed()
        val webContents = runCatching { extractWebContents(popupContents) }.getOrNull()
            ?: return chain.proceed()

        val activity = handles.activity
        val decorView = activity.window?.decorView ?: return chain.proceed()
        val displayMetrics = activity.resources.displayMetrics
        val density = displayMetrics.density.takeIf { it > 0f } ?: return chain.proceed()
        val decorWidthPx = decorView.width
        val decorHeightPx = decorView.height
        val decorWidthDp = if (decorWidthPx > 0) {
            decorWidthPx / density
        } else {
            activity.resources.configuration.screenWidthDp.toFloat()
        }

        val state = getOrCreateState(popupContents)

        if (!PhoneToolbarPolicy.isNarrowPhoneWidth(decorWidthDp)) {
            if (state.zoomModified) {
                restoreDefaultZoom(webContents, state)
                state.appliedScale = 1.0
            }
            recordDesiredSizePx(state, widthDip, heightDip, displayMetrics, decorWidthPx, decorHeightPx)
            return chain.proceed()
        }

        val availableWidthDp = ExtensionPopupScalePolicy.computeAvailableWidthDp(
            decorWidthPx = if (decorWidthPx > 0) decorWidthPx else (decorWidthDp * density).roundToInt(),
            density = density,
        )
        val maxScalePercent = getPopupMaxScalePercent()
        val targetScale = ExtensionPopupScalePolicy.computeTargetScale(
            reportedWidthDip = widthDip,
            currentAppliedScale = state.appliedScale,
            availableWidthDp = availableWidthDp,
            maxScalePercent = maxScalePercent,
        )

        var effectiveWidthDip = widthDip
        var effectiveHeightDip = heightDip

        if (ExtensionPopupScalePolicy.shouldApplyScaleChange(
                currentScale = state.appliedScale,
                targetScale = targetScale,
                adjustmentCount = state.adjustmentCount,
            )
        ) {
            val previousScale = state.appliedScale
            if (applyScale(webContents, targetScale, state)) {
                state.appliedScale = targetScale
                state.adjustmentCount += 1
                state.zoomModified = abs(targetScale - 1.0) >= 0.005
                effectiveWidthDip = ExtensionPopupScalePolicy.predictScaledDip(
                    reportedDip = widthDip,
                    currentScale = previousScale,
                    targetScale = targetScale,
                )
                effectiveHeightDip = ExtensionPopupScalePolicy.predictScaledDip(
                    reportedDip = heightDip,
                    currentScale = previousScale,
                    targetScale = targetScale,
                )
                val modeLabel = if (maxScalePercent == ModuleConfig.POPUP_SCALE_FIT_WIDTH) {
                    "fit-width"
                } else {
                    "max=$maxScalePercent%"
                }
                logInfo(
                    String.format(
                        Locale.US,
                        "Scaled extension popup: reported=%dx%ddp availW=%.1fdp scale=%.3f->%.3f " +
                            "predicted=%dx%ddp (step=%d, %s)",
                        widthDip,
                        heightDip,
                        availableWidthDp,
                        previousScale,
                        targetScale,
                        effectiveWidthDip,
                        effectiveHeightDip,
                        state.adjustmentCount,
                        modeLabel,
                    ),
                )
            }
        }

        recordDesiredSizePx(
            state = state,
            widthDip = effectiveWidthDip,
            heightDip = effectiveHeightDip,
            displayMetrics = displayMetrics,
            decorWidthPx = decorWidthPx,
            decorHeightPx = decorHeightPx,
        )

        return if (effectiveWidthDip != widthDip || effectiveHeightDip != heightDip) {
            chain.proceed(arrayOf(effectiveWidthDip, effectiveHeightDip))
        } else {
            chain.proceed()
        }
    }

    private fun onPopupLoaded(popupContents: Any) {
        if (!isModuleEnabled() || !isPopupAutoScaleEnabled()) return
        val handles = resolvePopupWindowHandles(popupContents) ?: return
        val state = getOrCreateState(popupContents)
        attachVisibleFrameObserver(popupContents, handles, state)
    }

    private fun attachVisibleFrameObserver(
        popupContents: Any,
        handles: PopupWindowHandles,
        state: PopupState,
    ) {
        val decorView = handles.activity.window?.decorView ?: return
        val anchoredPopup = handles.anchoredPopupWindow ?: return
        val setDesiredSize = handles.setDesiredSizeMethod ?: return

        detachObserver(state)
        decorView.getWindowVisibleDisplayFrame(state.lastVisibleRect)

        val popupContentsRef = WeakReference(popupContents)
        val decorViewRef = WeakReference(decorView)
        val anchoredPopupRef = WeakReference(anchoredPopup)
        val popupWindowRef = WeakReference(handles.popupWindow)
        val rectProviderRef = WeakReference(handles.rectProvider)

        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            val view = decorViewRef.get() ?: return@OnGlobalLayoutListener
            val targetAnchored = anchoredPopupRef.get() ?: return@OnGlobalLayoutListener
            val targetContents = popupContentsRef.get() ?: return@OnGlobalLayoutListener
            val currentState = synchronized(popupStates) { popupStates[targetContents] }
                ?: return@OnGlobalLayoutListener

            val popupWindow = popupWindowRef.get()
            if (popupWindow != null && !popupWindow.isShowing) {
                return@OnGlobalLayoutListener
            }

            val currentRect = Rect()
            view.getWindowVisibleDisplayFrame(currentRect)
            if (currentRect == currentState.lastVisibleRect) {
                return@OnGlobalLayoutListener
            }
            currentState.lastVisibleRect.set(currentRect)

            val desiredW = currentState.lastDesiredWidthPx
            val desiredH = currentState.lastDesiredHeightPx
            if (desiredW <= 0 || desiredH <= 0) {
                return@OnGlobalLayoutListener
            }

            view.post {
                runCatching {
                    val pw = popupWindowRef.get()
                    if (pw != null && !pw.isShowing) return@runCatching
                    rectProviderRef.get()?.onLayoutChange(view, 0, 0, 0, 0, 0, 0, 0, 0)
                    setDesiredSize.invoke(targetAnchored, desiredW, desiredH, true)
                }.onFailure { err ->
                    logWarn("Failed relayouting extension popup after IME/frame change", err)
                }
            }
        }

        val vto = decorView.viewTreeObserver
        if (vto.isAlive) {
            vto.addOnGlobalLayoutListener(listener)
            state.globalLayoutListener = listener
            state.observedDecorView = WeakReference(decorView)
        }
    }

    private fun cleanupPopup(popupContents: Any, removeState: Boolean) {
        val state = synchronized(popupStates) {
            if (removeState) popupStates.remove(popupContents) else popupStates[popupContents]
        } ?: return

        detachObserver(state)
        if (state.zoomModified && state.usedHostZoomMap) {
            val webContents = runCatching { extractWebContents(popupContents) }.getOrNull()
            if (webContents != null) {
                restoreDefaultZoom(webContents, state)
            }
        }
    }

    private fun detachAllObservers() {
        val states = synchronized(popupStates) { popupStates.values.toList() }
        states.forEach { detachObserver(it) }
    }

    private fun detachObserver(state: PopupState) {
        val listener = state.globalLayoutListener ?: return
        state.globalLayoutListener = null
        val decorView = state.observedDecorView?.get()
        state.observedDecorView = null
        if (decorView != null) {
            runCatching {
                val vto = decorView.viewTreeObserver
                if (vto.isAlive) {
                    vto.removeOnGlobalLayoutListener(listener)
                }
            }
        }
    }

    private fun applyScale(webContents: Any, scale: Double, state: PopupState): Boolean {
        val bridge = cachedZoomBridge ?: return false
        if (isWebContentsDestroyed(webContents, bridge)) return false

        val zoomLevel = ExtensionPopupScalePolicy.scaleToZoomLevel(scale)

        if (invokeHostZoomMapSetZoom(webContents, zoomLevel, zoomLevel, bridge)) {
            state.usedHostZoomMap = true
            return true
        }

        if (invokeCssZoomFallback(webContents, scale, bridge)) {
            state.usedHostZoomMap = false
            return true
        }

        return false
    }

    private fun restoreDefaultZoom(webContents: Any, state: PopupState) {
        state.zoomModified = false
        val bridge = cachedZoomBridge ?: return
        if (isWebContentsDestroyed(webContents, bridge)) return

        val adjustedDefault = runCatching {
            (bridge.getAdjustedZoomLevel?.invoke(null, 0.0) as? Double) ?: 0.0
        }.getOrDefault(0.0)

        invokeHostZoomMapSetZoom(webContents, 0.0, adjustedDefault, bridge)
    }

    private fun invokeHostZoomMapSetZoom(
        webContents: Any,
        newZoomLevel: Double,
        adjustedZoomLevel: Double,
        bridge: ZoomBridge,
    ): Boolean {
        val unobfuscated = bridge.unobfuscatedSetZoom
        if (unobfuscated != null) {
            val ok = runCatching {
                unobfuscated.invoke(null, webContents, newZoomLevel)
                true
            }.onFailure { err ->
                logWarn("HostZoomMapImpl#setZoomLevel invocation failed", err)
            }.getOrDefault(false)
            if (ok) return true
        }

        val jniMethod = bridge.jniSetZoom ?: return false
        return runCatching {
            jniMethod.invoke(null, newZoomLevel, adjustedZoomLevel, webContents)
            true
        }.onFailure { err ->
            logWarn("J.N#${jniMethod.name} HostZoomMap setZoomLevel failed", err)
        }.getOrDefault(false)
    }

    private fun invokeCssZoomFallback(
        webContents: Any,
        scale: Double,
        bridge: ZoomBridge,
    ): Boolean {
        val getMainFrame = bridge.webContentsGetMainFrame ?: return false
        val executeJs = bridge.executeJsInIsolatedWorld ?: return false
        return runCatching {
            val mainFrame = getMainFrame.invoke(webContents) ?: return@runCatching false
            val script = if (abs(scale - 1.0) < 0.005) {
                "if(document&&document.documentElement){document.documentElement.style.zoom='';}"
            } else {
                String.format(
                    Locale.US,
                    "if(document&&document.documentElement){document.documentElement.style.zoom='%.4f';}",
                    scale,
                )
            }
            executeJs.invoke(mainFrame, script, null)
            true
        }.onFailure { err ->
            logWarn("CSS zoom fallback via executeJavaScriptInIsolatedWorld failed", err)
        }.getOrDefault(false)
    }

    private fun isWebContentsDestroyed(webContents: Any, bridge: ZoomBridge): Boolean {
        val method = bridge.webContentsIsDestroyed ?: return false
        return runCatching { (method.invoke(webContents) as? Boolean) == true }.getOrDefault(false)
    }

    private fun recordDesiredSizePx(
        state: PopupState,
        widthDip: Int,
        heightDip: Int,
        displayMetrics: android.util.DisplayMetrics,
        decorWidthPx: Int,
        decorHeightPx: Int,
    ) {
        var widthPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            widthDip.toFloat(),
            displayMetrics,
        ).roundToInt()
        var heightPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            heightDip.toFloat(),
            displayMetrics,
        ).roundToInt()
        if (decorWidthPx > 0) widthPx = minOf(widthPx, decorWidthPx)
        if (decorHeightPx > 0) heightPx = minOf(heightPx, decorHeightPx)
        state.lastDesiredWidthPx = widthPx
        state.lastDesiredHeightPx = heightPx
    }

    private fun getOrCreateState(popupContents: Any): PopupState {
        return synchronized(popupStates) {
            popupStates.getOrPut(popupContents) { PopupState() }
        }
    }

    private fun resolveZoomBridge(classLoader: ClassLoader): ZoomBridge {
        val webContentsClass = runCatching {
            Class.forName(ModuleConfig.WEB_CONTENTS_CLASS, false, classLoader)
        }.getOrNull()
        val hostZoomMapClass = runCatching {
            Class.forName(ModuleConfig.HOST_ZOOM_MAP_IMPL_CLASS, false, classLoader)
        }.getOrNull()

        val unobfuscatedSetZoom = if (hostZoomMapClass != null && webContentsClass != null) {
            runCatching {
                hostZoomMapClass.getDeclaredMethod(
                    "setZoomLevel",
                    webContentsClass,
                    Double::class.javaPrimitiveType,
                ).apply { isAccessible = true }
            }.getOrNull()
        } else {
            null
        }

        val getAdjustedZoomLevel = hostZoomMapClass?.let { clazz ->
            runCatching {
                clazz.getDeclaredMethod("getAdjustedZoomLevel", Double::class.javaPrimitiveType)
                    .apply { isAccessible = true }
            }.getOrNull()
        }

        val jniSetZoom = runCatching {
            val jniClass = Class.forName("J.N", false, classLoader)
            val candidates = jniClass.declaredMethods.filter { method ->
                Modifier.isStatic(method.modifiers) &&
                    method.returnType == Void.TYPE &&
                    method.parameterCount == 3 &&
                    method.parameterTypes[0] == Double::class.javaPrimitiveType &&
                    method.parameterTypes[1] == Double::class.javaPrimitiveType &&
                    method.parameterTypes[2] == Any::class.java
            }
            if (candidates.size == 1) {
                candidates[0].apply { isAccessible = true }
            } else {
                null
            }
        }.getOrNull()

        val webContentsIsDestroyed = webContentsClass?.let { clazz ->
            runCatching {
                clazz.getMethod("isDestroyed").apply { isAccessible = true }
            }.getOrNull()
        }

        val webContentsGetMainFrame = webContentsClass?.let { clazz ->
            runCatching {
                clazz.getMethod("getMainFrame").apply { isAccessible = true }
            }.getOrNull()
        }

        val executeJsInIsolatedWorld = runCatching {
            val rfhClass = Class.forName(ModuleConfig.RENDER_FRAME_HOST_CLASS, false, classLoader)
            val cbClass = Class.forName(ModuleConfig.JAVA_SCRIPT_CALLBACK_CLASS, false, classLoader)
            rfhClass.getMethod("executeJavaScriptInIsolatedWorld", String::class.java, cbClass)
                .apply { isAccessible = true }
        }.getOrNull()

        return ZoomBridge(
            unobfuscatedSetZoom = unobfuscatedSetZoom,
            jniSetZoom = jniSetZoom,
            getAdjustedZoomLevel = getAdjustedZoomLevel,
            webContentsIsDestroyed = webContentsIsDestroyed,
            webContentsGetMainFrame = webContentsGetMainFrame,
            executeJsInIsolatedWorld = executeJsInIsolatedWorld,
        )
    }

    private fun findWebContentsField(popupContentsClass: Class<*>, classLoader: ClassLoader): Field? {
        val webContentsClass = runCatching {
            Class.forName(ModuleConfig.WEB_CONTENTS_CLASS, false, classLoader)
        }.getOrNull() ?: return null
        return popupContentsClass.declaredFields.firstOrNull { field ->
            !Modifier.isStatic(field.modifiers) && webContentsClass.isAssignableFrom(field.type)
        }?.apply { isAccessible = true }
    }

    private fun extractWebContents(popupContents: Any): Any? {
        val field = cachedWebContentsField ?: findWebContentsField(
            popupContents.javaClass,
            popupContents.javaClass.classLoader ?: return null,
        )?.also { cachedWebContentsField = it } ?: return null
        return field.get(popupContents)
    }

    private fun resolvePopupWindowHandles(popupContents: Any): PopupWindowHandles? {
        val popupController = findPopupController(popupContents) ?: return null
        var activity: Activity? = null
        var anchoredPopupWindow: Any? = null

        for (field in popupController.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(popupController)
            }.getOrNull() ?: continue

            if (activity == null && value is Activity) {
                activity = value
            } else if (anchoredPopupWindow == null && looksLikeAnchoredPopupWindow(value)) {
                anchoredPopupWindow = value
            }
        }

        val resolvedActivity = activity ?: return null
        var popupWindow: PopupWindow? = null
        var rectProvider: View.OnLayoutChangeListener? = null
        var setDesiredSizeMethod: Method? = null

        if (anchoredPopupWindow != null) {
            setDesiredSizeMethod = findSetDesiredContentSizeMethod(anchoredPopupWindow.javaClass)
            for (field in anchoredPopupWindow.javaClass.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(anchoredPopupWindow)
                }.getOrNull() ?: continue

                if (popupWindow == null && value is PopupWindow) {
                    popupWindow = value
                } else if (rectProvider == null && value is View.OnLayoutChangeListener) {
                    // Distinguish the decorView visible-frame provider (r20 extends RectProvider)
                    // from the dismiss-on-resize listener (qcv implements OnLayoutChangeListener
                    // directly and holds a dismiss Runnable).
                    if (isVisibleFrameRectProvider(value.javaClass)) {
                        rectProvider = value
                    }
                }
            }
        }

        return PopupWindowHandles(
            activity = resolvedActivity,
            anchoredPopupWindow = anchoredPopupWindow,
            popupWindow = popupWindow,
            rectProvider = rectProvider,
            setDesiredSizeMethod = setDesiredSizeMethod,
        )
    }

    private fun findPopupController(popupContents: Any): Any? {
        for (field in popupContents.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            val candidate = runCatching {
                field.isAccessible = true
                field.get(popupContents)
            }.getOrNull() ?: continue
            if (hasDirectActivityField(candidate)) return candidate

            for (innerField in candidate.javaClass.declaredFields) {
                if (Modifier.isStatic(innerField.modifiers) || innerField.type.isPrimitive) continue
                val nested = runCatching {
                    innerField.isAccessible = true
                    innerField.get(candidate)
                }.getOrNull() ?: continue
                if (hasDirectActivityField(nested)) return nested
            }
        }
        return null
    }

    private fun hasDirectActivityField(obj: Any): Boolean {
        if (obj is Activity || obj is View) return false
        return obj.javaClass.declaredFields.any { field ->
            !Modifier.isStatic(field.modifiers) && Activity::class.java.isAssignableFrom(field.type)
        }
    }

    private fun looksLikeAnchoredPopupWindow(candidate: Any): Boolean {
        if (candidate !is View.OnTouchListener) return false
        return findSetDesiredContentSizeMethod(candidate.javaClass) != null
    }

    private fun findSetDesiredContentSizeMethod(clazz: Class<*>): Method? {
        val matches = clazz.declaredMethods.filter { method ->
            !Modifier.isStatic(method.modifiers) &&
                !method.isSynthetic &&
                !method.isBridge &&
                method.returnType == Void.TYPE &&
                method.parameterCount == 3 &&
                method.parameterTypes[0] == Int::class.javaPrimitiveType &&
                method.parameterTypes[1] == Int::class.javaPrimitiveType &&
                method.parameterTypes[2] == Boolean::class.javaPrimitiveType
        }
        return if (matches.size == 1) {
            matches[0].apply { isAccessible = true }
        } else {
            null
        }
    }

    private fun isVisibleFrameRectProvider(clazz: Class<*>): Boolean {
        if (clazz.superclass == Any::class.java) return false
        val holdsRunnable = clazz.declaredFields.any { field ->
            !Modifier.isStatic(field.modifiers) && Runnable::class.java.isAssignableFrom(field.type)
        }
        if (holdsRunnable) return false
        return hasRectFieldInHierarchy(clazz)
    }

    private fun hasRectFieldInHierarchy(clazz: Class<*>): Boolean {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            val hasRect = current.declaredFields.any { field ->
                !Modifier.isStatic(field.modifiers) && field.type == Rect::class.java
            }
            if (hasRect) return true
            current = current.superclass
        }
        return false
    }
}
