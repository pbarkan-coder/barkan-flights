package com.peretz.barkanflights

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Updates are GitHub releases of the public repository pbarkan-coder/barkan-flights.
 * The app only checks: the "עדכן" button opens the APK link in the browser and
 * Android installs it (only if it is signed with the same key as the installed app).
 */
object Updater {
    private const val REPO = "pbarkan-coder/barkan-flights"
    private const val LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    private const val DOWNLOAD_PREFIX = "https://github.com/$REPO/releases/download/"
    private val TAG_RE = Regex("""v1\.0\.(\d{1,7})""")

    data class Info(val versionCode: Int, val versionName: String, val url: String)

    /** Returns the newer release, or null when the installed version is current. */
    fun check(): Info? {
        val conn = URL(LATEST).openConnection() as? HttpsURLConnection ?: return null
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("User-Agent", "BarkanFlights")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val obj = JSONObject(conn.inputStream.bufferedReader().use { it.readText().take(500_000) })
            val tag = obj.optString("tag_name")
            val code = TAG_RE.matchEntire(tag)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            if (code <= BuildConfig.VERSION_CODE) return null
            val assets = obj.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val url = a.optString("browser_download_url")
                if (a.optString("name").endsWith(".apk") && url.startsWith(DOWNLOAD_PREFIX)) {
                    return Info(code, tag.removePrefix("v"), url)
                }
            }
            return null
        } catch (e: Exception) {
            return null
        } finally {
            conn.disconnect()
        }
    }

    fun open(ctx: Context, info: Info) {
        require(info.url.startsWith(DOWNLOAD_PREFIX))
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
