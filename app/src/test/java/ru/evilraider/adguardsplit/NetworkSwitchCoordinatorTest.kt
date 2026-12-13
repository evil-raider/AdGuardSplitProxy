package ru.evilraider.adguardsplit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.evilraider.adguardsplit.data.NetworkKind
import ru.evilraider.adguardsplit.xposed.NetworkSwitchCoordinator
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Delayed
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class NetworkSwitchCoordinatorTest {

    private class FakeScheduledExecutor : AbstractExecutorService(), ScheduledExecutorService {
        data class Task(
            val runnable: Runnable,
            val delayMs: Long,
            var cancelled: Boolean = false,
            var done: Boolean = false
        ) : ScheduledFuture<Any?> {
            override fun getDelay(unit: TimeUnit): Long = unit.convert(delayMs, TimeUnit.MILLISECONDS)
            override fun compareTo(other: Delayed): Int = 0
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
                if (done) return false
                cancelled = true
                done = true
                return true
            }
            override fun isCancelled(): Boolean = cancelled
            override fun isDone(): Boolean = done
            override fun get(): Any? = null
            override fun get(timeout: Long, unit: TimeUnit): Any? = null
        }

        val tasks = mutableListOf<Task>()

        fun runAllPending() {
            val snapshot = tasks.filter { !it.cancelled && !it.done }
            for (t in snapshot) {
                t.done = true
                t.runnable.run()
            }
        }

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            val t = Task(command, unit.toMillis(delay))
            tasks.add(t)
            return t
        }

        override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> =
            throw UnsupportedOperationException()

        override fun scheduleAtFixedRate(
            command: Runnable,
            initialDelay: Long,
            period: Long,
            unit: TimeUnit
        ): ScheduledFuture<*> = throw UnsupportedOperationException()

        override fun scheduleWithFixedDelay(
            command: Runnable,
            initialDelay: Long,
            delay: Long,
            unit: TimeUnit
        ): ScheduledFuture<*> = throw UnsupportedOperationException()

        override fun shutdown() {}
        override fun shutdownNow(): List<Runnable> = emptyList()
        override fun isShutdown(): Boolean = false
        override fun isTerminated(): Boolean = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
        override fun execute(command: Runnable) {
            command.run()
        }
    }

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
    fun resolvePhysicalNetworkPrefersValidatedCellularOverUnvalidatedWifi() {
        assertEquals(
            NetworkKind.MOBILE,
            NetworkSwitchCoordinator.resolvePhysicalNetwork(
                activeHasWifiOrEth = false,
                activeHasCellular = false,
                anyWifiOrEthInternet = true,
                anyCellularInternet = true,
                anyValidatedWifiOrEth = false,
                anyValidatedCellular = true
            )
        )
    }

    @Test
    fun resolvePhysicalNetworkFallsBackToUnvalidatedCellularOnWhiteLists() {
        assertEquals(
            NetworkKind.MOBILE,
            NetworkSwitchCoordinator.resolvePhysicalNetwork(
                activeHasWifiOrEth = false,
                activeHasCellular = false,
                anyWifiOrEthInternet = false,
                anyCellularInternet = true,
                anyValidatedWifiOrEth = false,
                anyValidatedCellular = false
            )
        )
    }

    @Test
    fun transientBounceCancelsSwitchToMobile() {
        val scheduler = FakeScheduledExecutor()
        val coordinator = NetworkSwitchCoordinator(debounceMs = 3000L, scheduler = scheduler)
        val triggered = CopyOnWriteArrayList<NetworkKind>()

        coordinator.scheduleSwitch(NetworkKind.MOBILE) {
            triggered.add(it)
        }
        coordinator.scheduleSwitch(NetworkKind.WIFI) {
            triggered.add(it)
        }
        assertTrue("First task should be cancelled", scheduler.tasks[0].isCancelled)
        scheduler.runAllPending()

        assertEquals(listOf(NetworkKind.WIFI), triggered)
    }

    @Test
    fun cancelPendingPreventsScheduledSwitch() {
        val scheduler = FakeScheduledExecutor()
        val coordinator = NetworkSwitchCoordinator(debounceMs = 3000L, scheduler = scheduler)
        val triggered = CopyOnWriteArrayList<NetworkKind>()

        coordinator.scheduleSwitch(NetworkKind.MOBILE) {
            triggered.add(it)
        }
        coordinator.cancelPending()
        scheduler.runAllPending()

        assertTrue("Cancelled switch must not fire", triggered.isEmpty())
    }

    @Test
    fun cancelPendingInvalidatesAlreadyDequeuedTaskViaGeneration() {
        val scheduler = FakeScheduledExecutor()
        val coordinator = NetworkSwitchCoordinator(debounceMs = 3000L, scheduler = scheduler)
        val triggered = CopyOnWriteArrayList<NetworkKind>()

        coordinator.scheduleSwitch(NetworkKind.MOBILE) {
            triggered.add(it)
        }
        val queuedTask = scheduler.tasks.single()
        // Simulate executor already pulling runnable before cancelPending runs
        coordinator.cancelPending()
        queuedTask.runnable.run()

        assertTrue("Stale generation runnable must not fire", triggered.isEmpty())
    }

    @Test
    fun duplicateScheduleForSameNetworkDoesNotFireTwice() {
        val scheduler = FakeScheduledExecutor()
        val coordinator = NetworkSwitchCoordinator(debounceMs = 3000L, scheduler = scheduler)
        val triggered = CopyOnWriteArrayList<NetworkKind>()

        coordinator.scheduleSwitch(NetworkKind.MOBILE) {
            triggered.add(it)
        }
        coordinator.scheduleSwitch(NetworkKind.MOBILE) {
            triggered.add(it)
        }

        assertEquals(1, scheduler.tasks.size)
        scheduler.runAllPending()
        assertEquals(listOf(NetworkKind.MOBILE), triggered)
    }

    @Test
    fun exceptionInActionIsForwardedToOnError() {
        val scheduler = FakeScheduledExecutor()
        val errors = CopyOnWriteArrayList<Throwable>()
        val coordinator = NetworkSwitchCoordinator(
            debounceMs = 3000L,
            scheduler = scheduler,
            onError = { errors.add(it) }
        )

        coordinator.scheduleSwitch(NetworkKind.WIFI) {
            throw IllegalStateException("boom")
        }
        scheduler.runAllPending()

        assertEquals(1, errors.size)
        assertEquals("boom", errors[0].message)
    }
}
