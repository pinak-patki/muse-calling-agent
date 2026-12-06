package com.pinak.musecallingagent

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log

class IncomingCallService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var currentMessage: String = "Muse is calling."
    private var currentCallId: String? = null
    private var currentCallerName: String = "Muse"
    private var mediaPlayer: MediaPlayer? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val refreshHeadsUpRunnable = Runnable {
        val manager = getSystemService(NotificationManager::class.java)
        val refreshed = MuseNotifications.buildIncomingCallNotification(
            this,
            currentMessage,
            currentCallId,
            currentCallerName
        )
        manager.notify(MuseNotifications.NOTIFICATION_ID, refreshed)
    }

    private val timeoutRunnable = Runnable {
        BridgeClient.reportCallStatusAsync(this, currentCallId, "missed_timeout")
        stopCallAndFinish()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_CALL -> {
                stopCallAndFinish()
                return START_NOT_STICKY
            }

            else -> {
                currentMessage = intent?.getStringExtra(MuseNotifications.EXTRA_MESSAGE)
                    ?: "Muse is calling."
                currentCallId = intent?.getStringExtra(MuseNotifications.EXTRA_CALL_ID)
                currentCallerName = intent?.getStringExtra(MuseNotifications.EXTRA_CALLER_NAME)
                    ?: "Muse"

                val notification = MuseNotifications.buildIncomingCallNotification(
                    this,
                    currentMessage,
                    currentCallId,
                    currentCallerName
                )

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                        MuseNotifications.NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                } else {
                    startForeground(MuseNotifications.NOTIFICATION_ID, notification)
                }

                acquireWakeLock()
                startRingtoneIfAllowed()

                handler.removeCallbacks(refreshHeadsUpRunnable)
                handler.removeCallbacks(timeoutRunnable)
                handler.postDelayed(refreshHeadsUpRunnable, MuseNotifications.HEADS_UP_REFRESH_MS)
                handler.postDelayed(timeoutRunnable, MuseNotifications.CALL_TIMEOUT_MS)
                return START_NOT_STICKY
            }
        }
    }

    private fun stopCallAndFinish() {
        handler.removeCallbacks(refreshHeadsUpRunnable)
        handler.removeCallbacks(timeoutRunnable)
        stopRingtone()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        MuseNotifications.cancel(this)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:IncomingCallWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(MuseNotifications.CALL_TIMEOUT_MS + 5_000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing wake lock", e)
        } finally {
            wakeLock = null
        }
    }

    private fun startRingtoneIfAllowed() {
        if (mediaPlayer?.isPlaying == true) return

        val audioManager = getSystemService(AudioManager::class.java)
        if (audioManager.ringerMode != AudioManager.RINGER_MODE_NORMAL) {
            Log.i(TAG, "Skipping ringtone because ringerMode=${audioManager.ringerMode}")
            return
        }

        val notificationManager = getSystemService(NotificationManager::class.java)
        val filter = notificationManager.currentInterruptionFilter
        if (filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
            filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        ) {
            Log.i(TAG, "Skipping ringtone because interruptionFilter=$filter")
            return
        }

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .build()
        audioManager.requestAudioFocus(focusRequest)
        audioFocusRequest = focusRequest

        val candidates = listOfNotNull(
            RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_RINGTONE),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
            Settings.System.DEFAULT_RINGTONE_URI,
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        )

        for (uri in candidates) {
            if (tryStartMediaPlayer(uri, attributes)) {
                return
            }
        }
        Log.w(TAG, "All ringtone URI candidates failed")
        stopRingtone()
    }

    private fun tryStartMediaPlayer(uri: Uri, attributes: AudioAttributes): Boolean {
        var player: MediaPlayer? = null
        return try {
            player = MediaPlayer().apply {
                setAudioAttributes(attributes)
                setDataSource(applicationContext, uri)
                isLooping = true
                prepare()
                start()
            }
            mediaPlayer = player
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to play ringtone URI $uri", e)
            try {
                player?.release()
            } catch (_: Exception) {
            }
            false
        }
    }

    private fun stopRingtone() {
        try {
            mediaPlayer?.let {
                if (it.isPlaying) {
                    it.stop()
                }
                it.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping mediaPlayer", e)
        } finally {
            mediaPlayer = null
        }

        audioFocusRequest?.let { request ->
            getSystemService(AudioManager::class.java).abandonAudioFocusRequest(request)
            audioFocusRequest = null
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(refreshHeadsUpRunnable)
        handler.removeCallbacks(timeoutRunnable)
        stopRingtone()
        releaseWakeLock()
        MuseNotifications.cancel(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "IncomingCallService"
        private const val ACTION_START_CALL = "com.pinak.musecallingagent.ACTION_START_CALL"
        private const val ACTION_STOP_CALL = "com.pinak.musecallingagent.ACTION_STOP_CALL"

        fun start(
            context: Context,
            message: String,
            callId: String? = null,
            callerName: String = "Muse"
        ) {
            val intent = Intent(context, IncomingCallService::class.java).apply {
                action = ACTION_START_CALL
                putExtra(MuseNotifications.EXTRA_MESSAGE, message)
                putExtra(MuseNotifications.EXTRA_CALL_ID, callId)
                putExtra(MuseNotifications.EXTRA_CALLER_NAME, callerName)
            }
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start IncomingCallService", e)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, IncomingCallService::class.java).apply {
                action = ACTION_STOP_CALL
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to stop IncomingCallService", e)
            }
        }
    }
}
