package ru.evilraider.adguardsplit.xposed

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import de.robv.android.xposed.XposedBridge
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.data.NetworkKind
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AdGuard-side event-driven FlClash watchdog (zero timers/polling, zero traffic hooks).
 *
 * Listens exclusively to passive system & lifecycle events:
 * 1. Physical network confirmation / return from offline (NetworkCallback).
 * 2. Screen unlock (ACTION_USER_PRESENT).
 *
 * Never inspects or interrupts live connections: only probes local split proxy ports
 * (7891/7892) when physical connectivity exists and FlClash was not manually stopped,
 * and only sends `start` if both split ports are closed.
 *
 * Completely idle when SplitConfig.flClashWatchdog == false.
 */
object FlClashWatchdogController {

    private const val PORT_WIFI = 7891
    private const val PORT_MOBILE = 7892
    private const val PROBE_TIMEOUT_MS = 250

    private val policy = FlClashWatchdogPolicy()
    private val probeInFlight = AtomicBoolean(false)
    private val userStopped = AtomicBoolean(false)

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SplitProxyFlClashWatchdog").apply { isDaemon = true }
    }

    fun onNetworkConfirmed(context: Context?, network: NetworkKind) {
        val cfg = HookState.config.get()
        if (!cfg.flClashWatchdog || !cfg.enabled) return
        val ctx = context ?: HookState.appContextRef.get() ?: return
        val elapsedNow = SystemClock.elapsedRealtime()
        val hasNet = HookState.hasPhysicalNetwork.get()
        val stopped = userStopped.get()
        if (!policy.shouldProbeOnEvent(cfg.flClashWatchdog, hasNet, stopped, elapsedNow)) return
        scheduleProbe(
            ctx,
            FlClashWatchdogPolicy.Trigger.NETWORK_CHANGED,
            "network_${network.wireName}"
        )
    }

    fun onUserPresent(context: Context?) {
        val cfg = HookState.config.get()
        if (!cfg.flClashWatchdog || !cfg.enabled) return
        val ctx = context ?: HookState.appContextRef.get() ?: return
        val elapsedNow = SystemClock.elapsedRealtime()
        val hasNet = HookState.hasPhysicalNetwork.get()
        val stopped = userStopped.get()
        if (!policy.shouldProbeOnEvent(cfg.flClashWatchdog, hasNet, stopped, elapsedNow)) return
        scheduleProbe(ctx, FlClashWatchdogPolicy.Trigger.USER_PRESENT, "user_present")
    }

    fun onFlClashUserState(stopped: Boolean) {
        val prev = userStopped.getAndSet(stopped)
        if (prev != stopped) {
            XposedBridge.log("[AdGuardSplitProxy] FlClashWatchdog: synced userStopped=$stopped")
            HookLogger.logEvent("WATCHDOG", "FlClash userStopped=$stopped")
        }
    }

    fun onConfigChanged(enabled: Boolean) {
        if (!enabled) {
            policy.reset()
        }
    }

    private fun scheduleProbe(
        context: Context,
        trigger: FlClashWatchdogPolicy.Trigger,
        reason: String
    ) {
        if (!probeInFlight.compareAndSet(false, true)) return
        val appCtx = context.applicationContext ?: context
        executor.execute {
            try {
                val cfg = HookState.config.get()
                val hasNet = HookState.hasPhysicalNetwork.get()
                val stopped = userStopped.get()
                if (!cfg.flClashWatchdog || !cfg.enabled || !hasNet || stopped) {
                    return@execute
                }

                val portOpen = isSplitProxyPortOpen(HookState.detectedNetwork.get())
                val elapsedNow = SystemClock.elapsedRealtime()
                val action = policy.decideAction(
                    enabled = cfg.flClashWatchdog,
                    hasPhysicalNetwork = hasNet,
                    userStopped = stopped,
                    trigger = trigger,
                    localPortOpen = portOpen,
                    elapsedNowMs = elapsedNow
                )

                if (action != FlClashWatchdogPolicy.RecoveryAction.START) {
                    return@execute
                }

                val intent = Intent(Constants.ACTION_FLCLASH_RECOVER).apply {
                    setPackage(Constants.FLCLASH_PACKAGE)
                    putExtra(Constants.EXTRA_RECOVER_ACTION, Constants.RECOVER_ACTION_START)
                    putExtra(Constants.EXTRA_RECOVER_REASON, reason)
                }
                appCtx.sendBroadcast(intent)
                val msg = "trigger=$reason portOpen=false -> action=${Constants.RECOVER_ACTION_START}"
                XposedBridge.log("[AdGuardSplitProxy] FlClashWatchdog: $msg")
                HookLogger.logEvent("WATCHDOG", msg)
            } catch (t: Throwable) {
                XposedBridge.log("[AdGuardSplitProxy] FlClashWatchdog probe error: ${t.message}")
            } finally {
                probeInFlight.set(false)
            }
        }
    }

    private fun isSplitProxyPortOpen(network: NetworkKind): Boolean {
        val ports = when (network) {
            NetworkKind.WIFI -> intArrayOf(PORT_WIFI, PORT_MOBILE)
            NetworkKind.MOBILE -> intArrayOf(PORT_MOBILE, PORT_WIFI)
        }
        for (port in ports) {
            if (isTcpPortOpen(port)) return true
        }
        return false
    }

    private fun isTcpPortOpen(port: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), PROBE_TIMEOUT_MS)
                true
            }
        } catch (_: Throwable) {
            false
        }
    }
}
