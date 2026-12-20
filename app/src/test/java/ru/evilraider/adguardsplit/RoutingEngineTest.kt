package ru.evilraider.adguardsplit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.evilraider.adguardsplit.data.ModeOverride
import ru.evilraider.adguardsplit.data.NetworkKind
import ru.evilraider.adguardsplit.data.RoutingEngine
import ru.evilraider.adguardsplit.data.SplitConfig

class RoutingEngineTest {

    @Test
    fun wifiUsesWhitelistAndMobileUsesBlacklist() {
        val cfg = SplitConfig(
            enabled = true,
            modeOverride = ModeOverride.AUTO,
            wifiWhitelist = setOf("com.youtube.app"),
            mobileBlacklist = setOf("ru.sberbank.app")
        )

        // Wi-Fi: only whitelisted app goes through proxy
        assertEquals(true, RoutingEngine.shouldProxy(cfg, NetworkKind.WIFI, 10100, arrayOf("com.youtube.app")))
        assertEquals(false, RoutingEngine.shouldProxy(cfg, NetworkKind.WIFI, 10101, arrayOf("com.browser.app")))
        assertEquals(false, RoutingEngine.shouldProxy(cfg, NetworkKind.WIFI, 10102, arrayOf("ru.sberbank.app")))

        // Mobile: everything EXCEPT blacklisted app goes through proxy
        assertEquals(true, RoutingEngine.shouldProxy(cfg, NetworkKind.MOBILE, 10100, arrayOf("com.youtube.app")))
        assertEquals(true, RoutingEngine.shouldProxy(cfg, NetworkKind.MOBILE, 10101, arrayOf("com.browser.app")))
        assertEquals(false, RoutingEngine.shouldProxy(cfg, NetworkKind.MOBILE, 10102, arrayOf("ru.sberbank.app")))
    }

    @Test
    fun quarantinedNewAppBypassesVpnOnBothNetworksUntilUserChooses() {
        val initial = SplitConfig(enabled = true, quarantineNewApps = true)
        val quarantined = initial.quarantinePackage("com.new.bank")

        // Right after install: no VPN on Wi-Fi, no VPN on Mobile
        assertEquals(false, RoutingEngine.shouldProxy(quarantined, NetworkKind.WIFI, 10200, arrayOf("com.new.bank")))
        assertEquals(false, RoutingEngine.shouldProxy(quarantined, NetworkKind.MOBILE, 10200, arrayOf("com.new.bank")))

        // User taps "VPN: только мобильная"
        val mobileOnly = quarantined
            .withWifiProxied("com.new.bank", false)
            .withMobileProxied("com.new.bank", true)
        assertEquals(false, RoutingEngine.shouldProxy(mobileOnly, NetworkKind.WIFI, 10200, arrayOf("com.new.bank")))
        assertEquals(true, RoutingEngine.shouldProxy(mobileOnly, NetworkKind.MOBILE, 10200, arrayOf("com.new.bank")))

        // User taps "VPN: везде"
        val both = quarantined
            .withWifiProxied("com.new.bank", true)
            .withMobileProxied("com.new.bank", true)
        assertEquals(true, RoutingEngine.shouldProxy(both, NetworkKind.WIFI, 10200, arrayOf("com.new.bank")))
        assertEquals(true, RoutingEngine.shouldProxy(both, NetworkKind.MOBILE, 10200, arrayOf("com.new.bank")))
    }

    @Test
    fun modeOverridesWorkForWifiAllVpnAndMobileAllDirect() {
        val wifiAll = SplitConfig(
            enabled = true,
            modeOverride = ModeOverride.WIFI_ALL_VPN,
            wifiWhitelist = setOf("com.a"),
            mobileBlacklist = setOf("ru.bank")
        )
        // On Wi-Fi: ALL apps go through VPN (even if not in whitelist)
        assertEquals(true, RoutingEngine.shouldProxy(wifiAll, NetworkKind.WIFI, 10300, arrayOf("com.b")))
        assertEquals(true, RoutingEngine.shouldProxy(wifiAll, NetworkKind.WIFI, 10301, arrayOf("ru.bank")))
        // On Mobile: normal mobile blacklist still applies
        assertEquals(false, RoutingEngine.shouldProxy(wifiAll, NetworkKind.MOBILE, 10301, arrayOf("ru.bank")))
        assertEquals(true, RoutingEngine.shouldProxy(wifiAll, NetworkKind.MOBILE, 10300, arrayOf("com.b")))

        val mobileDirect = wifiAll.copy(modeOverride = ModeOverride.MOBILE_ALL_DIRECT)
        // On Mobile: ALL apps go direct (even if not in blacklist)
        assertEquals(false, RoutingEngine.shouldProxy(mobileDirect, NetworkKind.MOBILE, 10300, arrayOf("com.b")))
        assertEquals(false, RoutingEngine.shouldProxy(mobileDirect, NetworkKind.MOBILE, 10302, arrayOf("com.a")))
        // On Wi-Fi: normal Wi-Fi whitelist still applies
        assertEquals(true, RoutingEngine.shouldProxy(mobileDirect, NetworkKind.WIFI, 10302, arrayOf("com.a")))
        assertEquals(false, RoutingEngine.shouldProxy(mobileDirect, NetworkKind.WIFI, 10300, arrayOf("com.b")))

        val disabled = wifiAll.copy(enabled = false)
        assertNull(RoutingEngine.shouldProxy(disabled, NetworkKind.WIFI, 10300, arrayOf("com.b")))
    }

    @Test
    fun protectedAdGuardPackagesAlwaysDelegateToAdGuard() {
        val cfg = SplitConfig(enabled = true)
        assertNull(RoutingEngine.shouldProxy(cfg, NetworkKind.MOBILE, 10050, arrayOf(Constants.ADGUARD_PACKAGE)))
        assertNull(RoutingEngine.shouldProxy(cfg, NetworkKind.WIFI, 10051, arrayOf(Constants.ADGUARD_DNS_PSEUDO_PACKAGE)))
    }

    @Test
    fun voWifiAndImsPackagesAlwaysBypassProxy() {
        val cfg = SplitConfig(
            enabled = true,
            modeOverride = ModeOverride.WIFI_ALL_VPN,
            wifiWhitelist = Constants.ALWAYS_DIRECT_VOWIFI_PACKAGES,
            mobileBlacklist = emptySet()
        )
        for (pkg in Constants.ALWAYS_DIRECT_VOWIFI_PACKAGES) {
            assertEquals(false, RoutingEngine.shouldProxy(cfg, NetworkKind.WIFI, 10116, arrayOf(pkg)))
            assertEquals(false, RoutingEngine.shouldProxy(cfg, NetworkKind.MOBILE, 10116, arrayOf(pkg)))
        }
        assertEquals(
            false,
            RoutingEngine.shouldProxy(cfg, NetworkKind.MOBILE, 1001, arrayOf("com.android.ons", "com.android.phone"))
        )
        assertNull(RoutingEngine.shouldProxy(cfg.copy(enabled = false), NetworkKind.MOBILE, 10116, arrayOf("com.qualcomm.qti.cne")))
    }

    @Test
    fun systemUidRoutingBehavesAsConfigured() {
        val defaultDirect = SplitConfig(systemUidWifiVpn = false, systemUidMobileVpn = false)
        assertEquals(false, RoutingEngine.shouldProxy(defaultDirect, NetworkKind.WIFI, 0, emptyArray()))
        assertEquals(false, RoutingEngine.shouldProxy(defaultDirect, NetworkKind.MOBILE, -1, null))

        val mobileVpn = SplitConfig(systemUidWifiVpn = false, systemUidMobileVpn = true)
        assertEquals(false, RoutingEngine.shouldProxy(mobileVpn, NetworkKind.WIFI, 0, emptyArray()))
        assertEquals(true, RoutingEngine.shouldProxy(mobileVpn, NetworkKind.MOBILE, 0, emptyArray()))

        val wifiVpn = SplitConfig(systemUidWifiVpn = true, systemUidMobileVpn = false)
        assertEquals(true, RoutingEngine.shouldProxy(wifiVpn, NetworkKind.WIFI, 0, emptyArray()))
        assertEquals(false, RoutingEngine.shouldProxy(wifiVpn, NetworkKind.MOBILE, 0, emptyArray()))

        // Mode overrides apply to uid <= 0 consistently
        val forceWifiVpn = defaultDirect.copy(modeOverride = ModeOverride.WIFI_ALL_VPN)
        assertEquals(true, RoutingEngine.shouldProxy(forceWifiVpn, NetworkKind.WIFI, 0, emptyArray()))
        val forceMobileDirect = mobileVpn.copy(modeOverride = ModeOverride.MOBILE_ALL_DIRECT)
        assertEquals(false, RoutingEngine.shouldProxy(forceMobileDirect, NetworkKind.MOBILE, 0, emptyArray()))
    }

    @Test
    fun configJsonRoundTripPreservesAllFields() {
        val original = SplitConfig(
            enabled = true,
            modeOverride = ModeOverride.MOBILE_ALL_DIRECT,
            wifiWhitelist = setOf("com.one", "com.two"),
            mobileBlacklist = setOf("ru.bank"),
            knownPackages = setOf("com.one", "ru.bank"),
            quarantineNewApps = true,
            autoSwitchProxy = true,
            wifiProxyName = "FlClash-WiFi",
            mobileProxyName = "FlClash-Mobile",
            systemUidWifiVpn = true,
            systemUidMobileVpn = false,
            debugLogging = true,
            redirectAdGuardProxyAppsScreen = true,
            initialized = true
        )
        val restored = SplitConfig.fromJson(original.toJson(includeKnownPackages = true))
        assertEquals(original, restored)
        assertTrue(restored.isProxiedOnWifi("com.one"))
        assertFalse(restored.isProxiedOnMobile("ru.bank"))
        assertEquals("FlClash-WiFi", RoutingEngine.targetProxyName(restored, NetworkKind.WIFI))
        assertEquals("FlClash-Mobile", RoutingEngine.targetProxyName(restored, NetworkKind.MOBILE))

        val strict = SplitConfig.fromJsonStrict(original.toJson(includeKnownPackages = false))
        assertEquals(original.wifiWhitelist, strict.wifiWhitelist)
        assertEquals(original.mobileBlacklist, strict.mobileBlacklist)

        val cleaned = original.removePackage("com.one").removePackage("ru.bank")
        assertFalse("com.one" in cleaned.wifiWhitelist)
        assertFalse("com.one" in cleaned.knownPackages)
        assertFalse("ru.bank" in cleaned.mobileBlacklist)
    }

    @Test(expected = Exception::class)
    fun strictImportRejectsUnrelatedJson() {
        SplitConfig.fromJsonStrict("""{"proxies": [], "rules": []}""")
    }

    @Test(expected = Exception::class)
    fun strictImportRejectsMalformedJson() {
        SplitConfig.fromJsonStrict("not a json file")
    }
}
