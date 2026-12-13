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
    private val scheduler: ScheduledExecutorService = defaultScheduler()
) {
    private val lock = Any()
    private var pendingFuture: ScheduledFuture<*>? = null
    private var pendingNetwork: NetworkKind? = null

    fun scheduleSwitch(network: NetworkKind, action: (NetworkKind) -> Unit) {
        synchronized(lock) {
            if (pendingNetwork == network && pendingFuture?.isDone == false) {
                return
            }
            pendingFuture?.cancel(false)
            pendingNetwork = network
            pendingFuture = scheduler.schedule({
                synchronized(lock) {
                    if (pendingNetwork == network) {
                        pendingNetwork = null
                        pendingFuture = null
                    }
                }
                action(network)
            }, debounceMs, TimeUnit.MILLISECONDS)
        }
    }

    fun cancelPending() {
        synchronized(lock) {
            pendingFuture?.cancel(false)
            pendingFuture = null
            pendingNetwork = null
        }
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS = 3000L

        fun resolvePhysicalNetwork(
            activeHasWifiOrEth: Boolean,
            activeHasCellular: Boolean,
            anyWifiOrEthInternet: Boolean,
            anyCellularInternet: Boolean
        ): NetworkKind? {
            if (activeHasWifiOrEth && !activeHasCellular) return NetworkKind.WIFI
            if (activeHasCellular && !activeHasWifiOrEth) return NetworkKind.MOBILE
            if (activeHasWifiOrEth) return NetworkKind.WIFI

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
