package com.pinak.musecallingagent

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class CallActivity : Activity() {
    private var callId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        IncomingCallService.stop(this)
        MuseNotifications.cancel(this)

        callId = intent.getStringExtra(MuseNotifications.EXTRA_CALL_ID)
        val callerName = intent.getStringExtra(MuseNotifications.EXTRA_CALLER_NAME) ?: "Muse"
        val message = intent.getStringExtra(MuseNotifications.EXTRA_MESSAGE)
            ?: "Muse is ready to speak with you."

        BridgeClient.reportCallStatusAsync(this, callId, "answered")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(28, 32, 28, 32)
            setBackgroundColor(0xFFF7F7FB.toInt())
        }
        val title = TextView(this).apply {
            text = callerName
            textSize = 30f
            gravity = Gravity.CENTER
            setTextColor(0xFF20212A.toInt())
        }
        val status = TextView(this).apply {
            text = "You answered the $callerName call.\n\n$message\n\nVoice conversation (TTS + speech) is Stage 7."
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(0xFF555765.toInt())
            setPadding(0, 24, 0, 28)
        }
        val endButton = Button(this).apply {
            text = "End"
            setOnClickListener {
                BridgeClient.reportCallStatusAsync(this@CallActivity, callId, "ended")
                finish()
            }
        }
        root.addView(title)
        root.addView(status)
        root.addView(endButton)
        setContentView(root)
    }
}
