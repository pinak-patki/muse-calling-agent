package com.pinak.musecallingagent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class DismissCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val callId = intent?.getStringExtra(MuseNotifications.EXTRA_CALL_ID)
        BridgeClient.reportCallStatusAsync(context, callId, "declined")
        IncomingCallService.stop(context)
        MuseNotifications.cancel(context)
    }
}
