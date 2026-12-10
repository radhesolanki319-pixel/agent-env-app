package com.agentenv.app.env

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

// Self-update check against the public GitHub repo. The latest version
// is read from app/build.gradle.kts on main (CI release notes carry no
// version stamp and the workflow file cannot be edited without the
// workflow OAuth scope); the APK comes from the latest release asset.
// Download goes through the browser so the normal Android installer
// (and its signature check against the stable keystore) stays in charge.
// Note: for ~3 min after a push, main is ahead of the finished release.
object UpdateChecker {

    data class Result(
        val currentVersionName: String,
        val currentVersionCode: Int,
        val latestTag: String,
        val latestVersionName: String?,
        val latestVersionCode: Int?,
        val apkUrl: String?,
    ) {
        val updateAvailable: Boolean
            get() = latestVersionCode != null && latestVersionCode > currentVersionCode && apkUrl != null
    }

    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/radhesolanki319-pixel/agent-env-app/releases/latest"
    private const val GRADLE_URL =
        "https://raw.githubusercontent.com/radhesolanki319-pixel/agent-env-app/main/app/build.gradle.kts"

    private fun fetchText(url: String, accept: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("Accept", accept)
        conn.setRequestProperty("User-Agent", "AgentEnv-Android")
        return conn.inputStream.bufferedReader().use { it.readText() }
    }

    fun check(context: Context): Result {
        val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        val currentCode = pkg.versionCode
        val currentName = pkg.versionName ?: "?"

        val json = JSONObject(fetchText(LATEST_RELEASE_URL, "application/vnd.github+json"))

        val gradle = runCatching { fetchText(GRADLE_URL, "text/plain") }.getOrDefault("")
        val notes = json.optString("body")
        val latestCode = Regex("""versionCode\s*=\s*(\d+)""").find(gradle)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""versionCode=(\d+)""").find(notes)?.groupValues?.get(1)?.toIntOrNull()
        val latestName = Regex("""versionName\s*=\s*"([^"]+)"""").find(gradle)?.groupValues?.get(1)
            ?: Regex("""versionName=([0-9][0-9A-Za-z.\-]*)""").find(notes)?.groupValues?.get(1)

        var apkUrl: String? = null
        val assets = json.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                if (asset.optString("name").endsWith(".apk", ignoreCase = true)) {
                    apkUrl = asset.optString("browser_download_url").ifBlank { null }
                    break
                }
            }
        }

        return Result(
            currentVersionName = currentName,
            currentVersionCode = currentCode,
            latestTag = json.optString("tag_name", "?"),
            latestVersionName = latestName,
            latestVersionCode = latestCode,
            apkUrl = apkUrl,
        )
    }
}
