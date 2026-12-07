package com.pinak.musecallingagent

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.firebase.messaging.FirebaseMessaging

class MainActivity : Activity() {
    private val permissionsRequestCode = 9001
    private lateinit var bridgeStatusText: TextView
    private lateinit var savedCredsText: TextView
    private lateinit var bridgeUrlInput: EditText
    private lateinit var apiKeyInput: EditText
    private var apiKeyVisible = false
    private var lastLoadedUrl = ""
    private var lastLoadedKey = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MuseNotifications.createChannel(this)
        renderScreen()
        requestStartupPermissionsIfNeeded()
        MuseStandbyService.start(this)
        syncFcmToken(showToast = false)
    }

    override fun onResume() {
        super.onResume()
        refreshCredentialFieldsFromPrefs()
    }

    override fun onPause() {
        persistUiCredentialsIfChanged()
        super.onPause()
    }

    private fun renderScreen() {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(0xFFF7F7FB.toInt())
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(40, 40, 40, 40)
        }

        val title = TextView(this).apply {
            text = "Muse Calling Agent"
            textSize = 26f
            setTextColor(0xFF20212A.toInt())
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "Compact incoming-call alerts driven by Meta Muse via FCM."
            textSize = 15f
            setTextColor(0xFF666875.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 20)
        }

        lastLoadedUrl = BridgeClient.getBridgeUrl(this)
        lastLoadedKey = BridgeClient.getApiKey(this)

        bridgeUrlInput = EditText(this).apply {
            hint = "Bridge URL (e.g. https://your-app.onrender.com)"
            setText(lastLoadedUrl)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_URI or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
        }

        val apiKeyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        apiKeyInput = EditText(this).apply {
            hint = "Bridge API Key (optional for local)"
            setText(lastLoadedKey)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
        }
        val toggleKeyButton = Button(this).apply {
            text = "Show"
            setOnClickListener {
                apiKeyVisible = !apiKeyVisible
                val sel = apiKeyInput.selectionEnd
                apiKeyInput.inputType = if (apiKeyVisible) {
                    InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                } else {
                    InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_PASSWORD or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                if (sel >= 0) apiKeyInput.setSelection(sel.coerceAtMost(apiKeyInput.text.length))
                text = if (apiKeyVisible) "Hide" else "Show"
            }
        }
        apiKeyRow.addView(
            apiKeyInput,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        apiKeyRow.addView(
            toggleKeyButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        savedCredsText = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFF4B5563.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 6, 0, 10)
        }
        updateSavedCredsLabel()

        val registerButton = Button(this).apply {
            text = "Save & Register Device"
            setOnClickListener {
                saveFromInputs()
                syncFcmToken(showToast = true)
            }
        }
        bridgeStatusText = TextView(this).apply {
            text = "FCM status: checking token..."
            textSize = 13f
            setTextColor(0xFF4B5563.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 18)
        }
        val copyTokenButton = Button(this).apply {
            text = "Copy FCM Token (for Render fallback)"
            setOnClickListener { copyFcmTokenToClipboard() }
        }
        val testButton = Button(this).apply {
            text = "Test local incoming alert"
            setOnClickListener { showTestAlertNow() }
        }
        val settingsButton = Button(this).apply {
            text = "Notification settings"
            setOnClickListener { openNotificationSettings() }
        }
        val batteryButton = Button(this).apply {
            text = "App info & battery settings"
            setOnClickListener { openAppInfoSettings() }
        }
        val note = TextView(this).apply {
            text = "Credentials stay saved on device · Auto-syncs in standby"
            textSize = 13f
            setTextColor(0xFF777987.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 20, 0, 0)
        }

        root.addView(title, matchWrap())
        root.addView(subtitle, matchWrap())
        root.addView(bridgeUrlInput, matchWrap())
        root.addView(apiKeyRow, matchWrap())
        root.addView(savedCredsText, matchWrap())
        root.addView(registerButton, matchWrap())
        root.addView(bridgeStatusText, matchWrap())
        root.addView(copyTokenButton, matchWrap())
        root.addView(testButton, matchWrap())
        root.addView(settingsButton, matchWrap())
        root.addView(batteryButton, matchWrap())
        root.addView(note, matchWrap())
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun refreshCredentialFieldsFromPrefs() {
        val savedUrl = BridgeClient.getBridgeUrl(this)
        val savedKey = BridgeClient.getApiKey(this)
        if (savedUrl != lastLoadedUrl) {
            bridgeUrlInput.setText(savedUrl)
            lastLoadedUrl = savedUrl
        }
        if (savedKey != lastLoadedKey) {
            apiKeyInput.setText(savedKey)
            lastLoadedKey = savedKey
        }
        updateSavedCredsLabel()
    }

    private fun saveFromInputs() {
        val rawUrl = bridgeUrlInput.text.toString().trim().trimEnd('/')
        val urlToSave = if (rawUrl.isNotEmpty()) rawUrl else BridgeClient.DEFAULT_BRIDGE_URL
        val keyToSave = apiKeyInput.text.toString().trim()
        BridgeClient.saveCredentials(this, urlToSave, keyToSave)
        lastLoadedUrl = BridgeClient.getBridgeUrl(this)
        lastLoadedKey = BridgeClient.getApiKey(this)
        updateSavedCredsLabel()
    }

    private fun persistUiCredentialsIfChanged() {
        if (!::bridgeUrlInput.isInitialized || !::apiKeyInput.isInitialized) return
        val currentUrl = bridgeUrlInput.text.toString().trim().trimEnd('/')
        val currentKey = apiKeyInput.text.toString().trim()
        if (currentUrl.isEmpty()) return
        if (currentUrl != lastLoadedUrl || currentKey != lastLoadedKey) {
            BridgeClient.saveCredentials(this, currentUrl, currentKey)
            lastLoadedUrl = BridgeClient.getBridgeUrl(this)
            lastLoadedKey = BridgeClient.getApiKey(this)
            updateSavedCredsLabel()
        }
    }

    private fun updateSavedCredsLabel() {
        if (!::savedCredsText.isInitialized) return
        val url = BridgeClient.getBridgeUrl(this)
        val hasKey = BridgeClient.getApiKey(this).isNotEmpty()
        savedCredsText.text = if (BridgeClient.hasConfiguredBridge(this)) {
            val keyStatus = if (hasKey) "API Key: saved" else "API Key: not set"
            "Saved on phone · $keyStatus"
        } else {
            "Enter your Render Bridge URL above & tap Save"
        }
        if (::bridgeUrlInput.isInitialized && bridgeUrlInput.text.isNullOrBlank() && url.isNotEmpty()) {
            bridgeUrlInput.setText(url)
        }
    }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun syncFcmToken(showToast: Boolean) {
        if (!BridgeClient.hasConfiguredBridge(this)) {
            bridgeStatusText.text = "Set your Bridge URL above and tap Save & Register Device."
            if (showToast) {
                Toast.makeText(this, "Enter a valid Bridge URL (https://...) first.", Toast.LENGTH_LONG).show()
            }
            return
        }

        bridgeStatusText.text = "FCM status: waking bridge & registering..."
        FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
            if (!task.isSuccessful) {
                val msg = task.exception?.message ?: "Token fetch failed"
                bridgeStatusText.text = "FCM error: $msg"
                if (showToast) {
                    Toast.makeText(this, "FCM token failed: $msg", Toast.LENGTH_LONG).show()
                }
                return@addOnCompleteListener
            }
            val token = task.result
            BridgeClient.registerDeviceAsync(this, token) { ok, detail ->
                if (ok) {
                    bridgeStatusText.text = "Bridge connected (${BridgeClient.getBridgeUrl(this)})"
                    if (showToast) {
                        Toast.makeText(this, "Saved & registered with Muse bridge.", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    bridgeStatusText.text = "Credentials saved; bridge unreachable ($detail)"
                    if (showToast) {
                        Toast.makeText(this, "Credentials saved, but bridge unreachable: $detail", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun copyFcmTokenToClipboard() {
        val cached = BridgeClient.getFcmToken(this)
        if (!cached.isNullOrBlank()) {
            val clipboard = getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText("Muse FCM Token", cached))
            Toast.makeText(this, "FCM token copied to clipboard.", Toast.LENGTH_SHORT).show()
            return
        }
        FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
            if (task.isSuccessful && !task.result.isNullOrBlank()) {
                BridgeClient.saveFcmToken(this, task.result)
                val clipboard = getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(ClipData.newPlainText("Muse FCM Token", task.result))
                Toast.makeText(this, "FCM token copied to clipboard.", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "FCM token not available yet.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), permissionsRequestCode)
            Toast.makeText(this, "Allow notifications, then tap the test button again.", Toast.LENGTH_LONG).show()
            return false
        }
        return true
    }

    private fun showTestAlertNow() {
        if (!hasNotificationPermission()) return
        IncomingCallService.start(
            this,
            "Your daily briefing is ready. Tap Answer when you're free."
        )
    }

    private fun requestStartupPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), permissionsRequestCode)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == permissionsRequestCode &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            MuseStandbyService.start(this)
        }
    }

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            putExtra(Settings.EXTRA_CHANNEL_ID, MuseNotifications.CHANNEL_ID)
        }
        startActivity(intent)
    }

    private fun openAppInfoSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }
}
