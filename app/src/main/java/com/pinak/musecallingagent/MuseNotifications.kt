package com.pinak.musecallingagent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat

object MuseNotifications {
    const val CHANNEL_ID = "muse_incoming_calls"
    const val NOTIFICATION_ID = 4101
    const val EXTRA_MESSAGE = "muse_message"
    const val EXTRA_CALL_ID = "muse_call_id"
    const val EXTRA_CALLER_NAME = "muse_caller_name"
    const val HEADS_UP_REFRESH_MS = 5_000L
    const val CALL_TIMEOUT_MS = 15_000L

    fun createChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return

        val ringtone = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val channel = NotificationChannel(
            CHANNEL_ID,
            "Muse incoming calls",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Compact ringing alerts from Muse. They never take over the screen."
            setSound(ringtone, audioAttributes)
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 350, 250, 350)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    fun buildIncomingCallNotification(
        context: Context,
        message: String,
        callId: String? = null,
        callerName: String = "Muse"
    ): Notification {
        createChannel(context)

        val title = "$callerName is calling"

        val answerIntent = Intent(context, CallActivity::class.java).apply {
            putExtra(EXTRA_MESSAGE, message)
            putExtra(EXTRA_CALL_ID, callId)
            putExtra(EXTRA_CALLER_NAME, callerName)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val answerPendingIntent = PendingIntent.getActivity(
            context,
            4102,
            answerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val declineIntent = Intent(context, DismissCallReceiver::class.java).apply {
            putExtra(EXTRA_CALL_ID, callId)
        }
        val declinePendingIntent = PendingIntent.getBroadcast(
            context,
            4103,
            declineIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val collapsedView = buildRemoteViews(
            context,
            R.layout.notification_incoming_call_collapsed,
            title,
            message,
            answerPendingIntent,
            declinePendingIntent
        )
        val headsUpView = buildRemoteViews(
            context,
            R.layout.notification_incoming_call_headsup,
            title,
            message,
            answerPendingIntent,
            declinePendingIntent
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle(title)
            .setContentText(message)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(false)
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())
            .setTimeoutAfter(CALL_TIMEOUT_MS)
            .setContentIntent(answerPendingIntent)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(collapsedView)
            .setCustomHeadsUpContentView(headsUpView)
            .setCustomBigContentView(headsUpView)

        // Intentionally no setFullScreenIntent(): Muse must not take over the display.
        return builder.build().apply {
            flags = flags or Notification.FLAG_INSISTENT
        }
    }

    private fun buildRemoteViews(
        context: Context,
        layoutResId: Int,
        title: String,
        message: String,
        answerPendingIntent: PendingIntent,
        declinePendingIntent: PendingIntent
    ): RemoteViews {
        return RemoteViews(context.packageName, layoutResId).apply {
            setTextViewText(R.id.call_title, title)
            setTextViewText(R.id.call_message, message)
            setOnClickPendingIntent(R.id.btn_answer, answerPendingIntent)
            setOnClickPendingIntent(R.id.btn_decline, declinePendingIntent)
        }
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }
}
