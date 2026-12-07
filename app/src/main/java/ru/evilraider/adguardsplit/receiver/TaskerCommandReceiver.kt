package ru.evilraider.adguardsplit.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.data.ConfigStore
import ru.evilraider.adguardsplit.data.ModeOverride

/**
 * Allows Tasker / MacroDroid to control mode and optionally trigger an AdGuard proxy switch:
 *
 * Package: ru.evilraider.adguardsplit
 * Action:  ru.evilraider.adguardsplit.SET_MODE
 * Extras:
 *   mode:auto | mode:wifi | mode:mobile | mode:off
 *   proxy:<AdGuard outbound proxy name>   (optional)
 */
class TaskerCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            Constants.ACTION_SYNC -> {
                ConfigStore.pushToAdGuard(context)
            }

            Constants.ACTION_SET_MODE -> {
                val rawMode = intent.getStringExtra(Constants.EXTRA_MODE)?.trim()?.lowercase()
                val proxyOverride = intent.getStringExtra(Constants.EXTRA_PROXY)?.trim()

                val updated = ConfigStore.update(context, notifyAdGuard = false) { cfg ->
                    when (rawMode) {
                        "off", "disable", "disabled", "passthrough" -> cfg.copy(enabled = false)
                        "on", "enable", "enabled" -> cfg.copy(enabled = true)
                        "auto" -> cfg.copy(enabled = true, modeOverride = ModeOverride.AUTO)
                        "wifi_all_vpn", "wifi", "wi-fi", "wlan" ->
                            cfg.copy(enabled = true, modeOverride = ModeOverride.WIFI_ALL_VPN)
                        "mobile_all_direct", "mobile", "cellular", "cell" ->
                            cfg.copy(enabled = true, modeOverride = ModeOverride.MOBILE_ALL_DIRECT)
                        else -> cfg
                    }
                }

                // Forward config + optional explicit proxy switch directly to AdGuard hook
                val forward = Intent(Constants.ACTION_CONFIG_UPDATED).apply {
                    setPackage(Constants.ADGUARD_PACKAGE)
                    putExtra(Constants.EXTRA_CONFIG_JSON, updated.toJson(includeKnownPackages = false))
                    if (!proxyOverride.isNullOrEmpty()) {
                        putExtra(Constants.EXTRA_PROXY, proxyOverride)
                    }
                }
                try {
                    context.applicationContext.sendBroadcast(forward)
                } catch (_: Throwable) {
                }
            }

            Constants.ACTION_PERSIST_TASKER_OVERRIDE -> {
                val rawMode = intent.getStringExtra(Constants.EXTRA_MODE)?.trim()?.lowercase()
                ConfigStore.update(context, notifyAdGuard = false) { cfg ->
                    when (rawMode) {
                        "off", "disable", "disabled", "passthrough" -> cfg.copy(enabled = false)
                        "on", "enable", "enabled" -> cfg.copy(enabled = true)
                        "auto" -> cfg.copy(enabled = true, modeOverride = ModeOverride.AUTO)
                        "wifi_all_vpn", "wifi", "wi-fi", "wlan" ->
                            cfg.copy(enabled = true, modeOverride = ModeOverride.WIFI_ALL_VPN)
                        "mobile_all_direct", "mobile", "cellular", "cell" ->
                            cfg.copy(enabled = true, modeOverride = ModeOverride.MOBILE_ALL_DIRECT)
                        else -> cfg
                    }
                }
            }
        }
    }
}
