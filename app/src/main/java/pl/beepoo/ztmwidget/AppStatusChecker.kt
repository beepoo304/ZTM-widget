package pl.beepoo.ztmwidget

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

sealed interface AppGate {
    data object Allowed : AppGate
    data class Blocked(val title: String, val message: String) : AppGate
}

class AppStatusChecker(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val versionCode: Long by lazy {
        runCatching {
            PackageInfoCompat.getLongVersionCode(
                appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            )
        }.getOrDefault(0L)
    }

    fun cachedGate(now: Long = System.currentTimeMillis()): AppGate {
        val stored = prefs.getString(KEY_STATUS, null)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: return AppGate.Allowed

        val checkedAt = prefs.getLong(KEY_CHECKED_AT, 0L)
        if (now - checkedAt > MAX_OFFLINE_DAYS * DAY_MS) {
            return AppGate.Blocked(
                "Połącz się z internetem",
                "Aplikacja nie mogła sprawdzić swojego statusu od ponad $MAX_OFFLINE_DAYS dni. Połącz się z internetem i spróbuj ponownie."
            )
        }

        return evaluate(stored, versionCode)
    }

    suspend fun check(): AppGate = withContext(Dispatchers.IO) {
        val fresh = runCatching { download() }.getOrNull()
            ?: return@withContext cachedGate()

        prefs.edit()
            .putString(KEY_STATUS, fresh.toString())
            .putLong(KEY_CHECKED_AT, System.currentTimeMillis())
            .apply()

        evaluate(fresh, versionCode)
    }

    private fun download(): JSONObject {
        val connection = (URL(STATUS_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 8_000
            useCaches = false
            setRequestProperty("Cache-Control", "no-cache")
        }

        try {
            check(connection.responseCode == HttpURLConnection.HTTP_OK) {
                "HTTP ${connection.responseCode}"
            }
            return JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val STATUS_URL =
            "https://raw.githubusercontent.com/beepoo304/ZTM-widget_remote/main/status.json"
        const val MAX_OFFLINE_DAYS = 14L

        private const val DAY_MS = 24L * 60L * 60L * 1_000L
        private const val PREFS = "ztm_remote_status"
        private const val KEY_STATUS = "status"
        private const val KEY_CHECKED_AT = "checked_at"

        internal fun evaluate(status: JSONObject, versionCode: Long): AppGate {
            val message = status.optString("message")
                .trim()
                .takeIf { it.isNotEmpty() && it != "null" }

            if (status.optBoolean("disabled", false)) {
                return AppGate.Blocked(
                    "Aplikacja wyłączona",
                    message ?: "Aplikacja jest obecnie wyłączona."
                )
            }

            val minVersion = status.optLong("minVersionCode", 0L)
            if (versionCode < minVersion) {
                return AppGate.Blocked(
                    "Wymagana aktualizacja",
                    message ?: "Ta wersja aplikacji nie jest już obsługiwana."
                )
            }

            return AppGate.Allowed
        }
    }
}
