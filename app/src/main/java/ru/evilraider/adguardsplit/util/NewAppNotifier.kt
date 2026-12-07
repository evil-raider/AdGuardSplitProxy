package ru.evilraider.adguardsplit.util

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.R
import ru.evilraider.adguardsplit.receiver.NotificationActionReceiver
import ru.evilraider.adguardsplit.ui.MainActivity

object NewAppNotifier {

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val existing = manager.getNotificationChannel(Constants.NOTIF_CHANNEL_NEW_APPS)
        if (existing != null) return

        val channel = NotificationChannel(
            Constants.NOTIF_CHANNEL_NEW_APPS,
            context.getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.notif_channel_desc)
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)
    }

    fun showNewAppNotification(context: Context, packageName: String, customLabel: String? = null) {
        ensureChannel(context)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val appLabel = customLabel ?: resolveAppLabel(context, packageName)
        val notificationId = (packageName.hashCode() and 0x0FFFFFFF).coerceAtLeast(1000)

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(Constants.EXTRA_PACKAGE_NAME, packageName)
        }
        val contentPi = PendingIntent.getActivity(
            context,
            notificationId,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val mobileOnlyIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = Constants.ACTION_NOTIF_MOBILE_ONLY
            putExtra(Constants.EXTRA_PACKAGE_NAME, packageName)
            putExtra(Constants.EXTRA_NOTIFICATION_ID, notificationId)
        }
        val mobileOnlyPi = PendingIntent.getBroadcast(
            context,
            notificationId * 3 + 1,
            mobileOnlyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val bothIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = Constants.ACTION_NOTIF_BOTH
            putExtra(Constants.EXTRA_PACKAGE_NAME, packageName)
            putExtra(Constants.EXTRA_NOTIFICATION_ID, notificationId)
        }
        val bothPi = PendingIntent.getBroadcast(
            context,
            notificationId * 3 + 2,
            bothIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = context.getString(R.string.notif_new_app_title, appLabel)
        val body = context.getString(R.string.notif_new_app_text)

        val notification = NotificationCompat.Builder(context, Constants.NOTIF_CHANNEL_NEW_APPS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$body\n($packageName)"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(contentPi)
            .addAction(0, context.getString(R.string.notif_btn_mobile_only), mobileOnlyPi)
            .addAction(0, context.getString(R.string.notif_btn_both), bothPi)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        } catch (_: SecurityException) {
        }
    }

    fun resolveAppLabel(context: Context, packageName: String): String {
        return try {
            val pm = context.packageManager
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
            pm.getApplicationLabel(appInfo).toString().ifBlank { packageName }
        } catch (_: Throwable) {
            packageName
        }
    }
}
