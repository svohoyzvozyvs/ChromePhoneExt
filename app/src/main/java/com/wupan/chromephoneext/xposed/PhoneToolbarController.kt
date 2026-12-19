package com.wupan.chromephoneext.xposed

import android.content.Context
import android.content.res.Configuration
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dynamic proxy wrapping individual `ToolbarWidthConsumer` entries inside `ToolbarTablet`
 * so narrow phone screens render a clean phone-native toolbar (`[Home] [URL] [+] [Tabs] [Menu]`).
 *
 * Kept non-obfuscated via ProGuard so a hot-reloaded module classloader can unwrap and replace
 * proxies installed by an earlier classloader generation without nesting.
 */
class PhoneToolbarConsumerProxy(
    @JvmField val delegate: Any,
    private val action: ConsumerSlotAction,
    private val isActiveNarrowPhone: () -> Boolean,
    private val densityProvider: () -> Float,
) : InvocationHandler {

    override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
        when (method.name) {
            "equals" -> {
                val other = args?.firstOrNull() ?: return false
                return delegate == unwrapProxy(other)
            }
            "hashCode" -> return delegate.hashCode()
            "toString" -> return "PhoneToolbarConsumerProxy($action, $delegate)"
        }

        if (isWidthAllocationMethod(method, args) && isActiveNarrowPhone()) {
            val nonNullArgs = args!!
            val availableWidth = nonNullArgs[0] as Int
            return when (action) {
                ConsumerSlotAction.KEEP -> invokeDelegate(method, nonNullArgs)
                ConsumerSlotAction.CAP_LOCATION_BAR_MIN -> {
                    val capped = PhoneToolbarPolicy.computeCappedLocationBarWidthPx(
                        availableWidthPx = availableWidth,
                        density = densityProvider(),
                    )
                    invokeDelegate(method, withFirstArg(nonNullArgs, capped))
                }
                ConsumerSlotAction.PASS_ZERO_KEEP_RESULT -> {
                    invokeDelegate(method, withFirstArg(nonNullArgs, 0))
                }
                ConsumerSlotAction.SUPPRESS -> {
                    invokeDelegate(method, withFirstArg(nonNullArgs, 0))
                    0
                }
            }
        }

        return invokeDelegate(method, args)
    }

    private fun withFirstArg(args: Array<out Any?>, firstArg: Any?): Array<Any?> {
        return Array(args.size) { index -> if (index == 0) firstArg else args[index] }
    }

    private fun invokeDelegate(method: Method, args: Array<out Any?>?): Any? {
        return try {
            if (args == null) method.invoke(delegate) else method.invoke(delegate, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }

    companion object {
        private const val PROXY_CLASS_NAME = "com.wupan.chromephoneext.xposed.PhoneToolbarConsumerProxy"

        fun isWidthAllocationMethod(method: Method, args: Array<out Any?>?): Boolean {
            return method.returnType == Int::class.javaPrimitiveType &&
                args != null &&
                args.isNotEmpty() &&
                args[0] is Int
        }

        fun unwrapProxy(candidate: Any): Any {
            var current = candidate
            var depth = 0
            while (Proxy.isProxyClass(current.javaClass) && depth < 8) {
                val handler = runCatching { Proxy.getInvocationHandler(current) }.getOrNull() ?: break
                if (handler is PhoneToolbarConsumerProxy) {
                    current = handler.delegate
                    depth += 1
                    continue
                }
                if (handler.javaClass.name == PROXY_CLASS_NAME) {
                    val next = runCatching {
                        handler.javaClass.getDeclaredField("delegate")
                            .apply { isAccessible = true }
                            .get(handler)
                    }.getOrNull() ?: break
                    current = next
                    depth += 1
                    continue
                }
                break
            }
            return current
        }

        fun isCurrentGenerationProxy(candidate: Any): Boolean {
            if (!Proxy.isProxyClass(candidate.javaClass)) return false
            val handler = runCatching { Proxy.getInvocationHandler(candidate) }.getOrNull()
            return handler is PhoneToolbarConsumerProxy
        }
    }
}

/**
 * Coordinates phone-native toolbar layout on `ToolbarTablet` and restores phone adaptive
 * button selection (`+` New Tab) without hardcoding obfuscated Chrome class or method names.
 */
internal class PhoneToolbarController(
    private val isModuleEnabled: () -> Boolean,
    private val isPhoneNativeEnabled: () -> Boolean,
    private val suppressBucketOverride: ThreadLocal<Boolean>,
    private val getHookManager: () -> HotReloadHookManager,
    private val logInfo: (String) -> Unit,
    private val logWarn: (String, Throwable?) -> Unit,
) {
    private class ToolbarState(
        @Volatile var isNarrowPhone: Boolean = true,
        @Volatile var density: Float = 1f,
        var lastRawConsumers: Array<Any?>? = null,
        var lastWrapped: Boolean = false,
    )

    private val toolbarMeasureHookInstalled = AtomicBoolean(false)
    private val layoutListenerHookInstalled = AtomicBoolean(false)
    private val hookedBehaviorClasses = ConcurrentHashMap.newKeySet<String>()
    private val hookedNewTabClasses = ConcurrentHashMap.newKeySet<String>()
    private val consumersFieldByClass = ConcurrentHashMap<Class<*>, Field>()

    @Volatile
    private var toolbarControlContainerClass: Class<*>? = null

    private val trackedToolbars = Collections.synchronizedMap(WeakHashMap<ViewGroup, ToolbarState>())

    fun resetForHotReload() {
        toolbarMeasureHookInstalled.set(false)
        layoutListenerHookInstalled.set(false)
        hookedBehaviorClasses.clear()
        hookedNewTabClasses.clear()
        consumersFieldByClass.clear()
        toolbarControlContainerClass = null
    }

    fun installHooks(classLoader: ClassLoader, phase: String) {
        installViewLayoutListenerHook(classLoader, phase)
        installToolbarTabletMeasureHook(classLoader, phase)
    }

    fun requestRelayoutAll() {
        val snapshot = synchronized(trackedToolbars) { trackedToolbars.keys.toList() }
        snapshot.forEach { toolbar ->
            runCatching {
                if (toolbar.isAttachedToWindow) {
                    toolbar.post { runCatching { toolbar.requestLayout() } }
                }
            }
        }
    }

    private fun installToolbarTabletMeasureHook(classLoader: ClassLoader, phase: String) {
        val toolbarTabletClass = runCatching {
            Class.forName(ModuleConfig.TOOLBAR_TABLET_CLASS, false, classLoader)
        }.getOrNull() ?: return

        if (!toolbarMeasureHookInstalled.compareAndSet(false, true)) return

        runCatching {
            val onMeasureMethod = toolbarTabletClass.getDeclaredMethod(
                "onMeasure",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            getHookManager().hookOrReplace(
                executable = onMeasureMethod,
                stableKey = ModuleConfig.HOOK_KEY_TOOLBAR_TABLET_ON_MEASURE,
                exceptionMode = XposedInterface.ExceptionMode.PROTECTIVE,
                hooker = XposedInterface.Hooker { chain ->
                    val toolbar = chain.thisObject as? ViewGroup
                    val widthMeasureSpec = chain.getArg(0) as? Int
                    if (toolbar != null && widthMeasureSpec != null) {
                        runCatching { onBeforeToolbarMeasure(toolbar, widthMeasureSpec) }
                            .onFailure { err ->
                                logWarn("ToolbarTablet.onMeasure pre-hook failed", err)
                            }
                    }
                    chain.proceed()
                },
            )
            logInfo("Installed ToolbarTablet#onMeasure hook (phase=$phase)")
        }.onFailure { err ->
            toolbarMeasureHookInstalled.set(false)
            logWarn("Failed to hook ToolbarTablet#onMeasure (phase=$phase)", err)
        }
    }

    private fun installViewLayoutListenerHook(classLoader: ClassLoader, phase: String) {
        runCatching {
            Class.forName(ModuleConfig.TOOLBAR_CONTROL_CONTAINER_CLASS, false, classLoader)
        }.getOrNull()?.let { toolbarControlContainerClass = it }

        if (!layoutListenerHookInstalled.compareAndSet(false, true)) return

        runCatching {
            val addListenerMethod = View::class.java.getDeclaredMethod(
                "addOnLayoutChangeListener",
                View.OnLayoutChangeListener::class.java,
            )
            getHookManager().hookOrReplace(
                executable = addListenerMethod,
                stableKey = ModuleConfig.HOOK_KEY_VIEW_ADD_LAYOUT_CHANGE_LISTENER,
                exceptionMode = XposedInterface.ExceptionMode.PROTECTIVE,
                hooker = XposedInterface.Hooker { chain ->
                    val view = chain.thisObject as? View
                    val listener = chain.getArg(0)
                    if (view != null && listener != null && isToolbarControlContainer(view)) {
                        runCatching { inspectAdaptiveToolbarListener(view, listener) }
                            .onFailure { err ->
                                logWarn("Failed inspecting ToolbarControlContainer listener", err)
                            }
                    }
                    chain.proceed()
                },
            )
            logInfo("Installed View#addOnLayoutChangeListener hook (phase=$phase)")
        }.onFailure { err ->
            layoutListenerHookInstalled.set(false)
            logWarn("Failed to hook View#addOnLayoutChangeListener (phase=$phase)", err)
        }
    }

    private fun isToolbarControlContainer(view: View): Boolean {
        val cached = toolbarControlContainerClass
        if (cached != null) return view.javaClass === cached
        if (view.javaClass.name == ModuleConfig.TOOLBAR_CONTROL_CONTAINER_CLASS) {
            toolbarControlContainerClass = view.javaClass
            return true
        }
        return false
    }

    private fun onBeforeToolbarMeasure(toolbarTablet: ViewGroup, widthMeasureSpec: Int) {
        val resources = toolbarTablet.resources
        val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
        val measuredWidthPx = View.MeasureSpec.getSize(widthMeasureSpec)
        val widthDp = if (measuredWidthPx > 0) {
            measuredWidthPx / density
        } else {
            resources.configuration.screenWidthDp.toFloat()
        }

        val state = synchronized(trackedToolbars) {
            trackedToolbars.getOrPut(toolbarTablet) { ToolbarState() }
        }
        state.density = density
        state.isNarrowPhone = PhoneToolbarPolicy.isNarrowPhoneWidth(widthDp)

        if (isModuleEnabled() && isPhoneNativeEnabled()) {
            ensureConsumersWrapped(toolbarTablet, state)
        }
    }

    private fun ensureConsumersWrapped(toolbarTablet: ViewGroup, state: ToolbarState) {
        val field = findConsumersArrayField(toolbarTablet) ?: return
        @Suppress("UNCHECKED_CAST")
        val consumers = field.get(toolbarTablet) as? Array<Any?> ?: return
        val consumerInterface = field.type.componentType ?: return
        if (!consumerInterface.isInterface) return

        val rawConsumers = Array<Any?>(consumers.size) { index ->
            consumers[index]?.let { PhoneToolbarConsumerProxy.unwrapProxy(it) }
        }

        val alreadySynced = state.lastWrapped &&
            state.lastRawConsumers != null &&
            state.lastRawConsumers!!.size == rawConsumers.size &&
            rawConsumers.indices.all { i ->
                val raw = rawConsumers[i]
                val current = consumers[i]
                state.lastRawConsumers!![i] === raw &&
                    (current == null || current === raw || PhoneToolbarConsumerProxy.isCurrentGenerationProxy(current))
            }
        if (alreadySynced) return

        val anchors = findToolbarAnchors(toolbarTablet) ?: return
        val extensionsCoordinator = findExtensionsCoordinator(toolbarTablet, anchors, rawConsumers)

        val descriptors = mutableListOf<ConsumerSlotDescriptor>()
        for (i in rawConsumers.indices) {
            val raw = rawConsumers[i] ?: continue
            descriptors += ConsumerSlotDescriptor(
                index = i,
                holdsToolbarLayout = hasDirectFieldReference(raw, anchors.toolbarLinearLayout),
                referencesHomeButton = anchors.homeButton != null && referencesObject(raw, anchors.homeButton, maxDepth = 2),
                referencesTabSwitcher = anchors.tabSwitcher != null && referencesObject(raw, anchors.tabSwitcher, maxDepth = 2),
                referencesMenuButton = anchors.menuButton != null && referencesObject(raw, anchors.menuButton, maxDepth = 2),
                isSimpleToolbarTabletInner = isSimpleToolbarTabletInner(raw, toolbarTablet),
                isExtensionsCoordinatorInner = extensionsCoordinator != null &&
                    hasDirectFieldReference(raw, extensionsCoordinator),
                booleanFieldCount = countDeclaredBooleanFields(raw.javaClass),
            )
        }

        val actions = PhoneToolbarPolicy.classifyConsumerSlots(descriptors)
        val hasMenuAnchorMatched = anchors.menuButton == null || descriptors.any { it.referencesMenuButton }
        val hasTabSwitcherMatched = anchors.tabSwitcher == null || descriptors.any { it.referencesTabSwitcher }
        if (
            actions.values.none { it == ConsumerSlotAction.CAP_LOCATION_BAR_MIN } ||
            !hasMenuAnchorMatched ||
            !hasTabSwitcherMatched
        ) {
            // Consumers not fully initialized yet (or unrecognized Chrome layout); stay non-destructive.
            return
        }

        var wrappedCount = 0
        for (i in rawConsumers.indices) {
            val raw = rawConsumers[i] ?: continue
            val action = actions[i] ?: continue
            if (action == ConsumerSlotAction.KEEP) {
                if (consumers[i] !== raw) {
                    consumers[i] = raw
                }
            } else {
                val proxy = Proxy.newProxyInstance(
                    consumerInterface.classLoader,
                    arrayOf(consumerInterface),
                    PhoneToolbarConsumerProxy(
                        delegate = raw,
                        action = action,
                        isActiveNarrowPhone = {
                            isModuleEnabled() && isPhoneNativeEnabled() && state.isNarrowPhone
                        },
                        densityProvider = { state.density },
                    ),
                )
                consumers[i] = proxy
                wrappedCount += 1
            }
        }

        state.lastRawConsumers = rawConsumers
        state.lastWrapped = true
        val keptIndices = actions.filterValues { it == ConsumerSlotAction.KEEP }.keys
        val capIndices = actions.filterValues { it == ConsumerSlotAction.CAP_LOCATION_BAR_MIN }.keys
        val extZeroIndices = actions.filterValues { it == ConsumerSlotAction.PASS_ZERO_KEEP_RESULT }.keys
        logInfo(
            "Configured phone-native ToolbarTablet consumers: " +
                "keep=$keptIndices capUrl=$capIndices extZero=$extZeroIndices wrapped=$wrappedCount",
        )
    }

    private fun inspectAdaptiveToolbarListener(controlContainer: View, listener: Any) {
        val controller = findCapturedAdaptiveController(controlContainer, listener) ?: return
        val mapField = findMapField(controller.javaClass)
        val behaviorField = findAdaptiveBehaviorField(controller)

        if (behaviorField != null) {
            val behavior = runCatching { behaviorField.get(controller) }.getOrNull()
            if (behavior != null) {
                hookAdaptiveBehaviorClass(
                    behaviorClass = behavior.javaClass,
                    controllerClass = controller.javaClass,
                    controller = controller,
                    mapField = mapField,
                    context = controlContainer.context,
                )
            }
        }

        if (mapField != null) {
            maybeHookNewTabProvider(controller, mapField, controlContainer.context)
        }
    }

    private fun hookAdaptiveBehaviorClass(
        behaviorClass: Class<*>,
        controllerClass: Class<*>,
        controller: Any,
        mapField: Field?,
        context: Context,
    ) {
        val classKey = behaviorClass.name
        if (!hookedBehaviorClasses.add(classKey)) return

        val methods = behaviorClass.declaredMethods.filter { method ->
            !Modifier.isStatic(method.modifiers) &&
                !method.isSynthetic &&
                !method.isBridge &&
                method.name !in OBJECT_METHOD_NAMES &&
                !(method.returnType == Void.TYPE && method.parameterCount == 0)
        }

        val manager = getHookManager()
        var hookedCount = 0
        for (method in methods) {
            val isRegisterMethod = method.returnType == Void.TYPE &&
                method.parameterTypes.any { param ->
                    param != Any::class.java && param.isAssignableFrom(controllerClass)
                }
            val stableKey = "${ModuleConfig.HOOK_KEY_ADAPTIVE_BEHAVIOR_PREFIX}:${behaviorClass.simpleName}#${method.name}"
            runCatching {
                manager.hookOrReplace(
                    executable = method,
                    stableKey = stableKey,
                    exceptionMode = XposedInterface.ExceptionMode.PROTECTIVE,
                    hooker = XposedInterface.Hooker { chain ->
                        val active = shouldSuppressAdaptiveTabletBucket(context)
                        val result = if (active) {
                            withSuppressedBucketOverride { chain.proceed() }
                        } else {
                            chain.proceed()
                        }
                        if (isRegisterMethod && mapField != null) {
                            runCatching {
                                val targetController = chain.args.firstOrNull {
                                    it != null && controllerClass.isInstance(it)
                                } ?: controller
                                maybeHookNewTabProvider(targetController, mapField, context)
                            }.onFailure { err ->
                                logWarn("Post-registerPerSurfaceButtons NewTab hook failed", err)
                            }
                        }
                        result
                    },
                )
                hookedCount += 1
            }.onFailure { err ->
                logWarn("Failed hooking adaptive behavior method ${behaviorClass.name}#${method.name}", err)
            }
        }
        logInfo("Hooked $hookedCount AdaptiveToolbarBehavior methods on ${behaviorClass.name}")
    }

    private fun maybeHookNewTabProvider(controller: Any, mapField: Field, context: Context) {
        val map = runCatching { mapField.get(controller) as? Map<*, *> }.getOrNull() ?: return
        val newTabProvider = map[ModuleConfig.ADAPTIVE_VARIANT_NEW_TAB] ?: return

        if (shouldSuppressAdaptiveTabletBucket(context)) {
            clearSingleBooleanTabletFlag(newTabProvider)
        }

        val providerClass = newTabProvider.javaClass
        if (!hookedNewTabClasses.add(providerClass.name)) return

        val configMethod = providerClass.declaredMethods.firstOrNull { method ->
            !Modifier.isStatic(method.modifiers) &&
                !method.isSynthetic &&
                !method.isBridge &&
                method.returnType == Void.TYPE &&
                method.parameterTypes.size == 1 &&
                method.parameterTypes[0] == Configuration::class.java
        } ?: return

        runCatching {
            getHookManager().hookOrReplace(
                executable = configMethod,
                stableKey = ModuleConfig.HOOK_KEY_NEW_TAB_CONFIG_CHANGED,
                exceptionMode = XposedInterface.ExceptionMode.PROTECTIVE,
                hooker = XposedInterface.Hooker { chain ->
                    val config = chain.getArg(0) as? Configuration
                    val narrow = isModuleEnabled() &&
                        isPhoneNativeEnabled() &&
                        (config == null || PhoneToolbarPolicy.isNarrowPhoneWidth(config.screenWidthDp.toFloat()))
                    if (narrow) {
                        withSuppressedBucketOverride { chain.proceed() }
                    } else {
                        chain.proceed()
                    }
                },
            )
            logInfo("Hooked OptionalNewTabButtonController#onConfigurationChanged on ${providerClass.name}")
        }.onFailure { err ->
            hookedNewTabClasses.remove(providerClass.name)
            logWarn("Failed hooking OptionalNewTabButtonController#onConfigurationChanged", err)
        }
    }

    private fun clearSingleBooleanTabletFlag(newTabProvider: Any) {
        val booleanFields = newTabProvider.javaClass.declaredFields.filter { field ->
            !Modifier.isStatic(field.modifiers) && field.type == Boolean::class.javaPrimitiveType
        }
        if (booleanFields.size == 1) {
            runCatching {
                booleanFields[0].apply { isAccessible = true }.setBoolean(newTabProvider, false)
            }
        }
    }

    private fun shouldSuppressAdaptiveTabletBucket(context: Context): Boolean {
        if (!isModuleEnabled() || !isPhoneNativeEnabled()) return false
        val widthDp = context.resources.configuration.screenWidthDp.toFloat()
        return PhoneToolbarPolicy.isNarrowPhoneWidth(widthDp)
    }

    private inline fun <T> withSuppressedBucketOverride(block: () -> T): T {
        val previous = suppressBucketOverride.get() == true
        suppressBucketOverride.set(true)
        return try {
            block()
        } finally {
            suppressBucketOverride.set(previous)
        }
    }

    private fun findCapturedAdaptiveController(controlContainer: View, listener: Any): Any? {
        for (field in listener.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            val candidate = runCatching {
                field.isAccessible = true
                field.get(listener)
            }.getOrNull() ?: continue
            if (candidate === controlContainer || candidate is View || candidate is Context) continue
            if (looksLikeAdaptiveToolbarController(candidate, controlContainer)) {
                return candidate
            }
        }
        return null
    }

    private fun looksLikeAdaptiveToolbarController(candidate: Any, controlContainer: View): Boolean {
        var hasMap = false
        var hasControlContainerRef = false
        var hasContext = false
        for (field in candidate.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(candidate)
            }.getOrNull() ?: continue
            if (value is Map<*, *>) hasMap = true
            if (value === controlContainer) hasControlContainerRef = true
            if (value is Context) hasContext = true
        }
        return hasMap && hasControlContainerRef && hasContext
    }

    private fun findMapField(clazz: Class<*>): Field? {
        return clazz.declaredFields.firstOrNull { field ->
            !Modifier.isStatic(field.modifiers) && Map::class.java.isAssignableFrom(field.type)
        }?.apply { isAccessible = true }
    }

    private fun findAdaptiveBehaviorField(controller: Any): Field? {
        val controllerClass = controller.javaClass
        for (field in controllerClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(controller)
            }.getOrNull() ?: continue
            if (
                value === controller ||
                value is View ||
                value is Context ||
                value is Map<*, *> ||
                value is Iterable<*>
            ) {
                continue
            }
            val methods = value.javaClass.declaredMethods.filter {
                !Modifier.isStatic(it.modifiers) && !it.isSynthetic && !it.isBridge
            }
            val declaresRegisterMethod = methods.any { method ->
                method.returnType == Void.TYPE &&
                    method.parameterTypes.any { param ->
                        param != Any::class.java && param.isAssignableFrom(controllerClass)
                    }
            }
            val declaresResultFilter = methods.any { method ->
                method.returnType == Int::class.javaPrimitiveType &&
                    method.parameterTypes.size == 1 &&
                    List::class.java.isAssignableFrom(method.parameterTypes[0])
            }
            if (declaresRegisterMethod && declaresResultFilter) {
                return field
            }
        }
        return null
    }

    private fun findConsumersArrayField(toolbarTablet: ViewGroup): Field? {
        consumersFieldByClass[toolbarTablet.javaClass]?.let { return it }
        val found = toolbarTablet.javaClass.declaredFields.firstOrNull { field ->
            if (Modifier.isStatic(field.modifiers)) return@firstOrNull false
            val type = field.type
            if (!type.isArray || !type.componentType.isInterface) return@firstOrNull false
            val arr = runCatching {
                field.isAccessible = true
                field.get(toolbarTablet) as? Array<*>
            }.getOrNull()
            arr != null && arr.size >= 8
        }
        if (found != null) {
            found.isAccessible = true
            consumersFieldByClass[toolbarTablet.javaClass] = found
        }
        return found
    }

    private data class ToolbarAnchors(
        val toolbarLinearLayout: LinearLayout,
        val homeButton: View?,
        val tabSwitcher: View?,
        val menuButton: View?,
        val locationBarHolder: View?,
    )

    private fun findToolbarAnchors(toolbarTablet: ViewGroup): ToolbarAnchors? {
        var linearLayout: LinearLayout? = null
        for (i in 0 until toolbarTablet.childCount) {
            val child = toolbarTablet.getChildAt(i)
            if (child is LinearLayout) {
                linearLayout = child
                break
            }
        }
        val layout = linearLayout ?: return null

        var homeButton: View? = null
        var tabSwitcher: View? = null
        var menuButton: View? = null
        var locationBarHolder: View? = null

        for (i in 0 until layout.childCount) {
            val child = layout.getChildAt(i)
            when {
                child.javaClass.name == ModuleConfig.HOME_BUTTON_CLASS -> homeButton = child
                child.javaClass.name == ModuleConfig.TAB_SWITCHER_BUTTON_CLASS -> tabSwitcher = child
                child.javaClass.name == ModuleConfig.MENU_BUTTON_CLASS -> menuButton = child
                containsDescendantClass(child, ModuleConfig.MENU_BUTTON_CLASS) -> {
                    menuButton = findDescendantClass(child, ModuleConfig.MENU_BUTTON_CLASS) ?: child
                }
                containsDescendantClass(child, ModuleConfig.LOCATION_BAR_TABLET_CLASS) -> {
                    locationBarHolder = child
                }
            }
        }

        return ToolbarAnchors(
            toolbarLinearLayout = layout,
            homeButton = homeButton,
            tabSwitcher = tabSwitcher,
            menuButton = menuButton,
            locationBarHolder = locationBarHolder,
        )
    }

    private fun findExtensionsCoordinator(
        toolbarTablet: ViewGroup,
        anchors: ToolbarAnchors,
        rawConsumers: Array<Any?>,
    ): Any? {
        val locationBarIndex = anchors.locationBarHolder?.let {
            anchors.toolbarLinearLayout.indexOfChild(it)
        } ?: -1
        val trailingLinearLayouts = mutableSetOf<View>()
        for (i in 0 until anchors.toolbarLinearLayout.childCount) {
            if (i <= locationBarIndex) continue
            val child = anchors.toolbarLinearLayout.getChildAt(i)
            if (child is LinearLayout && child !== anchors.tabSwitcher && child !== anchors.menuButton) {
                trailingLinearLayouts += child
            }
        }
        if (trailingLinearLayouts.isEmpty()) return null

        val refCounts = IdentityHashMap<Any, Int>()
        for (consumer in rawConsumers) {
            if (consumer == null) continue
            for (field in consumer.javaClass.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(consumer)
                }.getOrNull() ?: continue
                if (value === toolbarTablet || value is View || value is Context) continue
                refCounts[value] = (refCounts[value] ?: 0) + 1
            }
        }

        return refCounts.entries
            .filter { it.value >= 2 }
            .sortedByDescending { it.value }
            .map { it.key }
            .firstOrNull { candidate ->
                trailingLinearLayouts.any { extContainer ->
                    hasDirectFieldReference(candidate, extContainer)
                }
            }
    }

    private fun isSimpleToolbarTabletInner(consumer: Any, toolbarTablet: ViewGroup): Boolean {
        if (consumer.javaClass.superclass != Any::class.java) return false
        if (consumer is View.OnClickListener) return false
        return hasDirectFieldReference(consumer, toolbarTablet)
    }

    private fun countDeclaredBooleanFields(clazz: Class<*>): Int {
        return clazz.declaredFields.count { field ->
            !Modifier.isStatic(field.modifiers) && field.type == Boolean::class.javaPrimitiveType
        }
    }

    private fun hasDirectFieldReference(holder: Any, target: Any): Boolean {
        var clazz: Class<*>? = holder.javaClass
        while (clazz != null && clazz != Any::class.java) {
            for (field in clazz.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(holder)
                }.getOrNull()
                if (value === target) return true
            }
            clazz = clazz.superclass
        }
        return false
    }

    private fun referencesObject(root: Any, target: Any, maxDepth: Int): Boolean {
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        fun dfs(current: Any, depth: Int): Boolean {
            if (current === target) return true
            if (depth >= maxDepth || !visited.add(current)) return false
            if (current is Context || current is Class<*>) return false
            var clazz: Class<*>? = current.javaClass
            while (clazz != null && clazz != Any::class.java) {
                for (field in clazz.declaredFields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val value = runCatching {
                        field.isAccessible = true
                        field.get(current)
                    }.getOrNull() ?: continue
                    if (value === target) return true
                    if (value !is View && value !is Context && value !is String && value !is Number) {
                        if (dfs(value, depth + 1)) return true
                    }
                }
                clazz = clazz.superclass
            }
            return false
        }
        return dfs(root, 0)
    }

    private fun containsDescendantClass(view: View, className: String): Boolean {
        return findDescendantClass(view, className) != null
    }

    private fun findDescendantClass(view: View, className: String): View? {
        if (view.javaClass.name == className) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findDescendantClass(view.getChildAt(i), className)?.let { return it }
            }
        }
        return null
    }

    companion object {
        private val OBJECT_METHOD_NAMES = setOf(
            "equals",
            "hashCode",
            "toString",
            "getClass",
            "notify",
            "notifyAll",
            "wait",
        )
    }
}
