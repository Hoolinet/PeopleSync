package com.paxios.sync

import android.content.Context
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

internal data class BetaActivationResult(
    val success: Boolean,
    val expiresAtMillis: Long = 0L,
    val error: String = ""
)

internal suspend fun activateBetaLicense(context: Context, key: String): BetaActivationResult =
    withContext(Dispatchers.IO) {
        val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?: return@withContext BetaActivationResult(false, error = "Не удалось определить устройство.")
        var connection: HttpURLConnection? = null
        try {
            connection = (URL("https://people-sync-beta-api.vladimirov-psbank.workers.dev/activate").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15000
                readTimeout = 15000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            val payload = JSONObject().put("key", key).put("deviceId", androidId).toString()
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val json = JSONObject(response.ifBlank { "{}" })
            if (code in 200..299 && json.optBoolean("valid")) {
                BetaActivationResult(true, json.optLong("expiresAt", 0L) * 1000L)
            } else {
                val message = when (json.optString("code")) {
                    "INVALID_KEY" -> "Ключ не найден или отключён."
                    "EXPIRED" -> "Срок действия Beta-ключа истёк."
                    "DEVICE_LIMIT" -> "Лимит устройств по этому ключу исчерпан (15)."
                    else -> json.optString("message").ifBlank {
                        "Не удалось связаться с сервером активации. Попробуйте позже."
                    }
                }
                BetaActivationResult(false, error = message)
            }
        } catch (_: Exception) {
            BetaActivationResult(false, error = "Сервер временно недоступен. Проверьте интернет и повторите попытку.")
        } finally {
            connection?.disconnect()
        }
    }
