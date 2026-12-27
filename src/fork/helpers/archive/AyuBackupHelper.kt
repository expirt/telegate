package desu.inugram.helpers.archive

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import desu.inugram.helpers.SharePicker
import desu.inugram.helpers.StickerDownloadHelper
import desu.inugram.helpers.exec
import desu.inugram.helpers.savepoint
import desu.inugram.helpers.telegator.ContactCustomEmoji
import desu.inugram.helpers.useCursor
import org.json.JSONObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.MediaController
import org.telegram.messenger.R
import org.telegram.messenger.Utilities
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.Components.BulletinFactory
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Full AyuGram / Telegator backup & restore bridge on top of entinyGram's ArchiveDatabase.
 * - Imports AyuGram SQLite exports (`DeletedMessage`, `EditedMessage`, any schema v21..v39+)
 *   and Telegator `.zip` bundles (`database-export.sqlite` + `contact_custom_emojis.json`).
 * - Exports portable Telegator `.zip` bundles containing AyuGram-compatible `database-export.sqlite`
 *   plus `contact_custom_emojis.json`.
 */
object AyuBackupHelper {
    const val REQUEST_IMPORT = 31901
    private const val SQLITE_ENTRY = "database-export.sqlite"
    private const val EMOJI_ENTRY = "contact_custom_emojis.json"

    data class ImportResult(
        val deleted: Int,
        val edited: Int,
        val contactEmojis: Boolean,
        val replaced: Boolean,
    )

    fun pickImport(fragment: BaseFragment) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            fragment.startActivityForResult(intent, REQUEST_IMPORT)
        } catch (e: Exception) {
            BulletinFactory.of(fragment).createErrorBulletin(e.message ?: "Cannot open picker").show()
        }
    }

    fun onActivityResult(fragment: BaseFragment, requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_IMPORT) return false
        if (resultCode != Activity.RESULT_OK) return true
        val uri = data?.data ?: return true
        showImportModeDialog(fragment, uri)
        return true
    }

    private fun showImportModeDialog(fragment: BaseFragment, uri: Uri) {
        val activity = fragment.parentActivity ?: return
        fragment.showDialog(
            AlertDialog.Builder(activity, fragment.resourceProvider)
                .setTitle("Import AyuGram / Telegator Backup")
                .setMessage("Supports AyuGram .sqlite/.db exports and Telegator .zip backups (deleted messages, edit history, and contact custom emojis).")
                .setPositiveButton("Merge") { _, _ -> runImport(fragment, uri, replace = false) }
                .setNeutralButton("Replace") { _, _ -> runImport(fragment, uri, replace = true) }
                .setNegativeButton("Cancel", null)
                .create()
        )
    }

    private fun runImport(fragment: BaseFragment, uri: Uri, replace: Boolean) {
        val activity = fragment.parentActivity ?: return
        val progress = AlertDialog(activity, AlertDialog.ALERT_TYPE_SPINNER, fragment.resourceProvider)
        progress.setCanCancel(false)
        progress.show()
        val account = fragment.currentAccount
        Utilities.globalQueue.postRunnable {
            val staged = File(AndroidUtilities.getCacheDir(), "ayu-in-${System.currentTimeMillis()}.tmp")
            val outcome = runCatching {
                val input = ApplicationLoader.applicationContext.contentResolver.openInputStream(uri)
                    ?: error("Cannot read selected file")
                input.use { src -> FileOutputStream(staged).use { dst -> src.copyTo(dst, 64 * 1024) } }
                if (isZipFile(staged)) importZip(account, staged, replace)
                else importSqlite(account, staged, replace)
            }
            staged.delete()
            AndroidUtilities.runOnUIThread {
                runCatching { if (progress.isShowing) progress.dismiss() }
                val parent = fragment.parentActivity ?: return@runOnUIThread
                outcome.onSuccess { res ->
                    val summary = buildString {
                        append(if (res.replaced) "Mode: Replace\n" else "Mode: Merge\n")
                        append("Deleted messages: ${res.deleted}\n")
                        append("Edited messages: ${res.edited}")
                        if (res.contactEmojis) append("\nContact custom emojis: restored")
                    }
                    BulletinFactory.of(fragment)
                        .createSimpleBulletin(R.raw.done, "Imported ${res.deleted + res.edited} archived messages")
                        .show()
                    AlertDialog.Builder(parent, fragment.resourceProvider)
                        .setTitle("Backup Imported")
                        .setMessage(summary)
                        .setPositiveButton("OK", null)
                        .show()
                }.onFailure { err ->
                    FileLog.e("AyuBackupHelper.import", err)
                    BulletinFactory.of(fragment)
                        .createErrorBulletin("Import failed: ${err.message ?: err.javaClass.simpleName}")
                        .show()
                }
            }
        }
    }

    fun exportBackup(fragment: BaseFragment) {
        val activity = fragment.parentActivity ?: return
        val progress = AlertDialog(activity, AlertDialog.ALERT_TYPE_SPINNER, fragment.resourceProvider)
        progress.setCanCancel(false)
        progress.show()
        val account = fragment.currentAccount
        Utilities.globalQueue.postRunnable {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val dbFile = File(AndroidUtilities.getCacheDir(), "ayu-export-$stamp.sqlite")
            val zipFile = File(AndroidUtilities.getCacheDir(), "telegator-ayu-backup-$stamp.zip")
            val outcome = runCatching {
                val counts = exportAyuSqlite(account, dbFile)
                ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                    if (dbFile.exists()) {
                        zos.putNextEntry(ZipEntry(SQLITE_ENTRY))
                        FileInputStream(dbFile).use { it.copyTo(zos, 64 * 1024) }
                        zos.closeEntry()
                    }
                    val emojis = ContactCustomEmoji.exportJson().toString().toByteArray(Charsets.UTF_8)
                    zos.putNextEntry(ZipEntry(EMOJI_ENTRY))
                    zos.write(emojis)
                    zos.closeEntry()
                }
                counts
            }
            dbFile.delete()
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
                            .setTitle("Backup Ready ($delCount deleted, $editCount edited)")
                            .setItems(arrayOf("Share Backup (.zip)", "Save to Downloads")) { _, which ->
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
                    zipFile.delete()
                    FileLog.e("AyuBackupHelper.export", err)
                    BulletinFactory.of(fragment)
                        .createErrorBulletin("Export failed: ${err.message ?: err.javaClass.simpleName}")
                        .show()
                }
            }
        }
    }

    private fun isZipFile(file: File): Boolean {
        if (file.length() < 4) return false
        FileInputStream(file).use { input ->
            val h = ByteArray(4)
            if (input.read(h) != 4) return false
            return h[0] == 0x50.toByte() && h[1] == 0x4b.toByte() && h[2] == 0x03.toByte() && h[3] == 0x04.toByte()
        }
    }

    private fun importZip(account: Int, zipFile: File, replace: Boolean): ImportResult {
        var deleted = 0
        var edited = 0
        var contactEmojis = false
        val extractedDb = File(AndroidUtilities.getCacheDir(), "ayu-zip-${System.currentTimeMillis()}.sqlite")
        try {
            var hasDb = false
            ZipInputStream(FileInputStream(zipFile)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val name = entry.name.substringAfterLast('/')
                    if (!entry.isDirectory && (name == SQLITE_ENTRY || name.endsWith(".sqlite") || name.endsWith(".db"))) {
                        FileOutputStream(extractedDb).use { zis.copyTo(it, 64 * 1024) }
                        hasDb = true
                    } else if (!entry.isDirectory && name == EMOJI_ENTRY) {
                        val text = zis.readBytes().toString(Charsets.UTF_8)
                        runCatching {
                            ContactCustomEmoji.importJson(JSONObject(text))
                            contactEmojis = true
                        }
                    }
                    zis.closeEntry()
                }
            }
            if (hasDb) {
                val r = importSqlite(account, extractedDb, replace)
                deleted = r.deleted
                edited = r.edited
            }
        } finally {
            extractedDb.delete()
        }
        return ImportResult(deleted, edited, contactEmojis, replace)
    }

    private fun tableColumns(db: SQLiteDatabase, table: String): Set<String> {
        val cols = HashSet<String>()
        db.rawQuery("PRAGMA table_info(`$table`)", null).use { c ->
            while (c.moveToNext()) cols.add(c.getString(1))
        }
        return cols
    }

    private fun hasTable(db: SQLiteDatabase, table: String): Boolean {
        db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use { c ->
            return c.moveToFirst()
        }
    }

    private fun Cursor.optLong(idx: Int, fallback: Long = 0L): Long =
        if (idx < 0 || isNull(idx)) fallback else getLong(idx)

    private fun Cursor.optInt(idx: Int, fallback: Int = 0): Int =
        if (idx < 0 || isNull(idx)) fallback else getInt(idx)

    private fun Cursor.optString(idx: Int): String? =
        if (idx < 0 || isNull(idx)) null else getString(idx)

    private fun importSqlite(account: Int, file: File, replace: Boolean): ImportResult {
        var deletedCount = 0
        var editedCount = 0
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { src ->
            if (!src.isDatabaseIntegrityOk) error("SQLite integrity check failed")
            val nowSec = System.currentTimeMillis() / 1000L
            ArchiveDatabase.write(account) { archive ->
                val dst = archive.db
                val own = archive.userId
                if (replace) {
                    dst.exec("DELETE FROM entiny_deleted WHERE user_id = ?", own)
                    dst.exec("DELETE FROM entiny_edits WHERE user_id = ?", own)
                }
                if (hasTable(src, "DeletedMessage")) {
                    val cols = tableColumns(src, "DeletedMessage")
                    val cDialog = if ("dialogId" in cols) "dialogId" else "dialog_id"
                    val cMsg = if ("messageId" in cols) "messageId" else "msg_id"
                    val cFrom = if ("fromId" in cols) "fromId" else "from_id"
                    val cDate = if ("date" in cols) "date" else "entityCreateDate"
                    val cDel = if ("entityCreateDate" in cols) "entityCreateDate" else cDate
                    val cText = if ("text" in cols) "text" else "''"
                    src.rawQuery("SELECT `$cDialog`, `$cMsg`, `$cFrom`, `$cDate`, `$cDel`, $cText FROM `DeletedMessage`", null).use { c ->
                        while (c.moveToNext()) {
                            val did = c.optLong(0)
                            val mid = c.optInt(1)
                            if (did == 0L || mid == 0) continue
                            val fromId = c.optLong(2)
                            val date = c.optLong(3, nowSec)
                            val deletedAt = c.optLong(4, nowSec)
                            val text = c.optString(5).orEmpty()
                            dst.exec(
                                "INSERT OR IGNORE INTO entiny_deleted(user_id, dialog_id, msg_id, from_id, date, deleted_at, text, file_key, message) VALUES(?, ?, ?, ?, ?, ?, ?, NULL, NULL)",
                                own, did, mid, fromId, date, deletedAt, text,
                            )
                            deletedCount++
                        }
                    }
                }
                if (hasTable(src, "EditedMessage")) {
                    val cols = tableColumns(src, "EditedMessage")
                    val cDialog = if ("dialogId" in cols) "dialogId" else "dialog_id"
                    val cMsg = if ("messageId" in cols) "messageId" else "msg_id"
                    val cFrom = if ("fromId" in cols) "fromId" else "from_id"
                    val cDate = if ("date" in cols) "date" else "entityCreateDate"
                    val cArch = if ("entityCreateDate" in cols) "entityCreateDate" else cDate
                    val cText = if ("text" in cols) "text" else "''"
                    src.rawQuery("SELECT `$cDialog`, `$cMsg`, `$cFrom`, `$cDate`, `$cArch`, $cText FROM `EditedMessage`", null).use { c ->
                        while (c.moveToNext()) {
                            val did = c.optLong(0)
                            val mid = c.optInt(1)
                            if (did == 0L || mid == 0) continue
                            val fromId = c.optLong(2)
                            val date = c.optLong(3, nowSec)
                            val archAt = c.optLong(4, nowSec)
                            val text = c.optString(5).orEmpty()
                            dst.exec(
                                "INSERT INTO entiny_edits(user_id, dialog_id, msg_id, from_id, date, archived_at, text, entities, media, file_key) VALUES(?, ?, ?, ?, ?, ?, ?, NULL, NULL, NULL)",
                                own, did, mid, fromId, date, archAt, text,
                            )
                            editedCount++
                        }
                    }
                }
            }
        }
        return ImportResult(deletedCount, editedCount, contactEmojis = false, replaced = replace)
    }

    private fun exportAyuSqlite(account: Int, outFile: File): Pair<Int, Int> {
        var delCount = 0
        var editCount = 0
        outFile.delete()
        SQLiteDatabase.openOrCreateDatabase(outFile, null).use { dst ->
            dst.execSQL(
                "CREATE TABLE IF NOT EXISTS DeletedMessage(" +
                    "fakeId INTEGER PRIMARY KEY AUTOINCREMENT, userId INTEGER NOT NULL, dialogId INTEGER NOT NULL, " +
                    "messageId INTEGER NOT NULL, fromId INTEGER NOT NULL, date INTEGER NOT NULL, " +
                    "entityCreateDate INTEGER NOT NULL, text TEXT)"
            )
            dst.execSQL(
                "CREATE TABLE IF NOT EXISTS EditedMessage(" +
                    "fakeId INTEGER PRIMARY KEY AUTOINCREMENT, userId INTEGER NOT NULL, dialogId INTEGER NOT NULL, " +
                    "messageId INTEGER NOT NULL, fromId INTEGER NOT NULL, date INTEGER NOT NULL, " +
                    "entityCreateDate INTEGER NOT NULL, text TEXT)"
            )
            dst.beginTransaction()
            try {
                ArchiveDatabase.read(account) { archive ->
                    val uid = archive.userId
                    archive.db.queryFinalized(
                        "SELECT dialog_id, msg_id, COALESCE(from_id, 0), COALESCE(date, 0), COALESCE(deleted_at, 0), COALESCE(text, '') " +
                            "FROM entiny_deleted WHERE user_id = $uid"
                    ).useCursor { c ->
                        while (c.next()) {
                            val cv = ContentValues().apply {
                                put("userId", uid)
                                put("dialogId", c.longValue(0))
                                put("messageId", c.intValue(1))
                                put("fromId", c.longValue(2))
                                put("date", c.longValue(3))
                                put("entityCreateDate", c.longValue(4))
                                put("text", c.stringValue(5))
                            }
                            dst.insert("DeletedMessage", null, cv)
                            delCount++
                        }
                    }
                    archive.db.queryFinalized(
                        "SELECT dialog_id, msg_id, COALESCE(from_id, 0), COALESCE(date, 0), COALESCE(archived_at, 0), COALESCE(text, '') " +
                            "FROM entiny_edits WHERE user_id = $uid"
                    ).useCursor { c ->
                        while (c.next()) {
                            val cv = ContentValues().apply {
                                put("userId", uid)
                                put("dialogId", c.longValue(0))
                                put("messageId", c.intValue(1))
                                put("fromId", c.longValue(2))
                                put("date", c.longValue(3))
                                put("entityCreateDate", c.longValue(4))
                                put("text", c.stringValue(5))
                            }
                            dst.insert("EditedMessage", null, cv)
                            editCount++
                        }
                    }
                }
                dst.setTransactionSuccessful()
            } finally {
                dst.endTransaction()
            }
        }
        return delCount to editCount
    }
}
