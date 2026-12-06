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
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

class CallActivity : Activity(), TextToSpeech.OnInitListener {
    private val micPermissionCode = 9002
    private val mainHandler = Handler(Looper.getMainLooper())

    private var callId: String? = null
    private var callerName: String = "Muse"
    private var lastMuseMessage: String = "Muse is ready to speak with you."
    private val conversationTurns = mutableListOf<String>()
    private val userReplyChunks = mutableListOf<String>()
    private val pendingSpeakQueue = ArrayDeque<String>()

    private var hasReportedEnd = false
    private var keepListeningDuringCall = false
    private var isListening = false
    private var isSpeaking = false
    private var ttsReady = false

    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private lateinit var stateLabel: TextView
    private lateinit var transcriptScroll: ScrollView
    private lateinit var transcriptView: TextView
    private lateinit var replyButton: Button

    private var isLongPolling = false

    private val restartListeningRunnable = Runnable {
        if (keepListeningDuringCall && !isSpeaking && !isFinishing && !isDestroyed) {
            beginRecognitionSession()
        }
    }

    private val pollMuseMessagesRunnable = Runnable {
        startMuseMessageLongPoll()
    }

    private fun startMuseMessageLongPoll() {
        val id = callId
        if (id.isNullOrBlank() || isFinishing || isDestroyed || isLongPolling) return
        isLongPolling = true
        BridgeClient.fetchNextMuseMessagesAsync(this, id, waitSec = 15) { messages, terminal ->
            isLongPolling = false
            if (isFinishing || isDestroyed) return@fetchNextMuseMessagesAsync
            if (messages.isNotEmpty()) {
                onNewMuseMessages(messages)
            }
            if (!terminal) {
                val delay = if (messages.isNotEmpty()) 50L else 300L
                mainHandler.postDelayed(pollMuseMessagesRunnable, delay)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        IncomingCallService.stop(this)
        MuseNotifications.cancel(this)

        callId = intent.getStringExtra(MuseNotifications.EXTRA_CALL_ID)
        callerName = intent.getStringExtra(MuseNotifications.EXTRA_CALLER_NAME) ?: "Muse"
        lastMuseMessage = intent.getStringExtra(MuseNotifications.EXTRA_MESSAGE)
            ?: "Muse is ready to speak with you."

        conversationTurns.add("$callerName: $lastMuseMessage")
        BridgeClient.reportCallStatusAsync(this, callId, "answered")
        buildUi()
        renderTranscript()
        requestVoiceAudioFocus()
        tts = TextToSpeech(this, this)
        if (!callId.isNullOrBlank()) {
            startMuseMessageLongPoll()
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 36)
            setBackgroundColor(0xFFF7F7FB.toInt())
        }

        val title = TextView(this).apply {
            text = callerName
            textSize = 28f
            gravity = Gravity.CENTER
            setTextColor(0xFF20212A.toInt())
        }
        stateLabel = TextView(this).apply {
            text = "Connecting voice..."
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(0xFF1E8E3E.toInt())
            setPadding(0, 6, 0, 16)
        }

        transcriptView = TextView(this).apply {
            textSize = 16f
            setTextColor(0xFF2B2D3A.toInt())
            setLineSpacing(6f, 1.15f)
            setPadding(16, 16, 16, 16)
        }
        transcriptScroll = ScrollView(this).apply {
            setBackgroundColor(0xFFFFFFFF.toInt())
            addView(transcriptView, matchWrap())
        }
        val scrollParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        ).apply {
            bottomMargin = 16
        }

        replyButton = Button(this).apply {
            text = "Start Mic"
            setOnClickListener { toggleListening() }
        }
        val replayButton = Button(this).apply {
            text = "Replay Last Message"
            setOnClickListener { speakText(lastMuseMessage) }
        }
        val endButton = Button(this).apply {
            text = "End Call"
            setOnClickListener { endCall() }
        }

        root.addView(title, matchWrap())
        root.addView(stateLabel, matchWrap())
        root.addView(transcriptScroll, scrollParams)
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
                mainHandler.post {
                    isSpeaking = true
                    stateLabel.text = "$callerName is speaking..."
                }
            }

            override fun onDone(utteranceId: String?) {
                mainHandler.post {
                    isSpeaking = false
                    if (isFinishing || isDestroyed) return@post
                    if (pendingSpeakQueue.isNotEmpty()) {
                        val next = pendingSpeakQueue.removeFirst()
                        speakText(next)
                    } else {
                        startContinuousListening(autoTriggered = true)
                    }
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post {
                    isSpeaking = false
                    stateLabel.text = "Could not speak message"
                }
            }
        })
        ttsReady = true
        speakText(lastMuseMessage)
    }

    private fun onNewMuseMessages(messages: List<String>) {
        for (msg in messages) {
            lastMuseMessage = msg
            conversationTurns.add("$callerName: $msg")
            pendingSpeakQueue.addLast(msg)
        }
        renderTranscript()
        if (!isSpeaking && ttsReady && pendingSpeakQueue.isNotEmpty()) {
            val next = pendingSpeakQueue.removeFirst()
            speakText(next)
        }
    }

    private fun speakText(text: String) {
        if (!ttsReady) return
        stopContinuousListening()
        isSpeaking = true
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "muse_turn_${System.currentTimeMillis()}")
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
        if (isSpeaking) return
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

        keepListeningDuringCall = true
        replyButton.text = "Pause Mic"
        beginRecognitionSession()
    }

    private fun beginRecognitionSession() {
        if (!keepListeningDuringCall || isSpeaking || isFinishing || isDestroyed) return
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
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1100L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 600L)
        }
        isListening = true
        stateLabel.text = "Listening — speak whenever ready..."
        speechRecognizer?.startListening(intent)
    }

    private fun scheduleListeningRestart(delayMs: Long) {
        if (!keepListeningDuringCall || isSpeaking || isFinishing || isDestroyed) return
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

    private fun currentFullUserReply(): String? {
        if (userReplyChunks.isEmpty()) return null
        return userReplyChunks.joinToString(" ").trim().takeIf { it.isNotEmpty() }
    }

    private fun renderTranscript(partial: String? = null) {
        val sb = StringBuilder(conversationTurns.joinToString("\n\n"))
        if (!partial.isNullOrBlank()) {
            sb.append("\n\nYou (listening): ").append(partial)
        }
        transcriptView.text = sb.toString()
        transcriptScroll.post {
            transcriptScroll.fullScroll(ScrollView.FOCUS_DOWN)
        }
    }

    private fun buildRecognitionListener() = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (keepListeningDuringCall && !isSpeaking) {
                stateLabel.text = "Listening — speak whenever ready..."
            }
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            if (keepListeningDuringCall && !isSpeaking) {
                stateLabel.text = "Sending..."
            }
        }

        override fun onError(error: Int) {
            isListening = false
            if (!keepListeningDuringCall || isSpeaking) return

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

            scheduleListeningRestart(300L)
        }

        override fun onResults(results: Bundle?) {
            isListening = false
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val chunk = matches?.firstOrNull()?.trim().orEmpty()
            if (chunk.isNotEmpty()) {
                userReplyChunks.add(chunk)
                conversationTurns.add("You: $chunk")
                renderTranscript()
                stateLabel.text = "Sent to $callerName — waiting or keep speaking..."
                BridgeClient.reportCallStatusAsync(
                    this@CallActivity,
                    callId,
                    "answered",
                    userReply = currentFullUserReply(),
                    turnText = chunk
                )
            }
            if (keepListeningDuringCall && !isSpeaking) {
                scheduleListeningRestart(150L)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val partial = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
            if (!partial.isNullOrEmpty()) {
                renderTranscript(partial)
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
            userReply = currentFullUserReply()
        )
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(pollMuseMessagesRunnable)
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
