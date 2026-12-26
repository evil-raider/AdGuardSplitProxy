package ru.evilraider.adguardsplit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.evilraider.adguardsplit.data.SplitConfig
import ru.evilraider.adguardsplit.data.TunBypassMode
import ru.evilraider.adguardsplit.xposed.TunBypassPlanner

class TunBypassPlannerTest {

    private val installed = listOf(
        "com.android.phone", "org.codeaurora.ims", "vendor.qti.iwlan", "com.qualcomm.qti.cne",
        "com.qti.dpmserviceapp", "vendor.qti.data.txpwradmin", "com.android.ons",
        "com.adguard.android", "com.google.android.dialer", "com.phonebook.app", "ru.mts.mymts"
    )

    @Test
    fun selectsTelephonyPackagesByPrefix() {
        val r = TunBypassPlanner.select(installed)
        assertTrue(r.containsAll(listOf(
            "com.android.phone", "org.codeaurora.ims", "vendor.qti.iwlan", "com.qualcomm.qti.cne",
            "com.qti.dpmserviceapp", "vendor.qti.data.txpwradmin", "com.android.ons"
        )))
    }

    @Test
    fun doesNotTouchUnrelatedOrProtectedPackages() {
        val r = TunBypassPlanner.select(installed)
        assertFalse("com.adguard.android" in r)
        assertFalse("com.google.android.dialer" in r)
        assertFalse("ru.mts.mymts" in r)
        assertFalse("com.phonebook.app" in r)
    }

    @Test
    fun skipsAlreadyDisallowed() {
        val r = TunBypassPlanner.select(installed, alreadyDisallowed = setOf("com.android.phone"))
        assertFalse("com.android.phone" in r)
        assertTrue("org.codeaurora.ims" in r)
    }

    @Test
    fun prefixMatchingIsSegmentAware() {
        assertTrue(TunBypassPlanner.matches("com.android.phone", "com.android.phone"))
        assertTrue(TunBypassPlanner.matches("com.android.phone.overlay", "com.android.phone"))
        assertFalse(TunBypassPlanner.matches("com.android.phonebook", "com.android.phone"))
        assertEquals(true, TunBypassPlanner.matches("vendor.qti.x", "vendor.qti."))
    }

    @Test
    fun tunBypassModeParsesAndRoundTrips() {
        assertEquals(TunBypassMode.OFF, TunBypassMode.fromWire("off"))
        assertEquals(TunBypassMode.TELEPHONY, TunBypassMode.fromWire("telephony"))
        assertEquals(TunBypassMode.ALL_SYSTEM, TunBypassMode.fromWire("all_system"))
        assertEquals(TunBypassMode.TELEPHONY, TunBypassMode.fromWire("unknown"))

        for (mode in TunBypassMode.values()) {
            val restored = SplitConfig.fromJson(SplitConfig(tunBypassMode = mode).toJson())
            assertEquals(mode, restored.tunBypassMode)
        }
    }

    @Test
    fun tunBypassModeMigratesLegacyBoolean() {
        assertEquals(
            TunBypassMode.OFF,
            SplitConfig.fromJson("""{"tunBypassTelephony":false}""").tunBypassMode
        )
        assertEquals(
            TunBypassMode.TELEPHONY,
            SplitConfig.fromJson("""{"tunBypassTelephony":true}""").tunBypassMode
        )
        assertEquals(
            TunBypassMode.TELEPHONY,
            SplitConfig.fromJson("{}").tunBypassMode
        )
    }
}
