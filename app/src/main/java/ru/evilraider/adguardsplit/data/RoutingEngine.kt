package ru.evilraider.adguardsplit.data

import ru.evilraider.adguardsplit.Constants

/**
 * Pure, stateless routing decision engine used inside the AdGuard hook.
 * Returning null means "delegate to AdGuard's original OutboundProxyPermissionBundle".
 */
object RoutingEngine {

    /**
     * Human-readable summary of the active routing rule for diagnostics.
     */
    fun describeEffectiveRule(config: SplitConfig, detectedNetwork: NetworkKind): String {
        if (!config.enabled) return "выкл (AdGuard)"
        return when (detectedNetwork) {
            NetworkKind.WIFI -> if (config.modeOverride == ModeOverride.WIFI_ALL_VPN) {
                "весь Wi-Fi → VPN"
            } else {
                "Wi-Fi (белый список)"
            }
            NetworkKind.MOBILE -> if (config.modeOverride == ModeOverride.MOBILE_ALL_DIRECT) {
                "вся моб. → прямо"
            } else {
                "моб. (чёрный список)"
            }
        }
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

        // Kernel / root / unresolved sockets (uid <= 0 or no package name)
        if (uid <= 0 || packages.isNullOrEmpty()) {
            return when (detectedNetwork) {
                NetworkKind.WIFI -> when (config.modeOverride) {
                    ModeOverride.WIFI_ALL_VPN -> true
                    else -> config.systemUidWifiVpn
                }

                NetworkKind.MOBILE -> when (config.modeOverride) {
                    ModeOverride.MOBILE_ALL_DIRECT -> false
                    else -> config.systemUidMobileVpn
                }
            }
        }

        // Never override AdGuard itself or our own module
        for (pkg in packages) {
            if (pkg in Constants.PROTECTED_DIRECT_PACKAGES) {
                return null
            }
        }

        // Always bypass outbound proxy for VoWiFi / IMS / ePDG / IWLAN services
        for (pkg in packages) {
            if (pkg in Constants.ALWAYS_DIRECT_VOWIFI_PACKAGES) {
                return false
            }
        }

        return when (detectedNetwork) {
            NetworkKind.WIFI -> when (config.modeOverride) {
                ModeOverride.WIFI_ALL_VPN -> true
                else -> packages.any { it in config.wifiWhitelist }
            }

            NetworkKind.MOBILE -> when (config.modeOverride) {
                ModeOverride.MOBILE_ALL_DIRECT -> false
                else -> packages.none { it in config.mobileBlacklist }
            }
        }
    }

    /**
     * Returns the configured AdGuard outbound proxy server name (or spec) for the physical network,
     * or null if auto-switching is disabled or not configured for that network.
     */
    fun targetProxyName(config: SplitConfig, detectedNetwork: NetworkKind): String? {
        if (!config.enabled || !config.autoSwitchProxy) return null
        val name = when (detectedNetwork) {
            NetworkKind.WIFI -> config.wifiProxyName
            NetworkKind.MOBILE -> config.mobileProxyName
        }.trim()
        return name.ifEmpty { null }
    }
}
