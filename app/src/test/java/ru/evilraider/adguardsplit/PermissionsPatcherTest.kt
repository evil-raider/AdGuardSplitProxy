package ru.evilraider.adguardsplit

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.evilraider.adguardsplit.data.NetworkKind
import ru.evilraider.adguardsplit.data.SplitConfig
import ru.evilraider.adguardsplit.xposed.DynamicProxyPermissionMap
import ru.evilraider.adguardsplit.xposed.HookState
import ru.evilraider.adguardsplit.xposed.PermissionsPatcher

/**
 * Mirrors AdGuard 4.16.1's obfuscated PermissionsChecker (T0.f),
 * OutboundProxyPermissionBundle (I0.g -> z1.n), and FilteringPermissionsBundle (F.a)
 * to verify our R8-independent reflection patcher picks the right Map field even when empty.
 */
class PermissionsPatcherTest {

    // Mirrors z1.n (PersistentOutboundProxyPermissionBundle)
    open class FakePersistentOutboundBundle(
        var e: List<String> = emptyList(),
        var i: Boolean? = null
    )

    // Mirrors I0.g (OutboundProxyPermissionBundle)
    class FakeOutboundBundle(
        var j: Int,
        packageNames: List<String>,
        processThroughOutboundProxy: Boolean?
    ) : FakePersistentOutboundBundle(packageNames, processThroughOutboundProxy) {
        fun g(): Boolean = i ?: true
    }

    // Mirrors F.a (FilteringPermissionsBundle — has TWO Boolean fields!)
    class FakeFilteringBundle(
        var uid: Int,
        var packageNames: List<String>,
        var filterTraffic: Boolean?,
        var blockAds: Boolean?
    )

    // Mirrors T0.f (PermissionsChecker) with obfuscated field names
    class FakePermissionsChecker(
        @JvmField val a: Map<Int, FakeOutboundBundle>,
        @JvmField val e: HashMap<Int, FakeFilteringBundle>
    ) {
        fun d(uid: Int): Boolean {
            val bundle = a[uid]
            return bundle?.g() ?: true
        }
    }

    // Mirrors W0.a (ProxyServerEventsListener)
    class FakeProxyServerListener(
        @JvmField val f: FakePermissionsChecker
    )

    @Test
    fun patchesEmptyOutboundProxyPermissionsMapAndSkipsFilteringMap() {
        val checker = FakePermissionsChecker(
            a = emptyMap(),
            e = hashMapOf(10001 to FakeFilteringBundle(10001, listOf("com.test"), true, true))
        )
        val listener = FakeProxyServerListener(checker)

        val patched = PermissionsPatcher.patchFromListener(listener, null)
        assertTrue("PermissionsPatcher should find and wrap field 'a'", patched)

        // Verify 'a' was replaced with DynamicProxyPermissionMap while 'e' remained untouched
        val fieldA = FakePermissionsChecker::class.java.getDeclaredField("a")
        fieldA.isAccessible = true
        assertTrue(fieldA.get(checker) is DynamicProxyPermissionMap)

        val fieldE = FakePermissionsChecker::class.java.getDeclaredField("e")
        fieldE.isAccessible = true
        assertFalse(fieldE.get(checker) is DynamicProxyPermissionMap)

        // Verify dynamic uid=0 routing via systemUidWifiVpn / systemUidMobileVpn
        HookState.config.set(SplitConfig(enabled = true, systemUidWifiVpn = false, systemUidMobileVpn = true))
        HookState.detectedNetwork.set(NetworkKind.WIFI)
        assertFalse("On Wi-Fi, uid=0 should bypass proxy", checker.d(0))

        HookState.detectedNetwork.set(NetworkKind.MOBILE)
        assertTrue("On Mobile with systemUidMobileVpn=true, uid=0 should use proxy", checker.d(0))
    }
}
