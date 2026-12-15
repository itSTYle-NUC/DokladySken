package sk.dokladysken.app.storage

import android.content.Context

data class UploadSettings(
    val webhookUrl: String,
    val secretToken: String
) {
    val isConfigured: Boolean
        get() = webhookUrl.startsWith("https://") && secretToken.length >= 16
}

/**
 * Uklada URL a tajny token vyhradne do sukromneho uloziska aplikacie v telefone.
 * Prihlasovacie udaje sa nikdy neukladaju do zdrojoveho kodu na GitHube.
 */
object AppConfig {
    private const val PREFS_NAME = "doklady_sken_config"
    private const val KEY_URL = "webhook_url"
    private const val KEY_TOKEN = "secret_token"

    fun load(context: Context): UploadSettings {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return UploadSettings(
            webhookUrl = prefs.getString(KEY_URL, "")?.trim().orEmpty(),
            secretToken = prefs.getString(KEY_TOKEN, "")?.trim().orEmpty()
        )
    }

    fun save(context: Context, webhookUrl: String, secretToken: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_URL, webhookUrl.trim())
            .putString(KEY_TOKEN, secretToken.trim())
            .apply()
    }
}
