package com.pinak.musecallingagent

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

class MuseFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.i(TAG, "Received refreshed FCM token")
        BridgeClient.registerDeviceAsync(applicationContext, token)
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        val data = remoteMessage.data
        if (data.isEmpty()) return

        val type = data["type"] ?: "incoming_call"
        if (type != "incoming_call") {
            Log.i(TAG, "Ignoring FCM message type=$type")
            return
        }

        val callId = data["call_id"]
        val callerName = data["caller_name"]?.takeIf { it.isNotBlank() } ?: "Muse"
        val message = data["message"]?.takeIf { it.isNotBlank() }
            ?: "Muse is calling. Tap Answer when you're free."

        Log.i(TAG, "Incoming FCM call received callId=$callId")
        IncomingCallService.start(
            context = applicationContext,
            message = message,
            callId = callId,
            callerName = callerName
        )
    }

    companion object {
        private const val TAG = "MuseFcmService"
    }
}
