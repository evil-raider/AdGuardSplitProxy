package ru.evilraider.adguardsplit.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.R
import ru.evilraider.adguardsplit.data.ConfigStore
import ru.evilraider.adguardsplit.util.NewAppNotifier

class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val packageName = intent.getStringExtra(Constants.EXTRA_PACKAGE_NAME) ?: return
        val notificationId = intent.getIntExtra(Constants.EXTRA_NOTIFICATION_ID, -1)

        val appLabel = NewAppNotifier.resolveAppLabel(context, packageName)

        val isTest = packageName == Constants.TEST_PACKAGE_NAME

        when (action) {
            Constants.ACTION_NOTIF_MOBILE_ONLY -> {
                if (!isTest) {
                    ConfigStore.update(context, notifyAdGuard = true) { cfg ->
                        cfg.withWifiProxied(packageName, false)
                            .withMobileProxied(packageName, true)
                    }
                }
                Toast.makeText(
                    context,
                    context.getString(R.string.toast_set_mobile_only, appLabel),
                    Toast.LENGTH_SHORT
                ).show()
            }

            Constants.ACTION_NOTIF_BOTH -> {
                if (!isTest) {
                    ConfigStore.update(context, notifyAdGuard = true) { cfg ->
                        cfg.withWifiProxied(packageName, true)
                            .withMobileProxied(packageName, true)
                    }
                }
                Toast.makeText(
                    context,
                    context.getString(R.string.toast_set_both, appLabel),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        if (notificationId >= 0) {
            NotificationManagerCompat.from(context).cancel(notificationId)
        }
    }
}
