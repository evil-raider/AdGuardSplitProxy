package ru.evilraider.adguardsplit.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import ru.evilraider.adguardsplit.Constants

object ConfigStore {

    private val lock = Any()

    @Volatile
    private var cached: SplitConfig? = null

    @Suppress("DEPRECATION")
    @SuppressLint("WorldReadableFiles")
    private fun getPrefs(context: Context): SharedPreferences {
        val appContext = context.applicationContext
        return try {
            appContext.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_WORLD_READABLE)
        } catch (_: SecurityException) {
            appContext.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    fun load(context: Context): SplitConfig = synchronized(lock) {
        cached?.let { return it }
        val json = getPrefs(context).getString(Constants.KEY_CONFIG_JSON, null)
        var parsed = SplitConfig.fromJson(json)
        if (Constants.TEST_PACKAGE_NAME in parsed.wifiWhitelist ||
            Constants.TEST_PACKAGE_NAME in parsed.mobileBlacklist
        ) {
            parsed = parsed.copy(
                wifiWhitelist = parsed.wifiWhitelist - Constants.TEST_PACKAGE_NAME,
                mobileBlacklist = parsed.mobileBlacklist - Constants.TEST_PACKAGE_NAME
            )
            getPrefs(context).edit()
                .putString(Constants.KEY_CONFIG_JSON, parsed.toJson(includeKnownPackages = true))
                .apply()
        }
        cached = parsed
        parsed
    }

    fun save(context: Context, config: SplitConfig, notifyAdGuard: Boolean = true): SplitConfig {
        synchronized(lock) {
            cached = config
            getPrefs(context).edit()
                .putString(Constants.KEY_CONFIG_JSON, config.toJson(includeKnownPackages = true))
                .apply()
        }
        if (notifyAdGuard) {
            pushToAdGuard(context, config)
        }
        return config
    }

    fun update(
        context: Context,
        notifyAdGuard: Boolean = true,
        transform: (SplitConfig) -> SplitConfig
    ): SplitConfig {
        val updated = synchronized(lock) {
            val current = load(context)
            val next = transform(current)
            cached = next
            getPrefs(context).edit()
                .putString(Constants.KEY_CONFIG_JSON, next.toJson(includeKnownPackages = true))
                .apply()
            next
        }
        if (notifyAdGuard) {
            pushToAdGuard(context, updated)
        }
        return updated
    }

    /**
     * Seeds [SplitConfig.knownPackages] on first run with all currently installed packages,
     * so existing apps are never treated as "newly installed".
     */
    fun ensureInitialized(context: Context): SplitConfig {
        val current = load(context)
        if (current.initialized) return current
        val installed = queryInstalledPackageNames(context)
        return update(context, notifyAdGuard = true) { cfg ->
            if (cfg.initialized) cfg
            else cfg.copy(
                knownPackages = cfg.knownPackages + installed,
                initialized = true
            )
        }
    }

    fun queryInstalledPackageNames(context: Context): Set<String> {
        val pm = context.packageManager
        val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(0)
        }
        return apps.mapTo(HashSet(apps.size)) { it.packageName }
    }

    fun pushToAdGuard(context: Context, config: SplitConfig = load(context)) {
        val json = config.toJson(includeKnownPackages = false)
        for (targetPkg in arrayOf(Constants.ADGUARD_PACKAGE, Constants.FLCLASH_PACKAGE)) {
            val intent = Intent(Constants.ACTION_CONFIG_UPDATED).apply {
                setPackage(targetPkg)
                putExtra(Constants.EXTRA_CONFIG_JSON, json)
            }
            try {
                context.applicationContext.sendBroadcast(intent)
            } catch (_: Throwable) {
                // Target app may not be installed or running yet
            }
        }
    }

    fun sendPingToAdGuard(context: Context) {
        val intent = Intent(Constants.ACTION_PING).apply {
            setPackage(Constants.ADGUARD_PACKAGE)
        }
        try {
            context.applicationContext.sendBroadcast(intent)
        } catch (_: Throwable) {
        }
    }

    fun sendAdGuardProxyStateToAdGuard(context: Context, enabled: Boolean) {
        val intent = Intent(Constants.ACTION_SET_ADGUARD_PROXY_STATE).apply {
            setPackage(Constants.ADGUARD_PACKAGE)
            putExtra(Constants.EXTRA_ADGUARD_PROXY_ENABLED, enabled)
        }
        try {
            context.applicationContext.sendBroadcast(intent)
        } catch (_: Throwable) {
        }
    }
}
