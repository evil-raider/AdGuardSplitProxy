package ru.evilraider.adguardsplit.xposed

import android.content.Context
import android.net.Uri
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.data.NetworkKind
import ru.evilraider.adguardsplit.data.SplitConfig
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared in-memory runtime state inside the com.adguard.android process.
 */
object HookState {

    val config = AtomicReference(SplitConfig())
    val detectedNetwork = AtomicReference(NetworkKind.MOBILE)
    val hasPhysicalNetwork = AtomicBoolean(true)
    val patchedCheckerCount = AtomicInteger(0)
    val lastProxySwitch = AtomicReference("")
    val lastProxySwitchError = AtomicReference("")
    val appContextRef = AtomicReference<Context?>(null)
    val adGuardBypassedPackages = AtomicReference<Set<String>>(emptySet())

    private const val MAX_UID_CACHE_SIZE = 2048
    private val uidPackagesCache = ConcurrentHashMap<Int, Array<String>>()
    private val emptyStrings = emptyArray<String>()

    fun getPackagesForUid(context: Context?, uid: Int): Array<String> {
        if (uid <= 0) return emptyStrings
        uidPackagesCache[uid]?.let { return it }
        val ctx = context ?: appContextRef.get() ?: return emptyStrings
        val pkgs = try {
            ctx.packageManager.getPackagesForUid(uid) ?: emptyStrings
        } catch (_: Throwable) {
            return emptyStrings
        }
        if (uidPackagesCache.size > MAX_UID_CACHE_SIZE) {
            uidPackagesCache.clear()
        }
        uidPackagesCache[uid] = pkgs
        return pkgs
    }

    fun invalidateUidCache() {
        uidPackagesCache.clear()
    }

    /**
     * Loads config on AdGuard cold start: tries ContentProvider first, then XSharedPreferences.
     */
    fun loadInitialConfig(context: Context?) {
        // 1. Try ContentProvider (works even if XSharedPreferences is blocked on a custom ROM)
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
                    XposedBridge.log("[AdGuardSplitProxy] Loaded config via ContentProvider")
                    return
                }
            } catch (t: Throwable) {
                XposedBridge.log("[AdGuardSplitProxy] ContentProvider load skipped: ${t.message}")
            }
        }

        // 2. Fallback to LSPosed XSharedPreferences
        try {
            val prefs = XSharedPreferences(Constants.MODULE_PACKAGE, Constants.PREFS_NAME)
            prefs.makeWorldReadable()
            prefs.reload()
            val json = prefs.getString(Constants.KEY_CONFIG_JSON, null)
            if (!json.isNullOrBlank()) {
                config.set(SplitConfig.fromJson(json))
                XposedBridge.log("[AdGuardSplitProxy] Loaded config via XSharedPreferences")
            }
        } catch (t: Throwable) {
            XposedBridge.log("[AdGuardSplitProxy] XSharedPreferences load failed: ${t.message}")
        }
    }
}
