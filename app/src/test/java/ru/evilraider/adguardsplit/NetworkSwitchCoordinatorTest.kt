package ru.evilraider.adguardsplit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.evilraider.adguardsplit.data.NetworkKind
import ru.evilraider.adguardsplit.xposed.NetworkSwitchCoordinator
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class NetworkSwitchCoordinatorTest {

    @Test
    fun resolvePhysicalNetworkReturnsNullWhenNoPhysicalNetworkExists() {
        assertNull(
            NetworkSwitchCoordinator.resolvePhysicalNetwork(
                activeHasWifiOrEth = false,
                activeHasCellular = false,
                anyWifiOrEthInternet = false,
                anyCellularInternet = false
            )
        )
    }

    @Test
    fun resolvePhysicalNetworkPrefersWifiAndHandlesFallback() {
        assertEquals(
            NetworkKind.WIFI,
            NetworkSwitchCoordinator.resolvePhysicalNetwork(
                activeHasWifiOrEth = true,
                activeHasCellular = true,
                anyWifiOrEthInternet = false,
                anyCellularInternet = false
            )
        )
        assertEquals(
            NetworkKind.MOBILE,
            NetworkSwitchCoordinator.resolvePhysicalNetwork(
                activeHasWifiOrEth = false,
                activeHasCellular = true,
                anyWifiOrEthInternet = false,
                anyCellularInternet = false
            )
        )
        assertEquals(
            NetworkKind.WIFI,
            NetworkSwitchCoordinator.resolvePhysicalNetwork(
                activeHasWifiOrEth = false,
                activeHasCellular = false,
                anyWifiOrEthInternet = true,
                anyCellularInternet = true
            )
        )
        assertEquals(
            NetworkKind.MOBILE,
            NetworkSwitchCoordinator.resolvePhysicalNetwork(
                activeHasWifiOrEth = false,
                activeHasCellular = false,
                anyWifiOrEthInternet = false,
                anyCellularInternet = true
            )
        )
    }

    @Test
    fun transientBounceCancelsSwitchToMobile() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val coordinator = NetworkSwitchCoordinator(debounceMs = 150L, scheduler = scheduler)
            val triggered = CopyOnWriteArrayList<NetworkKind>()
            val latch = CountDownLatch(1)

            // Flicker: WIFI -> MOBILE, then back to WIFI after 40ms
            coordinator.scheduleSwitch(NetworkKind.MOBILE) {
                triggered.add(it)
            }
            Thread.sleep(40L)
            coordinator.scheduleSwitch(NetworkKind.WIFI) {
                triggered.add(it)
                latch.countDown()
            }

            assertTrue("Debounced final WIFI switch should run", latch.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(NetworkKind.WIFI), triggered)
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun cancelPendingPreventsScheduledSwitch() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val coordinator = NetworkSwitchCoordinator(debounceMs = 100L, scheduler = scheduler)
            val triggered = CopyOnWriteArrayList<NetworkKind>()

            coordinator.scheduleSwitch(NetworkKind.MOBILE) {
                triggered.add(it)
            }
            coordinator.cancelPending()
            Thread.sleep(180L)

            assertTrue("Cancelled switch must not fire", triggered.isEmpty())
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun duplicateScheduleForSameNetworkDoesNotFireTwice() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val coordinator = NetworkSwitchCoordinator(debounceMs = 120L, scheduler = scheduler)
            val triggered = CopyOnWriteArrayList<NetworkKind>()
            val latch = CountDownLatch(1)

            coordinator.scheduleSwitch(NetworkKind.MOBILE) {
                triggered.add(it)
                latch.countDown()
            }
            Thread.sleep(30L)
            coordinator.scheduleSwitch(NetworkKind.MOBILE) {
                triggered.add(it)
                latch.countDown()
            }

            assertTrue("Scheduled switch should execute once", latch.await(2, TimeUnit.SECONDS))
            Thread.sleep(150L)
            assertEquals(listOf(NetworkKind.MOBILE), triggered)
        } finally {
            scheduler.shutdownNow()
        }
    }
}
