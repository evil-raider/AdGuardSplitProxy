package ru.evilraider.adguardsplit.xposed

import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Method
import java.util.concurrent.Executors

/**
 * Triggers AdGuard's built-in "proxy_default" automation action directly inside
 * the AdGuard process (no automation password required and no toast spam).
 *
 * Discovery path (independent of R8 names):
 * 1. Instantiate public non-obfuscated `com.adguard.android.receiver.AutomationReceiver`
 * 2. Read its Kotlin Lazy field holding `AutomationManager`
 * 3. Inside `AutomationManager`, find the `Map` containing key `"proxy_default"`
 * 4. Invoke the `(String) -> String` method on the `"proxy_default"` handler with the proxy name/spec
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
                val ok = invokeProxyDefault(classLoader, trimmed)
                if (ok) {
                    lastRequestedProxy = trimmed
                    HookState.lastProxySwitch.set(trimmed)
                    XposedBridge.log("[AdGuardSplitProxy] Switched AdGuard outbound proxy to: $trimmed")
                } else {
                    XposedBridge.log("[AdGuardSplitProxy] Could not locate proxy_default handler for: $trimmed")
                }
            } catch (t: Throwable) {
                XposedBridge.log("[AdGuardSplitProxy] Error switching proxy to $trimmed: $t")
            }
        }
    }

    fun resetLastSwitched() {
        lastRequestedProxy = null
    }

    private fun invokeProxyDefault(classLoader: ClassLoader, proxyExtra: String): Boolean {
        val receiverClass = classLoader.loadClass("com.adguard.android.receiver.AutomationReceiver")
        val receiver = receiverClass.getDeclaredConstructor().newInstance()

        // Find Lazy field whose getValue() returns AutomationManager (an object holding Map with "proxy_default")
        for (field in receiverClass.declaredFields) {
            field.isAccessible = true
            val lazyObj = field.get(receiver) ?: continue
            val valueMethod = findZeroArgGetValue(lazyObj.javaClass) ?: continue
            val manager = try {
                valueMethod.invoke(lazyObj)
            } catch (_: Throwable) {
                null
            } ?: continue

            val handler = findProxyDefaultHandler(manager) ?: continue
            val invokeMethod = findStringToStringMethod(handler.javaClass) ?: continue
            invokeMethod.invoke(handler, proxyExtra)
            return true
        }
        return false
    }

    private fun findZeroArgGetValue(clazz: Class<*>): Method? {
        return try {
            clazz.getMethod("getValue").takeIf { it.parameterCount == 0 }
        } catch (_: Throwable) {
            null
        }
    }

    private fun findProxyDefaultHandler(manager: Any): Any? {
        var c: Class<*>? = manager.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (!Map::class.java.isAssignableFrom(f.type)) continue
                f.isAccessible = true
                val map = f.get(manager) as? Map<*, *> ?: continue
                val handler = map["proxy_default"]
                if (handler != null) return handler
            }
            c = c.superclass
        }
        return null
    }

    private fun findStringToStringMethod(clazz: Class<*>): Method? {
        // Handler implements InterfaceC3646a.InterfaceC1474a:
        // - String a(String extra)   <-- executes proxy_default
        // - String b()               <-- returns extraKey ("server")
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
