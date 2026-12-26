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

/**
 * Controls kernel-level TUN bypass (shared between the AdGuard Xposed hook and the root script
 * `scripts/vowifi-tun-bypass/vowifi_tun_bypass.sh`, which reads `tunBypassMode` from prefs XML).
 */
enum class TunBypassMode(val wireName: String) {
    OFF("off"),
    TELEPHONY("telephony"),
    ALL_SYSTEM("all_system");

    companion object {
        fun fromWire(value: String?): TunBypassMode = when (value?.trim()?.lowercase()) {
            "off", "none", "disabled", "false" -> OFF
            "all_system", "all", "system", "root" -> ALL_SYSTEM
            else -> TELEPHONY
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
 * - Service/root sockets without package (uid <= 0): explicitly controlled by
 *   [systemUidWifiVpn] and [systemUidMobileVpn].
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
    val systemUidWifiVpn: Boolean = false,
    val systemUidMobileVpn: Boolean = false,
    val debugLogging: Boolean = false,
    val redirectAdGuardProxyAppsScreen: Boolean = false,
    val flClashWatchdog: Boolean = false,
    /** Kernel-level TUN bypass mode for telephony/IMS/VoWiFi and root script UID 0-999 rules. */
    val tunBypassMode: TunBypassMode = TunBypassMode.TELEPHONY,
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

    fun removePackage(packageName: String): SplitConfig = copy(
        wifiWhitelist = wifiWhitelist - packageName,
        mobileBlacklist = mobileBlacklist - packageName,
        knownPackages = knownPackages - packageName
    )

    fun toJson(includeKnownPackages: Boolean = true): String {
        val obj = JSONObject()
        obj.put("version", 2)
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
        obj.put("systemUidWifiVpn", systemUidWifiVpn)
        obj.put("systemUidMobileVpn", systemUidMobileVpn)
        obj.put("debugLogging", debugLogging)
        obj.put("redirectAdGuardProxyAppsScreen", redirectAdGuardProxyAppsScreen)
        obj.put("flClashWatchdog", flClashWatchdog)
        obj.put("tunBypassMode", tunBypassMode.wireName)
        obj.put("tunBypassTelephony", tunBypassMode != TunBypassMode.OFF)
        obj.put("initialized", initialized)
        return obj.toString()
    }

    companion object {
        fun fromJson(json: String?): SplitConfig {
            if (json.isNullOrBlank()) return SplitConfig()
            return try {
                parseJsonObject(JSONObject(json))
            } catch (_: Throwable) {
                SplitConfig()
            }
        }

        /**
         * Validates user-selected backup JSON before replacing active configuration.
         * Throws IllegalArgumentException if file is not a valid AdGuard Split Proxy backup.
         */
        fun fromJsonStrict(json: String?): SplitConfig {
            if (json.isNullOrBlank()) {
                throw IllegalArgumentException("Empty config")
            }
            val obj = JSONObject(json)
            if (!obj.has("wifiWhitelist") || !obj.has("mobileBlacklist")) {
                throw IllegalArgumentException("Missing whitelist/blacklist fields")
            }
            if (obj.opt("wifiWhitelist") !is JSONArray || obj.opt("mobileBlacklist") !is JSONArray) {
                throw IllegalArgumentException("Invalid list format")
            }
            return parseJsonObject(obj)
        }

        private fun parseJsonObject(obj: JSONObject): SplitConfig {
            val bypassMode = if (obj.has("tunBypassMode")) {
                TunBypassMode.fromWire(obj.optString("tunBypassMode", TunBypassMode.TELEPHONY.wireName))
            } else if (obj.has("tunBypassTelephony")) {
                if (obj.optBoolean("tunBypassTelephony", true)) TunBypassMode.TELEPHONY else TunBypassMode.OFF
            } else {
                TunBypassMode.TELEPHONY
            }
            return SplitConfig(
                enabled = obj.optBoolean("enabled", true),
                modeOverride = ModeOverride.fromWire(obj.optString("modeOverride", "auto")),
                wifiWhitelist = obj.optJSONArray("wifiWhitelist").toStringSet(),
                mobileBlacklist = obj.optJSONArray("mobileBlacklist").toStringSet(),
                knownPackages = obj.optJSONArray("knownPackages").toStringSet(),
                quarantineNewApps = obj.optBoolean("quarantineNewApps", true),
                autoSwitchProxy = obj.optBoolean("autoSwitchProxy", false),
                wifiProxyName = obj.optString("wifiProxyName", ""),
                mobileProxyName = obj.optString("mobileProxyName", ""),
                systemUidWifiVpn = obj.optBoolean("systemUidWifiVpn", false),
                systemUidMobileVpn = obj.optBoolean("systemUidMobileVpn", false),
                debugLogging = obj.optBoolean("debugLogging", false),
                redirectAdGuardProxyAppsScreen =
                    obj.optBoolean("redirectAdGuardProxyAppsScreen", false),
                flClashWatchdog = obj.optBoolean("flClashWatchdog", false),
                tunBypassMode = bypassMode,
                initialized = obj.optBoolean("initialized", false)
            )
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
