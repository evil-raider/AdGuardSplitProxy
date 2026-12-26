package ru.evilraider.adguardsplit.xposed

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.data.ModeOverride
import ru.evilraider.adguardsplit.data.NetworkKind
import ru.evilraider.adguardsplit.data.RoutingEngine
import ru.evilraider.adguardsplit.data.SplitConfig
import ru.evilraider.adguardsplit.data.TunBypassMode
import java.util.ArrayList
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

object AdGuardHook {

    private val initialized = AtomicBoolean(false)
    private val builderDisallowedMap =
        Collections.synchronizedMap(WeakHashMap<Any, MutableSet<String>>())
    private val networkSwitchCoordinator = NetworkSwitchCoordinator(
        onError = { t ->
            XposedBridge.log("[AdGuardSplitProxy] Debounced network switch error: $t")
            HookLogger.logEvent("NET", "Debounced switch error: ${t.message ?: t.javaClass.simpleName}")
        }
    )

    fun init(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        XposedBridge.log("[AdGuardSplitProxy] Initializing hooks in ${lpparam.packageName} (process=${lpparam.processName})")

        runSafe("hookApplication") { hookApplication(cl) }
        runSafe("hookVpnServiceBuilder") { hookVpnServiceBuilder() }
        runSafe("hookProxyServer") { hookProxyServer(cl) }
        runSafe("hookNativeTcpIpStack") { hookNativeTcpIpStack(cl) }
        runSafe("hookAutomationReceiver") { hookAutomationReceiver(cl) }
        runSafe("hookProxyAppsFragment") { hookProxyAppsFragment(cl) }
    }

    private fun runSafe(name: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            XposedBridge.log("[AdGuardSplitProxy] $name failed: $t")
        }
    }

    private fun hookApplication(cl: ClassLoader) {
        XposedHelpers.findAndHookMethod(
            Application::class.java,
            "onCreate",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val app = param.thisObject as? Application ?: return
                    if (!initialized.compareAndSet(false, true)) return

                    val appCtx = app.applicationContext ?: app
                    HookState.appContextRef.set(appCtx)
                    HookState.loadInitialConfig(appCtx)
                    val initialResolved = registerNetworkMonitor(appCtx, cl)
                    registerControlReceivers(appCtx, cl)
                    val net = HookState.detectedNetwork.get()
                    val cfg = HookState.config.get()
                    if (initialResolved) {
                        maybeAutoSwitchProxy(cl, cfg, net)
                    }
                    XposedBridge.log("[AdGuardSplitProxy] Runtime hooks ready in ${app.javaClass.name} (network=$net, resolved=$initialResolved)")
                    HookLogger.logEvent(
                        "INIT",
                        "Hooks ready in ${app.javaClass.name} | net=$net resolved=$initialResolved enabled=${cfg.enabled} mode=${cfg.modeOverride} " +
                            "wifiWhitelist=${cfg.wifiWhitelist.size} mobileBlacklist=${cfg.mobileBlacklist.size} " +
                            "sysUid(wifi=${cfg.systemUidWifiVpn},mob=${cfg.systemUidMobileVpn})"
                    )
                }
            }
        )
    }

    /**
     * Captures exact packages excluded from AdGuard's TUN ("Направлять трафик через AdGuard" = OFF)
     * via public Android SDK `VpnService.Builder.addDisallowedApplication` + `establish`,
     * and clears them when AdGuard's `VpnService` stops or is revoked.
     */
    private fun hookVpnServiceBuilder() {
        val builderClass = VpnService.Builder::class.java
        XposedHelpers.findAndHookMethod(
            builderClass,
            "addDisallowedApplication",
            String::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val builder = param.thisObject ?: return
                    val pkg = param.args[0] as? String ?: return
                    if (pkg.isBlank()) return
                    synchronized(builderDisallowedMap) {
                        val set = builderDisallowedMap.getOrPut(builder) { HashSet() }
                        set.add(pkg)
                    }
                }
            }
        )
        XposedHelpers.findAndHookMethod(
            builderClass,
            "establish",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    applyTelephonyTunBypass(param.thisObject as? VpnService.Builder ?: return)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val builder = param.thisObject ?: return
                    val captured = synchronized(builderDisallowedMap) {
                        builderDisallowedMap[builder]?.toSet() ?: emptySet()
                    }
                    HookState.adGuardBypassedPackages.set(captured)
                    HookLogger.logEvent(
                        "TUN",
                        "VpnService.Builder.establish -> bypassedApps=${captured.size}"
                    )
                }
            }
        )

        val vpnServiceClass = VpnService::class.java
        XposedHelpers.findAndHookMethod(
            vpnServiceClass,
            "onRevoke",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HookState.adGuardBypassedPackages.set(emptySet())
                    HookLogger.logEvent("TUN", "VpnService.onRevoke -> cleared bypassedApps")
                }
            }
        )
        XposedHelpers.findAndHookMethod(
            vpnServiceClass,
            "onDestroy",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    HookState.adGuardBypassedPackages.set(emptySet())
                    HookLogger.logEvent("TUN", "VpnService.onDestroy -> cleared bypassedApps")
                }
            }
        )
    }

    /**
     * Excludes telephony/IMS/IWLAN packages from the TUN right before `establish()`, so that their
     * sockets never get routed into tun0 (kernel-level, unlike the userspace proxy bypass).
     * Never throws: a failure here must not prevent AdGuard from establishing its VPN.
     */
    private fun applyTelephonyTunBypass(builder: VpnService.Builder) {
        try {
            val bypassMode = HookState.config.get().tunBypassMode
            if (bypassMode == TunBypassMode.OFF) {
                HookLogger.logEvent("TUN", "tunBypass mode=off -> skipped")
                return
            }
            val ctx = HookState.appContextRef.get() ?: return
            val installed = ctx.packageManager.getInstalledApplications(0).map { it.packageName }
            val already = synchronized(builderDisallowedMap) {
                builderDisallowedMap[builder]?.toSet() ?: emptySet()
            }
            val toAdd = TunBypassPlanner.select(installed, already)
            var added = 0
            for (pkg in toAdd) {
                try {
                    builder.addDisallowedApplication(pkg)
                    added++
                } catch (t: Throwable) {
                    // Android throws UnsupportedOperationException when AdGuard uses an allow-list.
                    HookLogger.logEvent("TUN", "tunBypass skip $pkg: ${t.javaClass.simpleName}")
                    if (t is UnsupportedOperationException || t is IllegalArgumentException) break
                }
            }
            HookLogger.logEvent(
                "TUN",
                "tunBypass mode=${bypassMode.wireName} -> +$added disallowed (candidates=${toAdd.size})"
            )
        } catch (t: Throwable) {
            XposedBridge.log("[AdGuardSplitProxy] applyTelephonyTunBypass failed: $t")
        }
    }

    private fun hookProxyServer(cl: ClassLoader) {
        val proxyServerClass =
            XposedHelpers.findClassIfExists("com.adguard.corelibs.proxy.ProxyServer", cl)
        if (proxyServerClass == null) {
            XposedBridge.log("[AdGuardSplitProxy] ProxyServer class not found")
            return
        }

        XposedBridge.hookAllConstructors(proxyServerClass, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val args = param.args ?: return
                val ctx = args.firstOrNull { it is Context } as? Context
                if (ctx != null) {
                    HookState.appContextRef.compareAndSet(null, ctx.applicationContext)
                }
                for (arg in args) {
                    if (arg != null && arg.javaClass.interfaces.any {
                            it.name == "com.adguard.corelibs.proxy.ProxyServerListener"
                        }
                    ) {
                        val patched = PermissionsPatcher.patchFromListener(arg, ctx ?: HookState.appContextRef.get())
                        if (patched) {
                            HookLogger.logEvent("PATCH", "ProxyServerListener patched (total=${HookState.patchedCheckerCount.get()})")
                        }
                    }
                }
            }
        })
        XposedBridge.log("[AdGuardSplitProxy] Hooked ProxyServer constructors")
    }

    private fun hookNativeTcpIpStack(cl: ClassLoader) {
        val stackClass =
            XposedHelpers.findClassIfExists("com.adguard.corelibs.tcpip.NativeTcpIpStackImpl", cl)
        if (stackClass == null) {
            XposedBridge.log("[AdGuardSplitProxy] NativeTcpIpStackImpl class not found")
            return
        }

        XposedBridge.hookAllConstructors(stackClass, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val args = param.args ?: return
                val ctx = HookState.appContextRef.get()
                for (arg in args) {
                    if (arg != null && arg.javaClass.interfaces.any {
                            it.name == "com.adguard.corelibs.tcpip.NativeTcpIpStackListener"
                        }
                    ) {
                        val patched = PermissionsPatcher.patchFromListener(arg, ctx)
                        if (patched) {
                            HookLogger.logEvent("PATCH", "NativeTcpIpStackListener patched (total=${HookState.patchedCheckerCount.get()})")
                        }
                    }
                }
            }
        })
        XposedBridge.log("[AdGuardSplitProxy] Hooked NativeTcpIpStackImpl constructors")
    }

    private fun hookAutomationReceiver(cl: ClassLoader) {
        val receiverClass =
            XposedHelpers.findClassIfExists("com.adguard.android.receiver.AutomationReceiver", cl)
                ?: return

        XposedHelpers.findAndHookMethod(
            receiverClass,
            "onReceive",
            Context::class.java,
            Intent::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val ctx = param.args[0] as? Context
                    val intent = param.args[1] as? Intent ?: return
                    if (intent.action == Constants.AUTOMATION_ACTION_SPLIT_MODE) {
                        val rawMode = intent.getStringExtra(Constants.EXTRA_MODE)?.trim()?.lowercase()
                        val proxyOverride = intent.getStringExtra(Constants.EXTRA_PROXY)?.trim()
                        applyTaskerOverride(cl, ctx, rawMode, proxyOverride)
                        param.result = null // Consume custom action so AdGuard doesn't log unknown action
                    }
                }
            }
        )
        XposedBridge.log("[AdGuardSplitProxy] Hooked AutomationReceiver.onReceive")
    }

    private fun hookProxyAppsFragment(cl: ClassLoader) {
        val fragClass = XposedHelpers.findClassIfExists(
            "com.adguard.android.ui.fragment.preferences.network.proxy.AppsOperatingThroughOutboundProxyFragment",
            cl
        ) ?: return

        XposedHelpers.findAndHookMethod(
            fragClass,
            "onViewCreated",
            android.view.View::class.java,
            android.os.Bundle::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = HookState.config.get()
                    if (!cfg.enabled || !cfg.redirectAdGuardProxyAppsScreen) return
                    try {
                        val frag = param.thisObject
                        val activity = XposedHelpers.callMethod(frag, "getActivity") as? Context
                            ?: return
                        val launch = activity.packageManager
                            .getLaunchIntentForPackage(Constants.MODULE_PACKAGE)
                            ?: return
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        activity.startActivity(launch)
                    } catch (t: Throwable) {
                        XposedBridge.log("[AdGuardSplitProxy] Redirect failed: ${t.message}")
                    }
                }
            }
        )
    }

    private fun registerControlReceivers(context: Context, cl: ClassLoader) {
        val controlFilter = IntentFilter().apply {
            addAction(Constants.ACTION_CONFIG_UPDATED)
            addAction(Constants.ACTION_PING)
            addAction(Constants.ACTION_SET_MODE)
            addAction(Constants.ACTION_SET_ADGUARD_PROXY_STATE)
            addAction(Constants.ACTION_FLCLASH_USER_STATE)
        }

        val controlReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                when (intent?.action) {
                    Constants.ACTION_CONFIG_UPDATED -> {
                        val json = intent.getStringExtra(Constants.EXTRA_CONFIG_JSON)
                        if (!json.isNullOrBlank()) {
                            val parsed = SplitConfig.fromJson(json)
                            val wasLogging = HookState.config.get().debugLogging
                            HookState.config.set(parsed)
                            networkSwitchCoordinator.cancelPending()
                            AdGuardProxySwitcher.resetLastSwitched()
                            val explicitProxy = intent.getStringExtra(Constants.EXTRA_PROXY)
                            val appCtx = ctx.applicationContext ?: ctx
                            if (!explicitProxy.isNullOrBlank()) {
                                AdGuardProxySwitcher.switchProxyAsync(cl, explicitProxy) {
                                    sendPongFromSnapshot(cl, appCtx)
                                }
                            } else {
                                val target = RoutingEngine.targetProxyName(parsed, HookState.detectedNetwork.get())
                                if (target != null) {
                                    AdGuardProxySwitcher.switchProxyAsync(cl, target) {
                                        sendPongFromSnapshot(cl, appCtx)
                                    }
                                }
                            }
                            FlClashWatchdogController.onConfigChanged(parsed.flClashWatchdog)
                            XposedBridge.log(
                                "[AdGuardSplitProxy] Config updated: enabled=${parsed.enabled}, " +
                                    "mode=${parsed.modeOverride}, wifiWhitelist=${parsed.wifiWhitelist.size}, " +
                                    "mobileBlacklist=${parsed.mobileBlacklist.size}, debugLog=${parsed.debugLogging}, " +
                                    "flClashWatchdog=${parsed.flClashWatchdog}"
                            )
                            if (parsed.debugLogging) {
                                HookLogger.logEvent(
                                    "CONFIG",
                                    "Updated: enabled=${parsed.enabled} mode=${parsed.modeOverride} " +
                                        "net=${HookState.detectedNetwork.get()} wifiWhitelist=${parsed.wifiWhitelist.size} " +
                                        "mobileBlacklist=${parsed.mobileBlacklist.size} " +
                                        "sysUid(wifi=${parsed.systemUidWifiVpn},mob=${parsed.systemUidMobileVpn}) " +
                                        "autoProxy=${parsed.autoSwitchProxy} flClashWatchdog=${parsed.flClashWatchdog}"
                                )
                                HookLogger.flushNow()
                            } else if (wasLogging) {
                                HookLogger.flushNow()
                            }
                        }
                    }

                    Constants.ACTION_SET_MODE -> {
                        val rawMode = intent.getStringExtra(Constants.EXTRA_MODE)?.trim()?.lowercase()
                        val proxyOverride = intent.getStringExtra(Constants.EXTRA_PROXY)?.trim()
                        applyTaskerOverride(cl, null, rawMode, proxyOverride)
                    }

                    Constants.ACTION_SET_ADGUARD_PROXY_STATE -> {
                        val desired = intent.getBooleanExtra(Constants.EXTRA_ADGUARD_PROXY_ENABLED, true)
                        val appCtx = ctx.applicationContext ?: ctx
                        AdGuardProxySwitcher.setProxyEnabledAsync(cl, desired) { snapshot ->
                            sendPong(appCtx, snapshot)
                        }
                    }

                    Constants.ACTION_FLCLASH_USER_STATE -> {
                        val stopped = intent.getBooleanExtra(Constants.EXTRA_USER_STOPPED, false)
                        FlClashWatchdogController.onFlClashUserState(stopped)
                    }

                    Constants.ACTION_PING -> {
                        val appCtx = ctx.applicationContext ?: ctx
                        sendPongFromSnapshot(cl, appCtx)
                    }
                }
            }
        }

        registerExported(context, controlReceiver, controlFilter)

        // Package install/remove listener inside AdGuard's persistent process:
        // 1) invalidates UID cache immediately
        // 2) immediately updates quarantine / cleanup in-memory
        // 3) explicitly wakes our companion app (works reliably even on MIUI/HyperOS)
        val pkgFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        val pkgReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                HookState.invalidateUidCache()
                if (intent?.getBooleanExtra(Intent.EXTRA_REPLACING, false) == true) return
                val pkg = intent?.data?.schemeSpecificPart ?: return
                if (pkg.isBlank() || pkg in Constants.PROTECTED_DIRECT_PACKAGES) return

                when (intent.action) {
                    Intent.ACTION_PACKAGE_ADDED -> {
                        val cfg = HookState.config.get()
                        if (cfg.quarantineNewApps && pkg !in cfg.mobileBlacklist) {
                            HookState.config.set(cfg.quarantinePackage(pkg))
                            XposedBridge.log("[AdGuardSplitProxy] Quarantined newly installed package: $pkg")
                            HookLogger.logEvent("PKG", "Quarantined new package: $pkg")
                        }
                        val wake = Intent(Constants.ACTION_PACKAGE_INSTALLED_FROM_HOOK).apply {
                            setPackage(Constants.MODULE_PACKAGE)
                            putExtra(Constants.EXTRA_PACKAGE_NAME, pkg)
                        }
                        try {
                            ctx.sendBroadcast(wake)
                        } catch (_: Throwable) {
                        }
                    }

                    Intent.ACTION_PACKAGE_REMOVED -> {
                        val cfg = HookState.config.get()
                        if (pkg in cfg.knownPackages || pkg in cfg.wifiWhitelist || pkg in cfg.mobileBlacklist) {
                            HookState.config.set(cfg.removePackage(pkg))
                            XposedBridge.log("[AdGuardSplitProxy] Cleaned up uninstalled package: $pkg")
                            HookLogger.logEvent("PKG", "Removed uninstalled package: $pkg")
                        }
                        val wake = Intent(Constants.ACTION_PACKAGE_REMOVED_FROM_HOOK).apply {
                            setPackage(Constants.MODULE_PACKAGE)
                            putExtra(Constants.EXTRA_PACKAGE_NAME, pkg)
                        }
                        try {
                            ctx.sendBroadcast(wake)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }
        registerExported(context, pkgReceiver, pkgFilter)

        // Passive screen-unlock fallback for FlClash watchdog (zero-cost no-op when disabled)
        val unlockFilter = IntentFilter(Intent.ACTION_USER_PRESENT)
        val unlockReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent?) {
                if (intent?.action != Intent.ACTION_USER_PRESENT) return
                FlClashWatchdogController.onUserPresent(ctx)
            }
        }
        registerExported(context, unlockReceiver, unlockFilter)
    }

    private fun sendPongFromSnapshot(cl: ClassLoader, ctx: Context) {
        AdGuardProxySwitcher.readSnapshotAsync(cl) { snapshot ->
            sendPong(ctx, snapshot)
        }
    }

    private fun sendPong(ctx: Context, snapshot: AdGuardProxySwitcher.AdGuardProxySnapshot) {
        val cfg = HookState.config.get()
        val net = HookState.detectedNetwork.get()
        val effectiveDesc = RoutingEngine.describeEffectiveRule(cfg, net)
        val proxyStateInt = when (snapshot.proxyEnabled) {
            true -> 1
            false -> 0
            null -> -1
        }
        val bypassed = ArrayList(HookState.adGuardBypassedPackages.get())
        val pong = Intent(Constants.ACTION_PONG).apply {
            setPackage(Constants.MODULE_PACKAGE)
            putExtra(Constants.EXTRA_HOOK_ACTIVE, true)
            putExtra(Constants.EXTRA_CURRENT_NETWORK, net.wireName)
            putExtra(Constants.EXTRA_EFFECTIVE_MODE, effectiveDesc)
            putExtra(Constants.EXTRA_HOOK_CONFIG_ENABLED, cfg.enabled)
            putExtra(Constants.EXTRA_HOOK_MODE_OVERRIDE, cfg.modeOverride.wireName)
            putExtra(Constants.EXTRA_PATCHED_COUNT, HookState.patchedCheckerCount.get())
            putExtra(Constants.EXTRA_LAST_PROXY_SWITCH, HookState.lastProxySwitch.get())
            putExtra(Constants.EXTRA_LAST_PROXY_ERROR, HookState.lastProxySwitchError.get())
            putStringArrayListExtra(Constants.EXTRA_ADGUARD_PROXY_NAMES, ArrayList(snapshot.proxyNames))
            putExtra(Constants.EXTRA_ADGUARD_PROXY_ENABLED, proxyStateInt)
            putStringArrayListExtra(Constants.EXTRA_ADGUARD_BYPASSED_PACKAGES, bypassed)
        }
        try {
            ctx.sendBroadcast(pong)
        } catch (_: Throwable) {
        }
    }

    private fun applyTaskerOverride(
        cl: ClassLoader,
        persistContext: Context?,
        rawMode: String?,
        proxyOverride: String?
    ) {
        val current = HookState.config.get()
        val updated = when (rawMode) {
            "off", "disable", "disabled", "passthrough" -> current.copy(enabled = false)
            "on", "enable", "enabled" -> current.copy(enabled = true)
            "auto" -> current.copy(enabled = true, modeOverride = ModeOverride.AUTO)
            "wifi_all_vpn", "wifi", "wi-fi", "wlan" ->
                current.copy(enabled = true, modeOverride = ModeOverride.WIFI_ALL_VPN)
            "mobile_all_direct", "mobile", "cellular", "cell" ->
                current.copy(enabled = true, modeOverride = ModeOverride.MOBILE_ALL_DIRECT)
            else -> current
        }
        HookState.config.set(updated)
        networkSwitchCoordinator.cancelPending()
        AdGuardProxySwitcher.resetLastSwitched()
        if (!proxyOverride.isNullOrEmpty()) {
            AdGuardProxySwitcher.switchProxyAsync(cl, proxyOverride)
        } else {
            maybeAutoSwitchProxy(cl, updated, HookState.detectedNetwork.get())
        }
        // Sync back to companion ConfigStore so opening the app UI doesn't overwrite Tasker's change
        val syncCtx = persistContext ?: HookState.appContextRef.get()
        if (syncCtx != null && rawMode != null) {
            val persistIntent = Intent(Constants.ACTION_PERSIST_TASKER_OVERRIDE).apply {
                setPackage(Constants.MODULE_PACKAGE)
                putExtra(Constants.EXTRA_MODE, rawMode)
            }
            try {
                syncCtx.sendBroadcast(persistIntent)
            } catch (_: Throwable) {
            }
        }
        XposedBridge.log("[AdGuardSplitProxy] Tasker override applied: mode=$rawMode, proxy=$proxyOverride")
        HookLogger.logEvent("TASKER", "Applied mode=$rawMode proxy=$proxyOverride")
    }

    private fun registerNetworkMonitor(context: Context, cl: ClassLoader): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false

        val initialResolved = AtomicBoolean(false)
        val latestObserved = AtomicReference<NetworkKind?>(null)
        val capLock = Any()
        var lastCapNetwork: Network? = null
        var lastCapSig = -1

        fun capabilitiesSignature(caps: NetworkCapabilities): Int {
            var sig = 0
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) sig = sig or 1
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) sig = sig or 2
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) sig = sig or 4
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) sig = sig or 8
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) sig = sig or 16
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) sig = sig or 32
            return sig
        }

        fun resetCapCache() {
            synchronized(capLock) {
                lastCapNetwork = null
                lastCapSig = -1
            }
        }

        fun refreshNetworkState() {
            val detected = detectCurrentPhysicalNetwork(cm)
            if (detected == null) {
                HookState.hasPhysicalNetwork.set(false)
                return
            }
            val wasOffline = !HookState.hasPhysicalNetwork.getAndSet(true)
            latestObserved.set(detected)

            // First real physical network after cold start with no network: commit & switch immediately
            if (initialResolved.compareAndSet(false, true)) {
                HookState.detectedNetwork.set(detected)
                XposedBridge.log("[AdGuardSplitProxy] Initial physical network resolved: $detected")
                HookLogger.logEvent("NET", "Initial physical network resolved: $detected")
                maybeAutoSwitchProxy(cl, HookState.config.get(), detected)
                FlClashWatchdogController.onNetworkConfirmed(HookState.appContextRef.get(), detected)
                return
            }

            val committed = HookState.detectedNetwork.get()
            if (detected == committed) {
                // Bounced back to committed network before debounce expired -> cancel pending switch
                networkSwitchCoordinator.cancelPending()
                if (HookState.lastProxySwitchError.get().isNotEmpty()) {
                    maybeAutoSwitchProxy(cl, HookState.config.get(), committed)
                }
                if (wasOffline) {
                    FlClashWatchdogController.onNetworkConfirmed(HookState.appContextRef.get(), detected)
                }
                return
            }

            // Debounce BOTH HookState.detectedNetwork and AdGuard proxy switch together so rules & ports stay in sync
            networkSwitchCoordinator.scheduleSwitch(detected) { confirmed ->
                if (latestObserved.get() != confirmed) return@scheduleSwitch
                val prev = HookState.detectedNetwork.getAndSet(confirmed)
                if (prev != confirmed || HookState.lastProxySwitchError.get().isNotEmpty()) {
                    XposedBridge.log("[AdGuardSplitProxy] Physical network confirmed: $prev -> $confirmed")
                    HookLogger.logEvent("NET", "Physical network confirmed: $prev -> $confirmed")
                    maybeAutoSwitchProxy(cl, HookState.config.get(), confirmed)
                    FlClashWatchdogController.onNetworkConfirmed(HookState.appContextRef.get(), confirmed)
                }
            }
        }

        // Initial detection
        val initial = detectCurrentPhysicalNetwork(cm)
        HookState.hasPhysicalNetwork.set(initial != null)
        if (initial != null) {
            HookState.detectedNetwork.set(initial)
            latestObserved.set(initial)
            initialResolved.set(true)
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                resetCapCache()
                refreshNetworkState()
            }

            override fun onLost(network: Network) {
                resetCapCache()
                refreshNetworkState()
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val sig = capabilitiesSignature(caps)
                synchronized(capLock) {
                    if (network == lastCapNetwork && sig == lastCapSig) {
                        return
                    }
                    lastCapNetwork = network
                    lastCapSig = sig
                }
                refreshNetworkState()
            }
        }

        try {
            cm.registerDefaultNetworkCallback(callback)
        } catch (t: Throwable) {
            XposedBridge.log("[AdGuardSplitProxy] DefaultNetworkCallback error: ${t.message}")
        }

        // Secondary Wi-Fi / Ethernet watchers to guarantee instant updates even when activeNetwork is TRANSPORT_VPN
        for (transport in intArrayOf(
            NetworkCapabilities.TRANSPORT_WIFI,
            NetworkCapabilities.TRANSPORT_ETHERNET
        )) {
            try {
                val req = NetworkRequest.Builder()
                    .addTransportType(transport)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        resetCapCache()
                        refreshNetworkState()
                    }

                    override fun onLost(network: Network) {
                        resetCapCache()
                        refreshNetworkState()
                    }
                })
            } catch (t: Throwable) {
                XposedBridge.log("[AdGuardSplitProxy] Transport($transport) NetworkCallback error: ${t.message}")
            }
        }
        return initialResolved.get()
    }

    /**
     * Detects whether the phone is currently on Wi-Fi/Ethernet or Mobile data,
     * safely handling Android's TRANSPORT_VPN active network.
     * Returns null when no physical internet network is currently visible so the caller
     * preserves the last known network across brief link transitions.
     */
    @Suppress("DEPRECATION")
    private fun detectCurrentPhysicalNetwork(cm: ConnectivityManager): NetworkKind? {
        try {
            val active = cm.activeNetwork
            val activeCaps = if (active != null) cm.getNetworkCapabilities(active) else null
            val activeHasWifiOrEth = activeCaps != null && (
                activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                )
            val activeHasCellular = activeCaps != null &&
                activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)

            var anyWifiOrEthInternet = false
            var anyCellularInternet = false
            var anyValidatedWifiOrEth = false
            var anyValidatedCellular = false
            if (!activeHasWifiOrEth && !activeHasCellular) {
                // Fallback: inspect non-VPN physical networks with internet capability
                for (net in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(net) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                    val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    ) {
                        anyWifiOrEthInternet = true
                        if (isValidated) anyValidatedWifiOrEth = true
                    } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        anyCellularInternet = true
                        if (isValidated) anyValidatedCellular = true
                    }
                }
            }

            return NetworkSwitchCoordinator.resolvePhysicalNetwork(
                activeHasWifiOrEth = activeHasWifiOrEth,
                activeHasCellular = activeHasCellular,
                anyWifiOrEthInternet = anyWifiOrEthInternet,
                anyCellularInternet = anyCellularInternet,
                anyValidatedWifiOrEth = anyValidatedWifiOrEth,
                anyValidatedCellular = anyValidatedCellular
            )
        } catch (_: Throwable) {
            return null
        }
    }

    private fun maybeAutoSwitchProxy(cl: ClassLoader, config: SplitConfig, network: NetworkKind) {
        val target = RoutingEngine.targetProxyName(config, network) ?: return
        AdGuardProxySwitcher.switchProxyAsync(cl, target)
    }

    private fun registerExported(context: Context, receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
    }
}
