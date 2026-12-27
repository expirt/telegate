package desu.inugram.helpers.telegator

import desu.inugram.InuConfig
import desu.inugram.SearchRegistry
import desu.inugram.helpers.SharePicker
import desu.inugram.helpers.StickerDownloadHelper
import desu.inugram.helpers.archive.ArchiveDatabase
import desu.inugram.helpers.archive.KeepForMeHelper
import desu.inugram.helpers.menu.DrawerMenuConfig
import desu.inugram.helpers.useCursor
import desu.inugram.helpers.vibration.HapticFeedbackConstants
import desu.inugram.proxy.TgWsProxyBridge
import desu.inugram.proxy.TgWsProxyConfig
import desu.inugram.proxy.TgWsProxyHelper
import org.json.JSONArray
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.BuildConfig
import org.telegram.messenger.MediaController
import org.telegram.messenger.SharedConfig
import org.telegram.messenger.UserConfig
import org.telegram.messenger.Utilities
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.Components.BulletinFactory
import org.telegram.utils.proxy.ProxySettings
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-app self-test runner for Telegator features.
 * Reports PASS (true), FAIL (false + reason), or SKIP (disabled by user).
 * Writes a plain-text report to Downloads.
 */
object FunctionalityVerifier {
    private enum class Status(val tag: String) {
        PASS("true  [PASS]"),
        FAIL("false [FAIL]"),
        SKIP("skip  [DISABLED]"),
    }

    private data class CheckResult(
        val group: String,
        val name: String,
        val status: Status,
        val detail: String = "",
    )

    fun run(fragment: BaseFragment) {
        val activity = fragment.parentActivity ?: return
        val progress = AlertDialog(activity, AlertDialog.ALERT_TYPE_SPINNER, fragment.resourceProvider)
        progress.setCanCancel(false)
        progress.show()

        Utilities.globalQueue.postRunnable {
            val results = ArrayList<CheckResult>()
            val ctx = ApplicationLoader.applicationContext
            val account = UserConfig.selectedAccount

            fun verify(group: String, name: String, enabled: Boolean = true, block: () -> String) {
                if (!enabled) {
                    results.add(CheckResult(group, name, Status.SKIP, "disabled in settings"))
                    return
                }
                val r = runCatching(block)
                results.add(
                    if (r.isSuccess) CheckResult(group, name, Status.PASS, r.getOrNull().orEmpty())
                    else {
                        val e = r.exceptionOrNull()
                        CheckResult(group, name, Status.FAIL, "${e?.javaClass?.simpleName}: ${e?.message ?: "error"}")
                    }
                )
            }

            // 1. Storage & cache
            verify("Storage", "Cache directory writable") {
                val tmp = File(AndroidUtilities.getCacheDir(), "tg-verify-${System.currentTimeMillis()}.tmp")
                tmp.writeText("ok")
                val back = tmp.readText()
                tmp.delete()
                check(back == "ok") { "readback mismatch" }
                tmp.parent ?: "ok"
            }

            // 2. Archive database (only when Save deleted or edited is enabled)
            val archiveEnabled = InuConfig.SAVE_DELETED_MESSAGES.value || InuConfig.SAVE_EDITED_MESSAGES.value
            verify("Archive", "Archive database accessible & schema valid", enabled = archiveEnabled) {
                if (!ArchiveDatabase.exists()) {
                    "archive.db not yet created (no archived messages yet)"
                } else {
                    var tables = HashSet<String>()
                    var delCount = 0
                    var editCount = 0
                    ArchiveDatabase.use { db ->
                        db.queryFinalized("SELECT name FROM sqlite_master WHERE type='table'").useCursor { c ->
                            while (c.next()) tables.add(c.stringValue(0) ?: "")
                        }
                        if ("entiny_deleted" in tables) {
                            delCount = db.executeInt("SELECT COUNT(*) FROM entiny_deleted") ?: 0
                        }
                        if ("entiny_edits" in tables) {
                            editCount = db.executeInt("SELECT COUNT(*) FROM entiny_edits") ?: 0
                        }
                    }
                    check("entiny_deleted" in tables && "entiny_edits" in tables) { "missing tables: $tables" }
                    "deleted=$delCount, edited=$editCount"
                }
            }

            // 3. Keep for me round-trip (uses synthetic dialogId = Long.MIN_VALUE + 12345)
            verify("Archive", "Keep-for-me mark/check/forget & JSON round-trip") {
                val testDialog = -999999999123L
                val testMsgId = 1999999999
                KeepForMeHelper.markForced(account, testDialog, listOf(testMsgId))
                val forced = KeepForMeHelper.isForced(account, testDialog, testMsgId)
                val exported = KeepForMeHelper.exportJson().toString()
                KeepForMeHelper.forget(account, testDialog, testMsgId)
                val cleared = !KeepForMeHelper.isForced(account, testDialog, testMsgId)
                check(forced) { "isForced returned false after markForced" }
                check(cleared) { "isForced stayed true after forget" }
                JSONArray(exported)
                "round-trip OK"
            }

            // 4. Contact custom emojis
            verify("Appearance", "ContactCustomEmoji JSON export/import round-trip") {
                val exported = ContactCustomEmoji.exportJson()
                ContactCustomEmoji.importJson(exported)
                "entries=${exported.length()}"
            }

            // 5. Settings Search & Deep Links
            verify("Settings", "SearchRegistry slugs unique & valid") {
                SearchRegistry.verifySlugs()
                "no duplicate/empty slugs"
            }

            // 6. Side menu configuration
            verify("Interface", "DrawerMenuConfig parse & entries") {
                val items = InuConfig.DRAWER_MENU_ITEMS.value
                val nonDiv = items.count { !it.item.isDivider }
                val enabled = items.count { !it.item.isDivider && it.enabled }
                check(nonDiv > 0) { "no drawer menu items configured" }
                "enabled=$enabled/$nonDiv (total defs=${DrawerMenuConfig.Item.entries.size})"
            }

            // 7. Haptic feedback sync
            verify("Interface", "HapticFeedbackConstants synced with setting") {
                HapticFeedbackConstants.sync()
                val off = InuConfig.FORCE_NO_VIBRATION.value
                val expected = if (off) -1 else android.view.HapticFeedbackConstants.LONG_PRESS
                check(HapticFeedbackConstants.LONG_PRESS == expected) {
                    "mismatch: LONG_PRESS=${HapticFeedbackConstants.LONG_PRESS}, expected=$expected"
                }
                if (off) "vibration disabled (LONG_PRESS=-1)" else "vibration enabled (LONG_PRESS=$expected)"
            }

            // 8. TG WS Proxy config & in-memory ProxySettings check
            verify("Proxy", "TG WS Proxy config & ProxySettings.builder()") {
                val cfg = TgWsProxyConfig.load(ctx)
                val settings = ProxySettings.builder()
                    .setType(ProxySettings.Type.MTPROTO)
                    .setAddress(cfg.bindIp)
                    .setPort(cfg.port)
                    .setSecret(cfg.secret)
                    .build()
                check(settings.address == cfg.bindIp && settings.port == cfg.port) { "builder mismatch" }
                val state = TgWsProxyBridge.getState()
                "state=$state, endpoint=${cfg.bindIp}:${cfg.port}, autoStart=${TgWsProxyHelper.isAutoStartEnabled(ctx)}"
            }

            verify("Proxy", "No stale TG WS 127.0.0.1 entry in proxy list") {
                val stale = SharedConfig.proxyList.count { it.settings.address == "127.0.0.1" }
                check(stale == 0) { "found $stale injected 127.0.0.1 proxy row(s)" }
                "clean (list size=${SharedConfig.proxyList.size})"
            }

            // 9. Cloud sync session check (skip if no active account)
            val hasAccount = UserConfig.getInstance(account).isClientActivated
            verify("Cloud", "Active Telegram session for CloudStorage", enabled = hasAccount) {
                val uid = UserConfig.getInstance(account).clientUserId
                check(uid != 0L) { "clientUserId == 0" }
                "account=$account, userId=$uid"
            }

            // 10. External Python plugin bridge check (only when external engines compiled in)
            verify("Plugins", "ExternalPythonHost bridge class present", enabled = BuildConfig.INU_EXTERNAL_ENGINES) {
                Class.forName("desu.inugram.helpers.plugins.ExternalPythonHost")
                Class.forName("desu.inugram.helpers.plugins.PythonEngineBridge")
                "classes loaded"
            }

            val passCount = results.count { it.status == Status.PASS }
            val failCount = results.count { it.status == Status.FAIL }
            val skipCount = results.count { it.status == Status.SKIP }
            val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

            val report = buildString {
                appendLine("Telegator Functionality Verification Report")
                appendLine("Generated: $now")
                appendLine("Version: ${desu.inugram.helpers.update.UpdateHelper.stockVersionName} (${BuildConfig.BUILD_VERSION_STRING})")
                appendLine("Summary: PASS=$passCount, FAIL=$failCount, SKIPPED=$skipCount")
                appendLine("--------------------------------------------------")
                for (r in results) {
                    val suffix = if (r.detail.isNotEmpty()) " — ${r.detail}" else ""
                    appendLine("${r.status.tag}  [${r.group}] ${r.name}$suffix")
                }
            }

            val cacheFile = File(AndroidUtilities.getCacheDir(), "telegator-verify-$stamp.txt")
            val writeErr = runCatching { cacheFile.writeText(report) }.exceptionOrNull()

            AndroidUtilities.runOnUIThread {
                runCatching { if (progress.isShowing) progress.dismiss() }
                val parent = fragment.parentActivity ?: return@runOnUIThread
                if (fragment.isFinished) return@runOnUIThread
                if (writeErr != null) {
                    BulletinFactory.of(fragment)
                        .createErrorBulletin("Verify failed to write report: ${writeErr.message}")
                        .show()
                    return@runOnUIThread
                }

                val savedToDownloads = if (StickerDownloadHelper.ensureStoragePermission(parent)) {
                    MediaController.saveFile(cacheFile.absolutePath, parent, 2, cacheFile.name, "text/plain") {
                        BulletinFactory.global()
                            .createDownloadBulletin(BulletinFactory.FileType.UNKNOWN, 1, fragment.resourceProvider)
                            .show()
                    }
                    true
                } else false

                val failedLines = results.filter { it.status == Status.FAIL }
                    .joinToString("\n") { "• ${it.name}: ${it.detail}" }
                val msg = buildString {
                    append("PASS: $passCount  •  FAIL: $failCount  •  SKIPPED: $skipCount\n")
                    append(if (savedToDownloads) "Saved to Downloads/${cacheFile.name}" else "Saved to cache/${cacheFile.name}")
                    if (failedLines.isNotEmpty()) append("\n\nFailures:\n$failedLines")
                }
                AlertDialog.Builder(parent, fragment.resourceProvider)
                    .setTitle(if (failCount == 0) "All checks passed" else "Verification finished")
                    .setMessage(msg)
                    .setPositiveButton("OK", null)
                    .setNeutralButton("Share") { _, _ ->
                        SharePicker.showShareSheet(fragment, cacheFile, "text/plain")
                    }
                    .show()
            }
        }
    }
}
