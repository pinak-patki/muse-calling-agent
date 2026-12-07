package com.pinak.musecallingagent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessaging

class MuseStandbyService : Service() {
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            syncDeviceRegistration(applicationContext, force = false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            connectivityManager = cm
            cm?.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Unable to register network callback", e)
        }
    }

    override fun onDestroy() {
        if (networkCallbackRegistered) {
            try {
                connectivityManager?.unregisterNetworkCallback(networkCallback)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to unregister network callback", e)
            }
            networkCallbackRegistered = false
        }
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_STANDBY) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildStandbyNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                STANDBY_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            )
        } else {
            startForeground(STANDBY_NOTIFICATION_ID, notification)
        }

        syncDeviceRegistration(applicationContext, force = false)
        return START_STICKY
    }

    private fun buildStandbyNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(STANDBY_CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                STANDBY_CHANNEL_ID,
                "Muse standby",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Keeps Muse Calling Agent ready to receive incoming calls."
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            manager.createNotificationChannel(channel)
        }

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            4100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, STANDBY_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle("Muse Calling Agent")
            .setContentText("Ready for incoming calls")
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPendingIntent)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "MuseStandbyService"
        private const val STANDBY_CHANNEL_ID = "muse_standby"
        private const val STANDBY_NOTIFICATION_ID = 4100
        private const val ACTION_START_STANDBY = "com.pinak.musecallingagent.ACTION_START_STANDBY"
        private const val ACTION_STOP_STANDBY = "com.pinak.musecallingagent.ACTION_STOP_STANDBY"

        fun start(context: Context) {
            val intent = Intent(context, MuseStandbyService::class.java).apply {
                action = ACTION_START_STANDBY
            }
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to start MuseStandbyService", e)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MuseStandbyService::class.java).apply {
                action = ACTION_STOP_STANDBY
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to stop MuseStandbyService", e)
            }
        }

        fun syncDeviceRegistration(
            context: Context,
            force: Boolean = false,
            onDone: (() -> Unit)? = null
        ) {
            val appContext = context.applicationContext
            if (!BridgeClient.hasConfiguredBridge(appContext)) {
                onDone?.invoke()
                return
            }
            if (!force && BridgeClient.wasRegisteredRecently(appContext)) {
                onDone?.invoke()
                return
            }
            try {
                FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                    if (!task.isSuccessful || task.result.isNullOrBlank()) {
                        onDone?.invoke()
                        return@addOnCompleteListener
                    }
                    BridgeClient.registerDeviceAsync(appContext, task.result) { _, _ ->
                        onDone?.invoke()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to sync FCM registration", e)
                onDone?.invoke()
            }
        }
    }
}
