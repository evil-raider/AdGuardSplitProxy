package ru.evilraider.adguardsplit.data

import ru.evilraider.adguardsplit.Constants

/**
 * Pure, stateless routing decision engine used inside the AdGuard hook.
 * Returning null means "delegate to AdGuard's original OutboundProxyPermissionBundle".
 */
object RoutingEngine {

    fun effectiveNetwork(config: SplitConfig, detectedNetwork: NetworkKind): NetworkKind =
        when (config.modeOverride) {
            ModeOverride.AUTO -> detectedNetwork
            ModeOverride.WIFI -> NetworkKind.WIFI
            ModeOverride.MOBILE -> NetworkKind.MOBILE
        }

    /**
     * Decide whether connections from [uid] (owning [packages]) should go through
     * AdGuard's outbound proxy.
     *
     * @return true = force via outbound proxy, false = force direct (bypass proxy),
     *         null = delegate to AdGuard's original permission map.
     */
    fun shouldProxy(
        config: SplitConfig,
        detectedNetwork: NetworkKind,
        uid: Int,
        packages: Array<String>?
    ): Boolean? {
        if (!config.enabled) return null

        val network = effectiveNetwork(config, detectedNetwork)

        // Kernel / root / unresolved sockets (uid <= 0)
        if (uid <= 0 || packages.isNullOrEmpty()) {
            return when (config.systemUidPolicy) {
                SystemUidPolicy.ADGUARD_DEFAULT -> null
                SystemUidPolicy.BYPASS_ON_WIFI -> if (network == NetworkKind.WIFI) false else null
                SystemUidPolicy.ALWAYS_BYPASS -> false
            }
        }

        // Never override AdGuard itself or our own module
        for (pkg in packages) {
            if (pkg in Constants.PROTECTED_DIRECT_PACKAGES) {
                return null
            }
        }

        return when (network) {
            // Wi-Fi = WHITELIST: proxy ONLY if listed in wifiWhitelist
            NetworkKind.WIFI -> packages.any { it in config.wifiWhitelist }

            // Mobile = BLACKLIST: proxy EVERYTHING unless listed in mobileBlacklist
            NetworkKind.MOBILE -> packages.none { it in config.mobileBlacklist }
        }
    }

    /**
     * Returns the configured AdGuard outbound proxy server name (or spec) for the effective network,
     * or null if auto-switching is disabled or not configured for that network.
     */
    fun targetProxyName(config: SplitConfig, detectedNetwork: NetworkKind): String? {
        if (!config.enabled || !config.autoSwitchProxy) return null
        val name = when (effectiveNetwork(config, detectedNetwork)) {
            NetworkKind.WIFI -> config.wifiProxyName
            NetworkKind.MOBILE -> config.mobileProxyName
        }.trim()
        return name.ifEmpty { null }
    }
}
