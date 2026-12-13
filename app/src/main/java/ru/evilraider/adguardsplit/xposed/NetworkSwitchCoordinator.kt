package ru.evilraider.adguardsplit.xposed

import ru.evilraider.adguardsplit.data.NetworkKind
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Resolves physical network state without falling back to MOBILE on transient blackouts,
 * and debounces automatic AdGuard outbound proxy switches so brief Wi-Fi drops
 * do not trigger double ~8s AdGuard TUN/ProxyServer rebuilds.
 */
class NetworkSwitchCoordinator(
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val scheduler: ScheduledExecutorService = defaultScheduler(),
    private val onError: (Throwable) -> Unit = {}
) {
    private val lock = Any()
    private var pendingFuture: ScheduledFuture<*>? = null
    private var pendingNetwork: NetworkKind? = null
    private var generation: Long = 0L

    fun scheduleSwitch(network: NetworkKind, action: (NetworkKind) -> Unit) {
        synchronized(lock) {
            if (pendingNetwork == network && pendingFuture?.isDone == false) {
                return
            }
            pendingFuture?.cancel(false)
            val scheduledGen = ++generation
            pendingNetwork = network
            pendingFuture = scheduler.schedule({
                val shouldRun = synchronized(lock) {
                    if (generation == scheduledGen && pendingNetwork == network) {
                        pendingNetwork = null
                        pendingFuture = null
                        true
                    } else {
                        false
                    }
                }
                if (!shouldRun) return@schedule
                try {
                    action(network)
                } catch (t: Throwable) {
                    onError(t)
                }
            }, debounceMs, TimeUnit.MILLISECONDS)
        }
    }

    fun cancelPending() {
        synchronized(lock) {
            generation++
            pendingFuture?.cancel(false)
            pendingFuture = null
            pendingNetwork = null
        }
    }

    fun currentGeneration(): Long = synchronized(lock) { generation }

    companion object {
        const val DEFAULT_DEBOUNCE_MS = 3000L

        fun resolvePhysicalNetwork(
            activeHasWifiOrEth: Boolean,
            activeHasCellular: Boolean,
            anyWifiOrEthInternet: Boolean,
            anyCellularInternet: Boolean,
            anyValidatedWifiOrEth: Boolean = false,
            anyValidatedCellular: Boolean = false
        ): NetworkKind? {
            if (activeHasWifiOrEth && !activeHasCellular) return NetworkKind.WIFI
            if (activeHasCellular && !activeHasWifiOrEth) return NetworkKind.MOBILE
            if (activeHasWifiOrEth) return NetworkKind.WIFI

            // Prefer validated physical networks so dead/captive Wi-Fi does not override working LTE
            if (anyValidatedWifiOrEth) return NetworkKind.WIFI
            if (anyValidatedCellular) return NetworkKind.MOBILE

            // Fallback for unvalidated networks (important on mobile white-lists where captive check fails)
            if (anyWifiOrEthInternet) return NetworkKind.WIFI
            if (anyCellularInternet) return NetworkKind.MOBILE
            return null
        }

        private fun defaultScheduler(): ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "SplitProxyNetDebounce").apply { isDaemon = true }
            }
    }
}
