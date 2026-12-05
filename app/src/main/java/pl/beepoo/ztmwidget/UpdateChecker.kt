package pl.beepoo.ztmwidget

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sprawdza najnowszy GitHub Release aplikacji i mówi, czy jest nowsza wersja do pobrania.
 *
 * CI (workflow Android) na każdy build z main tworzy Release z plikiem `ZTM-widget.apk` i w nazwie
 * oraz opisie zapisuje `versionCode=...`. Tu porównujemy go z własnym versionCode z build.gradle.
 * APK pobiera się ze stałego linku [APK_URL] (GitHub „latest"); instaluje użytkownik ręcznie.
 */
object UpdateChecker {

    const val REPO = "beepoo304/ZTM-widget"
    const val APK_URL = "https://github.com/$REPO/releases/latest/download/ZTM-widget.apk"
    private const val LATEST_API = "https://api.github.com/repos/$REPO/releases/latest"

    data class Update(val available: Boolean, val latestVersionCode: Long, val ownVersionCode: Long, val name: String)

    suspend fun check(context: Context): Update? = withContext(Dispatchers.IO) {
        val own = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            PackageInfoCompat.getLongVersionCode(info)
        }.getOrNull() ?: return@withContext null

        val json = runCatching { httpGet(LATEST_API) }.getOrNull() ?: return@withContext null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return@withContext null
        val haystack = obj.optString("name") + " " + obj.optString("body") + " " + obj.optString("tag_name")
        // Tylko jawny token versionCode=... — nazwa „ZTM Widget build N" zawiera numer builda,
        // którego NIE wolno pomylić z versionCode.
        val latest = Regex("versionCode\\s*=\\s*(\\d+)").find(haystack)?.groupValues?.get(1)?.toLongOrNull()
            ?: return@withContext null
        Update(
            available = latest > own,
            latestVersionCode = latest,
            ownVersionCode = own,
            name = obj.optString("name").ifBlank { obj.optString("tag_name") }
        )
    }

    private fun httpGet(url: String): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 8000
            useCaches = false
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "ZTM-widget")
        }
        return try {
            if (conn.responseCode in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else null
        } finally {
            conn.disconnect()
        }
    }
}
