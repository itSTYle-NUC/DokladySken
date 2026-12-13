package sk.dokladysken.app.upload

import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import sk.dokladysken.app.model.DocMetadata
import sk.dokladysken.app.storage.UploadSettings
import java.io.File
import java.util.concurrent.TimeUnit

sealed class UploadOutcome {
    data class Success(val message: String) : UploadOutcome()
    data class AuthError(val message: String) : UploadOutcome()
    data class RetryableError(val message: String) : UploadOutcome()
}

object DriveWebhookClient {

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun ping(settings: UploadSettings): UploadOutcome {
        val payload = JSONObject().apply {
            put("action", "ping")
            put("token", settings.secretToken)
        }
        return postJson(settings.webhookUrl, payload)
    }

    fun uploadPdf(settings: UploadSettings, file: File): UploadOutcome {
        val bytes = file.readBytes()
        val base64Data = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val bucketCode = DocMetadata.extractBucketCode(file.name)

        val payload = JSONObject().apply {
            put("action", "upload")
            put("token", settings.secretToken)
            put("bucket", bucketCode)
            put("filename", file.name)
            put("mimeType", "application/pdf")
            put("dataBase64", base64Data)
        }
        return postJson(settings.webhookUrl, payload)
    }

    private fun postJson(url: String, payload: JSONObject): UploadOutcome {
        return try {
            val request = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty().trim()
                if (!response.isSuccessful) {
                    return UploadOutcome.RetryableError("HTTP ${response.code}")
                }
                if (!rawBody.startsWith("{")) {
                    return UploadOutcome.AuthError(
                        "Server nevrátil JSON. Skontroluj URL a nastavenie prístupu 'Ktokoľvek' v Apps Scripte."
                    )
                }
                val json = JSONObject(rawBody)
                if (json.optBoolean("ok", false)) {
                    UploadOutcome.Success(json.optString("message", "OK"))
                } else {
                    val code = json.optString("error", "UNKNOWN")
                    val msg = json.optString("message", code)
                    if (code == "UNAUTHORIZED") {
                        UploadOutcome.AuthError("Neplatný tajný token.")
                    } else {
                        UploadOutcome.RetryableError(msg)
                    }
                }
            }
        } catch (e: Exception) {
            UploadOutcome.RetryableError(e.message ?: "Chyba siete")
        }
    }
}
