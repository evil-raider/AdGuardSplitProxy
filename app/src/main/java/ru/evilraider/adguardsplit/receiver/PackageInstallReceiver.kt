package ru.evilraider.adguardsplit.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.data.ConfigStore
import ru.evilraider.adguardsplit.util.NewAppNotifier

class PackageInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return

        when (action) {
            Intent.ACTION_PACKAGE_ADDED -> {
                if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
                    // App update, not a new installation
                    return
                }
                val packageName = intent.data?.schemeSpecificPart ?: return
                handleNewPackage(context, packageName)
            }

            Intent.ACTION_PACKAGE_REMOVED -> {
                if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
                    // App update, not an uninstall
                    return
                }
                val packageName = intent.data?.schemeSpecificPart ?: return
                handleRemovedPackage(context, packageName)
            }

            Constants.ACTION_PACKAGE_INSTALLED_FROM_HOOK -> {
                val packageName = intent.getStringExtra(Constants.EXTRA_PACKAGE_NAME) ?: return
                handleNewPackage(context, packageName)
            }

            Constants.ACTION_PACKAGE_REMOVED_FROM_HOOK -> {
                val packageName = intent.getStringExtra(Constants.EXTRA_PACKAGE_NAME) ?: return
                handleRemovedPackage(context, packageName)
            }

            Intent.ACTION_BOOT_COMPLETED -> {
                val config = ConfigStore.ensureInitialized(context)
                ConfigStore.pushToAdGuard(context, config)
            }
        }
    }

    private fun handleRemovedPackage(context: Context, packageName: String) {
        if (packageName.isBlank() || packageName in Constants.PROTECTED_DIRECT_PACKAGES) {
            return
        }
        val current = ConfigStore.load(context)
        if (packageName !in current.knownPackages &&
            packageName !in current.wifiWhitelist &&
            packageName !in current.mobileBlacklist
        ) {
            return
        }
        ConfigStore.update(context, notifyAdGuard = true) { cfg ->
            cfg.removePackage(packageName)
        }
    }

    private fun handleNewPackage(context: Context, packageName: String) {
        if (packageName.isBlank() || packageName in Constants.PROTECTED_DIRECT_PACKAGES) {
            return
        }

        val current = ConfigStore.ensureInitialized(context)
        if (packageName in current.knownPackages) {
            // Already handled (e.g., both manifest receiver and hook-forwarded broadcast arrived)
            return
        }

        if (current.quarantineNewApps) {
            ConfigStore.update(context, notifyAdGuard = true) { cfg ->
                if (packageName in cfg.knownPackages) cfg
                else cfg.quarantinePackage(packageName)
            }
            NewAppNotifier.showNewAppNotification(context, packageName)
        } else {
            ConfigStore.update(context, notifyAdGuard = true) { cfg ->
                cfg.copy(knownPackages = cfg.knownPackages + packageName)
            }
        }
    }
}
