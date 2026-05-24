package com.whatsapp.sender

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.whatsapp.sender.utils.Constants

object SenderNotifications {

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        if (nm.getNotificationChannel(Constants.CHANNEL_SENDER) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    Constants.CHANNEL_SENDER,
                    context.getString(R.string.notif_channel_sender),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = context.getString(R.string.notif_channel_sender_desc)
                    setShowBadge(false)
                }
            )
        }
        if (nm.getNotificationChannel(Constants.CHANNEL_A11Y) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    Constants.CHANNEL_A11Y,
                    context.getString(R.string.notif_channel_a11y),
                    NotificationManager.IMPORTANCE_MIN,
                ).apply {
                    description = context.getString(R.string.notif_channel_a11y_desc)
                    setShowBadge(false)
                }
            )
        }
    }

    fun senderNotification(
        context: Context,
        title: String,
        text: String,
    ): android.app.Notification {
        val openAppIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            context,
            1,
            Intent(context, WhatsAppSenderForegroundService::class.java).apply {
                action = Constants.ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, Constants.CHANNEL_SENDER)
            .setSmallIcon(R.drawable.ic_send)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                0,
                context.getString(R.string.notif_stop_action),
                stopIntent,
            )
            .build()
    }

    fun accessibilityKeepAliveNotification(context: Context): android.app.Notification {
        val openAppIntent = PendingIntent.getActivity(
            context,
            2,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, Constants.CHANNEL_A11Y)
            .setSmallIcon(R.drawable.ic_send)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.accessibility_service_summary))
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }
}
