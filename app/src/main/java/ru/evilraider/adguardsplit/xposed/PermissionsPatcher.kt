package ru.evilraider.adguardsplit.xposed

import android.content.Context
import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type

/**
 * Dynamically locates AdGuard's PermissionsChecker and its outboundProxyPermissions
 * Map<Integer, OutboundProxyPermissionBundle> field without relying on any R8-obfuscated
 * class or method names.
 */
object PermissionsPatcher {

    @Volatile
    private var cachedAllowBundle: Any? = null

    @Volatile
    private var cachedDenyBundle: Any? = null

    fun patchFromListener(listener: Any?, context: Context?): Boolean {
        if (listener == null) return false

        // Scan listener fields for PermissionsChecker-like object
        for (field in getAllFields(listener.javaClass)) {
            if (field.type.isPrimitive || field.type.name.startsWith("java.") ||
                field.type.name.startsWith("android.")
            ) {
                continue
            }
            val candidate = try {
                field.isAccessible = true
                field.get(listener)
            } catch (_: Throwable) {
                null
            } ?: continue

            if (tryPatchPermissionsChecker(candidate, context)) {
                return true
            }
        }
        return false
    }

    /**
     * Exposed as internal so unit tests can verify reflection discovery without Xposed runtime.
     */
    internal fun tryPatchPermissionsChecker(checker: Any, context: Context?): Boolean {
        val fields = getAllFields(checker.javaClass)
        for (mapField in fields) {
            if (!Map::class.java.isAssignableFrom(mapField.type)) continue

            val mapObj = try {
                mapField.isAccessible = true
                mapField.get(checker)
            } catch (_: Throwable) {
                null
            } ?: continue

            if (mapObj is DynamicProxyPermissionMap) {
                return true // Already patched (same PermissionsChecker shared by ProxyServer & TcpIpStack)
            }

            @Suppress("UNCHECKED_CAST")
            val originalMap = mapObj as? Map<Any?, Any?> ?: continue

            val valueClass = resolveMapValueClass(mapField, originalMap) ?: continue
            if (!isOutboundProxyBundleClass(valueClass)) continue

            val bundles = getOrCreateBundles(valueClass) ?: continue
            synchronized(checker) {
                val recheck = mapField.get(checker)
                if (recheck is DynamicProxyPermissionMap) return true
                val wrapped = DynamicProxyPermissionMap(
                    delegate = originalMap,
                    allowBundle = bundles.first,
                    denyBundle = bundles.second,
                    context = context
                )
                mapField.set(checker, wrapped)
                val count = HookState.patchedCheckerCount.incrementAndGet()
                log("Patched PermissionsChecker (${checker.javaClass.name}.${mapField.name}, bundle=${valueClass.name}), total=$count")
                return true
            }
        }
        return false
    }

    internal fun resolveMapValueClass(mapField: Field, map: Map<Any?, Any?>): Class<*>? {
        // 1. Check an existing value if present
        for (v in map.values) {
            if (v != null) return v.javaClass
        }
        // 2. Inspect generic signature Map<Integer, OutboundProxyPermissionBundle>
        val generic: Type = mapField.genericType
        if (generic is ParameterizedType && generic.actualTypeArguments.size == 2) {
            val valType = generic.actualTypeArguments[1]
            if (valType is Class<*>) return valType
        }
        return null
    }

    /**
     * Identifies OutboundProxyPermissionBundle (I0.g in AdGuard 4.16.1):
     * - Has constructor (int, List, Boolean)
     * - Has exactly 1 Boolean field across class hierarchy (FilteringPermissionsBundle has 2)
     * - Has at least 1 List field and 1 int field (uid)
     * - Optional bonus check: toString() contains "OutboundProxy"
     */
    internal fun isOutboundProxyBundleClass(clazz: Class<*>): Boolean {
        val ctor = findBundleConstructor(clazz) ?: return false

        val allFields = getAllFields(clazz)
        var booleanCount = 0
        var listCount = 0
        var intCount = 0
        for (f in allFields) {
            val t = f.type
            when {
                t == java.lang.Boolean::class.java || t == Boolean::class.javaPrimitiveType -> booleanCount++
                List::class.java.isAssignableFrom(t) -> listCount++
                t == Int::class.javaPrimitiveType -> intCount++
            }
        }
        if (booleanCount == 1 && listCount >= 1 && intCount >= 1) {
            return true
        }

        // Secondary check via toString() of a probe instance
        return try {
            val probe = ctor.newInstance(0, emptyList<String>(), java.lang.Boolean.TRUE)
            probe.toString().contains("OutboundProxy", ignoreCase = true)
        } catch (_: Throwable) {
            false
        }
    }

    internal fun findBundleConstructor(clazz: Class<*>): Constructor<*>? {
        for (ctor in clazz.declaredConstructors) {
            val params = ctor.parameterTypes
            if (params.size == 3 &&
                params[0] == Int::class.javaPrimitiveType &&
                List::class.java.isAssignableFrom(params[1]) &&
                (params[2] == java.lang.Boolean::class.java || params[2] == Boolean::class.javaPrimitiveType)
            ) {
                ctor.isAccessible = true
                return ctor
            }
        }
        return null
    }

    private fun getOrCreateBundles(bundleClass: Class<*>): Pair<Any, Any>? {
        val allow = cachedAllowBundle
        val deny = cachedDenyBundle
        if (allow != null && deny != null && allow.javaClass == bundleClass) {
            return allow to deny
        }

        val ctor = findBundleConstructor(bundleClass) ?: return null
        return try {
            val newAllow = ctor.newInstance(0, emptyList<String>(), java.lang.Boolean.TRUE)
            val newDeny = ctor.newInstance(0, emptyList<String>(), java.lang.Boolean.FALSE)
            cachedAllowBundle = newAllow
            cachedDenyBundle = newDeny
            newAllow to newDeny
        } catch (t: Throwable) {
            log("Failed to instantiate OutboundProxyPermissionBundle: $t")
            null
        }
    }

    private fun getAllFields(clazz: Class<*>): List<Field> {
        val result = ArrayList<Field>()
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            result.addAll(current.declaredFields)
            current = current.superclass
        }
        return result
    }

    private fun log(msg: String) {
        try {
            XposedBridge.log("[AdGuardSplitProxy] $msg")
        } catch (_: Throwable) {
            // Running in JVM unit test without XposedBridge
        }
    }
}
