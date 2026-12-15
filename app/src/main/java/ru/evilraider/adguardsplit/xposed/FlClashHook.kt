package ru.evilraider.adguardsplit.xposed

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.data.SplitConfig
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * LSPosed hook loaded inside com.follow.clash (FlClash).
 *
 * Purely event-driven and start-only (zero timers/polling, zero connection resets):
 * - Tracks UI & action manual stops (`requestStop`, `handleStopAction`, `handleVpnRevokeAction`)
 *   and syncs that state to AdGuardHook so it does not wake FlClash when stopped intentionally.
 * - Restarts FlClash if its background service drops unexpectedly (`handleServiceLost` / `handleServiceDisconnected`).
 * - Responds to explicit `RECOVER_ACTION_START` broadcasts from AdGuardHook on the Main Looper.
 * - Completely dormant when SplitConfig.flClashWatchdog == false.
 */
object FlClashHook {

    private const val INTERNAL_RECOVERY_COOLDOWN_MS = 20_000L

    private val config = AtomicReference(SplitConfig())
    private val userStopped = AtomicBoolean(false)
    private val receiverRegistered = AtomicBoolean(false)
    private val hasInternalRecovered = AtomicBoolean(false)
    private val lastInternalRecoveryElapsedMs = AtomicLong(0L)
    private val appContextRef = AtomicReference<Context?>(null)

    @Volatile
    private var configUpdatedByBroadcast = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SplitProxyFlClashHook").apply { isDaemon = true }
    }

    fun init(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        XposedBridge.log("[AdGuardSplitProxy] Hooking FlClash (${lpparam.packageName})")

        // Preload XSharedPreferences asynchronously (no ContentProvider IPC until Application context exists)
        executor.execute {
            loadInitialConfig(null)
        }
        hookApplication(cl)
        hookServiceLifecycle(cl)
    }

    private fun hookApplication(cl: ClassLoader) {
        val appClass = XposedHelpers.findClassIfExists("com.follow.clash.FlClashApplication", cl)
            ?: Application::class.java

        try {
            XposedHelpers.findAndHookMethod(
                appClass,
                "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val app = param.thisObject as? Context ?: return
                        val appCtx = app.applicationContext ?: app
                        appContextRef.compareAndSet(null, appCtx)
                        registerReceivers(appCtx, cl)
                        // Perform ContentProvider IPC off the main thread so cold startup never stutters
                        executor.execute {
                            loadInitialConfig(appCtx)
                        }
                    }
                }
            )
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: hooked ${appClass.name}.onCreate")
        } catch (t: Throwable) {
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: failed to hook Application.onCreate: ${t.message}")
        }
    }

    private fun hookServiceLifecycle(cl: ClassLoader) {
        val markStartedCallback = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val prev = userStopped.getAndSet(false)
                if (prev) {
                    notifyUserStateToAdGuard(stopped = false)
                }
            }
        }

        val markStoppedCallback = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val prev = userStopped.getAndSet(true)
                if (!prev) {
                    notifyUserStateToAdGuard(stopped = true)
                }
            }
        }

        for (className in arrayOf(
            "com.follow.clash.ServiceState",
            "com.follow.clash.ServiceStateMachine"
        )) {
            val cls = XposedHelpers.findClassIfExists(className, cl) ?: continue

            // UI start/stop calls requestStart() / requestStop(); tiles & receivers call handle*Action()
            hookAllByName(cls, "requestStart", markStartedCallback)
            hookAllByName(cls, "handleStartAction", markStartedCallback)

            hookAllByName(cls, "requestStop", markStoppedCallback)
            hookAllByName(cls, "handleStopAction", markStoppedCallback)
            hookAllByName(cls, "handleVpnRevokeAction", markStoppedCallback)

            // Kotlin `internal suspend fun handleServiceLost` may be mangled (`handleServiceLost$...`)
            hookByPrefix(cls, "handleServiceLost", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!config.get().flClashWatchdog) return
                    if (userStopped.get()) return
                    scheduleInternalRestart(cl, "service_lost:${cls.simpleName}")
                }
            })
        }

        val controllerCls = XposedHelpers.findClassIfExists("com.follow.clash.ServiceController", cl)
        if (controllerCls != null) {
            hookByPrefix(controllerCls, "handleServiceDisconnected", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!config.get().flClashWatchdog) return
                    if (userStopped.get()) return
                    scheduleInternalRestart(cl, "service_disconnected")
                }
            })
        }
    }

    private fun hookAllByName(cls: Class<*>, methodName: String, callback: XC_MethodHook) {
        try {
            val hooked = XposedBridge.hookAllMethods(cls, methodName, callback)
            if (hooked.isNotEmpty()) {
                XposedBridge.log("[AdGuardSplitProxy] FlClashHook: hooked ${cls.simpleName}.$methodName (${hooked.size})")
            }
        } catch (t: Throwable) {
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: hook ${cls.simpleName}.$methodName failed: ${t.message}")
        }
    }

    private fun hookByPrefix(cls: Class<*>, prefix: String, callback: XC_MethodHook) {
        try {
            val methods = cls.declaredMethods.filter { m ->
                m.name == prefix || m.name.startsWith("$prefix$")
            }
            for (m in methods) {
                XposedBridge.hookMethod(m, callback)
            }
            if (methods.isNotEmpty()) {
                XposedBridge.log("[AdGuardSplitProxy] FlClashHook: hooked ${cls.simpleName}.${methods.joinToString(",") { it.name }}")
            }
        } catch (t: Throwable) {
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: hookByPrefix ${cls.simpleName}.$prefix failed: ${t.message}")
        }
    }

    private fun registerReceivers(context: Context, cl: ClassLoader) {
        if (!receiverRegistered.compareAndSet(false, true)) return

        val filter = IntentFilter().apply {
            addAction(Constants.ACTION_CONFIG_UPDATED)
            addAction(Constants.ACTION_FLCLASH_RECOVER)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                when (intent?.action) {
                    Constants.ACTION_CONFIG_UPDATED -> {
                        val json = intent.getStringExtra(Constants.EXTRA_CONFIG_JSON)
                        if (!json.isNullOrBlank()) {
                            val parsed = SplitConfig.fromJson(json)
                            configUpdatedByBroadcast = true
                            config.set(parsed)
                            XposedBridge.log(
                                "[AdGuardSplitProxy] FlClashHook: config updated (flClashWatchdog=${parsed.flClashWatchdog})"
                            )
                        }
                    }

                    Constants.ACTION_FLCLASH_RECOVER -> {
                        if (!config.get().flClashWatchdog) return
                        val action = intent.getStringExtra(Constants.EXTRA_RECOVER_ACTION)
                        if (action != Constants.RECOVER_ACTION_START) {
                            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: ignoring invalid recover action=$action")
                            return
                        }
                        val reason = intent.getStringExtra(Constants.EXTRA_RECOVER_REASON) ?: "unknown"
                        executor.execute {
                            handleStartRecoverCommand(cl, reason)
                        }
                    }
                }
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, filter)
            }
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: registered control receiver")
        } catch (t: Throwable) {
            receiverRegistered.set(false)
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: receiver registration failed: ${t.message}")
        }
    }

    private fun notifyUserStateToAdGuard(stopped: Boolean) {
        val ctx = appContextRef.get() ?: return
        val intent = Intent(Constants.ACTION_FLCLASH_USER_STATE).apply {
            setPackage(Constants.ADGUARD_PACKAGE)
            putExtra(Constants.EXTRA_USER_STOPPED, stopped)
        }
        try {
            ctx.sendBroadcast(intent)
        } catch (_: Throwable) {
        }
    }

    private fun scheduleInternalRestart(cl: ClassLoader, reason: String) {
        val elapsedNow = SystemClock.elapsedRealtime()
        synchronized(lastInternalRecoveryElapsedMs) {
            val prev = lastInternalRecoveryElapsedMs.get()
            if (hasInternalRecovered.get() && (elapsedNow - prev) < INTERNAL_RECOVERY_COOLDOWN_MS) {
                return
            }
            hasInternalRecovered.set(true)
            lastInternalRecoveryElapsedMs.set(elapsedNow)
        }

        executor.execute {
            if (!config.get().flClashWatchdog || userStopped.get()) return@execute
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: internal restart triggered ($reason)")
            invokeStartAction(cl)
        }
    }

    private fun handleStartRecoverCommand(cl: ClassLoader, reason: String) {
        if (!config.get().flClashWatchdog) return
        if (userStopped.get()) {
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: skipping start ($reason) — user manually stopped FlClash")
            notifyUserStateToAdGuard(stopped = true)
            return
        }

        XposedBridge.log("[AdGuardSplitProxy] FlClashHook: executing start (reason=$reason)")
        invokeStartAction(cl)
    }

    private fun invokeStartAction(cl: ClassLoader) {
        mainHandler.post {
            if (!config.get().flClashWatchdog || userStopped.get()) return@post
            try {
                val serviceStateCls =
                    XposedHelpers.findClassIfExists("com.follow.clash.ServiceState", cl)
                val serviceStateInstance = serviceStateCls?.let { getKotlinObjectInstance(it) }

                // If FlClash got stuck with isRunRequested == true while the service/port died,
                // handleStartAction() returns early; requestStart() creates a fresh RunRequest.
                val runRequested = if (serviceStateCls != null && serviceStateInstance != null) {
                    try {
                        val getter = serviceStateCls.methods.firstOrNull {
                            it.name == "isRunRequested" || it.name == "getIsRunRequested"
                        }
                        getter?.invoke(serviceStateInstance) as? Boolean ?: false
                    } catch (_: Throwable) {
                        false
                    }
                } else {
                    false
                }

                if (runRequested && serviceStateCls != null && serviceStateInstance != null) {
                    val reqStart = serviceStateCls.methods.firstOrNull {
                        it.name == "requestStart" && it.parameterTypes.isEmpty()
                    }
                    if (reqStart != null) {
                        reqStart.invoke(serviceStateInstance)
                        XposedBridge.log("[AdGuardSplitProxy] FlClashHook: ServiceState.requestStart() invoked (isRunRequested was true)")
                        return@post
                    }
                }

                for (className in arrayOf(
                    "com.follow.clash.ServiceState",
                    "com.follow.clash.ServiceStateMachine"
                )) {
                    val cls = XposedHelpers.findClassIfExists(className, cl) ?: continue
                    val instance = getKotlinObjectInstance(cls) ?: continue

                    val zeroArg = cls.methods.firstOrNull {
                        it.name == "handleStartAction" && it.parameterTypes.isEmpty()
                    }
                    if (zeroArg != null) {
                        zeroArg.invoke(instance)
                        XposedBridge.log("[AdGuardSplitProxy] FlClashHook: ${cls.simpleName}.handleStartAction() invoked")
                        return@post
                    }

                    val contClass = XposedHelpers.findClassIfExists("kotlin.coroutines.Continuation", cl)
                    if (contClass != null) {
                        val suspendMethod = cls.methods.firstOrNull {
                            it.name == "handleStartAction" &&
                                it.parameterTypes.size == 1 &&
                                contClass.isAssignableFrom(it.parameterTypes[0])
                        }
                        if (suspendMethod != null) {
                            val dummyCont = createTargetContinuation(cl, contClass) ?: continue
                            suspendMethod.invoke(instance, dummyCont)
                            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: ${cls.simpleName}.handleStartAction(Cont) invoked")
                            return@post
                        }
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("[AdGuardSplitProxy] FlClashHook: invokeStartAction failed: ${t.message}")
            }
        }
    }

    private fun getKotlinObjectInstance(cls: Class<*>): Any? {
        return try {
            val f = cls.getDeclaredField("INSTANCE").apply { isAccessible = true }
            f.get(null)
        } catch (_: Throwable) {
            null
        }
    }

    private fun createTargetContinuation(cl: ClassLoader, contClass: Class<*>): Any? {
        return try {
            val emptyCtxClass = XposedHelpers.findClassIfExists("kotlin.coroutines.EmptyCoroutineContext", cl)
                ?: return null
            val emptyCtx = getKotlinObjectInstance(emptyCtxClass) ?: return null
            Proxy.newProxyInstance(cl, arrayOf(contClass)) { _, method, _ ->
                when (method.name) {
                    "getContext" -> emptyCtx
                    "resumeWith" -> Unit
                    "toString" -> "SplitProxyContinuation"
                    "hashCode" -> 0
                    "equals" -> false
                    else -> null
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: failed to build Continuation proxy: ${t.message}")
            null
        }
    }

    private fun loadInitialConfig(context: Context?) {
        if (context != null) {
            try {
                val uri = Uri.parse("content://${Constants.PROVIDER_AUTHORITY}")
                val bundle = context.contentResolver.call(
                    uri,
                    Constants.PROVIDER_METHOD_GET_CONFIG,
                    null,
                    null
                )
                val json = bundle?.getString(Constants.EXTRA_CONFIG_JSON)
                if (!json.isNullOrBlank()) {
                    if (!configUpdatedByBroadcast) {
                        config.set(SplitConfig.fromJson(json))
                    }
                    return
                }
            } catch (_: Throwable) {
            }
        }

        try {
            val prefs = XSharedPreferences(Constants.MODULE_PACKAGE, Constants.PREFS_NAME)
            prefs.makeWorldReadable()
            prefs.reload()
            val json = prefs.getString(Constants.KEY_CONFIG_JSON, null)
            if (!json.isNullOrBlank() && !configUpdatedByBroadcast) {
                config.set(SplitConfig.fromJson(json))
            }
        } catch (_: Throwable) {
        }
    }
}
