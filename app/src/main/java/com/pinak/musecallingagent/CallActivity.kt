package com.pinak.musecallingagent

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

class CallActivity : Activity(), TextToSpeech.OnInitListener {
    private val micPermissionCode = 9002
    private val mainHandler = Handler(Looper.getMainLooper())

    private var callId: String? = null
    private var callerName: String = "Muse"
    private var museMessage: String = "Muse is ready to speak with you."
    private val replySegments = mutableListOf<String>()
    private var hasReportedEnd = false
    private var keepListeningDuringCall = false
    private var isListening = false
    private var ttsReady = false

    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private lateinit var stateLabel: TextView
    private lateinit var messageView: TextView
    private lateinit var replyView: TextView
    private lateinit var replyButton: Button

    private val restartListeningRunnable = Runnable {
        if (keepListeningDuringCall && !isFinishing && !isDestroyed) {
            beginRecognitionSession()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        IncomingCallService.stop(this)
        MuseNotifications.cancel(this)

        callId = intent.getStringExtra(MuseNotifications.EXTRA_CALL_ID)
        callerName = intent.getStringExtra(MuseNotifications.EXTRA_CALLER_NAME) ?: "Muse"
        museMessage = intent.getStringExtra(MuseNotifications.EXTRA_MESSAGE)
            ?: "Muse is ready to speak with you."

        BridgeClient.reportCallStatusAsync(this, callId, "answered")
        buildUi()
        requestVoiceAudioFocus()
        tts = TextToSpeech(this, this)
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(44, 48, 44, 48)
            setBackgroundColor(0xFFF7F7FB.toInt())
        }

        val title = TextView(this).apply {
            text = callerName
            textSize = 30f
            gravity = Gravity.CENTER
            setTextColor(0xFF20212A.toInt())
        }
        stateLabel = TextView(this).apply {
            text = "Connecting voice..."
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(0xFF1E8E3E.toInt())
            setPadding(0, 8, 0, 20)
        }
        messageView = TextView(this).apply {
            text = museMessage
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(0xFF2B2D3A.toInt())
            setPadding(16, 16, 16, 20)
        }
        replyView = TextView(this).apply {
            text = "Your reply will appear here continuously as you speak."
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(0xFF5F6373.toInt())
            setPadding(12, 8, 12, 24)
        }

        replyButton = Button(this).apply {
            text = "Start Mic"
            setOnClickListener { toggleListening() }
        }
        val replayButton = Button(this).apply {
            text = "Replay Message"
            setOnClickListener { speakMuseMessage() }
        }
        val endButton = Button(this).apply {
            text = "End Call"
            setOnClickListener { endCall() }
        }

        root.addView(title, matchWrap())
        root.addView(stateLabel, matchWrap())
        root.addView(messageView, matchWrap())
        root.addView(replyView, matchWrap())
        root.addView(replyButton, matchWrap())
        root.addView(replayButton, matchWrap())
        root.addView(endButton, matchWrap())
        setContentView(root)
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun requestVoiceAudioFocus() {
        val audioManager = getSystemService(AudioManager::class.java)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .build()
        audioManager.requestAudioFocus(req)
        audioFocusRequest = req
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            ttsReady = false
            stateLabel.text = "Voice output unavailable on device"
            return
        }
        val engine = tts ?: return
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        val langResult = engine.setLanguage(Locale.getDefault())
        if (langResult == TextToSpeech.LANG_MISSING_DATA ||
            langResult == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            engine.setLanguage(Locale.US)
        }
        engine.setSpeechRate(0.95f)
        engine.setPitch(1.0f)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                mainHandler.post { stateLabel.text = "$callerName is speaking..." }
            }

            override fun onDone(utteranceId: String?) {
                mainHandler.post {
                    if (!isFinishing && !isDestroyed) {
                        startContinuousListening(autoTriggered = true)
                    }
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post { stateLabel.text = "Could not speak message" }
            }
        })
        ttsReady = true
        speakMuseMessage()
    }

    private fun speakMuseMessage() {
        if (!ttsReady) return
        stopContinuousListening()
        tts?.speak(museMessage, TextToSpeech.QUEUE_FLUSH, null, "muse_briefing")
    }

    private fun toggleListening() {
        if (keepListeningDuringCall) {
            stopContinuousListening()
            stateLabel.text = "Mic paused (tap Resume Mic to speak)"
            replyButton.text = "Resume Mic"
        } else {
            startContinuousListening(autoTriggered = false)
        }
    }

    private fun startContinuousListening(autoTriggered: Boolean) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (!autoTriggered) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), micPermissionCode)
            } else {
                stateLabel.text = "Tap Start Mic to grant microphone access"
            }
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            stateLabel.text = "Speech recognition unavailable"
            return
        }

        tts?.stop()
        keepListeningDuringCall = true
        replyButton.text = "Pause Mic"
        beginRecognitionSession()
    }

    private fun beginRecognitionSession() {
        if (!keepListeningDuringCall || isFinishing || isDestroyed) return
        mainHandler.removeCallbacks(restartListeningRunnable)

        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(buildRecognitionListener())
            }
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
        }
        isListening = true
        stateLabel.text = "Listening (stays active until End Call)..."
        speechRecognizer?.startListening(intent)
    }

    private fun scheduleListeningRestart(delayMs: Long) {
        if (!keepListeningDuringCall || isFinishing || isDestroyed) return
        mainHandler.removeCallbacks(restartListeningRunnable)
        mainHandler.postDelayed(restartListeningRunnable, delayMs)
    }

    private fun stopContinuousListening() {
        keepListeningDuringCall = false
        mainHandler.removeCallbacks(restartListeningRunnable)
        if (isListening) {
            speechRecognizer?.cancel()
            isListening = false
        }
        replyButton.text = "Start Mic"
    }

    private fun currentReplyTranscript(): String? {
        if (replySegments.isEmpty()) return null
        return replySegments.joinToString(" ").trim().takeIf { it.isNotEmpty() }
    }

    private fun renderReplyTranscript(partial: String? = null) {
        val saved = currentReplyTranscript()
        replyView.text = when {
            saved != null && !partial.isNullOrBlank() -> "You said:\n$saved\n\n...$partial"
            saved != null -> "You said:\n$saved"
            !partial.isNullOrBlank() -> "Listening: $partial"
            else -> "Your reply will appear here continuously as you speak."
        }
    }

    private fun buildRecognitionListener() = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (keepListeningDuringCall) {
                stateLabel.text = "Listening (stays active until End Call)..."
            }
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            if (keepListeningDuringCall) {
                stateLabel.text = "Listening..."
            }
        }

        override fun onError(error: Int) {
            isListening = false
            if (!keepListeningDuringCall) return

            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                keepListeningDuringCall = false
                replyButton.text = "Start Mic"
                stateLabel.text = "Microphone permission required"
                return
            }

            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                speechRecognizer?.destroy()
                speechRecognizer = null
                scheduleListeningRestart(500L)
                return
            }

            // Timeout / no-match / transient audio pauses: keep listening continuously.
            scheduleListeningRestart(300L)
        }

        override fun onResults(results: Bundle?) {
            isListening = false
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val chunk = matches?.firstOrNull()?.trim().orEmpty()
            if (chunk.isNotEmpty()) {
                replySegments.add(chunk)
                renderReplyTranscript()
                val fullReply = currentReplyTranscript()
                stateLabel.text = "Saved for $callerName — keep speaking or tap End Call"
                BridgeClient.reportCallStatusAsync(
                    this@CallActivity,
                    callId,
                    "answered",
                    userReply = fullReply
                )
            }
            if (keepListeningDuringCall) {
                scheduleListeningRestart(250L)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val partial = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
            if (!partial.isNullOrEmpty()) {
                renderReplyTranscript(partial)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == micPermissionCode &&
            grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        ) {
            startContinuousListening(autoTriggered = false)
        }
    }

    private fun endCall() {
        stopContinuousListening()
        reportCallEndedOnce()
        finish()
    }

    private fun reportCallEndedOnce() {
        if (hasReportedEnd) return
        hasReportedEnd = true
        BridgeClient.reportCallStatusAsync(
            this,
            callId,
            "ended",
            userReply = currentReplyTranscript()
        )
    }

    override fun onDestroy() {
        stopContinuousListening()
        reportCallEndedOnce()
        tts?.stop()
        tts?.shutdown()
        tts = null
        speechRecognizer?.destroy()
        speechRecognizer = null
        audioFocusRequest?.let {
            getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it)
            audioFocusRequest = null
        }
        super.onDestroy()
    }
}
