package desu.inugram.helpers.cloud

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import desu.inugram.helpers.SharePicker
import desu.inugram.helpers.StickerDownloadHelper
import desu.inugram.helpers.archive.Archive
import desu.inugram.helpers.archive.ArchiveCache
import desu.inugram.helpers.archive.ArchiveDatabase
import desu.inugram.helpers.archive.ArchiveFiles
import desu.inugram.helpers.archive.ArchiveStore
import desu.inugram.helpers.archive.KeepForMeHelper
import desu.inugram.helpers.exec
import desu.inugram.helpers.telegator.ContactCustomEmoji
import desu.inugram.helpers.useCursor
import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.AccountInstance
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.LiteMode
import org.telegram.messenger.MediaController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.SendMessagesHelper
import org.telegram.messenger.UserConfig
import org.telegram.messenger.Utilities
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.NativeByteBuffer
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.Components.BulletinFactory
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Native Telegator (entinyGram-format) database backup, Takeout export/import, and hidden cloud sync.
 *
 * - Cloud sync stores the database strictly inside Telegram Bot CloudStorage (same hidden storage
 *   as "Sync now" — never writes to Saved Messages).
 * - Takeout exports a full portable `.zip` for arbitrarily large databases.
 */
object TelegatorDbSyncHelper {
    const val REQUEST_RESTORE_FILE = 31902

    private const val PREFS_NAME = "telegator_db_sync"
    private const val DB_MANIFEST_KEY = "tg_db_manifest"
    private const val DB_CHUNK_PREFIX = "tg_db_chunk_"
    private const val DB_UPDATED_AT_KEY = "tg_db_updated_at"
    private const val AUTO_INTERVAL_KEY = "auto_backup_interval_ms"
    private const val AUTO_LAST_RUN_KEY = "auto_backup_last_ts"
    private const val MAX_CHUNK_CHARS = 3900
    private const val MAX_CLOUD_CHUNKS = 960 // safely under Bot CloudStorage's 1024-key cap
    private const val RESTORE_BATCH_SIZE = 50
    private const val AUTO_CHECK_INTERVAL_MS = 15L * 60L * 1000L

    const val AUTO_INTERVAL_OFF = 0L
    const val AUTO_INTERVAL_HOURLY = 60L * 60L * 1000L
    const val AUTO_INTERVAL_6H = 6L * 60L * 60L * 1000L
    const val AUTO_INTERVAL_DAILY = 24L * 60L * 60L * 1000L
    const val AUTO_INTERVAL_WEEKLY = 7L * 24L * 60L * 60L * 1000L

    data class AutoBackupOption(val intervalMs: Long, val label: String, val slug: String)

    val AUTO_BACKUP_OPTIONS = listOf(
        AutoBackupOption(AUTO_INTERVAL_OFF, "Off", "db-auto-backup-off"),
        AutoBackupOption(AUTO_INTERVAL_HOURLY, "Hourly", "db-auto-backup-hourly"),
        AutoBackupOption(AUTO_INTERVAL_6H, "Every 6 hours", "db-auto-backup-6h"),
        AutoBackupOption(AUTO_INTERVAL_DAILY, "Daily", "db-auto-backup-daily"),
        AutoBackupOption(AUTO_INTERVAL_WEEKLY, "Weekly", "db-auto-backup-weekly"),
    )

    @Volatile
    var isSyncing: Boolean = false
        private set

    @Volatile
    private var autoCheckScheduled: Boolean = false

    data class SyncMediaOptions(
        val photos: Boolean = false,
        val videos: Boolean = false,
        val gifs: Boolean = false,
        val voices: Boolean = false,
        val files: Boolean = false,
        val stickers: Boolean = false,
    ) {
        val allIncluded: Boolean
            get() = photos && videos && gifs && voices && files && stickers
        val selectedCount: Int
            get() = listOf(photos, videos, gifs, voices, files, stickers).count { it }
    }

    fun loadSyncMediaOptions(): SyncMediaOptions {
        val p = ApplicationLoader.applicationContext
            ?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            ?: return SyncMediaOptions()
        return SyncMediaOptions(
            photos = p.getBoolean("photos", false),
            videos = p.getBoolean("videos", false),
            gifs = p.getBoolean("gifs", false),
            voices = p.getBoolean("voices", false),
            files = p.getBoolean("files", false),
            stickers = p.getBoolean("stickers", false),
        )
    }

    fun setSyncMediaOption(key: String, enabled: Boolean) {
        ApplicationLoader.applicationContext
            ?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            ?.edit()
            ?.putBoolean(key, enabled)
            ?.apply()
    }

    fun hasSeenChecklist(): Boolean =
        ApplicationLoader.applicationContext
            ?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            ?.getBoolean("checklist_seen", false) == true

    fun markChecklistSeen() {
        ApplicationLoader.applicationContext
            ?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            ?.edit()
            ?.putBoolean("checklist_seen", true)
            ?.apply()
    }

    fun getVaultDialogId(): Long =
        ApplicationLoader.applicationContext
            ?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            ?.getLong("vault_dialog_id", 0L) ?: 0L

    fun getVaultTitle(): String =
        ApplicationLoader.applicationContext
            ?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            ?.getString("vault_title", "") ?: ""

    fun setVaultChannel(dialogId: Long, title: String) {
        ApplicationLoader.applicationContext
            ?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            ?.edit()
            ?.putLong("vault_dialog_id", dialogId)
            ?.putString("vault_title", title)
            ?.apply()
    }

    fun getAutoBackupIntervalMs(): Long =
        ApplicationLoader.applicationContext
            ?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            ?.getLong(AUTO_INTERVAL_KEY, AUTO_INTERVAL_OFF) ?: AUTO_INTERVAL_OFF

    fun setAutoBackupIntervalMs(intervalMs: Long) {
        ApplicationLoader.applicationContext
            ?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            ?.edit()
            ?.putLong(AUTO_INTERVAL_KEY, intervalMs)
            ?.apply()
    }

    fun getAutoBackupLabel(intervalMs: Long = getAutoBackupIntervalMs()): String =
        AUTO_BACKUP_OPTIONS.firstOrNull { it.intervalMs == intervalMs }?.label ?: "Off"

    fun getLastAutoBackupTs(): Long =
        ApplicationLoader.applicationContext
            ?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            ?.getLong(AUTO_LAST_RUN_KEY, 0L) ?: 0L

    private fun markAutoBackupRun(ts: Long) {
        ApplicationLoader.applicationContext
            ?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            ?.edit()
            ?.putLong(AUTO_LAST_RUN_KEY, ts)
            ?.apply()
    }

    fun maybeRunAutoBackup(account: Int) {
        val interval = getAutoBackupIntervalMs()
        if (interval <= 0L || isSyncing) return
        val now = System.currentTimeMillis()
        if (now - getLastAutoBackupTs() < interval) return
        if (!UserConfig.getInstance(account).isClientActivated) return
        val storedId = desu.inugram.InuConfig.CLOUD_SYNC_ACCOUNT_ID.value
        val session = (if (storedId != 0L) CloudSettingsHelper.resolveSession(storedId) else null)
            ?: CloudSettingsHelper.sessionForAccount(account)
            ?: return
        if (!CloudSettingsHelper.isSessionValid(session)) return
        syncDatabaseToCloud(
            fragment = null,
            session = session,
            mediaOptions = loadSyncMediaOptions(),
            silent = true,
        ) { _, _ -> }
        if (!autoCheckScheduled) {
            autoCheckScheduled = true
            val task = object : Runnable {
                override fun run() {
                    if (getAutoBackupIntervalMs() > 0L) {
                        maybeRunAutoBackup(UserConfig.selectedAccount)
                        AndroidUtilities.runOnUIThread(this, AUTO_CHECK_INTERVAL_MS)
                    } else {
                        autoCheckScheduled = false
                    }
                }
            }
            AndroidUtilities.runOnUIThread(task, AUTO_CHECK_INTERVAL_MS)
        }
    }

    private fun showBulletin(fragment: BaseFragment?, icon: Int, text: String, silent: Boolean = false) {
        if (silent) return
        if (fragment != null && !fragment.isFinished) {
            BulletinFactory.of(fragment).createSimpleBulletin(icon, text).show()
        } else {
            runCatching { BulletinFactory.global().createSimpleBulletin(icon, text).show() }
        }
    }

    fun pickVaultChannel(fragment: BaseFragment, onPicked: (Long, String) -> Unit) {
        val args = android.os.Bundle().apply {
            putBoolean("onlySelect", true)
            putInt("dialogsType", org.telegram.ui.DialogsActivity.DIALOGS_TYPE_FORWARD)
            putBoolean("canSelectTopics", false)
            putBoolean("allowSwitchAccount", false)
        }
        val picker = org.telegram.ui.DialogsActivity(args)
        picker.setDelegate { dlgFragment, dids, _, _, _, _, _, _ ->
            val key = dids.firstOrNull() ?: return@setDelegate false
            val did = key.dialogId
            val mc = MessagesController.getInstance(fragment.currentAccount)
            val title = when {
                did < 0 -> mc.getChat(-did)?.title ?: "Channel $did"
                else -> mc.getUser(did)?.let { org.telegram.messenger.UserObject.getUserName(it) } ?: "Chat $did"
            }
            setVaultChannel(did, title)
            dlgFragment.finishFragment()
            onPicked(did, title)
            true
        }
        fragment.presentFragment(picker)
    }

    private const val TAKEOUT_FORMAT = "telegator-takeout-v1"
    private const val ENTRY_META = "meta.json"
    private const val ENTRY_ARCHIVE_DB = "archive.db"
    private const val ENTRY_DELETED_JSONL = "deleted.jsonl"
    private const val ENTRY_EDITED_JSONL = "edited.jsonl"
    private const val ENTRY_EMOJIS = "contact_custom_emojis.json"
    private const val ENTRY_KEEP_FOR_ME = "keep_for_me.json"

    private const val DOC_PHOTO = 1
    private const val DOC_STICKER = 2
    private const val DOC_FILE = 3
    private const val DOC_WEBPAGE = 4
    private const val DOC_STORY = 5

    data class DbCloudMeta(
        val mode: String,
        val syncId: String,
        val chunks: Int,
        val ts: Long,
        val deleted: Int,
        val edited: Int,
        val tag: String?,
        val size: Long,
        val dialogId: Long = 0L,
        val msgId: Int = 0,
    )

    data class RestoreResult(
        val deleted: Int,
        val edited: Int,
        val mediaLinked: Int,
        val skipped: Int,
        val contactEmojis: Boolean,
        val keepForMe: Boolean,
        val replaced: Boolean,
    )

    // region Cloud metadata / sync / restore

    fun fetchCloudDbMeta(
        session: CloudSettingsHelper.CloudSession,
        onCancel: (() -> Unit)? = null,
        callback: (DbCloudMeta?) -> Unit,
    ): CloudSettingsHelper.CloudOp {
        val op = CloudSettingsHelper.CloudOp(session, onCancel)
        CloudStorageHelper.getItem(op, DB_MANIFEST_KEY) { raw, _ ->
            op.finish()
            callback(parseManifest(raw))
        }
        return op
    }

    private fun parseManifest(raw: String?): DbCloudMeta? {
        if (raw.isNullOrEmpty()) return null
        return runCatching {
            val o = JSONObject(raw)
            DbCloudMeta(
                mode = o.optString("mode", "cloud"),
                syncId = o.optString("id", ""),
                chunks = o.optInt("n", 0),
                ts = o.optLong("ts", 0L),
                deleted = o.optInt("del", 0),
                edited = o.optInt("ed", 0),
                tag = o.optString("tag", "").takeIf { it.isNotEmpty() },
                size = o.optLong("size", 0L),
                dialogId = o.optLong("did", 0L),
                msgId = o.optInt("mid", 0),
            )
        }.getOrNull()
    }

    fun syncDatabaseToCloud(
        fragment: BaseFragment?,
        session: CloudSettingsHelper.CloudSession,
        mediaOptions: SyncMediaOptions = loadSyncMediaOptions(),
        silent: Boolean = false,
        onDone: (Boolean, String?) -> Unit,
    ) {
        if (isSyncing) {
            if (!silent) showBulletin(fragment, R.raw.info, "Database backup is already running in background")
            onDone(false, "Backup already running")
            return
        }
        isSyncing = true
        if (!silent) showBulletin(fragment, R.raw.info, "Syncing database in background…")
        Utilities.globalQueue.postRunnable {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val zipFile = File(AndroidUtilities.getCacheDir(), "telegator-db-sync-$stamp.t7g")
            val built = runCatching { buildTakeoutZip(zipFile, mediaOptions) }
            if (built.isFailure) {
                zipFile.delete()
                val err = built.exceptionOrNull()
                FileLog.e("TelegatorDbSyncHelper.build", err)
                AndroidUtilities.runOnUIThread {
                    isSyncing = false
                    onDone(false, err?.message ?: "Failed to build database backup")
                }
                return@postRunnable
            }
            val (delCount, editCount) = built.getOrThrow()
            val fileSize = zipFile.length()
            val maxRawBytes = (MAX_CLOUD_CHUNKS * MAX_CHUNK_CHARS * 3L) / 4L
            val b64 = if (fileSize <= maxRawBytes) {
                runCatching { Base64.encodeToString(zipFile.readBytes(), Base64.NO_WRAP) }.getOrNull()
            } else null

            val syncId = UUID.randomUUID().toString().replace("-", "").take(16)
            val now = System.currentTimeMillis()
            if (b64 != null) {
                val numChunks = (b64.length + MAX_CHUNK_CHARS - 1) / MAX_CHUNK_CHARS
                if (numChunks in 1..MAX_CLOUD_CHUNKS) {
                    AndroidUtilities.runOnUIThread {
                        val op = CloudSettingsHelper.CloudOp(session)
                        CloudStorageHelper.getItem(op, DB_MANIFEST_KEY) { prevRaw, _ ->
                            uploadDbChunks(op, b64, syncId, 0, numChunks, now, delCount, editCount, fileSize, parseManifest(prevRaw)) { ok, err ->
                                zipFile.delete()
                                isSyncing = false
                                if (ok) {
                                    markAutoBackupRun(now)
                                    showBulletin(fragment, R.raw.done, "Database synced to CloudStorage ($delCount del, $editCount edit)", silent)
                                }
                                onDone(ok, err)
                            }
                        }
                    }
                    return@postRunnable
                }
            }

            // Larger than Bot CloudStorage (~2.8 MB zip): upload to user's selected Backup vault channel (never Saved Messages)
            val vaultId = getVaultDialogId()
            if (vaultId == 0L) {
                zipFile.delete()
                val sizeMb = String.format(Locale.US, "%.1f MB", fileSize / 1048576.0)
                val capMb = String.format(Locale.US, "%.1f MB", maxRawBytes / 1048576.0)
                AndroidUtilities.runOnUIThread {
                    isSyncing = false
                    onDone(false, "Database ($sizeMb) exceeds CloudStorage (~$capMb). Select a Backup vault channel or use Takeout.")
                }
                return@postRunnable
            }
            val tag = "tgdb_$syncId"
            val vaultName = getVaultTitle().ifEmpty { "vault channel" }
            AndroidUtilities.runOnUIThread {
                val account = session.account
                val nc = NotificationCenter.getInstance(account)
                var finished = false
                lateinit var observer: NotificationCenter.NotificationCenterDelegate
                val cleanupObserver = {
                    nc.removeObserver(observer, NotificationCenter.messageReceivedByServer)
                    nc.removeObserver(observer, NotificationCenter.messageSendError)
                }
                val commitManifest = { serverMsgId: Int ->
                    if (!finished) {
                        finished = true
                        cleanupObserver()
                        val manifest = JSONObject()
                            .put("mode", "vault")
                            .put("did", vaultId)
                            .put("mid", serverMsgId)
                            .put("id", syncId)
                            .put("tag", tag)
                            .put("ts", now)
                            .put("size", fileSize)
                            .put("del", delCount)
                            .put("ed", editCount)
                            .toString()
                        val op = CloudSettingsHelper.CloudOp(session)
                        CloudStorageHelper.getItem(op, DB_MANIFEST_KEY) { prevRaw, _ ->
                            CloudStorageHelper.setItem(op, DB_MANIFEST_KEY, manifest) { _, err ->
                                if (err != null) {
                                    op.finish()
                                    isSyncing = false
                                    onDone(false, err)
                                    return@setItem
                                }
                                CloudStorageHelper.setItem(op, DB_UPDATED_AT_KEY, now.toString()) { _, _ ->
                                    val prev = parseManifest(prevRaw)
                                    if (prev != null && prev.mode == "cloud" && prev.chunks > 0) {
                                        removeChunks(op, "$DB_CHUNK_PREFIX${prev.syncId}_", prev.chunks)
                                    } else {
                                        op.finish()
                                    }
                                    isSyncing = false
                                    markAutoBackupRun(now)
                                    val mb = String.format(Locale.US, "%.1f MB", fileSize / 1048576.0)
                                    showBulletin(fragment, R.raw.done, "Database ($mb) synced to $vaultName", silent)
                                    onDone(true, null)
                                }
                            }
                        }
                    }
                }
                observer = NotificationCenter.NotificationCenterDelegate { id, _, args ->
                    if (id == NotificationCenter.messageReceivedByServer && args.size >= 3) {
                        val newId = args[1] as? Int ?: 0
                        val msg = args[2] as? TLRPC.Message ?: return@NotificationCenterDelegate
                        if (newId > 0 && msg.message?.contains(tag) == true) {
                            commitManifest(newId)
                        }
                    } else if (id == NotificationCenter.messageSendError && !finished) {
                        finished = true
                        cleanupObserver()
                        isSyncing = false
                        onDone(false, "Upload to $vaultName failed")
                    }
                }
                nc.addObserver(observer, NotificationCenter.messageReceivedByServer)
                nc.addObserver(observer, NotificationCenter.messageSendError)
                val mb = String.format(Locale.US, "%.1f MB", fileSize / 1048576.0)
                showBulletin(fragment, R.raw.info, "Uploading database ($mb) to $vaultName…", silent)
                desu.inugram.helpers.media.DocumentRenameHelper.suppressPath(zipFile.absolutePath)
                SendMessagesHelper.prepareSendingDocument(
                    AccountInstance.getInstance(account),
                    zipFile.absolutePath, zipFile.absolutePath,
                    null, "#telegator_db_sync #$tag", "application/zip", vaultId,
                    null, null, null, null, null,
                    true, 0, null, null, false,
                )
            }
        }
    }

    private fun uploadDbChunks(
        op: CloudSettingsHelper.CloudOp,
        data: String,
        syncId: String,
        idx: Int,
        numChunks: Int,
        ts: Long,
        delCount: Int,
        editCount: Int,
        size: Long,
        previous: DbCloudMeta?,
        callback: (Boolean, String?) -> Unit,
    ) {
        if (idx >= numChunks) {
            val manifest = JSONObject()
                .put("mode", "cloud")
                .put("id", syncId)
                .put("n", numChunks)
                .put("ts", ts)
                .put("size", size)
                .put("del", delCount)
                .put("ed", editCount)
                .toString()
            CloudStorageHelper.setItem(op, DB_MANIFEST_KEY, manifest) { _, err ->
                if (err != null) {
                    op.finish()
                    return@setItem callback(false, err)
                }
                CloudStorageHelper.setItem(op, DB_UPDATED_AT_KEY, ts.toString()) { _, _ ->
                    if (previous != null && previous.mode == "cloud" && previous.chunks > 0 && previous.syncId != syncId) {
                        removeChunks(op, "$DB_CHUNK_PREFIX${previous.syncId}_", previous.chunks)
                    } else {
                        op.finish()
                    }
                    callback(true, null)
                }
            }
            return
        }
        val start = idx * MAX_CHUNK_CHARS
        val end = minOf(start + MAX_CHUNK_CHARS, data.length)
        CloudStorageHelper.setItem(op, "$DB_CHUNK_PREFIX${syncId}_$idx", data.substring(start, end)) { _, err ->
            if (err != null) {
                removeChunks(op, "$DB_CHUNK_PREFIX${syncId}_", idx + 1)
                callback(false, err)
            } else {
                uploadDbChunks(op, data, syncId, idx + 1, numChunks, ts, delCount, editCount, size, previous, callback)
            }
        }
    }

    private fun removeChunks(op: CloudSettingsHelper.CloudOp, prefix: String, count: Int, offset: Int = 0) {
        if (offset >= count) {
            op.finish()
            return
        }
        val size = minOf(RESTORE_BATCH_SIZE, count - offset)
        val keys = Array(size) { prefix + (offset + it) }
        CloudStorageHelper.removeItems(op, keys) { _, _ -> removeChunks(op, prefix, count, offset + size) }
    }

    fun deleteCloudDatabase(session: CloudSettingsHelper.CloudSession, onDone: ((Boolean, String?) -> Unit)? = null) {
        val op = CloudSettingsHelper.CloudOp(session)
        CloudStorageHelper.getKeys(op) { keys, err ->
            if (err != null) {
                op.finish()
                onDone?.invoke(false, err)
                return@getKeys
            }
            val ours = keys?.filter { it.startsWith("tg_db_") }?.toTypedArray()
            if (ours.isNullOrEmpty()) {
                op.finish()
                onDone?.invoke(false, null)
                return@getKeys
            }
            CloudStorageHelper.removeItems(op, ours) { _, e ->
                op.finish()
                onDone?.invoke(e == null, e)
            }
        }
    }

    fun restoreDatabaseFromCloud(
        fragment: BaseFragment,
        session: CloudSettingsHelper.CloudSession,
        meta: DbCloudMeta,
        replace: Boolean,
        onDone: (Boolean, String?) -> Unit,
    ) {
        val activity = fragment.parentActivity ?: return
        val progress = AlertDialog(activity, AlertDialog.ALERT_TYPE_SPINNER, fragment.resourceProvider)
        progress.setCanCancel(false)
        progress.show()
        if ((meta.mode == "vault" || meta.mode == "saved") && !meta.tag.isNullOrEmpty()) {
            val account = session.account
            val mc = MessagesController.getInstance(account)
            val targetDid = if (meta.mode == "vault" && meta.dialogId != 0L) meta.dialogId else getVaultDialogId()
            val inputPeer = if (meta.mode == "vault" && targetDid != 0L) mc.getInputPeer(targetDid) else TLRPC.TL_inputPeerSelf()
            if (inputPeer == null) {
                runCatching { if (progress.isShowing) progress.dismiss() }
                onDone(false, "Vault channel not accessible — pick it again in Backup & reset")
                return
            }
            val where = if (meta.mode == "vault") getVaultTitle().ifEmpty { "vault channel" } else "Saved Messages"
            val tag = meta.tag

            val collected = LinkedHashMap<Int, TLRPC.Message>()

            fun startBatchRestore() {
                if (collected.isEmpty()) {
                    runCatching { if (progress.isShowing) progress.dismiss() }
                    onDone(false, "No backup files found in $where")
                    return
                }
                val targets = collected.values.sortedByDescending { it.date }
                var totalDel = 0
                var totalEd = 0
                var totalMedia = 0
                var totalSkipped = 0
                var importedFiles = 0
                var failedFiles = 0

                fun finishAll() {
                    runCatching { if (progress.isShowing) progress.dismiss() }
                    for (acc in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
                        if (UserConfig.getInstance(acc).isClientActivated) ArchiveCache.invalidateSlot(acc)
                    }
                    val parent = fragment.parentActivity
                    if (!fragment.isFinished && parent != null) {
                        val summary = buildString {
                            append("Backups scanned: ${targets.size} ($importedFiles restored")
                            if (failedFiles > 0) append(", $failedFiles failed")
                            append(")\n")
                            append(if (replace) "Mode: Replace + merge missing\n" else "Mode: Merge missing\n")
                            append("Deleted messages: $totalDel\n")
                            append("Edited messages: $totalEd")
                            if (totalMedia > 0) append("\nMedia files linked: $totalMedia")
                            if (totalSkipped > 0) append("\nAlready present / skipped: $totalSkipped")
                        }
                        BulletinFactory.of(fragment)
                            .createSimpleBulletin(R.raw.done, "Scanned ${targets.size} backup(s), restored ${totalDel + totalEd}")
                            .show()
                        AlertDialog.Builder(parent, fragment.resourceProvider)
                            .setTitle("Cloud Database Restored")
                            .setMessage(summary)
                            .setPositiveButton("OK", null)
                            .show()
                    }
                    onDone(importedFiles > 0, if (importedFiles > 0) null else "Failed to restore backups from $where")
                }

                fun processNext(idx: Int) {
                    if (idx >= targets.size) {
                        finishAll()
                        return
                    }
                    val target = targets[idx]
                    val doc = target.media?.document
                    if (doc == null) {
                        failedFiles++
                        processNext(idx + 1)
                        return
                    }
                    val useReplace = replace && importedFiles == 0
                    val importOne = { file: File ->
                        Utilities.globalQueue.postRunnable {
                            val outcome = runCatching { importTakeoutZip(account, file, useReplace) }
                            AndroidUtilities.runOnUIThread {
                                outcome.onSuccess { res ->
                                    importedFiles++
                                    totalDel += res.deleted
                                    totalEd += res.edited
                                    totalMedia += res.mediaLinked
                                    totalSkipped += res.skipped
                                }.onFailure {
                                    failedFiles++
                                }
                                processNext(idx + 1)
                            }
                        }
                    }

                    val loader = FileLoader.getInstance(account)
                    val existing = loader.getPathToAttach(doc, true)
                    if (existing != null && existing.isFile && existing.length() > 0) {
                        importOne(existing)
                    } else {
                        val fileName = FileLoader.getAttachFileName(doc)
                        val nc = NotificationCenter.getInstance(account)
                        val observer = object : NotificationCenter.NotificationCenterDelegate {
                            override fun didReceivedNotification(id: Int, acc: Int, vararg args: Any?) {
                                if (id == NotificationCenter.fileLoaded && args.isNotEmpty() && args[0] == fileName) {
                                    nc.removeObserver(this, NotificationCenter.fileLoaded)
                                    nc.removeObserver(this, NotificationCenter.fileLoadFailed)
                                    val path = args.getOrNull(1) as? File ?: loader.getPathToAttach(doc, true)
                                    if (path != null && path.isFile) {
                                        importOne(path)
                                    } else {
                                        failedFiles++
                                        processNext(idx + 1)
                                    }
                                } else if (id == NotificationCenter.fileLoadFailed && args.isNotEmpty() && args[0] == fileName) {
                                    nc.removeObserver(this, NotificationCenter.fileLoaded)
                                    nc.removeObserver(this, NotificationCenter.fileLoadFailed)
                                    failedFiles++
                                    processNext(idx + 1)
                                }
                            }
                        }
                        nc.addObserver(observer, NotificationCenter.fileLoaded)
                        nc.addObserver(observer, NotificationCenter.fileLoadFailed)
                        loader.loadFile(doc, target, FileLoader.PRIORITY_HIGH, 1)
                    }
                }

                processNext(0)
            }

            fun collectHistoryPage(offsetId: Int, page: Int) {
                if (page >= 10) {
                    startBatchRestore()
                    return
                }
                val histReq = TLRPC.TL_messages_getHistory().apply {
                    peer = inputPeer
                    limit = 100
                    offset_id = offsetId
                }
                ConnectionsManager.getInstance(account).sendRequest(histReq) { res, err ->
                    AndroidUtilities.runOnUIThread {
                        val msgs = (res as? TLRPC.messages_Messages)?.messages
                        if (err != null || msgs.isNullOrEmpty()) {
                            startBatchRestore()
                            return@runOnUIThread
                        }
                        for (m in msgs) {
                            val txt = m.message.orEmpty()
                            if (m.media?.document != null && (txt.contains("#telegator_db_sync") || txt.contains(tag) || m.id == meta.msgId)) {
                                collected[m.id] = m
                            }
                        }
                        val nextOffset = msgs.minOfOrNull { it.id } ?: 0
                        if (msgs.size < 100 || nextOffset <= 0 || nextOffset == offsetId) {
                            startBatchRestore()
                        } else {
                            collectHistoryPage(nextOffset, page + 1)
                        }
                    }
                }
            }

            // Scan all backup documents in the vault channel via search first, then history fallback if empty.
            fun searchAllPage(offsetId: Int, page: Int) {
                if (page >= 10) {
                    startBatchRestore()
                    return
                }
                val req = TLRPC.TL_messages_search().apply {
                    peer = inputPeer
                    q = "#telegator_db_sync"
                    filter = TLRPC.TL_inputMessagesFilterDocument()
                    limit = 100
                    offset_id = offsetId
                }
                ConnectionsManager.getInstance(account).sendRequest(req) { res, _ ->
                    AndroidUtilities.runOnUIThread {
                        val msgs = (res as? TLRPC.messages_Messages)?.messages
                        if (msgs.isNullOrEmpty()) {
                            if (collected.isEmpty()) collectHistoryPage(0, 0) else startBatchRestore()
                            return@runOnUIThread
                        }
                        for (m in msgs) {
                            if (m.media?.document != null) collected[m.id] = m
                        }
                        val nextOffset = msgs.minOfOrNull { it.id } ?: 0
                        if (msgs.size < 100 || nextOffset <= 0 || nextOffset == offsetId) {
                            startBatchRestore()
                        } else {
                            searchAllPage(nextOffset, page + 1)
                        }
                    }
                }
            }

            searchAllPage(0, 0)
            return
        }

        val op = CloudSettingsHelper.CloudOp(session)
        val sb = StringBuilder(minOf(meta.chunks, 16) * MAX_CHUNK_CHARS)
        fetchDbChunks(op, "$DB_CHUNK_PREFIX${meta.syncId}_", meta.chunks, 0, sb) { payload, err ->
            op.finish()
            if (payload == null) {
                runCatching { if (progress.isShowing) progress.dismiss() }
                onDone(false, err ?: "Failed to download database chunks")
                return@fetchDbChunks
            }
            val tmp = File(AndroidUtilities.getCacheDir(), "tg-cloud-db-${System.currentTimeMillis()}.t7g")
            Utilities.globalQueue.postRunnable {
                val ok = runCatching { tmp.writeBytes(Base64.decode(payload, Base64.DEFAULT)) }
                if (ok.isFailure) {
                    tmp.delete()
                    AndroidUtilities.runOnUIThread {
                        runCatching { if (progress.isShowing) progress.dismiss() }
                        onDone(false, ok.exceptionOrNull()?.message ?: "Decode failed")
                    }
                    return@postRunnable
                }
                AndroidUtilities.runOnUIThread {
                    importFileAsync(fragment, session.account, tmp, replace, progress, deleteAfter = true, onDone = onDone)
                }
            }
        }
    }

    private fun fetchDbChunks(
        op: CloudSettingsHelper.CloudOp,
        prefix: String,
        numChunks: Int,
        offset: Int,
        sb: StringBuilder,
        callback: (String?, String?) -> Unit,
    ) {
        if (offset >= numChunks) {
            callback(sb.toString(), null)
            return
        }
        val end = minOf(offset + RESTORE_BATCH_SIZE, numChunks)
        val keys = Array(end - offset) { prefix + (offset + it) }
        CloudStorageHelper.getItems(op, keys) { res, err ->
            if (err != null || res == null) {
                callback(null, err)
                return@getItems
            }
            for (i in offset until end) {
                val part = res[prefix + i] ?: return@getItems callback(null, "Missing chunk $i")
                sb.append(part)
            }
            fetchDbChunks(op, prefix, numChunks, end, sb, callback)
        }
    }

    // endregion

    // region Takeout export & Restore from File

    fun exportTakeout(fragment: BaseFragment) {
        val activity = fragment.parentActivity ?: return
        val progress = AlertDialog(activity, AlertDialog.ALERT_TYPE_SPINNER, fragment.resourceProvider)
        progress.setCanCancel(false)
        progress.show()
        Utilities.globalQueue.postRunnable {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val zipFile = File(AndroidUtilities.getCacheDir(), "telegator-takeout-$stamp.t7g")
            val outcome = runCatching { buildTakeoutZip(zipFile) }
            if (outcome.isFailure) zipFile.delete()
            AndroidUtilities.runOnUIThread {
                runCatching { if (progress.isShowing) progress.dismiss() }
                val parent = fragment.parentActivity ?: return@runOnUIThread
                if (fragment.isFinished) {
                    zipFile.delete()
                    return@runOnUIThread
                }
                outcome.onSuccess { (delCount, editCount) ->
                    fragment.showDialog(
                        AlertDialog.Builder(parent, fragment.resourceProvider)
                            .setTitle("Takeout Ready ($delCount deleted, $editCount edited)")
                            .setItems(arrayOf("Share Takeout (.zip)", "Save to Downloads")) { _, which ->
                                if (which == 0) {
                                    SharePicker.showShareSheet(fragment, zipFile, "application/zip")
                                } else if (StickerDownloadHelper.ensureStoragePermission(parent)) {
                                    MediaController.saveFile(zipFile.absolutePath, parent, 2, zipFile.name, "application/zip") {
                                        BulletinFactory.global()
                                            .createDownloadBulletin(BulletinFactory.FileType.UNKNOWN, 1, fragment.resourceProvider)
                                            .show()
                                    }
                                }
                            }
                            .create()
                    )
                }.onFailure { err ->
                    FileLog.e("TelegatorDbSyncHelper.exportTakeout", err)
                    BulletinFactory.of(fragment)
                        .createErrorBulletin("Takeout failed: ${err.message ?: err.javaClass.simpleName}")
                        .show()
                }
            }
        }
    }

    fun pickRestoreFile(fragment: BaseFragment) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            fragment.startActivityForResult(intent, REQUEST_RESTORE_FILE)
        } catch (e: Exception) {
            BulletinFactory.of(fragment).createErrorBulletin(e.message ?: "Cannot open picker").show()
        }
    }

    fun onActivityResult(fragment: BaseFragment, requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_RESTORE_FILE) return false
        if (resultCode != Activity.RESULT_OK) return true
        val uri = data?.data ?: return true
        handlePickedUri(fragment, uri)
        return true
    }

    fun handlePickedUri(fragment: BaseFragment, uri: Uri) {
        if (isTakeoutZip(uri)) {
            showRestoreModeDialog(fragment, uri)
        } else {
            val resolver = fragment.parentActivity?.contentResolver ?: return
            SettingsBackupHelper.startImport(fragment) { resolver.openInputStream(uri) }
        }
    }

    fun isTakeoutZip(uri: Uri): Boolean = runCatching {
        val cr = ApplicationLoader.applicationContext.contentResolver
        cr.openInputStream(uri)?.use { input ->
            val h = ByteArray(4)
            if (input.read(h) != 4 || h[0] != 0x50.toByte() || h[1] != 0x4b.toByte() || h[2] != 0x03.toByte() || h[3] != 0x04.toByte()) {
                return@runCatching false
            }
        } ?: return@runCatching false
        cr.openInputStream(uri)?.use { input ->
            ZipInputStream(input).use { zis ->
                var n = 0
                while (n++ < 64) {
                    val e = zis.nextEntry ?: break
                    val base = e.name.substringAfterLast('/')
                    if (!e.isDirectory && (base == ENTRY_META || base == ENTRY_ARCHIVE_DB || base == ENTRY_DELETED_JSONL || base == ENTRY_EDITED_JSONL)) {
                        return@runCatching true
                    }
                    zis.closeEntry()
                }
            }
        }
        false
    }.getOrDefault(false)

    private fun showRestoreModeDialog(fragment: BaseFragment, uri: Uri) {
        val activity = fragment.parentActivity ?: return
        fragment.showDialog(
            AlertDialog.Builder(activity, fragment.resourceProvider)
                .setTitle("Restore Database from File")
                .setMessage("Restores deleted messages, edit history, media links, contact custom emojis, and Keep-for-me records from a Telegator Takeout (.zip).")
                .setPositiveButton("Merge") { _, _ -> startRestoreFromUri(fragment, uri, replace = false) }
                .setNeutralButton("Replace") { _, _ -> startRestoreFromUri(fragment, uri, replace = true) }
                .setNegativeButton("Cancel", null)
                .create()
        )
    }

    private fun startRestoreFromUri(fragment: BaseFragment, uri: Uri, replace: Boolean) {
        val activity = fragment.parentActivity ?: return
        val progress = AlertDialog(activity, AlertDialog.ALERT_TYPE_SPINNER, fragment.resourceProvider)
        progress.setCanCancel(false)
        progress.show()
        val account = fragment.currentAccount
        Utilities.globalQueue.postRunnable {
            val staged = File(AndroidUtilities.getCacheDir(), "tg-takeout-in-${System.currentTimeMillis()}.zip")
            val copyRes = runCatching {
                val input = ApplicationLoader.applicationContext.contentResolver.openInputStream(uri)
                    ?: error("Cannot read selected file")
                input.use { src -> FileOutputStream(staged).use { dst -> src.copyTo(dst, 64 * 1024) } }
            }
            if (copyRes.isFailure) {
                staged.delete()
                AndroidUtilities.runOnUIThread {
                    runCatching { if (progress.isShowing) progress.dismiss() }
                    BulletinFactory.of(fragment).createErrorBulletin("Restore failed: ${copyRes.exceptionOrNull()?.message}").show()
                }
                return@postRunnable
            }
            AndroidUtilities.runOnUIThread {
                importFileAsync(fragment, account, staged, replace, progress, deleteAfter = true) { _, _ -> }
            }
        }
    }

    private fun importFileAsync(
        fragment: BaseFragment,
        account: Int,
        zipFile: File,
        replace: Boolean,
        progress: AlertDialog,
        deleteAfter: Boolean,
        onDone: (Boolean, String?) -> Unit,
    ) {
        Utilities.globalQueue.postRunnable {
            val outcome = runCatching { importTakeoutZip(account, zipFile, replace) }
            if (deleteAfter) zipFile.delete()
            AndroidUtilities.runOnUIThread {
                runCatching { if (progress.isShowing) progress.dismiss() }
                val parent = fragment.parentActivity
                outcome.onSuccess { res ->
                    // Refresh archive cache across active accounts immediately (no restart needed)
                    for (acc in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
                        if (UserConfig.getInstance(acc).isClientActivated) ArchiveCache.invalidateSlot(acc)
                    }
                    if (!fragment.isFinished && parent != null) {
                        val summary = buildString {
                            append(if (res.replaced) "Mode: Replace\n" else "Mode: Merge\n")
                            append("Deleted messages: ${res.deleted}\n")
                            append("Edited messages: ${res.edited}")
                            if (res.mediaLinked > 0) append("\nMedia files linked: ${res.mediaLinked}")
                            if (res.skipped > 0) append("\nSkipped rows: ${res.skipped}")
                            if (res.contactEmojis) append("\nContact custom emojis: restored")
                            if (res.keepForMe) append("\nKeep-for-me records: restored")
                        }
                        BulletinFactory.of(fragment)
                            .createSimpleBulletin(R.raw.done, "Restored ${res.deleted + res.edited} messages")
                            .show()
                        AlertDialog.Builder(parent, fragment.resourceProvider)
                            .setTitle("Database Restored")
                            .setMessage(summary)
                            .setPositiveButton("OK", null)
                            .show()
                    }
                    onDone(true, null)
                }.onFailure { err ->
                    val chain = generateSequence(err) { it.cause }
                        .joinToString(" -> ") { "${it.javaClass.simpleName}: ${it.message ?: "no message"}" }
                    val root = generateSequence(err) { it.cause }.last()
                    FileLog.e("TelegatorDbSyncHelper.restore failed: $chain", root)
                    if (!fragment.isFinished) {
                        BulletinFactory.of(fragment)
                            .createErrorBulletin("Restore failed: ${root.javaClass.simpleName}: ${root.message ?: "unknown"}")
                            .show()
                    }
                    onDone(false, root.message ?: root.javaClass.simpleName)
                }
            }
        }
    }

    private fun buildTakeoutZip(outZip: File, mediaOptions: SyncMediaOptions? = null): Pair<Int, Int> {
        val snap = File(AndroidUtilities.getCacheDir(), "tg-arch-snap-${System.currentTimeMillis()}.db")
        var delCount = 0
        var editCount = 0
        val accounts = HashSet<Long>()
        try {
            if (ArchiveDatabase.exists()) {
                ArchiveDatabase.use { db ->
                    runCatching { db.exec("PRAGMA wal_checkpoint(FULL)") }
                    val dstPath = snap.absolutePath.replace("'", "''")
                    db.exec("VACUUM INTO '$dstPath'")
                    delCount = db.executeInt("SELECT COUNT(*) FROM entiny_deleted") ?: 0
                    editCount = db.executeInt("SELECT COUNT(*) FROM entiny_edits") ?: 0
                    db.queryFinalized("SELECT DISTINCT user_id FROM entiny_deleted UNION SELECT DISTINCT user_id FROM entiny_edits").useCursor { c ->
                        while (c.next()) accounts.add(c.longValue(0))
                    }
                }
                if (mediaOptions != null && !mediaOptions.allIncluded && snap.isFile) {
                    runCatching {
                        val sdb = android.database.sqlite.SQLiteDatabase.openDatabase(
                            snap.absolutePath, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE
                        )
                        try {
                            if (mediaOptions.selectedCount == 0) {
                                sdb.execSQL("DELETE FROM entiny_files")
                            } else {
                                val keepPatterns = ArrayList<String>()
                                if (mediaOptions.photos) keepPatterns.add("(key LIKE '%.jpg' OR key LIKE '%.jpeg' OR key LIKE '%.png' OR key LIKE '%.webp')")
                                if (mediaOptions.videos) keepPatterns.add("(key LIKE '%.mp4' OR key LIKE '%.mov' OR key LIKE '%.mkv')")
                                if (mediaOptions.gifs) keepPatterns.add("(key LIKE '%gif%')")
                                if (mediaOptions.voices) keepPatterns.add("(key LIKE '%.ogg' OR key LIKE '%.oga' OR key LIKE '%.opus')")
                                if (mediaOptions.stickers) keepPatterns.add("(key LIKE '%.tgs' OR key LIKE '%.webp' OR key LIKE '%.webm')")
                                if (!mediaOptions.files && keepPatterns.isNotEmpty()) {
                                    sdb.execSQL("DELETE FROM entiny_files WHERE NOT (${keepPatterns.joinToString(" OR ")})")
                                }
                            }
                            sdb.execSQL("VACUUM")
                        } finally {
                            sdb.close()
                        }
                    }
                }
            }
            ZipOutputStream(FileOutputStream(outZip)).apply { setLevel(Deflater.BEST_COMPRESSION) }.use { zos ->
                if (snap.isFile && snap.length() > 0) {
                    zos.putNextEntry(ZipEntry(ENTRY_ARCHIVE_DB))
                    FileInputStream(snap).use { it.copyTo(zos, 64 * 1024) }
                    zos.closeEntry()
                }
                val emojis = ContactCustomEmoji.exportJson().toString().toByteArray(Charsets.UTF_8)
                zos.putNextEntry(ZipEntry(ENTRY_EMOJIS))
                zos.write(emojis)
                zos.closeEntry()

                val kfm = KeepForMeHelper.exportJson().toString().toByteArray(Charsets.UTF_8)
                zos.putNextEntry(ZipEntry(ENTRY_KEEP_FOR_ME))
                zos.write(kfm)
                zos.closeEntry()

                val meta = JSONObject()
                    .put("format", TAKEOUT_FORMAT)
                    .put("kind", "sqlite")
                    .put("created_at", System.currentTimeMillis() / 1000L)
                    .put("deleted", delCount)
                    .put("edited", editCount)
                    .put("accounts", JSONArray(accounts.sorted()))
                    .toString(2)
                    .toByteArray(Charsets.UTF_8)
                zos.putNextEntry(ZipEntry(ENTRY_META))
                zos.write(meta)
                zos.closeEntry()
            }
        } finally {
            snap.delete()
        }
        return delCount to editCount
    }

    internal fun importTakeoutZip(account: Int, zipFile: File, replace: Boolean): RestoreResult {
        val workDir = File(AndroidUtilities.getCacheDir(), "tg-takeout-ex-${System.currentTimeMillis()}").apply { mkdirs() }
        var hasArchiveDb = false
        var hasDelJsonl = false
        var hasEditJsonl = false
        var emojisRestored = false
        var kfmRestored = false
        try {
            ZipInputStream(FileInputStream(zipFile)).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    val base = e.name.substringAfterLast('/')
                    if (!e.isDirectory && !base.contains("..")) {
                        when (base) {
                            ENTRY_ARCHIVE_DB -> {
                                FileOutputStream(File(workDir, ENTRY_ARCHIVE_DB)).use { zis.copyTo(it, 64 * 1024) }
                                hasArchiveDb = true
                            }
                            ENTRY_DELETED_JSONL -> {
                                FileOutputStream(File(workDir, ENTRY_DELETED_JSONL)).use { zis.copyTo(it, 64 * 1024) }
                                hasDelJsonl = true
                            }
                            ENTRY_EDITED_JSONL -> {
                                FileOutputStream(File(workDir, ENTRY_EDITED_JSONL)).use { zis.copyTo(it, 64 * 1024) }
                                hasEditJsonl = true
                            }
                            ENTRY_EMOJIS -> {
                                runCatching {
                                    ContactCustomEmoji.importJson(JSONObject(zis.readBytes().toString(Charsets.UTF_8)))
                                    emojisRestored = true
                                }
                            }
                            ENTRY_KEEP_FOR_ME -> {
                                runCatching {
                                    KeepForMeHelper.importJson(JSONArray(zis.readBytes().toString(Charsets.UTF_8)))
                                    kfmRestored = true
                                }
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
            return when {
                hasArchiveDb -> importNativeArchiveDb(account, File(workDir, ENTRY_ARCHIVE_DB), replace, emojisRestored, kfmRestored)
                hasDelJsonl || hasEditJsonl -> importJsonlTakeout(
                    account,
                    File(workDir, ENTRY_DELETED_JSONL).takeIf { hasDelJsonl },
                    File(workDir, ENTRY_EDITED_JSONL).takeIf { hasEditJsonl },
                    replace, emojisRestored, kfmRestored,
                )
                else -> error("Invalid Takeout file (missing archive.db or deleted.jsonl)")
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun importNativeArchiveDb(
        account: Int,
        srcDbFile: File,
        replace: Boolean,
        emojisRestored: Boolean,
        kfmRestored: Boolean,
    ): RestoreResult {
        var delCount = 0
        var editCount = 0
        val currentUserId = UserConfig.getInstance(account).clientUserId
        val activeUserIds = (0 until UserConfig.MAX_ACCOUNT_COUNT)
            .filter { UserConfig.getInstance(it).isClientActivated }
            .map { UserConfig.getInstance(it).clientUserId }
            .toHashSet()

        ArchiveDatabase.use { dst ->
            val escaped = srcDbFile.absolutePath.replace("'", "''")
            dst.exec("ATTACH DATABASE '$escaped' AS takeout")
            try {
                if (replace) {
                    dst.exec("DELETE FROM entiny_deleted")
                    dst.exec("DELETE FROM entiny_edits")
                }
                if (dst.executeInt("SELECT 1 FROM takeout.sqlite_master WHERE type='table' AND name='entiny_files'") != null) {
                    dst.exec("INSERT OR IGNORE INTO entiny_files SELECT * FROM takeout.entiny_files")
                }
                if (dst.executeInt("SELECT 1 FROM takeout.sqlite_master WHERE type='table' AND name='entiny_deleted'") != null) {
                    val srcUsers = ArrayList<Long>()
                    dst.queryFinalized("SELECT DISTINCT user_id FROM takeout.entiny_deleted").useCursor { c ->
                        while (c.next()) srcUsers.add(c.longValue(0))
                    }
                    for (uid in srcUsers) {
                        val targetUid = if (uid in activeUserIds || currentUserId == 0L) uid else currentUserId
                        dst.exec(
                            "INSERT OR REPLACE INTO entiny_deleted(user_id, dialog_id, msg_id, from_id, date, deleted_at, text, file_key, message) " +
                                "SELECT $targetUid, dialog_id, msg_id, from_id, date, deleted_at, text, file_key, message FROM takeout.entiny_deleted WHERE user_id = ?",
                            uid,
                        )
                    }
                    delCount = dst.executeInt("SELECT COUNT(*) FROM takeout.entiny_deleted") ?: 0
                }
                if (dst.executeInt("SELECT 1 FROM takeout.sqlite_master WHERE type='table' AND name='entiny_edits'") != null) {
                    val srcUsers = ArrayList<Long>()
                    dst.queryFinalized("SELECT DISTINCT user_id FROM takeout.entiny_edits").useCursor { c ->
                        while (c.next()) srcUsers.add(c.longValue(0))
                    }
                    for (uid in srcUsers) {
                        val targetUid = if (uid in activeUserIds || currentUserId == 0L) uid else currentUserId
                        dst.exec(
                            "INSERT INTO entiny_edits(user_id, dialog_id, msg_id, from_id, date, archived_at, text, entities, media, file_key) " +
                                "SELECT $targetUid, dialog_id, msg_id, from_id, date, archived_at, text, entities, media, file_key FROM takeout.entiny_edits WHERE user_id = ?",
                            uid,
                        )
                    }
                    editCount = dst.executeInt("SELECT COUNT(*) FROM takeout.entiny_edits") ?: 0
                }
            } finally {
                runCatching { dst.exec("DETACH DATABASE takeout") }
            }
        }
        return RestoreResult(delCount, editCount, 0, 0, emojisRestored, kfmRestored, replace)
    }

    // endregion

    // region JSONL Takeout importer (exact native TLRPC reconstruction per account)

    private class PendingDel(
        val targetUid: Long,
        val dialogId: Long,
        val msgId: Int,
        val fromId: Long,
        val text: String,
        val date: Int,
        val deletedAt: Int,
        val resolvedPath: String?,
        val msg: TLRPC.TL_message,
    )

    private class PendingEdit(
        val targetUid: Long,
        val dialogId: Long,
        val msgId: Int,
        val fromId: Long,
        val date: Int,
        val archivedAt: Int,
        val text: String,
        val entitiesWrapper: TLRPC.TL_textWithEntities?,
        val media: TLRPC.MessageMedia?,
        val resolvedPath: String?,
    )

    private fun importJsonlTakeout(
        account: Int,
        deletedFile: File?,
        editedFile: File?,
        replace: Boolean,
        emojisRestored: Boolean,
        kfmRestored: Boolean,
    ): RestoreResult {
        val mc = MessagesController.getInstance(account)
        val currentUserId = UserConfig.getInstance(account).clientUserId
        val activeUserIds = (0 until UserConfig.MAX_ACCOUNT_COUNT)
            .filter { UserConfig.getInstance(it).isClientActivated }
            .map { UserConfig.getInstance(it).clientUserId }
            .toHashSet()
        val nowSec = (System.currentTimeMillis() / 1000L).toInt()

        var delCount = 0
        var editCount = 0
        var mediaLinked = 0
        var skipped = 0
        var cleared = false

        fun targetUidOf(rawUid: Long): Long = if (rawUid != 0L && rawUid in activeUserIds) rawUid else currentUserId

        fun flushDeleted(batch: MutableList<PendingDel>) {
            if (batch.isEmpty() && !(replace && !cleared)) return
            val snap = ArrayList(batch)
            batch.clear()
            ArchiveDatabase.write(account) { archive ->
                val dst = archive.db
                if (replace && !cleared) {
                    dst.exec("DELETE FROM entiny_deleted")
                    dst.exec("DELETE FROM entiny_edits")
                    cleared = true
                }
                for (item in snap) {
                    var fileKey: String? = null
                    if (item.resolvedPath != null && registerLegacyFile(archive, item.resolvedPath, item.deletedAt.toLong())) {
                        fileKey = item.resolvedPath
                        mediaLinked++
                    }
                    val targetArchive = Archive(archive.account, item.targetUid, dst)
                    ArchiveStore.saveDeletedMessage(
                        targetArchive, item.dialogId, item.msgId, item.fromId,
                        item.text, item.date, item.deletedAt, fileKey, item.msg,
                    )
                    delCount++
                }
            }
        }

        fun flushEdited(batch: MutableList<PendingEdit>) {
            if (batch.isEmpty() && !(replace && !cleared)) return
            val snap = ArrayList(batch)
            batch.clear()
            ArchiveDatabase.write(account) { archive ->
                val dst = archive.db
                if (replace && !cleared) {
                    dst.exec("DELETE FROM entiny_deleted")
                    dst.exec("DELETE FROM entiny_edits")
                    cleared = true
                }
                for (item in snap) {
                    var fileKey: String? = null
                    if (item.resolvedPath != null && registerLegacyFile(archive, item.resolvedPath, item.archivedAt.toLong())) {
                        fileKey = item.resolvedPath
                        mediaLinked++
                    }
                    val stmt = dst.executeFast(
                        "INSERT INTO entiny_edits(user_id, dialog_id, msg_id, from_id, date, archived_at, text, entities, media, file_key) " +
                            "VALUES(${item.targetUid}, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    )
                    try {
                        stmt.bindLong(1, item.dialogId)
                        stmt.bindInteger(2, item.msgId)
                        stmt.bindLong(3, item.fromId)
                        stmt.bindInteger(4, item.date)
                        stmt.bindLong(5, item.archivedAt.toLong())
                        stmt.bindString(6, item.text)
                        if (item.entitiesWrapper == null) stmt.bindNull(7) else stmt.bindTlObject(7, item.entitiesWrapper)
                        if (item.media == null) stmt.bindNull(8) else stmt.bindTlObject(8, item.media)
                        if (fileKey == null) stmt.bindNull(9) else stmt.bindString(9, fileKey)
                        stmt.step()
                    } finally {
                        stmt.dispose()
                    }
                    editCount++
                }
            }
        }

        val delBatch = ArrayList<PendingDel>(200)
        deletedFile?.let { file ->
            BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    if (line.isBlank()) continue
                    try {
                        val o = JSONObject(line)
                        val did = o.optLong("d", 0L)
                        val mid = o.optInt("m", 0)
                        if (did == 0L || mid == 0) continue
                        val uid = targetUidOf(o.optLong("u", 0L))
                        val fromId = o.optLong("f", 0L)
                        val date = o.optInt("dt", nowSec)
                        val delAt = o.optInt("da", date)
                        val flags = o.optInt("fl", 0)
                        val docType = o.optInt("typ", 0)
                        val mime = o.optString("mime", "").takeIf { it.isNotEmpty() }
                        val rawPath = o.optString("mp", "").takeIf { it.isNotEmpty() }
                        val (builtMedia, resolvedPath) = buildMedia(
                            docType, decodeB64(o, "doc"), decodeB64(o, "th"), decodeB64(o, "at"), mime, rawPath, date
                        )
                        val placeholder = if (builtMedia == null && docType != 0) buildPlaceholderMedia(docType, mime, rawPath, date) else null
                        val mediaObj = builtMedia ?: placeholder
                        val text = o.optString("t", "")
                        val finalText = if (text.isBlank() && mediaObj == null && docType != 0) mediaFallbackLabel(docType, mime, rawPath) else text
                        val msg = TLRPC.TL_message().apply {
                            id = mid
                            realId = mid
                            dialog_id = did
                            grouped_id = o.optLong("g", 0L)
                            peer_id = peerFromId(mc, o.optLong("p", did))
                            from_id = peerFromId(mc, if (fromId != 0L) fromId else did)
                            this.date = date
                            edit_date = o.optInt("ed", 0)
                            unread = (flags and 1) != 0
                            out = (flags and 2) != 0 || (fromId == uid && uid != 0L)
                            mentioned = (flags and 16) != 0
                            media_unread = (flags and 32) != 0
                            silent = (flags and LiteMode.FLAG_ANIMATED_EMOJI_REACTIONS_NOT_PREMIUM) != 0
                            post = (flags and 16384) != 0
                            from_scheduled = (flags and 262144) != 0
                            legacy = (flags and 524288) != 0
                            edit_hide = (flags and 2097152) != 0
                            pinned = (flags and 16777216) != 0
                            views = o.optInt("v", 0)
                            forwards = o.optInt("fw", 0)
                            message = finalText
                            entities = deserializeMultiple(decodeB64(o, "ent")) { d ->
                                TLRPC.MessageEntity.TLdeserialize(d, d.readInt32(false), false)
                            }
                            o.optJSONObject("fwd")?.let { fo ->
                                val ff = fo.optLong("id", 0L)
                                val fn = fo.optString("n", "").takeIf { it.isNotEmpty() }
                                if (ff != 0L || fn != null) {
                                    fwd_from = TLRPC.TL_messageFwdHeader().apply {
                                        if (ff != 0L) from_id = mc.getPeer(ff)
                                        from_name = fn
                                        this.date = fo.optInt("dt", 0)
                                        post_author = fo.optString("a", "").takeIf { it.isNotEmpty() }
                                    }
                                }
                            }
                            o.optJSONObject("rep")?.let { ro ->
                                val rm = ro.optInt("id", 0)
                                if (rm != 0) {
                                    val rp = ro.optLong("p", 0L)
                                    reply_to = TLRPC.TL_messageReplyHeader().apply {
                                        reply_to_msg_id = rm
                                        if (rp != 0L) reply_to_peer_id = mc.getPeer(rp)
                                        reply_to_top_id = ro.optInt("top", 0)
                                        forum_topic = ro.optInt("ft", 0) != 0
                                        quote = ro.optInt("q", 0) != 0
                                        quote_text = ro.optString("qt", "").takeIf { it.isNotEmpty() }
                                        quote_entities = deserializeMultiple(decodeB64(ro, "qe")) { d ->
                                            TLRPC.MessageEntity.TLdeserialize(d, d.readInt32(false), false)
                                        }
                                        reply_from = deserializeOne(decodeB64(ro, "rf")) { d ->
                                            TLRPC.MessageFwdHeader.TLdeserialize(d, d.readInt32(false), false)
                                        }
                                    }
                                }
                            }
                            reply_markup = deserializeOne(decodeB64(o, "mk")) { d ->
                                TLRPC.ReplyMarkup.TLdeserialize(d, d.readInt32(false), false)
                            }
                            if (mediaObj != null) media = mediaObj
                            if (resolvedPath != null) attachPath = resolvedPath
                        }
                        if (prepareMessageForArchive(msg) < 0) {
                            skipped++
                            continue
                        }
                        delBatch.add(PendingDel(uid, did, mid, fromId, finalText, date, delAt, resolvedPath, msg))
                        if (delBatch.size >= 200) flushDeleted(delBatch)
                    } catch (e: Exception) {
                        skipped++
                    }
                }
            }
            flushDeleted(delBatch)
        }

        val editBatch = ArrayList<PendingEdit>(200)
        editedFile?.let { file ->
            BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    if (line.isBlank()) continue
                    try {
                        val o = JSONObject(line)
                        val did = o.optLong("d", 0L)
                        val mid = o.optInt("m", 0)
                        if (did == 0L || mid == 0) continue
                        val uid = targetUidOf(o.optLong("u", 0L))
                        val fromId = o.optLong("f", 0L)
                        val date = o.optInt("dt", nowSec)
                        val archAt = o.optInt("ar", date)
                        val docType = o.optInt("typ", 0)
                        val mime = o.optString("mime", "").takeIf { it.isNotEmpty() }
                        val rawPath = o.optString("mp", "").takeIf { it.isNotEmpty() }
                        val (builtMedia, resolvedPath) = buildMedia(
                            docType, decodeB64(o, "doc"), decodeB64(o, "th"), decodeB64(o, "at"), mime, rawPath, date
                        )
                        val placeholder = if (builtMedia == null && docType != 0) buildPlaceholderMedia(docType, mime, rawPath, date) else null
                        val mediaObj = builtMedia ?: placeholder
                        val text = o.optString("t", "")
                        val finalText = if (text.isBlank() && mediaObj == null && docType != 0) mediaFallbackLabel(docType, mime, rawPath) else text
                        val entities = deserializeMultiple(decodeB64(o, "ent")) { d ->
                            TLRPC.MessageEntity.TLdeserialize(d, d.readInt32(false), false)
                        }
                        val entitiesWrapper = if (entities.isEmpty()) null else TLRPC.TL_textWithEntities().apply {
                            this.text = finalText
                            this.entities = entities
                        }.takeIf(::canSerialize)
                        editBatch.add(PendingEdit(uid, did, mid, fromId, date, archAt, finalText, entitiesWrapper, mediaObj, resolvedPath))
                        if (editBatch.size >= 200) flushEdited(editBatch)
                    } catch (e: Exception) {
                        skipped++
                    }
                }
            }
            flushEdited(editBatch)
        }

        if (replace && !cleared) flushDeleted(delBatch)
        return RestoreResult(delCount, editCount, mediaLinked, skipped, emojisRestored, kfmRestored, replace)
    }

    // endregion

    // region TL helpers

    private fun decodeB64(o: JSONObject, key: String): ByteArray? {
        val s = o.optString(key, "")
        return if (s.isEmpty()) null else runCatching { Base64.decode(s, Base64.DEFAULT) }.getOrNull()
    }

    // Tiny valid stripped JPEG thumbnail (soft blurred neutral placeholder)
    private val BLURRED_STRIPPED_THUMB = byteArrayOf(
        0x01, 0x08, 0x08, 0x38.toByte(), 0x20.toByte(), 0x16.toByte(), 0x20.toByte(), 0x16.toByte(),
        0x20.toByte(), 0x16.toByte(), 0x3f.toByte(), 0x00.toByte(),
    )

    private fun buildPlaceholderMedia(docType: Int, mime: String?, mediaPath: String?, msgDate: Int): TLRPC.MessageMedia? {
        val ml = mime.orEmpty().lowercase(Locale.US)
        val pathLower = mediaPath.orEmpty().lowercase(Locale.US)
        return when {
            docType == DOC_PHOTO -> TLRPC.TL_messageMediaPhoto().apply {
                flags = 1
                photo = TLRPC.TL_photo().apply {
                    file_reference = ByteArray(0)
                    date = msgDate
                    sizes.add(TLRPC.TL_photoStrippedSize().apply {
                        type = "i"
                        bytes = BLURRED_STRIPPED_THUMB.copyOf()
                        w = 320
                        h = 240
                    })
                }
            }
            docType == DOC_FILE && (ml.contains("ogg") || pathLower.endsWith(".ogg") || pathLower.endsWith(".oga")) -> {
                TLRPC.TL_messageMediaDocument().apply {
                    flags = 1
                    document = TLRPC.TL_document().apply {
                        file_reference = ByteArray(0)
                        date = msgDate
                        size = 0L
                        mime_type = "audio/ogg"
                        attributes.add(TLRPC.TL_documentAttributeAudio().apply {
                            voice = true
                            duration = 0.0
                            waveform = ByteArray(0)
                            flags = 1024
                        })
                    }
                }
            }
            docType == DOC_FILE && (ml.startsWith("video/") || pathLower.contains("animation.gif")) -> {
                val isGif = pathLower.contains("animation.gif")
                TLRPC.TL_messageMediaDocument().apply {
                    flags = 1
                    document = TLRPC.TL_document().apply {
                        file_reference = ByteArray(0)
                        date = msgDate
                        size = 0L
                        mime_type = if (mime.isNullOrEmpty()) "video/mp4" else mime
                        thumbs.add(TLRPC.TL_photoStrippedSize().apply {
                            type = "i"
                            bytes = BLURRED_STRIPPED_THUMB.copyOf()
                            w = 320
                            h = 240
                        })
                        flags = 1
                        attributes.add(TLRPC.TL_documentAttributeVideo().apply {
                            duration = 0.0
                            w = 320
                            h = 240
                            supports_streaming = false
                        })
                        if (isGif) {
                            attributes.add(TLRPC.TL_documentAttributeAnimated())
                        }
                    }
                }
            }
            else -> null
        }
    }

    private fun mediaFallbackLabel(docType: Int, mime: String?, mediaPath: String?): String {
        val rawBase = mediaPath?.substringAfterLast('/')?.let {
            it.replace(Regex("@[A-Za-z0-9]+(?=\\.[^.]+$|$)"), "").replace(Regex("#\\d+x\\d+"), "")
        }.orEmpty()
        val nice = rawBase.takeIf { it.isNotEmpty() && !it.matches(Regex("^-?\\d+(_\\d+)?\\.(jpg|jpeg|png|webp)$", RegexOption.IGNORE_CASE)) && it != "animation.gif.mp4" }
        val ml = mime.orEmpty().lowercase(Locale.US)
        return when (docType) {
            DOC_PHOTO -> "[Photo]"
            DOC_STICKER -> "[Sticker]"
            DOC_WEBPAGE -> "[Web page]"
            DOC_STORY -> "[Story]"
            DOC_FILE -> when {
                ml.contains("ogg") || nice?.endsWith(".ogg", true) == true -> "[Voice message]"
                ml.startsWith("audio/") || nice?.endsWith(".mp3", true) == true -> if (nice != null) "[Audio: $nice]" else "[Audio]"
                mediaPath?.contains("animation.gif", true) == true -> "[GIF]"
                ml.startsWith("video/") -> if (nice != null) "[Video: $nice]" else "[Video]"
                nice != null -> "[File: $nice]"
                else -> "[File]"
            }
            else -> ""
        }
    }

    private fun registerLegacyFile(archive: Archive, path: String, timestamp: Long): Boolean {
        val f = File(path)
        if (!f.isFile || f.length() <= 0) return false
        archive.db.exec(
            "INSERT OR IGNORE INTO entiny_files(key, path, source, size, state, attempts, used_at) VALUES(?, ?, NULL, ?, ?, 0, ?)",
            path, path, f.length(), ArchiveFiles.LEGACY, timestamp,
        )
        return true
    }

    private fun peerFromId(mc: MessagesController, id: Long): TLRPC.Peer =
        if (id != 0L) (mc.getPeer(id) ?: TLRPC.TL_peerUser().apply { user_id = id }) else TLRPC.TL_peerUser()

    private fun <T : TLObject> deserializeOne(bytes: ByteArray?, reader: (NativeByteBuffer) -> T?): T? {
        if (bytes == null || bytes.isEmpty()) return null
        var data: NativeByteBuffer? = null
        return try {
            data = NativeByteBuffer(bytes.size)
            data.buffer.put(bytes)
            data.rewind()
            reader(data)
        } catch (e: Exception) {
            null
        } finally {
            data?.reuse()
        }
    }

    private fun <T : TLObject> deserializeMultiple(bytes: ByteArray?, reader: (NativeByteBuffer) -> T?): ArrayList<T> {
        val list = ArrayList<T>()
        if (bytes == null || bytes.isEmpty()) return list
        var data: NativeByteBuffer? = null
        try {
            data = NativeByteBuffer(bytes.size)
            data.buffer.put(bytes)
            data.rewind()
            while (data.buffer.hasRemaining()) {
                val item = reader(data) ?: break
                list.add(item)
            }
        } catch (_: Exception) {
        } finally {
            data?.reuse()
        }
        return list
    }

    private fun canSerialize(obj: TLObject): Boolean = runCatching {
        val size = obj.objectSize
        if (size <= 0) return false
        val data = NativeByteBuffer(size)
        try {
            obj.serializeToStream(data)
            true
        } finally {
            data.reuse()
        }
    }.getOrDefault(false)

    private fun sanitizePhoto(photo: TLRPC.Photo?) {
        if (photo == null) return
        if (photo.file_reference == null) photo.file_reference = ByteArray(0)
        if (photo.sizes == null) photo.sizes = ArrayList()
        if (photo is TLRPC.TL_photo) {
            var f = 0
            if (photo.has_stickers) f = f or 1
            if (!photo.video_sizes.isNullOrEmpty()) f = f or 2
            photo.flags = f
        }
    }

    private fun sanitizeDocument(doc: TLRPC.Document?) {
        if (doc == null) return
        if (doc.file_reference == null) doc.file_reference = ByteArray(0)
        if (doc.mime_type == null) doc.mime_type = "application/octet-stream"
        if (doc.attributes == null) doc.attributes = ArrayList()
        if (doc is TLRPC.TL_document) {
            var f = 0
            if (!doc.thumbs.isNullOrEmpty()) f = f or 1
            if (!doc.video_thumbs.isNullOrEmpty()) f = f or 2
            doc.flags = f
        }
    }

    private fun sanitizeFwdHeader(fwd: TLRPC.MessageFwdHeader?): TLRPC.MessageFwdHeader? {
        if (fwd == null) return null
        if (fwd is TLRPC.TL_messageFwdHeader) {
            var f = 0
            if (fwd.from_id != null) f = f or 1
            if (fwd.channel_post != 0) f = f or 4
            if (fwd.post_author != null) f = f or 8
            if (fwd.saved_from_peer != null) f = f or 16
            if (fwd.from_name != null) f = f or 32
            if (fwd.psa_type != null) f = f or 64
            if (fwd.imported) f = f or 128
            if (fwd.saved_from_id != null) f = f or 256
            if (fwd.saved_from_name != null) f = f or 512
            if (fwd.saved_date != 0) f = f or 1024
            if (fwd.saved_out) f = f or 2048
            fwd.flags = f
        }
        return fwd.takeIf(::canSerialize)
    }

    private fun sanitizeReplyHeader(reply: TLRPC.MessageReplyHeader?): TLRPC.MessageReplyHeader? {
        if (reply == null) return null
        if (reply is TLRPC.TL_messageReplyHeader) {
            reply.reply_from = sanitizeFwdHeader(reply.reply_from)
            reply.reply_media = sanitizeMedia(reply.reply_media)
            var f = 0
            if (reply.reply_to_peer_id != null) f = f or 1
            if (reply.reply_to_top_id != 0) f = f or 2
            if (reply.reply_to_scheduled) f = f or 4
            if (reply.forum_topic) f = f or 8
            if (reply.reply_to_msg_id != 0) f = f or 16
            if (reply.reply_from != null) f = f or 32
            if (reply.quote_text != null) f = f or 64
            if (!reply.quote_entities.isNullOrEmpty()) f = f or 128
            if (reply.reply_media != null) f = f or 256
            if (reply.quote) f = f or 512
            if (reply.quote_offset != 0) f = f or 1024
            if (reply.todo_item_id != 0) f = f or 2048
            if (reply.poll_option != null) f = f or 4096
            if (reply.reply_to_ephemeral) f = f or 8192
            if (reply.quote_rich != null) f = f or 16384
            reply.flags = f
        }
        return reply.takeIf(::canSerialize)
    }

    private fun sanitizeMedia(media: TLRPC.MessageMedia?): TLRPC.MessageMedia? {
        if (media == null) return null
        when (media) {
            is TLRPC.TL_messageMediaPhoto -> {
                if (media.photo == null) return null
                sanitizePhoto(media.photo)
                sanitizeDocument(media.document)
                var f = 1
                if (media.ttl_seconds != 0) f = f or 4
                if (media.spoiler) f = f or 8
                if (media.live_photo && media.document != null) f = f or 16 else media.live_photo = false
                media.flags = f
            }
            is TLRPC.TL_messageMediaDocument -> {
                if (media.document == null && media.ttl_seconds == 0) return null
                sanitizeDocument(media.document)
                media.alt_documents?.forEach(::sanitizeDocument)
                sanitizePhoto(media.video_cover)
                var f = 0
                if (media.document != null) f = f or 1
                if (media.ttl_seconds != 0) f = f or 4
                if (media.nopremium) f = f or 8
                if (media.spoiler) f = f or 16
                if (!media.alt_documents.isNullOrEmpty()) f = f or 32
                if (media.video) f = f or 64
                if (media.round) f = f or 128
                if (media.voice) f = f or 256
                if (media.video_cover != null) f = f or 512
                if (media.video_timestamp != 0) f = f or 1024
                if (media.live_photo) f = f or 2048
                if (media.webpage != null) f = f or 4096
                media.flags = f
            }
            is TLRPC.TL_messageMediaWebPage -> {
                if (media.webpage == null) return null
                sanitizePhoto(media.webpage.photo)
                sanitizeDocument(media.webpage.document)
            }
            is TLRPC.TL_messageMediaStory -> {
                if (media.peer == null) return null
                var f = 0
                if (media.storyItem != null) {
                    media.storyItem.media = sanitizeMedia(media.storyItem.media)
                    f = f or 1
                }
                if (media.via_mention) f = f or 2
                media.flags = f
            }
        }
        return media.takeIf(::canSerialize)
    }

    private fun syncMessageFlags(msg: TLRPC.TL_message) {
        if (msg.message == null) msg.message = ""
        if (msg.peer_id == null) msg.peer_id = TLRPC.TL_peerUser()
        if (msg.entities == null) msg.entities = ArrayList()
        msg.fwd_from = sanitizeFwdHeader(msg.fwd_from)
        msg.reply_to = sanitizeReplyHeader(msg.reply_to)
        msg.media = sanitizeMedia(msg.media)
        if (msg.reply_markup != null && !canSerialize(msg.reply_markup)) msg.reply_markup = null

        var f = 0
        if (msg.out) f = f or (1 shl 1)
        if (msg.fwd_from != null) f = f or (1 shl 2)
        if (msg.reply_to != null) f = f or (1 shl 3)
        if (msg.mentioned) f = f or (1 shl 4)
        if (msg.media_unread) f = f or (1 shl 5)
        if (msg.reply_markup != null) f = f or (1 shl 6)
        if (msg.entities.isNotEmpty()) f = f or (1 shl 7)
        if (msg.from_id != null) f = f or (1 shl 8)
        if (msg.media != null) f = f or (1 shl 9)
        if (msg.views != 0 || msg.forwards != 0) f = f or (1 shl 10)
        if (msg.silent) f = f or (1 shl 13)
        if (msg.post) f = f or (1 shl 14)
        if (msg.edit_date != 0) f = f or (1 shl 15)
        if (msg.post_author != null) f = f or (1 shl 16)
        if (msg.grouped_id != 0L) f = f or (1 shl 17)
        if (msg.from_scheduled) f = f or (1 shl 18)
        if (msg.legacy) f = f or (1 shl 19)
        if (msg.edit_hide) f = f or (1 shl 21)
        if (msg.pinned) f = f or (1 shl 24)
        if (msg.noforwards) f = f or (1 shl 26)
        if (msg.invert_media) f = f or (1 shl 27)
        msg.flags = f
        msg.flags2 = 0
    }

    private fun prepareMessageForArchive(msg: TLRPC.TL_message): Int {
        syncMessageFlags(msg)
        if (canSerialize(msg)) return 0
        if (msg.reply_markup != null) { msg.reply_markup = null; syncMessageFlags(msg); if (canSerialize(msg)) return 1 }
        if (msg.media != null) { msg.media = null; syncMessageFlags(msg); if (canSerialize(msg)) return 1 }
        if (msg.entities.isNotEmpty()) { msg.entities = ArrayList(); syncMessageFlags(msg); if (canSerialize(msg)) return 1 }
        if (msg.reply_to != null || msg.fwd_from != null) { msg.reply_to = null; msg.fwd_from = null; syncMessageFlags(msg); if (canSerialize(msg)) return 1 }
        return -1
    }

    private fun buildMedia(
        docType: Int,
        docBytes: ByteArray?,
        thumbsBytes: ByteArray?,
        attrsBytes: ByteArray?,
        mimeType: String?,
        mediaPath: String?,
        msgDate: Int,
    ): Pair<TLRPC.MessageMedia?, String?> {
        val existingFile = mediaPath?.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile && it.length() > 0 }
        val resolvedPath = existingFile?.absolutePath
        if (docType == DOC_WEBPAGE || docType == DOC_STORY || docType == DOC_STICKER) {
            val media = deserializeOne(docBytes) { d -> TLRPC.MessageMedia.TLdeserialize(d, d.readInt32(false), false) }
            if (media != null) {
                if (resolvedPath != null) {
                    if (media is TLRPC.TL_messageMediaStory && media.storyItem != null) {
                        media.storyItem.attachPath = resolvedPath
                        media.storyItem.media?.document?.localPath = resolvedPath
                    } else if (media.document != null) {
                        media.document.localPath = resolvedPath
                    }
                }
                return sanitizeMedia(media) to resolvedPath
            }
        }
        if (docType == DOC_PHOTO && existingFile != null) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching { BitmapFactory.decodeFile(existingFile.absolutePath, opts) }
            val media = TLRPC.TL_messageMediaPhoto().apply {
                flags = 1
                photo = TLRPC.TL_photo().apply {
                    file_reference = ByteArray(0)
                    date = msgDate
                    sizes.add(TLRPC.TL_photoSize().apply {
                        size = existingFile.length().toInt()
                        w = if (opts.outWidth > 0) opts.outWidth else 500
                        h = if (opts.outHeight > 0) opts.outHeight else 500
                        type = "y"
                    })
                }
            }
            return sanitizeMedia(media) to resolvedPath
        }
        if (docType == DOC_FILE) {
            val deserialized = deserializeOne(docBytes) { d -> TLRPC.MessageMedia.TLdeserialize(d, d.readInt32(false), false) }
            if (deserialized != null) {
                if (resolvedPath != null) deserialized.document?.localPath = resolvedPath
                val clean = sanitizeMedia(deserialized)
                if (clean != null) return clean to resolvedPath
            }
            if (existingFile != null) {
                val doc = TLRPC.TL_document().apply {
                    file_reference = ByteArray(0)
                    date = msgDate
                    localPath = existingFile.absolutePath
                    file_name = existingFile.name
                    file_name_fixed = existingFile.name
                    size = existingFile.length()
                    mime_type = mimeType ?: "application/octet-stream"
                    attributes = deserializeMultiple(attrsBytes) { d -> TLRPC.DocumentAttribute.TLdeserialize(d, d.readInt32(false), false) }
                    for (ps in deserializeMultiple(thumbsBytes) { d -> TLRPC.PhotoSize.TLdeserialize(0L, 0L, 0L, d, d.readInt32(false), false) }) {
                        if (ps.bytes != null && ps.bytes.isNotEmpty()) thumbs.add(ps)
                    }
                    flags = if (thumbs.isNotEmpty()) 1 else 0
                }
                val media = TLRPC.TL_messageMediaDocument().apply { flags = 1; document = doc }
                return sanitizeMedia(media) to resolvedPath
            }
        }
        return null to resolvedPath
    }

    // endregion
}
