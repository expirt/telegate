package desu.inugram.helpers.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import desu.inugram.InuConfig
import org.json.JSONObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLog
import org.telegram.messenger.Utilities
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.LaunchActivity
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases for expirt/telegate and shows an in-app update dialog
 * whenever a newer release version is published. Runs at most once every 4 hours
 * on LaunchActivity resume (zero background wakeups).
 */
object GitHubUpdateChecker {
    private const val REPO_API_URL = "https://api.github.com/repos/expirt/telegate/releases/latest"
    private const val PREFS_NAME = "telegator_update_prefs"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_SNOOZE_TAG = "snooze_tag"
    private const val KEY_SNOOZE_UNTIL_MS = "snooze_until_ms"

    private const val CHECK_INTERVAL_MS = 4L * 60 * 60 * 1000
    private const val SNOOZE_MS = 24L * 60 * 60 * 1000

    @Volatile
    private var inFlight = false

    @Volatile
    private var dialogShownForSession = false

    @JvmStatic
    fun maybeCheck(activity: LaunchActivity, force: Boolean = false) {
        if (!InuConfig.UPDATES_ENABLED.value) return
        if (inFlight) return
        if (!force && dialogShownForSession) return

        val prefs = activity.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong(KEY_LAST_CHECK_MS, 0L) < CHECK_INTERVAL_MS) return

        inFlight = true
        prefs.edit().putLong(KEY_LAST_CHECK_MS, now).apply()

        Utilities.globalQueue.postRunnable {
            try {
                val release = fetchLatestRelease() ?: return@postRunnable
                val tag = release.tagName.trim()
                if (tag.isEmpty()) return@postRunnable

                val snoozeTag = prefs.getString(KEY_SNOOZE_TAG, null)
                val snoozeUntil = prefs.getLong(KEY_SNOOZE_UNTIL_MS, 0L)
                if (!force && tag == snoozeTag && System.currentTimeMillis() < snoozeUntil) {
                    return@postRunnable
                }

                val currentVer = UpdateHelper.stockVersionName
                if (!isNewerVersion(tag, currentVer)) return@postRunnable

                AndroidUtilities.runOnUIThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUIThread
                    dialogShownForSession = true
                    showUpdateDialog(activity, release)
                }
            } catch (t: Throwable) {
                FileLog.w("GitHubUpdateChecker: check failed: ${t.message}")
            } finally {
                inFlight = false
            }
        }
    }

    private data class ReleaseInfo(
        val tagName: String,
        val title: String,
        val notes: String,
        val downloadUrl: String
    )

    private fun fetchLatestRelease(): ReleaseInfo? {
        val conn = (URL(REPO_API_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "Telegator-Android")
        }
        return try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            if (json.optBoolean("draft", false) || json.optBoolean("prerelease", false)) return null
            val tagName = json.optString("tag_name").trim()
            val tagLower = tagName.lowercase()
            if (listOf("canary", "beta", "alpha", "pre", "rc", "nightly").any { it in tagLower }) {
                return null
            }
            val title = json.optString("name").trim().ifEmpty { "Telegator $tagName" }
            val notes = json.optString("body").trim().take(1200)
            val fallbackUrl = json.optString("html_url").trim()

            val preferArm64 = "arm64-v8a" in Build.SUPPORTED_64_BIT_ABIS
            var bestApk: String? = null
            var anyApk: String? = null
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name").lowercase()
                    val url = asset.optString("browser_download_url")
                    if (!name.endsWith(".apk") || url.isBlank()) continue
                    if (anyApk == null) anyApk = url
                    val isArm64 = name.contains("arm64")
                    val isArmV7 = name.contains("armeabi") || name.contains("v7a")
                    if ((preferArm64 && isArm64) || (!preferArm64 && isArmV7)) {
                        bestApk = url
                        break
                    }
                }
            }

            val downloadUrl = bestApk ?: anyApk ?: fallbackUrl
            if (downloadUrl.isBlank()) return null
            ReleaseInfo(tagName, title, notes, downloadUrl)
        } finally {
            conn.disconnect()
        }
    }

    internal fun isNewerVersion(remoteTag: String, localVersion: String): Boolean {
        val remoteParts = extractVersionParts(remoteTag)
        val localParts = extractVersionParts(localVersion)
        if (remoteParts.isEmpty() || localParts.isEmpty()) return false
        val maxLen = maxOf(remoteParts.size, localParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val l = localParts.getOrElse(i) { 0 }
            if (r != l) return r > l
        }
        return false
    }

    private fun extractVersionParts(raw: String): List<Int> {
        val match = Regex("""(\d+(?:\.\d+)+)""").find(raw) ?: return emptyList()
        return match.groupValues[1].split('.').mapNotNull { it.toIntOrNull() }
    }

    private fun showUpdateDialog(activity: LaunchActivity, release: ReleaseInfo) {
        val message = buildString {
            append("A new version (${release.tagName}) is available.\n")
            if (release.notes.isNotBlank()) {
                append("\n")
                append(release.notes)
            }
        }
        AlertDialog.Builder(activity)
            .setTitle(release.title)
            .setMessage(message)
            .setPositiveButton("Update") { _, _ ->
                runCatching {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(release.downloadUrl))
                    activity.startActivity(intent)
                }
            }
            .setNegativeButton("Later") { _, _ ->
                val prefs = activity.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit()
                    .putString(KEY_SNOOZE_TAG, release.tagName)
                    .putLong(KEY_SNOOZE_UNTIL_MS, System.currentTimeMillis() + SNOOZE_MS)
                    .apply()
            }
            .show()
    }
}
