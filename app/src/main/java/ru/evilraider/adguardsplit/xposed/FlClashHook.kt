package ru.evilraider.adguardsplit.xposed

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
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
 * Purely event-driven (zero timers/polling):
 * - Tracks explicit user stops (handleStopAction) so it never fights manual Stop.
 * - Auto-restarts FlClash if the background service dies unexpectedly (handleServiceLost / handleServiceDisconnected).
 * - Responds to ACTION_FLCLASH_RECOVER from AdGuardHook (start or Core.resetNetwork()).
 * - Completely dormant when SplitConfig.flClashWatchdog == false.
 */
object FlClashHook {

    private const val INTERNAL_RECOVERY_COOLDOWN_MS = 20_000L

    private val config = AtomicReference(SplitConfig())
    private val userStopped = AtomicBoolean(false)
    private val receiverRegistered = AtomicBoolean(false)
    private val lastInternalRecoveryMs = AtomicLong(0L)
    private val appContextRef = AtomicReference<Context?>(null)

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SplitProxyFlClashHook").apply { isDaemon = true }
    }

    fun init(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        XposedBridge.log("[AdGuardSplitProxy] Hooking FlClash (${lpparam.packageName})")

        loadInitialConfig(null)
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
                        loadInitialConfig(appCtx)
                        registerReceivers(appCtx, cl)
                    }
                }
            )
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: hooked ${appClass.name}.onCreate")
        } catch (t: Throwable) {
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: failed to hook Application.onCreate: ${t.message}")
        }
    }

    private fun hookServiceLifecycle(cl: ClassLoader) {
        // Track manual stop/start and unexpected service loss on ServiceStateMachine / ServiceState
        for (className in arrayOf(
            "com.follow.clash.ServiceStateMachine",
            "com.follow.clash.ServiceState"
        )) {
            val cls = XposedHelpers.findClassIfExists(className, cl) ?: continue

            hookAllByName(cls, "handleStartAction", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    userStopped.set(false)
                }
            })

            hookAllByName(cls, "handleStopAction", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    userStopped.set(true)
                }
            })

            hookAllByName(cls, "handleServiceLost", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!config.get().flClashWatchdog) return
                    if (userStopped.get()) return
                    scheduleInternalRestart(cl, "service_lost:${cls.simpleName}")
                }
            })
        }

        val controllerCls = XposedHelpers.findClassIfExists("com.follow.clash.ServiceController", cl)
        if (controllerCls != null) {
            hookAllByName(controllerCls, "handleServiceDisconnected", object : XC_MethodHook() {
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
                            config.set(parsed)
                            XposedBridge.log(
                                "[AdGuardSplitProxy] FlClashHook: config updated (flClashWatchdog=${parsed.flClashWatchdog})"
                            )
                        }
                    }

                    Constants.ACTION_FLCLASH_RECOVER -> {
                        if (!config.get().flClashWatchdog) return
                        val action = intent.getStringExtra(Constants.EXTRA_RECOVER_ACTION)
                            ?: Constants.RECOVER_ACTION_RESET_NETWORK
                        val reason = intent.getStringExtra(Constants.EXTRA_RECOVER_REASON) ?: "unknown"
                        executor.execute {
                            handleRecoverCommand(cl, action, reason)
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

    private fun scheduleInternalRestart(cl: ClassLoader, reason: String) {
        val now = System.currentTimeMillis()
        val prev = lastInternalRecoveryMs.get()
        if (now - prev < INTERNAL_RECOVERY_COOLDOWN_MS) return
        if (!lastInternalRecoveryMs.compareAndSet(prev, now)) return

        executor.execute {
            if (!config.get().flClashWatchdog || userStopped.get()) return@execute
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: internal restart triggered ($reason)")
            invokeStartAction(cl)
        }
    }

    private fun handleRecoverCommand(cl: ClassLoader, action: String, reason: String) {
        if (!config.get().flClashWatchdog) return
        if (userStopped.get()) {
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: skipping $action ($reason) — user manually stopped FlClash")
            return
        }

        XposedBridge.log("[AdGuardSplitProxy] FlClashHook: executing $action (reason=$reason)")
        when (action) {
            Constants.RECOVER_ACTION_START -> {
                invokeStartAction(cl)
            }

            Constants.RECOVER_ACTION_RESET_NETWORK -> {
                val resetOk = invokeCoreResetNetwork(cl)
                if (!resetOk) {
                    invokeStartAction(cl)
                }
            }
        }
    }

    private fun invokeCoreResetNetwork(cl: ClassLoader): Boolean {
        return try {
            val coreClass = XposedHelpers.findClassIfExists("com.follow.clash.core.Core", cl)
                ?: return false
            val instance = getKotlinObjectInstance(coreClass) ?: return false
            val method = coreClass.methods.firstOrNull {
                it.name == "resetNetwork" && it.parameterTypes.isEmpty()
            } ?: return false
            method.invoke(instance)
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: Core.resetNetwork() invoked")
            true
        } catch (t: Throwable) {
            XposedBridge.log("[AdGuardSplitProxy] FlClashHook: Core.resetNetwork() failed: ${t.message}")
            false
        }
    }

    private fun invokeStartAction(cl: ClassLoader): Boolean {
        for (className in arrayOf(
            "com.follow.clash.ServiceState",
            "com.follow.clash.ServiceStateMachine"
        )) {
            try {
                val cls = XposedHelpers.findClassIfExists(className, cl) ?: continue
                val instance = getKotlinObjectInstance(cls) ?: continue

                // 1) Try non-suspend 0-arg handleStartAction() if present
                val zeroArg = cls.methods.firstOrNull {
                    it.name == "handleStartAction" && it.parameterTypes.isEmpty()
                }
                if (zeroArg != null) {
                    zeroArg.invoke(instance)
                    XposedBridge.log("[AdGuardSplitProxy] FlClashHook: ${cls.simpleName}.handleStartAction() invoked")
                    return true
                }

                // 2) Try suspend handleStartAction(Continuation) using target ClassLoader's Continuation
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
                        return true
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("[AdGuardSplitProxy] FlClashHook: $className.handleStartAction failed: ${t.message}")
            }
        }
        return false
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
                    config.set(SplitConfig.fromJson(json))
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
            if (!json.isNullOrBlank()) {
                config.set(SplitConfig.fromJson(json))
            }
        } catch (_: Throwable) {
        }
    }
}
