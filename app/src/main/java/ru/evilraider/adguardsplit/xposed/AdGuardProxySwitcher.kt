package ru.evilraider.adguardsplit.xposed

import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.Executors

/**
 * Triggers AdGuard's built-in automation actions ("proxy_default", "proxy_state")
 * directly inside the AdGuard process (no automation password required and no toast spam).
 *
 * Discovery path (independent of R8 names):
 * 1. Instantiate public non-obfuscated `com.adguard.android.receiver.AutomationReceiver`
 * 2. Read its Kotlin Lazy field holding `AutomationManager`
 * 3. Inside `AutomationManager`, find the `Map` containing keys `"proxy_default"` / `"proxy_state"`
 * 4. Invoke the `(String) -> String` method on the handler
 */
object AdGuardProxySwitcher {

    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var lastRequestedProxy: String? = null

    fun switchProxyAsync(classLoader: ClassLoader, proxyNameOrSpec: String) {
        val trimmed = proxyNameOrSpec.trim()
        if (trimmed.isEmpty()) return
        if (trimmed == lastRequestedProxy) return

        executor.execute {
            try {
                val ok = invokeAutomationHandler(classLoader, "proxy_default", trimmed)
                if (ok) {
                    lastRequestedProxy = trimmed
                    HookState.lastProxySwitch.set(trimmed)
                    XposedBridge.log("[AdGuardSplitProxy] Switched AdGuard outbound proxy to: $trimmed")
                    HookLogger.logEvent("PROXY", "Switched AdGuard proxy_default -> $trimmed")
                } else {
                    XposedBridge.log("[AdGuardSplitProxy] Could not locate proxy_default handler for: $trimmed")
                    HookLogger.logEvent("PROXY", "Failed to locate proxy_default handler for: $trimmed")
                }
            } catch (t: Throwable) {
                XposedBridge.log("[AdGuardSplitProxy] Error switching proxy to $trimmed: $t")
                HookLogger.logEvent("PROXY", "Error switching proxy to $trimmed: $t")
            }
        }
    }

    /**
     * Toggles AdGuard's main "Proxy" switch (same path as AdGuard's UI & official "proxy_state" automation).
     */
    fun setProxyEnabledAsync(
        classLoader: ClassLoader,
        enabled: Boolean,
        onComplete: ((Boolean?) -> Unit)? = null
    ) {
        executor.execute {
            try {
                val ok = invokeAutomationHandler(classLoader, "proxy_state", enabled.toString())
                val actual = readProxyEnabledInternal(classLoader) ?: if (ok) enabled else null
                XposedBridge.log(
                    "[AdGuardSplitProxy] Set AdGuard proxy_state=$enabled (ok=$ok, actual=$actual)"
                )
                HookLogger.logEvent("PROXY", "Set AdGuard proxy_state=$enabled (ok=$ok, actual=$actual)")
                onComplete?.invoke(actual)
            } catch (t: Throwable) {
                XposedBridge.log("[AdGuardSplitProxy] Error toggling AdGuard proxy_state=$enabled: $t")
                HookLogger.logEvent("PROXY", "Error toggling proxy_state=$enabled: $t")
                onComplete?.invoke(null)
            }
        }
    }

    /**
     * Reads AdGuard's current Outbound Proxy ON/OFF state asynchronously.
     */
    fun readProxyEnabledAsync(classLoader: ClassLoader, onComplete: (Boolean?) -> Unit) {
        executor.execute {
            val state = try {
                readProxyEnabledInternal(classLoader)
            } catch (t: Throwable) {
                XposedBridge.log("[AdGuardSplitProxy] Error reading AdGuard proxy state: $t")
                null
            }
            onComplete(state)
        }
    }

    fun resetLastSwitched() {
        lastRequestedProxy = null
    }

    private fun invokeAutomationHandler(
        classLoader: ClassLoader,
        actionKey: String,
        extra: String
    ): Boolean {
        val handler = findAutomationHandler(classLoader, actionKey) ?: return false
        val invokeMethod = findStringToStringMethod(handler.javaClass) ?: return false
        invokeMethod.invoke(handler, extra)
        return true
    }

    /**
     * Reads current OutboundProxy enabled state from OutboundProxyManagerImpl held inside the
     * `"proxy_state"` automation handler.
     *
     * Matches `ParamsForProtection b(boolean integrationEnabled)` structurally (immune to R8 names):
     * the sole `(boolean)` method returning a 2-field data class `(OutboundProxyParams?, Map)`.
     */
    private fun readProxyEnabledInternal(classLoader: ClassLoader): Boolean? {
        val handler = findAutomationHandler(classLoader, "proxy_state") ?: return null
        for (field in handler.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            field.isAccessible = true
            val owner = field.get(handler) ?: continue
            if (owner is String) continue

            val paramsMethod = findParamsForProtectionMethod(owner.javaClass) ?: continue
            val paramsObj = paramsMethod.invoke(owner, false) ?: continue
            val nonStaticFields = paramsObj.javaClass.declaredFields
                .filter { !Modifier.isStatic(it.modifiers) }
            val proxyParamsField = nonStaticFields
                .firstOrNull { !Map::class.java.isAssignableFrom(it.type) }
                ?: continue
            proxyParamsField.isAccessible = true
            return proxyParamsField.get(paramsObj) != null
        }
        return null
    }

    private fun findParamsForProtectionMethod(clazz: Class<*>): Method? {
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java) {
            for (m in c.declaredMethods) {
                if (m.parameterCount != 1 || m.parameterTypes[0] != Boolean::class.javaPrimitiveType) {
                    continue
                }
                val rt = m.returnType
                if (rt.isPrimitive || rt == Void.TYPE || rt == String::class.java) continue
                val nonStaticFields = rt.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
                val hasMapField = nonStaticFields.any { Map::class.java.isAssignableFrom(it.type) }
                val hasNonMapField = nonStaticFields.any { !Map::class.java.isAssignableFrom(it.type) }
                if (nonStaticFields.size == 2 && hasMapField && hasNonMapField) {
                    m.isAccessible = true
                    return m
                }
            }
            c = c.superclass
        }
        return null
    }

    private fun findAutomationHandler(classLoader: ClassLoader, actionKey: String): Any? {
        val receiverClass = classLoader.loadClass("com.adguard.android.receiver.AutomationReceiver")
        val receiver = receiverClass.getDeclaredConstructor().newInstance()

        for (field in receiverClass.declaredFields) {
            field.isAccessible = true
            val lazyObj = field.get(receiver) ?: continue
            val valueMethod = findZeroArgGetValue(lazyObj.javaClass) ?: continue
            val manager = try {
                valueMethod.invoke(lazyObj)
            } catch (_: Throwable) {
                null
            } ?: continue

            val handler = findHandlerInManager(manager, actionKey)
            if (handler != null) return handler
        }
        return null
    }

    private fun findZeroArgGetValue(clazz: Class<*>): Method? {
        return try {
            clazz.getMethod("getValue").takeIf { it.parameterCount == 0 }
        } catch (_: Throwable) {
            null
        }
    }

    private fun findHandlerInManager(manager: Any, actionKey: String): Any? {
        var c: Class<*>? = manager.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (!Map::class.java.isAssignableFrom(f.type)) continue
                f.isAccessible = true
                val map = f.get(manager) as? Map<*, *> ?: continue
                val handler = map[actionKey]
                if (handler != null) return handler
            }
            c = c.superclass
        }
        return null
    }

    private fun findStringToStringMethod(clazz: Class<*>): Method? {
        // Handler implements InterfaceC3646a.InterfaceC1474a:
        // - String a(String extra)   <-- executes action
        // - String b()               <-- returns extraKey ("server" / "enable")
        for (m in clazz.declaredMethods) {
            if (m.parameterCount == 1 &&
                m.parameterTypes[0] == String::class.java &&
                m.returnType == String::class.java
            ) {
                m.isAccessible = true
                return m
            }
        }
        return null
    }
}
