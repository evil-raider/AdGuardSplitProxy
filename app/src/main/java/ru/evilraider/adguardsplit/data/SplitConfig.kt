package ru.evilraider.adguardsplit.data

import org.json.JSONArray
import org.json.JSONObject

enum class NetworkKind(val wireName: String) {
    WIFI("wifi"),
    MOBILE("mobile");

    companion object {
        fun fromWire(value: String?): NetworkKind? = when (value?.trim()?.lowercase()) {
            "wifi", "wi-fi", "wlan" -> WIFI
            "mobile", "cellular", "cell", "lte" -> MOBILE
            else -> null
        }
    }
}

enum class ModeOverride(val wireName: String) {
    AUTO("auto"),
    WIFI_ALL_VPN("wifi_all_vpn"),
    MOBILE_ALL_DIRECT("mobile_all_direct");

    companion object {
        fun fromWire(value: String?): ModeOverride = when (value?.trim()?.lowercase()) {
            "wifi_all_vpn", "wifi", "wi-fi", "wlan" -> WIFI_ALL_VPN
            "mobile_all_direct", "mobile", "cellular", "cell" -> MOBILE_ALL_DIRECT
            else -> AUTO
        }
    }
}

enum class SystemUidPolicy(val wireName: String) {
    /** Leave uid <= 0 (kernel / unknown sockets) to AdGuard's original decision. */
    ADGUARD_DEFAULT("default"),
    /** Bypass proxy on Wi-Fi, follow AdGuard default on Mobile. */
    BYPASS_ON_WIFI("bypass_wifi"),
    /** Never proxy uid <= 0. */
    ALWAYS_BYPASS("always_bypass");

    companion object {
        fun fromWire(value: String?): SystemUidPolicy = when (value?.trim()?.lowercase()) {
            "bypass_wifi" -> BYPASS_ON_WIFI
            "always_bypass" -> ALWAYS_BYPASS
            else -> ADGUARD_DEFAULT
        }
    }
}

/**
 * Immutable configuration shared between the companion UI and the AdGuard Xposed hook.
 *
 * Semantics:
 * - On Wi-Fi: **Whitelist** — only packages in [wifiWhitelist] go through the outbound proxy.
 *   Newly installed apps are not in [wifiWhitelist], so they bypass VPN on Wi-Fi.
 * - On Mobile: **Blacklist** — all packages EXCEPT those in [mobileBlacklist] go through the outbound proxy.
 *   When [quarantineNewApps] is true, newly installed apps are automatically added to [mobileBlacklist]
 *   (so they start as "no VPN" on both networks until the user decides via notification or UI).
 */
data class SplitConfig(
    val enabled: Boolean = true,
    val modeOverride: ModeOverride = ModeOverride.AUTO,
    val wifiWhitelist: Set<String> = emptySet(),
    val mobileBlacklist: Set<String> = emptySet(),
    val knownPackages: Set<String> = emptySet(),
    val quarantineNewApps: Boolean = true,
    val autoSwitchProxy: Boolean = false,
    val wifiProxyName: String = "",
    val mobileProxyName: String = "",
    val systemUidPolicy: SystemUidPolicy = SystemUidPolicy.BYPASS_ON_WIFI,
    val redirectAdGuardProxyAppsScreen: Boolean = false,
    val initialized: Boolean = false
) {
    fun isProxiedOnWifi(packageName: String): Boolean = packageName in wifiWhitelist

    fun isProxiedOnMobile(packageName: String): Boolean = packageName !in mobileBlacklist

    fun withWifiProxied(packageName: String, proxied: Boolean): SplitConfig {
        val next = if (proxied) wifiWhitelist + packageName else wifiWhitelist - packageName
        return copy(wifiWhitelist = next)
    }

    fun withMobileProxied(packageName: String, proxied: Boolean): SplitConfig {
        // Mobile uses a blacklist: proxied == true means NOT in mobileBlacklist
        val next = if (proxied) mobileBlacklist - packageName else mobileBlacklist + packageName
        return copy(mobileBlacklist = next)
    }

    fun quarantinePackage(packageName: String): SplitConfig = copy(
        wifiWhitelist = wifiWhitelist - packageName,
        mobileBlacklist = mobileBlacklist + packageName,
        knownPackages = knownPackages + packageName
    )

    fun toJson(includeKnownPackages: Boolean = true): String {
        val obj = JSONObject()
        obj.put("version", 1)
        obj.put("enabled", enabled)
        obj.put("modeOverride", modeOverride.wireName)
        obj.put("wifiWhitelist", JSONArray(wifiWhitelist.sorted()))
        obj.put("mobileBlacklist", JSONArray(mobileBlacklist.sorted()))
        if (includeKnownPackages) {
            obj.put("knownPackages", JSONArray(knownPackages.sorted()))
        }
        obj.put("quarantineNewApps", quarantineNewApps)
        obj.put("autoSwitchProxy", autoSwitchProxy)
        obj.put("wifiProxyName", wifiProxyName)
        obj.put("mobileProxyName", mobileProxyName)
        obj.put("systemUidPolicy", systemUidPolicy.wireName)
        obj.put("redirectAdGuardProxyAppsScreen", redirectAdGuardProxyAppsScreen)
        obj.put("initialized", initialized)
        return obj.toString()
    }

    companion object {
        fun fromJson(json: String?): SplitConfig {
            if (json.isNullOrBlank()) return SplitConfig()
            return try {
                val obj = JSONObject(json)
                SplitConfig(
                    enabled = obj.optBoolean("enabled", true),
                    modeOverride = ModeOverride.fromWire(obj.optString("modeOverride", "auto")),
                    wifiWhitelist = obj.optJSONArray("wifiWhitelist").toStringSet(),
                    mobileBlacklist = obj.optJSONArray("mobileBlacklist").toStringSet(),
                    knownPackages = obj.optJSONArray("knownPackages").toStringSet(),
                    quarantineNewApps = obj.optBoolean("quarantineNewApps", true),
                    autoSwitchProxy = obj.optBoolean("autoSwitchProxy", false),
                    wifiProxyName = obj.optString("wifiProxyName", ""),
                    mobileProxyName = obj.optString("mobileProxyName", ""),
                    systemUidPolicy = SystemUidPolicy.fromWire(
                        obj.optString("systemUidPolicy", "bypass_wifi")
                    ),
                    redirectAdGuardProxyAppsScreen =
                        obj.optBoolean("redirectAdGuardProxyAppsScreen", false),
                    initialized = obj.optBoolean("initialized", false)
                )
            } catch (_: Throwable) {
                SplitConfig()
            }
        }

        private fun JSONArray?.toStringSet(): Set<String> {
            if (this == null) return emptySet()
            val result = LinkedHashSet<String>(length())
            for (i in 0 until length()) {
                val v = optString(i, "")
                if (v.isNotBlank()) result.add(v)
            }
            return result
        }
    }
}
