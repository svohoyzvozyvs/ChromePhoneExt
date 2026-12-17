package com.wupan.chromephoneext.xposed

import io.github.libxposed.api.XposedInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Proxy

class HotReloadHookManagerTest {

    private class SampleTarget {
        @Suppress("unused")
        fun getInteger(id: Int): Int = id

        @Suppress("unused")
        fun otherMethod(): Int = 0
    }

    private class FakeHookHandle(
        private val exec: Executable,
        private val hookId: String?,
    ) : XposedInterface.HookHandle {
        var unhooked = false
        var replacedWith: XposedInterface.Hooker? = null

        override fun getExecutable(): Executable = exec
        override fun getId(): String? = hookId
        override fun unhook() {
            unhooked = true
        }

        override fun replaceHook(hooker: XposedInterface.Hooker): XposedInterface.HookHandle {
            replacedWith = hooker
            return this
        }
    }

    private fun fakeXposed(createdHandles: MutableList<FakeHookHandle>): XposedInterface {
        return Proxy.newProxyInstance(
            XposedInterface::class.java.classLoader,
            arrayOf(XposedInterface::class.java),
        ) { _, method, args ->
            if (method.name == "hook") {
                val exec = args[0] as Executable
                var capturedId: String? = null
                lateinit var builder: XposedInterface.HookBuilder
                builder = Proxy.newProxyInstance(
                    XposedInterface.HookBuilder::class.java.classLoader,
                    arrayOf(XposedInterface.HookBuilder::class.java),
                ) { _, bMethod, bArgs ->
                    when (bMethod.name) {
                        "setId" -> {
                            capturedId = bArgs[0] as? String
                            builder
                        }
                        "setPriority", "setExceptionMode" -> builder
                        "intercept" -> {
                            FakeHookHandle(exec, capturedId).also { createdHandles += it }
                        }
                        else -> throw UnsupportedOperationException(bMethod.name)
                    }
                } as XposedInterface.HookBuilder
                builder
            } else {
                throw UnsupportedOperationException(method.name)
            }
        } as XposedInterface
    }

    @Test
    fun hotReloadReplacesMatchingHandleAndUnhooksStaleHandles() {
        val created = mutableListOf<FakeHookHandle>()
        val manager = HotReloadHookManager(fakeXposed(created))
        val targetMethod: Method = SampleTarget::class.java.getDeclaredMethod("getInteger", Int::class.javaPrimitiveType)
        val staleMethod: Method = SampleTarget::class.java.getDeclaredMethod("otherMethod")

        val stableId = manager.buildHookId(targetMethod, ModuleConfig.HOOK_KEY_RESOURCES_GET_INTEGER)
        val oldActive = FakeHookHandle(targetMethod, stableId)
        val oldStale = FakeHookHandle(staleMethod, manager.buildHookId(staleMethod, "obsolete"))

        manager.beginHotReload(listOf(oldActive, oldStale))
        val newHooker = XposedInterface.Hooker { chain -> chain.proceed() }
        val resultHandle = manager.hookOrReplace(
            executable = targetMethod,
            stableKey = ModuleConfig.HOOK_KEY_RESOURCES_GET_INTEGER,
            hooker = newHooker,
        )
        val summary = manager.finishHotReload()

        assertEquals(oldActive, resultHandle)
        assertEquals(newHooker, oldActive.replacedWith)
        assertTrue(oldStale.unhooked)
        assertEquals(0, created.size)
        assertEquals(1, summary.replaced)
        assertEquals(0, summary.newlyInstalled)
        assertEquals(1, summary.staleRemoved)
    }

    @Test
    fun freshInstallCreatesNewHookWithStableId() {
        val created = mutableListOf<FakeHookHandle>()
        val manager = HotReloadHookManager(fakeXposed(created))
        val targetMethod: Method = SampleTarget::class.java.getDeclaredMethod("getInteger", Int::class.javaPrimitiveType)

        val handle = manager.hookOrReplace(
            executable = targetMethod,
            stableKey = ModuleConfig.HOOK_KEY_RESOURCES_GET_INTEGER,
            hooker = XposedInterface.Hooker { chain -> chain.proceed() },
        )

        assertEquals(1, created.size)
        assertEquals(
            "chromephoneext:min_screen_width_bucket@${SampleTarget::class.java.name}#getInteger(int)",
            handle.id,
        )
    }
}
