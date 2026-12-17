package com.wupan.chromephoneext.xposed

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable

/**
 * Manages libxposed API 102 hook installation and in-place hot-reload replacement.
 *
 * Follows the same handle-indexing and stale-handle cleanup pattern as xinyi-relay's
 * `LibXposedHookApi`:
 * 1. Indexes `HotReloadedParam.oldHookHandles` by stable `HookHandle.id` and executable signature.
 * 2. Matches reinstalled hooks by stable ID first, then by unique executable signature, calling
 *    `oldHandle.replaceHook(hooker)` so no duplicate hook generations accumulate.
 * 3. Unhooks any stale old handles left unconsumed in `finishHotReload()`.
 */
class HotReloadHookManager(
    private val xposed: XposedInterface,
    private val hookIdPrefix: String = ModuleConfig.HOOK_ID_PREFIX,
    private val onWarn: (String, Throwable?) -> Unit = { _, _ -> },
) {
    data class HotReloadSummary(
        val replaced: Int,
        val newlyInstalled: Int,
        val staleRemoved: Int,
    )

    private val pendingOldHooksById = linkedMapOf<String, ArrayDeque<XposedInterface.HookHandle>>()
    private val pendingOldHooksByExecutable = linkedMapOf<String, ArrayDeque<XposedInterface.HookHandle>>()
    private val pendingOldHooks = linkedSetOf<XposedInterface.HookHandle>()

    private var replacingOldHooks = false
    private var replacedHookCount = 0
    private var newlyInstalledHookCount = 0

    fun beginHotReload(oldHandles: List<XposedInterface.HookHandle>) {
        replacingOldHooks = true
        replacedHookCount = 0
        newlyInstalledHookCount = 0
        pendingOldHooksById.clear()
        pendingOldHooksByExecutable.clear()
        pendingOldHooks.clear()

        oldHandles.forEach { handle ->
            pendingOldHooks += handle
            val id = handle.id
            if (!id.isNullOrBlank()) {
                pendingOldHooksById.getOrPut(id) { ArrayDeque() }.addLast(handle)
                parseExecutableSignature(id)?.let { signature ->
                    pendingOldHooksByExecutable.getOrPut(signature) { ArrayDeque() }.addLast(handle)
                }
            } else {
                runCatching { buildExecutableSignature(handle.executable) }.getOrNull()?.let { signature ->
                    pendingOldHooksByExecutable.getOrPut(signature) { ArrayDeque() }.addLast(handle)
                }
            }
        }
    }

    fun hookOrReplace(
        executable: Executable,
        stableKey: String,
        exceptionMode: XposedInterface.ExceptionMode = XposedInterface.ExceptionMode.PROTECTIVE,
        priority: Int = XposedInterface.PRIORITY_DEFAULT,
        hooker: XposedInterface.Hooker,
    ): XposedInterface.HookHandle {
        val hookId = buildHookId(executable, stableKey)
        val executableSignature = buildExecutableSignature(executable)
        val oldHandle = takePendingHook(pendingOldHooksById[hookId])
            ?: takeUniquePendingHookByExecutable(executableSignature)

        if (oldHandle != null) {
            replacedHookCount += 1
            return oldHandle.replaceHook(hooker)
        }

        newlyInstalledHookCount += 1
        return xposed.hook(executable)
            .setId(hookId)
            .setPriority(priority)
            .setExceptionMode(exceptionMode)
            .intercept(hooker)
    }

    fun finishHotReload(): HotReloadSummary {
        val staleHandles = pendingOldHooks.toList()
        staleHandles.forEach { handle ->
            runCatching { handle.unhook() }
                .onFailure { error ->
                    onWarn("Failed to unhook stale hot-reload handle: ${handle.id}", error)
                }
        }
        val summary = HotReloadSummary(
            replaced = replacedHookCount,
            newlyInstalled = newlyInstalledHookCount,
            staleRemoved = staleHandles.size,
        )
        clearPendingState()
        return summary
    }

    fun abortHotReload() {
        clearPendingState()
    }

    fun buildHookId(executable: Executable, stableKey: String): String {
        return "$hookIdPrefix:$stableKey@${buildExecutableSignature(executable)}"
    }

    fun buildExecutableSignature(executable: Executable): String {
        val params = executable.parameterTypes.joinToString(",") { it.name }
        return "${executable.declaringClass.name}#${executable.name}($params)"
    }

    private fun clearPendingState() {
        pendingOldHooksById.clear()
        pendingOldHooksByExecutable.clear()
        pendingOldHooks.clear()
        replacingOldHooks = false
    }

    private fun takePendingHook(queue: ArrayDeque<XposedInterface.HookHandle>?): XposedInterface.HookHandle? {
        if (!replacingOldHooks || queue == null) return null
        while (queue.isNotEmpty()) {
            val handle = queue.removeFirst()
            if (pendingOldHooks.remove(handle)) return handle
        }
        return null
    }

    private fun takeUniquePendingHookByExecutable(executableSignature: String): XposedInterface.HookHandle? {
        if (!replacingOldHooks) return null
        val queue = pendingOldHooksByExecutable[executableSignature] ?: return null
        var candidate: XposedInterface.HookHandle? = null
        var liveCount = 0
        queue.forEach { handle ->
            if (handle in pendingOldHooks) {
                liveCount += 1
                candidate = handle
                if (liveCount > 1) return null
            }
        }
        val matched = candidate ?: return null
        if (!queue.remove(matched)) return null
        return if (pendingOldHooks.remove(matched)) matched else null
    }

    private fun parseExecutableSignature(hookId: String): String? {
        if (!hookId.startsWith("$hookIdPrefix:")) return null
        val signature = hookId.substringAfter('@', missingDelimiterValue = "")
        return signature.ifBlank { null }
    }
}
