package sk.dokladysken.app.upload

import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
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

    private const val MAX_FILE_BYTES = 25L * 1024L * 1024L
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun ping(settings: UploadSettings): UploadOutcome {
        val payload = JSONObject().apply {
            put("action", "ping")
            put("token", settings.secretToken)
        }
        val body = payload.toString().toRequestBody(jsonMediaType)
        return postRequestBody(settings.webhookUrl, body)
    }

    fun uploadPdf(settings: UploadSettings, file: File): UploadOutcome {
        if (!file.exists()) {
            return UploadOutcome.RetryableError("Súbor sa nenašiel.")
        }
        if (file.length() > MAX_FILE_BYTES) {
            return UploadOutcome.AuthError("Súbor ${file.name} presahuje limit 25 MB.")
        }

        // RequestBody sa zostavi v samostatnom bloku, aby velke polia (ByteArray, Base64, JSON)
        // hned vysli z rozsahu a uvolnili sa z pamate okamzite po odoslani.
        val body = buildUploadBody(settings, file)
        return postRequestBody(settings.webhookUrl, body)
    }

    private fun buildUploadBody(settings: UploadSettings, file: File): RequestBody {
        val bucketCode = DocMetadata.extractBucketCode(file.name)
        var bytes: ByteArray? = file.readBytes()
        var base64Data: String? = Base64.encodeToString(bytes, Base64.NO_WRAP)
        bytes = null

        var payload: JSONObject? = JSONObject().apply {
            put("action", "upload")
            put("token", settings.secretToken)
            put("bucket", bucketCode)
            put("filename", file.name)
            put("mimeType", "application/pdf")
            put("dataBase64", base64Data)
        }
        base64Data = null

        val serialized = payload.toString()
        payload = null
        return serialized.toRequestBody(jsonMediaType)
    }

    private fun postRequestBody(url: String, body: RequestBody): UploadOutcome {
        return try {
            val request = Request.Builder()
                .url(url)
                .post(body)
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
                    if (code == "UNAUTHORIZED" || code == "INVALID_BUCKET") {
                        UploadOutcome.AuthError(msg)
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
