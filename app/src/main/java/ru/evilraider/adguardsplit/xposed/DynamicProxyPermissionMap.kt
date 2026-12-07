package ru.evilraider.adguardsplit.xposed

import android.content.Context
import ru.evilraider.adguardsplit.data.RoutingEngine

/**
 * Dynamic Map wrapper that replaces PermissionsChecker.outboundProxyPermissions
 * inside AdGuard. Every TCP, UDP, HTTP, and HTTPS connection calls Map.get(uid)
 * in real time, allowing zero-latency per-network whitelist/blacklist switching
 * without restarting AdGuard's TUN or CoreLibs.
 */
class DynamicProxyPermissionMap(
    private val delegate: Map<Any?, Any?>,
    private val allowBundle: Any,
    private val denyBundle: Any,
    private val context: Context?
) : Map<Any?, Any?> {

    override fun get(key: Any?): Any? {
        val uid = (key as? Number)?.toInt() ?: return delegate[key]
        val cfg = HookState.config.get()
        val net = HookState.detectedNetwork.get()
        val pkgs = HookState.getPackagesForUid(context, uid)

        val decision = RoutingEngine.shouldProxy(cfg, net, uid, pkgs)
        if (cfg.debugLogging) {
            HookLogger.logDecision(
                uid = uid,
                packages = pkgs,
                network = net,
                mode = cfg.modeOverride,
                decision = decision,
                delegateRaw = delegate[key]
            )
        }

        return when (decision) {
            true -> allowBundle
            false -> denyBundle
            null -> delegate[key]
        }
    }

    override val entries: Set<Map.Entry<Any?, Any?>> get() = delegate.entries
    override val keys: Set<Any?> get() = delegate.keys
    override val size: Int get() = delegate.size
    override val values: Collection<Any?> get() = delegate.values
    override fun containsKey(key: Any?): Boolean = delegate.containsKey(key)
    override fun containsValue(value: Any?): Boolean = delegate.containsValue(value)
    override fun isEmpty(): Boolean = delegate.isEmpty()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other is DynamicProxyPermissionMap) return delegate == other.delegate
        return delegate == other
    }

    override fun hashCode(): Int = delegate.hashCode()

    override fun toString(): String = "DynamicProxyPermissionMap(delegateSize=${delegate.size})"
}
