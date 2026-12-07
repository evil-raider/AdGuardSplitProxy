package ru.evilraider.adguardsplit.xposed

import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.Executors

/**
 * Triggers AdGuard's built-in automation actions ("proxy_default", "proxy_state") and
 * reads live outbound proxy state & configured proxy list directly inside the AdGuard process
 * (no automation password required and no toast spam).
 *
 * All reflection handles are cached after first discovery and resolved structurally
 * without depending on R8-obfuscated class or method names.
 */
object AdGuardProxySwitcher {

    data class AdGuardProxySnapshot(
        val proxyEnabled: Boolean?,
        val proxyNames: List<String>
    )

    private class CachedHandles(
        val classLoader: ClassLoader,
        val automationManager: Any,
        val proxyDefaultHandler: Any,
        val proxyDefaultMethod: Method,
        val proxyStateHandler: Any?,
        val proxyStateMethod: Method?,
        val outboundProxyManager: Any?,
        val paramsMethod: Method?,
        val outboundProxyClass: Class<*>?,
        val proxyListMethod: Method?,
        val selectedProxyMethod: Method?,
        val outboundProxyNameField: Field?
    )

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SplitProxySwitcher").apply { isDaemon = true }
    }

    @Volatile
    private var cachedHandles: CachedHandles? = null

    @Volatile
    private var lastRequestedProxy: String? = null

    fun switchProxyAsync(
        classLoader: ClassLoader,
        proxyNameOrSpec: String,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val trimmed = proxyNameOrSpec.trim()
        if (trimmed.isEmpty()) return
        if (trimmed == lastRequestedProxy && HookState.lastProxySwitchError.get().isEmpty()) {
            onComplete?.invoke(true)
            return
        }

        executor.execute {
            try {
                val handles = getOrResolveHandles(classLoader)
                if (handles == null) {
                    val err = "Не найден обработчик proxy_default в AdGuard"
                    HookState.lastProxySwitchError.set(err)
                    XposedBridge.log("[AdGuardSplitProxy] $err")
                    HookLogger.logEvent("PROXY", err)
                    onComplete?.invoke(false)
                    return@execute
                }

                // Invoke AdGuard's proxy_default action
                handles.proxyDefaultMethod.invoke(handles.proxyDefaultHandler, trimmed)

                // Verify the switch actually selected a valid proxy in AdGuard
                val verified = verifyProxySwitch(handles, trimmed)
                if (verified) {
                    lastRequestedProxy = trimmed
                    HookState.lastProxySwitch.set(trimmed)
                    HookState.lastProxySwitchError.set("")
                    XposedBridge.log("[AdGuardSplitProxy] Switched AdGuard outbound proxy to: $trimmed")
                    HookLogger.logEvent("PROXY", "Switched AdGuard proxy_default -> $trimmed")
                    onComplete?.invoke(true)
                } else {
                    lastRequestedProxy = null
                    val err = "Прокси «$trimmed» не найден в AdGuard"
                    HookState.lastProxySwitchError.set(err)
                    XposedBridge.log("[AdGuardSplitProxy] Proxy switch failed verification: $err")
                    HookLogger.logEvent("PROXY", err)
                    onComplete?.invoke(false)
                }
            } catch (t: Throwable) {
                invalidateCache()
                val err = "Ошибка переключения прокси «$trimmed»: ${t.message ?: t.javaClass.simpleName}"
                HookState.lastProxySwitchError.set(err)
                XposedBridge.log("[AdGuardSplitProxy] $err")
                HookLogger.logEvent("PROXY", err)
                onComplete?.invoke(false)
            }
        }
    }

    /**
     * Toggles AdGuard's main "Proxy" switch (same path as AdGuard's UI & official "proxy_state" automation).
     */
    fun setProxyEnabledAsync(
        classLoader: ClassLoader,
        enabled: Boolean,
        onComplete: ((AdGuardProxySnapshot) -> Unit)? = null
    ) {
        executor.execute {
            try {
                val handles = getOrResolveHandles(classLoader)
                val handler = handles?.proxyStateHandler
                val method = handles?.proxyStateMethod
                var ok = false
                if (handler != null && method != null) {
                    method.invoke(handler, enabled.toString())
                    ok = true
                }
                val actual = handles?.let { readProxyEnabledInternal(it) } ?: if (ok) enabled else null
                val names = handles?.let { readProxyNamesInternal(it) } ?: emptyList()
                XposedBridge.log(
                    "[AdGuardSplitProxy] Set AdGuard proxy_state=$enabled (ok=$ok, actual=$actual)"
                )
                HookLogger.logEvent("PROXY", "Set AdGuard proxy_state=$enabled (ok=$ok, actual=$actual)")
                onComplete?.invoke(AdGuardProxySnapshot(actual, names))
            } catch (t: Throwable) {
                invalidateCache()
                XposedBridge.log("[AdGuardSplitProxy] Error toggling AdGuard proxy_state=$enabled: $t")
                HookLogger.logEvent("PROXY", "Error toggling proxy_state=$enabled: $t")
                onComplete?.invoke(AdGuardProxySnapshot(null, emptyList()))
            }
        }
    }

    /**
     * Reads AdGuard's current Outbound Proxy ON/OFF state and configured proxy server names.
     */
    fun readSnapshotAsync(classLoader: ClassLoader, onComplete: (AdGuardProxySnapshot) -> Unit) {
        executor.execute {
            val snapshot = try {
                val handles = getOrResolveHandles(classLoader)
                if (handles == null) {
                    AdGuardProxySnapshot(null, emptyList())
                } else {
                    AdGuardProxySnapshot(
                        proxyEnabled = readProxyEnabledInternal(handles),
                        proxyNames = readProxyNamesInternal(handles)
                    )
                }
            } catch (t: Throwable) {
                invalidateCache()
                XposedBridge.log("[AdGuardSplitProxy] Error reading AdGuard proxy snapshot: $t")
                AdGuardProxySnapshot(null, emptyList())
            }
            onComplete(snapshot)
        }
    }

    fun resetLastSwitched() {
        lastRequestedProxy = null
        HookState.lastProxySwitchError.set("")
    }

    private fun invalidateCache() {
        cachedHandles = null
    }

    private fun verifyProxySwitch(handles: CachedHandles, requested: String): Boolean {
        // Spec URI (socks5://...) creates or matches an entry dynamically; trust invoke result unless we can read names
        val isSpecUrl = requested.contains("://")
        val names = readProxyNamesInternal(handles)
        if (!isSpecUrl && names.isNotEmpty() && requested !in names) {
            return false
        }
        val selectedName = readSelectedProxyNameInternal(handles)
        if (!isSpecUrl && selectedName != null && selectedName != requested) {
            return false
        }
        return true
    }

    private fun readProxyEnabledInternal(handles: CachedHandles): Boolean? {
        val manager = handles.outboundProxyManager ?: return null
        val paramsMethod = handles.paramsMethod ?: return null
        val paramsObj = paramsMethod.invoke(manager, false) ?: return null
        val nonStaticFields = paramsObj.javaClass.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) }
        val proxyParamsField = nonStaticFields
            .firstOrNull { !Map::class.java.isAssignableFrom(it.type) }
            ?: return null
        proxyParamsField.isAccessible = true
        return proxyParamsField.get(paramsObj) != null
    }

    private fun readProxyNamesInternal(handles: CachedHandles): List<String> {
        val manager = handles.outboundProxyManager ?: return emptyList()
        val listMethod = handles.proxyListMethod ?: return emptyList()
        val nameField = handles.outboundProxyNameField ?: return emptyList()
        val expectedClass = handles.outboundProxyClass
        val rawList = listMethod.invoke(manager) as? List<*> ?: return emptyList()
        val result = ArrayList<String>(rawList.size)
        for (item in rawList) {
            if (item == null) continue
            if (expectedClass != null && !expectedClass.isInstance(item)) continue
            val name = nameField.get(item) as? String ?: continue
            if (name.isNotBlank() && name !in result) {
                result.add(name)
            }
        }
        return result
    }

    private fun readSelectedProxyNameInternal(handles: CachedHandles): String? {
        val manager = handles.outboundProxyManager ?: return null
        val selMethod = handles.selectedProxyMethod ?: return null
        val nameField = handles.outboundProxyNameField ?: return null
        val selectedObj = selMethod.invoke(manager) ?: return null
        return nameField.get(selectedObj) as? String
    }

    private fun getOrResolveHandles(classLoader: ClassLoader): CachedHandles? {
        cachedHandles?.let {
            if (it.classLoader === classLoader) return it
        }

        val receiverClass = classLoader.loadClass("com.adguard.android.receiver.AutomationReceiver")
        val receiver = receiverClass.getDeclaredConstructor().newInstance()

        var automationManager: Any? = null
        var proxyDefaultHandler: Any? = null
        var proxyStateHandler: Any? = null

        for (field in receiverClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            field.isAccessible = true
            val lazyObj = field.get(receiver) ?: continue
            val valueMethod = findZeroArgGetValue(lazyObj.javaClass) ?: continue
            val manager = try {
                valueMethod.invoke(lazyObj)
            } catch (_: Throwable) {
                null
            } ?: continue

            val defHandler = findHandlerInManager(manager, "proxy_default")
            val stateHandler = findHandlerInManager(manager, "proxy_state")
            if (defHandler != null || stateHandler != null) {
                automationManager = manager
                proxyDefaultHandler = defHandler
                proxyStateHandler = stateHandler
                break
            }
        }

        if (automationManager == null || proxyDefaultHandler == null) return null
        val proxyDefaultMethod = findStringToStringMethod(proxyDefaultHandler.javaClass) ?: return null
        val proxyStateMethod = proxyStateHandler?.let { findStringToStringMethod(it.javaClass) }

        val outboundProxyManager = findOutboundProxyManager(proxyStateHandler ?: proxyDefaultHandler)
        val paramsMethod = outboundProxyManager?.let { findParamsForProtectionMethod(it.javaClass) }
        val outboundProxyClass = paramsMethod?.let { resolveOutboundProxyClass(it) }
        val proxyListMethod = if (outboundProxyManager != null && outboundProxyClass != null) {
            findProxyListMethod(outboundProxyManager.javaClass, outboundProxyClass)
        } else null
        val selectedProxyMethod = if (outboundProxyManager != null && outboundProxyClass != null) {
            findSelectedProxyMethod(outboundProxyManager.javaClass, outboundProxyClass)
        } else null
        val nameField = outboundProxyClass?.let { findOutboundProxyNameField(it) }

        val resolved = CachedHandles(
            classLoader = classLoader,
            automationManager = automationManager,
            proxyDefaultHandler = proxyDefaultHandler,
            proxyDefaultMethod = proxyDefaultMethod,
            proxyStateHandler = proxyStateHandler,
            proxyStateMethod = proxyStateMethod,
            outboundProxyManager = outboundProxyManager,
            paramsMethod = paramsMethod,
            outboundProxyClass = outboundProxyClass,
            proxyListMethod = proxyListMethod,
            selectedProxyMethod = selectedProxyMethod,
            outboundProxyNameField = nameField
        )
        cachedHandles = resolved
        return resolved
    }

    private fun findOutboundProxyManager(handler: Any): Any? {
        for (field in handler.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            field.isAccessible = true
            val candidate = field.get(handler) ?: continue
            if (candidate is String || candidate.javaClass.name.startsWith("java.")) continue
            if (findParamsForProtectionMethod(candidate.javaClass) != null) {
                return candidate
            }
        }
        return null
    }

    /**
     * Finds `ParamsForProtection b(boolean integrationEnabled)` structurally:
     * a 1-arg `(boolean)` method returning a 2-field data class `(OutboundProxyParams?, Map)`.
     */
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

    /**
     * Walks `ParamsForProtection` -> non-Map `OutboundProxyParams` -> its sole `OutboundProxy` field.
     */
    private fun resolveOutboundProxyClass(paramsMethod: Method): Class<*>? {
        val paramsForProtectionClass = paramsMethod.returnType
        val proxyParamsField = paramsForProtectionClass.declaredFields
            .firstOrNull { !Modifier.isStatic(it.modifiers) && !Map::class.java.isAssignableFrom(it.type) }
            ?: return null
        val proxyParamsClass = proxyParamsField.type
        val selectedProxyField = proxyParamsClass.declaredFields
            .firstOrNull { !Modifier.isStatic(it.modifiers) && !it.type.isPrimitive }
            ?: return null
        return selectedProxyField.type
    }

    /**
     * Finds `OutboundProxy h5()`: zero-arg method returning `outboundProxyClass`.
     */
    private fun findSelectedProxyMethod(clazz: Class<*>, outboundProxyClass: Class<*>): Method? {
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java) {
            for (m in c.declaredMethods) {
                if (m.parameterCount == 0 && m.returnType == outboundProxyClass) {
                    m.isAccessible = true
                    return m
                }
            }
            c = c.superclass
        }
        return null
    }

    /**
     * Finds `List<OutboundProxy> p2()`: zero-arg List method whose generic type argument is `outboundProxyClass`.
     */
    private fun findProxyListMethod(clazz: Class<*>, outboundProxyClass: Class<*>): Method? {
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java) {
            for (m in c.declaredMethods) {
                if (m.parameterCount != 0 || !List::class.java.isAssignableFrom(m.returnType)) {
                    continue
                }
                val genType = m.genericReturnType as? java.lang.reflect.ParameterizedType
                val elemType = genType?.actualTypeArguments?.firstOrNull()
                if (elemType == outboundProxyClass) {
                    m.isAccessible = true
                    return m
                }
            }
            c = c.superclass
        }
        return null
    }

    /**
     * `OutboundProxy` has fields `(Integer id, String name, Settings settings, boolean orbotIntegration)`:
     * exactly one `String` field (`name`).
     */
    private fun findOutboundProxyNameField(outboundProxyClass: Class<*>): Field? {
        val stringFields = outboundProxyClass.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) && it.type == String::class.java }
        val field = stringFields.singleOrNull() ?: return null
        field.isAccessible = true
        return field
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
