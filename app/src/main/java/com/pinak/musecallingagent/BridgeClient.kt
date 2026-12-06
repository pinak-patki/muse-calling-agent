package com.pinak.musecallingagent

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors

object BridgeClient {
    private const val TAG = "BridgeClient"
    private const val PREFS_NAME = "muse_bridge_prefs"
    private const val KEY_BRIDGE_URL = "bridge_url"
    private const val KEY_API_KEY = "bridge_api_key"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_FCM_TOKEN = "fcm_token"
    const val DEFAULT_BRIDGE_URL = "http://127.0.0.1:8000"

    private val executor = Executors.newSingleThreadExecutor()
    private val pollExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getBridgeUrl(context: Context): String {
        return prefs(context).getString(KEY_BRIDGE_URL, DEFAULT_BRIDGE_URL)
            ?.trim()
            ?.trimEnd('/')
            ?.ifEmpty { DEFAULT_BRIDGE_URL }
            ?: DEFAULT_BRIDGE_URL
    }

    fun setBridgeUrl(context: Context, url: String) {
        val cleaned = url.trim().trimEnd('/').ifEmpty { DEFAULT_BRIDGE_URL }
        prefs(context).edit().putString(KEY_BRIDGE_URL, cleaned).apply()
    }

    fun getApiKey(context: Context): String {
        return prefs(context).getString(KEY_API_KEY, "")?.trim().orEmpty()
    }

    fun setApiKey(context: Context, apiKey: String) {
        prefs(context).edit().putString(KEY_API_KEY, apiKey.trim()).apply()
    }

    fun getDeviceId(context: Context): String {
        val p = prefs(context)
        val existing = p.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        p.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    fun saveFcmToken(context: Context, token: String) {
        prefs(context).edit().putString(KEY_FCM_TOKEN, token).apply()
    }

    fun getFcmToken(context: Context): String? {
        return prefs(context).getString(KEY_FCM_TOKEN, null)
    }

    fun registerDeviceAsync(
        context: Context,
        tokenOverride: String? = null,
        onComplete: ((Boolean, String) -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        val token = tokenOverride ?: getFcmToken(appContext)
        if (token.isNullOrBlank()) {
            onComplete?.let { cb ->
                mainHandler.post { cb(false, "FCM token not ready yet.") }
            }
            return
        }
        saveFcmToken(appContext, token)

        val baseUrl = getBridgeUrl(appContext)
        val apiKey = getApiKey(appContext)
        val deviceId = getDeviceId(appContext)
        val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

        executor.execute {
            val payload = JSONObject().apply {
                put("device_id", deviceId)
                put("fcm_token", token)
                put("device_name", deviceName)
                put("app_version", "0.4.0")
            }
            val (ok, detail) = postJson("$baseUrl/api/devices/register", payload, apiKey)
            if (!ok) {
                Log.w(TAG, "Device registration failed: $detail")
            } else {
                Log.i(TAG, "Device registered at $baseUrl for $deviceId")
            }
            onComplete?.let { cb ->
                mainHandler.post { cb(ok, detail) }
            }
        }
    }

    fun reportCallStatusAsync(
        context: Context,
        callId: String?,
        status: String,
        userReply: String? = null,
        turnText: String? = null
    ) {
        if (callId.isNullOrBlank()) return
        val appContext = context.applicationContext
        val baseUrl = getBridgeUrl(appContext)
        val apiKey = getApiKey(appContext)
        executor.execute {
            val payload = JSONObject().apply {
                put("status", status)
                if (!userReply.isNullOrBlank()) {
                    put("user_reply", userReply)
                }
                if (!turnText.isNullOrBlank()) {
                    put("turn_text", turnText)
                }
            }
            val (ok, detail) = postJson("$baseUrl/api/calls/$callId/status", payload, apiKey)
            if (!ok) {
                Log.w(TAG, "Failed to report status '$status' for call $callId: $detail")
            }
        }
    }

    fun fetchNextMuseMessagesAsync(
        context: Context,
        callId: String?,
        waitSec: Int = 15,
        onComplete: (List<String>, Boolean) -> Unit
    ) {
        if (callId.isNullOrBlank()) return
        val appContext = context.applicationContext
        val baseUrl = getBridgeUrl(appContext)
        val apiKey = getApiKey(appContext)
        pollExecutor.execute {
            val (ok, body) = getRequest("$baseUrl/api/calls/$callId/next?wait_sec=$waitSec", apiKey)
            if (!ok || body.isBlank()) {
                mainHandler.post { onComplete(emptyList(), false) }
                return@execute
            }
            try {
                val json = JSONObject(body)
                val state = json.optString("call_state")
                val terminal = state in setOf("ended", "declined", "missed_timeout", "failed")
                val arr = json.optJSONArray("messages")
                val list = mutableListOf<String>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optString(i).trim()
                        if (item.isNotEmpty()) list.add(item)
                    }
                }
                mainHandler.post { onComplete(list, terminal) }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to parse /next response", e)
                mainHandler.post { onComplete(emptyList(), false) }
            }
        }
    }

    private fun getRequest(endpoint: String, apiKey: String): Pair<Boolean, String> {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(endpoint)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 20_000
                if (apiKey.isNotEmpty()) {
                    setRequestProperty("X-API-Key", apiKey)
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            (code in 200..299) to text
        } catch (e: Exception) {
            false to (e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    private fun postJson(endpoint: String, body: JSONObject, apiKey: String): Pair<Boolean, String> {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(endpoint)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 10_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (apiKey.isNotEmpty()) {
                    setRequestProperty("X-API-Key", apiKey)
                }
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(body.toString())
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            if (code in 200..299) {
                true to "HTTP $code"
            } else {
                false to "HTTP $code: $text"
            }
        } catch (e: Exception) {
            false to (e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }
}
