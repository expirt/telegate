package desu.inugram.helpers.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import desu.inugram.InuConfig
import org.json.JSONObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLog
import org.telegram.messenger.Utilities
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.LaunchActivity
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases for expirt/telegate and shows an in-app update dialog
 * whenever a newer stable release versionName is published.
 * Downloads the APK in-app, prompts for "Install unknown apps" if missing,
 * and automatically resumes installation once the user returns with permission granted.
 */
object GitHubUpdateChecker {
    private const val REPO_API_URL = "https://api.github.com/repos/expirt/telegate/releases/latest"
    private const val PREFS_NAME = "telegator_update_prefs"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_SNOOZE_TAG = "snooze_tag"
    private const val KEY_SNOOZE_UNTIL_MS = "snooze_until_ms"
    private const val KEY_PENDING_APK = "pending_apk_path"

    private const val CHECK_INTERVAL_MS = 4L * 60 * 60 * 1000
    private const val SNOOZE_MS = 24L * 60 * 60 * 1000

    @Volatile
    private var inFlight = false

    @Volatile
    private var dialogShownForSession = false

    @Volatile
    private var downloadInFlight = false

    @Volatile
    private var awaitingUnknownSources = false

    @JvmStatic
    fun resumePendingInstall(activity: LaunchActivity) {
        if (!awaitingUnknownSources) return
        val prefs = activity.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val path = prefs.getString(KEY_PENDING_APK, null)
        if (path.isNullOrBlank()) {
            awaitingUnknownSources = false
            return
        }
        val apk = File(path)
        if (!apk.isFile || apk.length() == 0L) {
            awaitingUnknownSources = false
            prefs.edit().remove(KEY_PENDING_APK).apply()
            return
        }
        val canInstall = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            activity.packageManager.canRequestPackageInstalls()
        if (canInstall) {
            awaitingUnknownSources = false
            prefs.edit().remove(KEY_PENDING_APK).apply()
            ApkInstaller.installFromFile(activity, apk)
        }
    }

    @JvmStatic
    fun maybeCheck(activity: LaunchActivity, force: Boolean = false) {
        resumePendingInstall(activity)
        if (!InuConfig.UPDATES_ENABLED.value) return
        if (inFlight || downloadInFlight) return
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
        val downloadUrl: String,
        val isApkAsset: Boolean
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

            val apkUrl = bestApk ?: anyApk
            val downloadUrl = apkUrl ?: fallbackUrl
            if (downloadUrl.isBlank()) return null
            ReleaseInfo(tagName, title, notes, downloadUrl, apkUrl != null)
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
                if (release.isApkAsset) {
                    downloadAndInstall(activity, release)
                } else {
                    runCatching {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.downloadUrl)))
                    }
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

    private fun downloadAndInstall(activity: LaunchActivity, release: ReleaseInfo) {
        if (downloadInFlight) return
        downloadInFlight = true
        val progressDialog = AlertDialog(activity, AlertDialog.ALERT_TYPE_MESSAGE).apply {
            setTitle("Downloading ${release.tagName}")
            setMessage("Preparing download...")
            setCancelable(false)
        }
        progressDialog.show()

        val dest = File(activity.applicationContext.cacheDir, "telegator-update.apk")
        Utilities.globalQueue.postRunnable {
            var ok = false
            var errorMsg: String? = null
            var conn: HttpURLConnection? = null
            try {
                if (dest.exists()) dest.delete()
                conn = (URL(release.downloadUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", "Telegator-Android")
                }
                if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                    errorMsg = "HTTP ${conn.responseCode}"
                } else {
                    val total = conn.contentLengthLong
                    var downloaded = 0L
                    var lastPct = -1
                    conn.inputStream.use { input ->
                        dest.outputStream().use { out ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                out.write(buf, 0, read)
                                downloaded += read
                                if (total > 0) {
                                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        AndroidUtilities.runOnUIThread {
                                            progressDialog.setMessage("Downloading... $pct%")
                                        }
                                    }
                                }
                            }
                        }
                    }
                    ok = dest.isFile && dest.length() > 0L
                }
            } catch (t: Throwable) {
                errorMsg = t.localizedMessage ?: "Download failed"
                FileLog.e("GitHubUpdateChecker: download failed", t)
            } finally {
                conn?.disconnect()
                downloadInFlight = false
            }

            AndroidUtilities.runOnUIThread {
                runCatching { progressDialog.dismiss() }
                if (activity.isFinishing || activity.isDestroyed) return@runOnUIThread
                if (!ok) {
                    AlertDialog.Builder(activity)
                        .setTitle("Download failed")
                        .setMessage(errorMsg ?: "Could not download the update.")
                        .setPositiveButton("Open in browser") { _, _ ->
                            runCatching {
                                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.downloadUrl)))
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                    return@runOnUIThread
                }
                promptPermissionOrInstall(activity, dest)
            }
        }
    }

    private fun promptPermissionOrInstall(activity: LaunchActivity, apk: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            val prefs = activity.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_PENDING_APK, apk.absolutePath).apply()
            awaitingUnknownSources = true
            AlertDialog.Builder(activity)
                .setTitle("Allow unknown apps")
                .setMessage("To install the downloaded update, allow Telegator to install unknown apps. Installation will continue automatically when you return.")
                .setPositiveButton("Allow") { _, _ ->
                    runCatching {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${activity.packageName}")
                        )
                        activity.startActivity(intent)
                    }
                }
                .setNegativeButton("Cancel") { _, _ ->
                    awaitingUnknownSources = false
                    prefs.edit().remove(KEY_PENDING_APK).apply()
                }
                .show()
            return
        }
        ApkInstaller.installFromFile(activity, apk)
    }
}
