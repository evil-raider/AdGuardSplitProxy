package ru.evilraider.adguardsplit.xposed

import android.content.Context
import android.content.Intent
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.data.NetworkKind
import java.lang.reflect.Field
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AdGuard-side event-driven FlClash watchdog (zero timers/polling).
 *
 * Listens exclusively to passive system & AdGuard events:
 * 1. ProxyServerListener.onRequestProcessed(RequestProcessedEvent) — detects FAILED outbound proxy traffic
 *    even when the screen is off (FCM/messenger keep-alive packets).
 * 2. Confirmed physical network transitions (Wi-Fi <-> Mobile).
 * 3. ACTION_USER_PRESENT (screen unlock) — starts FlClash only if its local proxy port is closed.
 *
 * Completely idle (single volatile boolean check) when SplitConfig.flClashWatchdog == false.
 */
object FlClashWatchdogController {

    private const val PORT_WIFI = 7891
    private const val PORT_MOBILE = 7892
    private const val PORT_DEFAULT_MIXED = 7890
    private const val PROBE_TIMEOUT_MS = 250

    private val policy = FlClashWatchdogPolicy()
    private val hookedListenerClasses = ConcurrentHashMap.newKeySet<Class<*>>()
    private val probeInFlight = AtomicBoolean(false)

    @Volatile
    private var eventFieldsInitialized = false
    @Volatile
    private var outboundProxyUsedField: Field? = null
    @Volatile
    private var mainRequestStatusField: Field? = null

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SplitProxyFlClashWatchdog").apply { isDaemon = true }
    }

    fun hookProxyServerListener(listener: Any) {
        val cls = listener.javaClass
        if (!hookedListenerClasses.add(cls)) return

        try {
            val targetMethod = cls.declaredMethods.firstOrNull { m ->
                m.name == "onRequestProcessed" && m.parameterTypes.size == 1
            } ?: cls.methods.firstOrNull { m ->
                m.name == "onRequestProcessed" && m.parameterTypes.size == 1
            }

            if (targetMethod == null) {
                XposedBridge.log("[AdGuardSplitProxy] FlClashWatchdog: onRequestProcessed not found on ${cls.name}")
                return
            }

            XposedBridge.hookMethod(targetMethod, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = HookState.config.get()
                    if (!cfg.flClashWatchdog || !cfg.enabled) return
                    val event = param.args?.firstOrNull() ?: return
                    handleRequestProcessed(event)
                }
            })
            XposedBridge.log("[AdGuardSplitProxy] FlClashWatchdog: hooked ${cls.name}.onRequestProcessed")
        } catch (t: Throwable) {
            XposedBridge.log("[AdGuardSplitProxy] FlClashWatchdog hook error on ${cls.name}: ${t.message}")
        }
    }

    private fun handleRequestProcessed(event: Any) {
        ensureEventFields(event.javaClass)
        val proxyUsedField = outboundProxyUsedField ?: return
        val statusField = mainRequestStatusField ?: return

        val outboundProxyUsed = try {
            proxyUsedField.getBoolean(event)
        } catch (_: Throwable) {
            return
        }
        if (!outboundProxyUsed) return

        val statusName = try {
            (statusField.get(event) as? Enum<*>)?.name
        } catch (_: Throwable) {
            return
        } ?: return

        when (statusName) {
            "FAILED" -> {
                val now = System.currentTimeMillis()
                if (policy.shouldProbeOnFailure(enabled = true, nowMs = now)) {
                    val ctx = HookState.appContextRef.get() ?: return
                    scheduleProbe(ctx, FlClashWatchdogPolicy.Trigger.PROXY_FAILED, "proxy_failed")
                }
            }

            "ALLOWED", "MODIFIED_CONTENT", "MODIFIED_META" -> {
                policy.onProxySuccess()
            }
        }
    }

    fun onNetworkConfirmed(context: Context?, network: NetworkKind) {
        val cfg = HookState.config.get()
        if (!cfg.flClashWatchdog || !cfg.enabled) return
        val ctx = context ?: HookState.appContextRef.get() ?: return
        val now = System.currentTimeMillis()
        if (!policy.shouldProbeOnEvent(enabled = true, nowMs = now)) return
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
        val now = System.currentTimeMillis()
        if (!policy.shouldProbeOnEvent(enabled = true, nowMs = now)) return
        scheduleProbe(ctx, FlClashWatchdogPolicy.Trigger.USER_PRESENT, "user_present")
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
                if (!cfg.flClashWatchdog || !cfg.enabled) return@execute

                val portOpen = isAnyLocalProxyPortOpen(HookState.detectedNetwork.get())
                val now = System.currentTimeMillis()
                val action = policy.decideAction(
                    enabled = cfg.flClashWatchdog,
                    trigger = trigger,
                    localPortOpen = portOpen,
                    nowMs = now
                )

                val wireAction = when (action) {
                    FlClashWatchdogPolicy.RecoveryAction.NONE -> return@execute
                    FlClashWatchdogPolicy.RecoveryAction.START -> Constants.RECOVER_ACTION_START
                    FlClashWatchdogPolicy.RecoveryAction.RESET_NETWORK -> Constants.RECOVER_ACTION_RESET_NETWORK
                }

                val intent = Intent(Constants.ACTION_FLCLASH_RECOVER).apply {
                    setPackage(Constants.FLCLASH_PACKAGE)
                    putExtra(Constants.EXTRA_RECOVER_ACTION, wireAction)
                    putExtra(Constants.EXTRA_RECOVER_REASON, reason)
                }
                appCtx.sendBroadcast(intent)
                val msg = "trigger=$reason portOpen=$portOpen -> action=$wireAction"
                XposedBridge.log("[AdGuardSplitProxy] FlClashWatchdog: $msg")
                HookLogger.logEvent("WATCHDOG", msg)
            } catch (t: Throwable) {
                XposedBridge.log("[AdGuardSplitProxy] FlClashWatchdog probe error: ${t.message}")
            } finally {
                probeInFlight.set(false)
            }
        }
    }

    private fun isAnyLocalProxyPortOpen(network: NetworkKind): Boolean {
        val ports = when (network) {
            NetworkKind.WIFI -> intArrayOf(PORT_WIFI, PORT_MOBILE, PORT_DEFAULT_MIXED)
            NetworkKind.MOBILE -> intArrayOf(PORT_MOBILE, PORT_WIFI, PORT_DEFAULT_MIXED)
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

    private fun ensureEventFields(cls: Class<*>) {
        if (eventFieldsInitialized) return
        try {
            outboundProxyUsedField = findField(cls, "outboundProxyUsed")
            mainRequestStatusField = findField(cls, "mainRequestStatus")
        } catch (t: Throwable) {
            XposedBridge.log("[AdGuardSplitProxy] FlClashWatchdog: RequestProcessedEvent fields error: ${t.message}")
        } finally {
            eventFieldsInitialized = true
        }
    }

    private fun findField(cls: Class<*>, name: String): Field? {
        var cur: Class<*>? = cls
        while (cur != null && cur != Any::class.java) {
            try {
                return cur.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                cur = cur.superclass
            }
        }
        return null
    }
}
