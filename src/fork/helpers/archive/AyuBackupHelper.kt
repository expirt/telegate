package desu.inugram.helpers.archive

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.graphics.BitmapFactory
import android.net.Uri
import desu.inugram.helpers.SharePicker
import desu.inugram.helpers.StickerDownloadHelper
import desu.inugram.helpers.exec
import desu.inugram.helpers.telegator.ContactCustomEmoji
import desu.inugram.helpers.useCursor
import org.json.JSONObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.LiteMode
import org.telegram.messenger.MediaController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.R
import org.telegram.messenger.Utilities
import org.telegram.tgnet.NativeByteBuffer
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.Components.BulletinFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Full 1:1 AyuGram / Telegator backup & restore bridge on top of entinyGram's ArchiveDatabase.
 *
 * - Import: reads AyuGram Room SQLite (`DeletedMessage`, `EditedMessage`, any schema v21..v39+)
 *   and Telegator `.zip` bundles (`database-export.sqlite` + `contact_custom_emojis.json` + media),
 *   rebuilding real `TLRPC.TL_message` BLOBs (entities, forwards, reply quotes, albums, views,
 *   inline keyboards, stickers, webpages, stories, photos, documents) and registering existing
 *   local media in `entiny_files`.
 * - Export: writes portable Telegator `.zip` containing a full 32-column AyuGram-compatible
 *   `database-export.sqlite` + `contact_custom_emojis.json`.
 */
object AyuBackupHelper {
    const val REQUEST_IMPORT = 31901
    private const val SQLITE_ENTRY = "database-export.sqlite"
    private const val EMOJI_ENTRY = "contact_custom_emojis.json"

    // AyuConstants.DOCUMENT_TYPE_*
    private const val DOC_NONE = 0
    private const val DOC_PHOTO = 1
    private const val DOC_STICKER = 2
    private const val DOC_FILE = 3
    private const val DOC_WEBPAGE = 4
    private const val DOC_STORY = 5

    private val SQLITE_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    data class ImportResult(
        val deleted: Int,
        val edited: Int,
        val mediaLinked: Int,
        val contactEmojis: Boolean,
        val replaced: Boolean,
    )

    fun isAyuOrZipUri(uri: Uri): Boolean {
        return runCatching {
            val cr = ApplicationLoader.applicationContext.contentResolver
            val header = ByteArray(16)
            val kind = cr.openInputStream(uri)?.use { input ->
                val n = input.read(header)
                when {
                    n >= 16 && header.contentEquals(SQLITE_MAGIC) -> 1
                    n >= 4 && header[0] == 0x50.toByte() && header[1] == 0x4b.toByte()
                        && header[2] == 0x03.toByte() && header[3] == 0x04.toByte() -> 2
                    else -> 0
                }
            } ?: 0
            if (kind == 1) return@runCatching true
            if (kind != 2) return@runCatching false
            // Distinguish AyuGram/Telegator ZIPs from entinyGram's own `.entiny` settings ZIPs
            cr.openInputStream(uri)?.use { input ->
                ZipInputStream(input).use { zis ->
                    var checked = 0
                    while (checked++ < 512) {
                        val entry = zis.nextEntry ?: break
                        val base = entry.name.substringAfterLast('/')
                        if (!entry.isDirectory && (base == SQLITE_ENTRY || base == EMOJI_ENTRY
                                || base.endsWith(".sqlite") || base.endsWith(".db"))
                        ) {
                            return@runCatching true
                        }
                        zis.closeEntry()
                    }
                }
            }
            false
        }.getOrDefault(false)
    }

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

    fun showImportModeDialog(fragment: BaseFragment, uri: Uri) {
        val activity = fragment.parentActivity ?: return
        fragment.showDialog(
            AlertDialog.Builder(activity, fragment.resourceProvider)
                .setTitle("Import AyuGram / Telegator Backup")
                .setMessage("Restores deleted messages, edit history (full formatting, forwards, quotes, keyboards, and available media), and contact custom emojis from .db, .sqlite, or .zip.")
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
                        if (res.mediaLinked > 0) append("\nMedia files linked: ${res.mediaLinked}")
                        if (res.contactEmojis) append("\nContact custom emojis: restored")
                    }
                    BulletinFactory.of(fragment)
                        .createSimpleBulletin(R.raw.done, "Imported ${res.deleted + res.edited} archived messages")
                        .show()
                    AlertDialog.Builder(parent, fragment.resourceProvider)
                        .setTitle("Backup Imported (1:1)")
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

    // region TL serialization helpers (matching AyuMessageUtils byte-for-byte)

    private fun <T : TLObject> deserializeOne(bytes: ByteArray?, reader: (NativeByteBuffer) -> T?): T? {
        if (bytes == null || bytes.isEmpty()) return null
        var data: NativeByteBuffer? = null
        return try {
            data = NativeByteBuffer(bytes.size)
            data.put(ByteBuffer.wrap(bytes))
            data.rewind()
            reader(data)
        } catch (e: Exception) {
            FileLog.e("AyuBackupHelper.deserializeOne", e)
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
        } catch (e: Exception) {
            FileLog.e("AyuBackupHelper.deserializeMultiple", e)
        } finally {
            data?.reuse()
        }
        return list
    }

    private fun serializeOne(obj: TLObject?): ByteArray? {
        if (obj == null) return null
        var data: NativeByteBuffer? = null
        return try {
            val size = obj.objectSize
            if (size <= 0) return null
            data = NativeByteBuffer(size)
            obj.serializeToStream(data)
            data.rewind()
            ByteArray(data.buffer.remaining()).also { data.buffer.get(it) }
        } catch (e: Exception) {
            FileLog.e("AyuBackupHelper.serializeOne", e)
            null
        } finally {
            data?.reuse()
        }
    }

    private fun serializeMultiple(list: List<TLObject>?): ByteArray? {
        if (list.isNullOrEmpty()) return null
        val out = ByteArrayOutputStream()
        for (item in list) {
            val b = serializeOne(item) ?: continue
            out.write(b)
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    private fun peerFromId(mc: MessagesController, id: Long): TLRPC.Peer =
        if (id != 0L) mc.getPeer(id) else TLRPC.TL_peerUser()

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
                return media to resolvedPath
            }
        }
        if (docType == DOC_PHOTO && existingFile != null) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching { BitmapFactory.decodeFile(existingFile.absolutePath, opts) }
            val w = if (opts.outWidth > 0) opts.outWidth else 500
            val h = if (opts.outHeight > 0) opts.outHeight else 500
            val media = TLRPC.TL_messageMediaPhoto().apply {
                flags = 1
                photo = TLRPC.TL_photo().apply {
                    has_stickers = false
                    date = msgDate
                    sizes.add(TLRPC.TL_photoSize().apply {
                        size = existingFile.length().toInt()
                        this.w = w
                        this.h = h
                        type = "y"
                    })
                }
            }
            return media to resolvedPath
        }
        if (docType == DOC_FILE) {
            val deserializedMedia = deserializeOne(docBytes) { d -> TLRPC.MessageMedia.TLdeserialize(d, d.readInt32(false), false) }
            if (deserializedMedia != null) {
                if (resolvedPath != null) deserializedMedia.document?.localPath = resolvedPath
                return deserializedMedia to resolvedPath
            }
            if (existingFile != null) {
                val doc = TLRPC.TL_document().apply {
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
                }
                val media = TLRPC.TL_messageMediaDocument().apply {
                    flags = 1
                    document = doc
                }
                return media to resolvedPath
            }
        }
        return null to resolvedPath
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

    // endregion

    // region ZIP / SQLite helpers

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
        var mediaLinked = 0
        var contactEmojis = false
        val extractedDb = File(AndroidUtilities.getCacheDir(), "ayu-zip-${System.currentTimeMillis()}.sqlite")
        val mediaOutDir = File(ApplicationLoader.applicationContext.getExternalFilesDir(null) ?: ApplicationLoader.applicationContext.filesDir, "archive")
        val mediaRemap = HashMap<String, String>()
        try {
            var hasDb = false
            ZipInputStream(FileInputStream(zipFile)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val rawName = entry.name
                    val baseName = rawName.substringAfterLast('/')
                    if (!entry.isDirectory && (baseName == SQLITE_ENTRY || baseName.endsWith(".sqlite") || baseName.endsWith(".db"))) {
                        FileOutputStream(extractedDb).use { zis.copyTo(it, 64 * 1024) }
                        hasDb = true
                    } else if (!entry.isDirectory && baseName == EMOJI_ENTRY) {
                        val text = zis.readBytes().toString(Charsets.UTF_8)
                        runCatching {
                            ContactCustomEmoji.importJson(JSONObject(text))
                            contactEmojis = true
                        }
                    } else if (!entry.isDirectory && rawName.startsWith("media/") && baseName.isNotEmpty() && !baseName.contains("..")) {
                        if (!mediaOutDir.exists()) mediaOutDir.mkdirs()
                        val target = File(mediaOutDir, "ayu_$baseName")
                        runCatching {
                            FileOutputStream(target).use { zis.copyTo(it, 64 * 1024) }
                            mediaRemap[baseName] = target.absolutePath
                        }
                    }
                    zis.closeEntry()
                }
            }
            if (hasDb) {
                val r = importSqlite(account, extractedDb, replace, mediaRemap)
                deleted = r.deleted
                edited = r.edited
                mediaLinked = r.mediaLinked
            }
        } finally {
            extractedDb.delete()
        }
        return ImportResult(deleted, edited, mediaLinked, contactEmojis, replace)
    }

    private fun tableColumns(db: SQLiteDatabase, table: String): Map<String, Int> {
        val cols = HashMap<String, Int>()
        db.rawQuery("PRAGMA table_info(`$table`)", null).use { c ->
            var idx = 0
            while (c.moveToNext()) {
                cols[c.getString(1)] = idx++
            }
        }
        return cols
    }

    private fun hasTable(db: SQLiteDatabase, table: String): Boolean {
        db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use { c ->
            return c.moveToFirst()
        }
    }

    private fun Cursor.idx(name: String, alt: String? = null): Int {
        val i = getColumnIndex(name)
        return if (i >= 0 || alt == null) i else getColumnIndex(alt)
    }

    private fun Cursor.optLong(i: Int, fallback: Long = 0L): Long =
        if (i < 0 || isNull(i)) fallback else getLong(i)

    private fun Cursor.optInt(i: Int, fallback: Int = 0): Int =
        if (i < 0 || isNull(i)) fallback else getInt(i)

    private fun Cursor.optString(i: Int): String? =
        if (i < 0 || isNull(i)) null else getString(i)

    private fun Cursor.optBlob(i: Int): ByteArray? =
        if (i < 0 || isNull(i)) null else getBlob(i)

    private fun resolveRemappedPath(rawPath: String?, remap: Map<String, String>): String? {
        if (rawPath.isNullOrEmpty()) return null
        if (File(rawPath).isFile) return rawPath
        return remap[rawPath.substringAfterLast('/')] ?: rawPath
    }

    private fun importSqlite(
        account: Int,
        file: File,
        replace: Boolean,
        mediaRemap: Map<String, String> = emptyMap(),
    ): ImportResult {
        var deletedCount = 0
        var editedCount = 0
        var mediaLinked = 0
        val mc = MessagesController.getInstance(account)
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { src ->
            if (!src.isDatabaseIntegrityOk) error("SQLite integrity check failed")
            val nowSec = (System.currentTimeMillis() / 1000L).toInt()
            ArchiveDatabase.write(account) { archive ->
                val dst = archive.db
                val own = archive.userId
                if (replace) {
                    dst.exec("DELETE FROM entiny_deleted WHERE user_id = ?", own)
                    dst.exec("DELETE FROM entiny_edits WHERE user_id = ?", own)
                }

                if (hasTable(src, "DeletedMessage")) {
                    src.rawQuery("SELECT * FROM `DeletedMessage`", null).use { c ->
                        val iDialog = c.idx("dialogId", "dialog_id")
                        val iMsg = c.idx("messageId", "msg_id")
                        val iPeer = c.idx("peerId")
                        val iFrom = c.idx("fromId", "from_id")
                        val iGroup = c.idx("groupedId")
                        val iDate = c.idx("date", "entityCreateDate")
                        val iEditDate = c.idx("editDate")
                        val iDelAt = c.idx("entityCreateDate", "date")
                        val iFlags = c.idx("flags")
                        val iViews = c.idx("views")
                        val iFwds = c.idx("forwards")
                        val iFwdFlags = c.idx("fwdFlags")
                        val iFwdFromId = c.idx("fwdFromId")
                        val iFwdName = c.idx("fwdName")
                        val iFwdDate = c.idx("fwdDate")
                        val iFwdAuthor = c.idx("fwdPostAuthor")
                        val iReplyFlags = c.idx("replyFlags")
                        val iReplyMsgId = c.idx("replyMessageId")
                        val iReplyPeerId = c.idx("replyPeerId")
                        val iReplyTopId = c.idx("replyTopId")
                        val iReplyForum = c.idx("replyForumTopic")
                        val iReplyQuote = c.idx("replyQuote")
                        val iReplyQuoteText = c.idx("replyQuoteText")
                        val iReplyQuoteEnt = c.idx("replyQuoteEntities")
                        val iReplyFrom = c.idx("replyFromSerialized")
                        val iText = c.idx("text")
                        val iEntities = c.idx("textEntities")
                        val iMediaPath = c.idx("mediaPath")
                        val iDocType = c.idx("documentType")
                        val iDocSer = c.idx("documentSerialized")
                        val iThumbs = c.idx("thumbsSerialized")
                        val iAttrs = c.idx("documentAttributesSerialized")
                        val iMime = c.idx("mimeType")
                        val iMarkup = c.idx("replyMarkupSerialized")

                        while (c.moveToNext()) {
                            val dialogId = c.optLong(iDialog)
                            val msgId = c.optInt(iMsg)
                            if (dialogId == 0L || msgId == 0) continue
                            val fromId = c.optLong(iFrom)
                            val date = c.optInt(iDate, nowSec)
                            val deletedAt = c.optInt(iDelAt, nowSec)
                            val flags = c.optInt(iFlags)
                            val text = c.optString(iText).orEmpty()
                            val rawPath = resolveRemappedPath(c.optString(iMediaPath), mediaRemap)

                            val msg = TLRPC.TL_message().apply {
                                id = msgId
                                realId = msgId
                                dialog_id = dialogId
                                grouped_id = c.optLong(iGroup)
                                peer_id = peerFromId(mc, c.optLong(iPeer, dialogId))
                                from_id = peerFromId(mc, if (fromId != 0L) fromId else dialogId)
                                this.date = date
                                edit_date = c.optInt(iEditDate)
                                this.flags = flags
                                unread = (flags and 1) != 0
                                out = (flags and 2) != 0
                                mentioned = (flags and 16) != 0
                                media_unread = (flags and 32) != 0
                                silent = (flags and LiteMode.FLAG_ANIMATED_EMOJI_REACTIONS_NOT_PREMIUM) != 0
                                post = (flags and 16384) != 0
                                from_scheduled = (flags and 262144) != 0
                                legacy = (flags and 524288) != 0
                                edit_hide = (flags and 2097152) != 0
                                pinned = (flags and 16777216) != 0
                                noforwards = false
                                views = c.optInt(iViews)
                                forwards = c.optInt(iFwds)
                                message = text
                                entities = deserializeMultiple(c.optBlob(iEntities)) { d ->
                                    TLRPC.MessageEntity.TLdeserialize(d, d.readInt32(false), false)
                                }
                                if ((flags and 4) != 0 || c.optLong(iFwdFromId) != 0L || !c.optString(iFwdName).isNullOrEmpty()) {
                                    this.flags = this.flags or 4
                                    fwd_from = TLRPC.TL_messageFwdHeader().apply {
                                        this.flags = c.optInt(iFwdFlags)
                                        val ff = c.optLong(iFwdFromId)
                                        if (ff != 0L) from_id = mc.getPeer(ff)
                                        from_name = c.optString(iFwdName)
                                        this.date = c.optInt(iFwdDate)
                                        post_author = c.optString(iFwdAuthor)
                                    }
                                }
                                val rMsgId = c.optInt(iReplyMsgId)
                                if ((flags and 8) != 0 || rMsgId != 0) {
                                    this.flags = this.flags or 8
                                    reply_to = TLRPC.TL_messageReplyHeader().apply {
                                        this.flags = c.optInt(iReplyFlags)
                                        reply_to_msg_id = rMsgId
                                        val rp = c.optLong(iReplyPeerId)
                                        if (rp != 0L) reply_to_peer_id = mc.getPeer(rp)
                                        reply_to_top_id = c.optInt(iReplyTopId)
                                        forum_topic = c.optInt(iReplyForum) != 0
                                        quote = c.optInt(iReplyQuote) != 0
                                        quote_text = c.optString(iReplyQuoteText)
                                        quote_entities = deserializeMultiple(c.optBlob(iReplyQuoteEnt)) { d ->
                                            TLRPC.MessageEntity.TLdeserialize(d, d.readInt32(false), false)
                                        }
                                        reply_from = deserializeOne(c.optBlob(iReplyFrom)) { d ->
                                            TLRPC.MessageFwdHeader.TLdeserialize(d, d.readInt32(false), false)
                                        }
                                    }
                                }
                                reply_markup = deserializeOne(c.optBlob(iMarkup)) { d ->
                                    TLRPC.ReplyMarkup.TLdeserialize(d, d.readInt32(false), false)
                                }
                            }

                            val (mediaObj, resolvedPath) = buildMedia(
                                c.optInt(iDocType), c.optBlob(iDocSer), c.optBlob(iThumbs),
                                c.optBlob(iAttrs), c.optString(iMime), rawPath, date,
                            )
                            if (mediaObj != null) {
                                msg.media = mediaObj
                                msg.flags = msg.flags or 512
                            }
                            var fileKey: String? = null
                            if (resolvedPath != null && registerLegacyFile(archive, resolvedPath, deletedAt.toLong())) {
                                msg.attachPath = resolvedPath
                                fileKey = resolvedPath
                                mediaLinked++
                            }

                            ArchiveStore.saveDeletedMessage(archive, dialogId, msgId, fromId, text, date, deletedAt, fileKey, msg)
                            deletedCount++
                        }
                    }
                }

                if (hasTable(src, "EditedMessage")) {
                    src.rawQuery("SELECT * FROM `EditedMessage`", null).use { c ->
                        val iDialog = c.idx("dialogId", "dialog_id")
                        val iMsg = c.idx("messageId", "msg_id")
                        val iFrom = c.idx("fromId", "from_id")
                        val iDate = c.idx("date", "entityCreateDate")
                        val iArch = c.idx("entityCreateDate", "date")
                        val iText = c.idx("text")
                        val iEntities = c.idx("textEntities")
                        val iMediaPath = c.idx("mediaPath")
                        val iDocType = c.idx("documentType")
                        val iDocSer = c.idx("documentSerialized")
                        val iThumbs = c.idx("thumbsSerialized")
                        val iAttrs = c.idx("documentAttributesSerialized")
                        val iMime = c.idx("mimeType")

                        while (c.moveToNext()) {
                            val dialogId = c.optLong(iDialog)
                            val msgId = c.optInt(iMsg)
                            if (dialogId == 0L || msgId == 0) continue
                            val fromId = c.optLong(iFrom)
                            val date = c.optInt(iDate, nowSec)
                            val archivedAt = c.optInt(iArch, nowSec)
                            val text = c.optString(iText).orEmpty()
                            val entities = deserializeMultiple(c.optBlob(iEntities)) { d ->
                                TLRPC.MessageEntity.TLdeserialize(d, d.readInt32(false), false)
                            }
                            val rawPath = resolveRemappedPath(c.optString(iMediaPath), mediaRemap)
                            val (mediaObj, resolvedPath) = buildMedia(
                                c.optInt(iDocType), c.optBlob(iDocSer), c.optBlob(iThumbs),
                                c.optBlob(iAttrs), c.optString(iMime), rawPath, date,
                            )
                            var fileKey: String? = null
                            if (resolvedPath != null && registerLegacyFile(archive, resolvedPath, archivedAt.toLong())) {
                                fileKey = resolvedPath
                                mediaLinked++
                            }
                            val stmt = dst.executeFast(
                                "INSERT INTO entiny_edits(user_id, dialog_id, msg_id, from_id, date, archived_at, text, entities, media, file_key) " +
                                    "VALUES($own, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                            )
                            try {
                                stmt.bindLong(1, dialogId)
                                stmt.bindInteger(2, msgId)
                                stmt.bindLong(3, fromId)
                                stmt.bindInteger(4, date)
                                stmt.bindLong(5, archivedAt.toLong())
                                stmt.bindString(6, text)
                                if (entities.isEmpty()) stmt.bindNull(7) else stmt.bindTlObject(7, TLRPC.TL_textWithEntities().apply {
                                    this.text = text
                                    this.entities = entities
                                })
                                if (mediaObj == null) stmt.bindNull(8) else stmt.bindTlObject(8, mediaObj)
                                if (fileKey == null) stmt.bindNull(9) else stmt.bindString(9, fileKey)
                                stmt.step()
                            } finally {
                                stmt.dispose()
                            }
                            editedCount++
                        }
                    }
                }
            }
        }
        return ImportResult(deletedCount, editedCount, mediaLinked, contactEmojis = false, replaced = replace)
    }

    private fun createAyuTable(dst: SQLiteDatabase, name: String) {
        dst.execSQL(
            "CREATE TABLE IF NOT EXISTS `$name`(" +
                "fakeId INTEGER PRIMARY KEY AUTOINCREMENT, userId INTEGER NOT NULL, dialogId INTEGER NOT NULL, " +
                "groupedId INTEGER NOT NULL DEFAULT 0, peerId INTEGER NOT NULL DEFAULT 0, fromId INTEGER NOT NULL DEFAULT 0, " +
                "topicId INTEGER NOT NULL DEFAULT 0, messageId INTEGER NOT NULL, date INTEGER NOT NULL DEFAULT 0, " +
                "flags INTEGER NOT NULL DEFAULT 0, editDate INTEGER NOT NULL DEFAULT 0, views INTEGER NOT NULL DEFAULT 0, " +
                "forwards INTEGER NOT NULL DEFAULT 0, fwdFlags INTEGER NOT NULL DEFAULT 0, fwdFromId INTEGER NOT NULL DEFAULT 0, " +
                "fwdName TEXT, fwdDate INTEGER NOT NULL DEFAULT 0, fwdPostAuthor TEXT, " +
                "replyFlags INTEGER NOT NULL DEFAULT 0, replyMessageId INTEGER NOT NULL DEFAULT 0, replyPeerId INTEGER NOT NULL DEFAULT 0, " +
                "replyTopId INTEGER NOT NULL DEFAULT 0, replyForumTopic INTEGER NOT NULL DEFAULT 0, replyQuote INTEGER NOT NULL DEFAULT 0, " +
                "replyQuoteText TEXT, replyQuoteEntities BLOB, replyFromSerialized BLOB, " +
                "entityCreateDate INTEGER NOT NULL DEFAULT 0, text TEXT, textEntities BLOB, " +
                "mediaPath TEXT, hqThumbPath TEXT, documentType INTEGER NOT NULL DEFAULT 0, " +
                "documentSerialized BLOB, thumbsSerialized BLOB, documentAttributesSerialized BLOB, " +
                "mimeType TEXT, replyMarkupSerialized BLOB)"
        )
    }

    private fun documentTypeOf(media: TLRPC.MessageMedia?): Int = when {
        media == null || media is TLRPC.TL_messageMediaEmpty -> DOC_NONE
        media is TLRPC.TL_messageMediaPhoto -> DOC_PHOTO
        media is TLRPC.TL_messageMediaStory -> DOC_STORY
        media is TLRPC.TL_messageMediaWebPage -> DOC_WEBPAGE
        media is TLRPC.TL_messageMediaDocument && media.document != null &&
            media.document.mime_type == "application/x-tgsticker" -> DOC_STICKER
        media is TLRPC.TL_messageMediaDocument -> DOC_FILE
        else -> DOC_NONE
    }

    private fun exportAyuSqlite(account: Int, outFile: File): Pair<Int, Int> {
        var delCount = 0
        var editCount = 0
        outFile.delete()
        SQLiteDatabase.openOrCreateDatabase(outFile, null).use { dst ->
            createAyuTable(dst, "DeletedMessage")
            createAyuTable(dst, "EditedMessage")
            dst.beginTransaction()
            try {
                ArchiveDatabase.read(account) { archive ->
                    val uid = archive.userId
                    archive.db.queryFinalized(
                        "SELECT d.dialog_id, d.msg_id, COALESCE(d.from_id, 0), COALESCE(d.date, 0), " +
                            "COALESCE(d.deleted_at, 0), COALESCE(d.text, ''), f.path, d.message " +
                            "FROM entiny_deleted d LEFT JOIN entiny_files f ON f.key = d.file_key WHERE d.user_id = $uid"
                    ).useCursor { c ->
                        while (c.next()) {
                            val did = c.longValue(0)
                            val mid = c.intValue(1)
                            val fromId = c.longValue(2)
                            val date = c.intValue(3)
                            val delAt = c.intValue(4)
                            val text = c.stringValue(5).orEmpty()
                            val mediaPath = if (c.isNull(6)) null else c.stringValue(6)
                            val msg: TLRPC.Message? = if (c.isNull(7)) null else runCatching {
                                val buf = c.byteBufferValue(7) ?: return@runCatching null
                                try {
                                    TLRPC.Message.TLdeserialize(buf, buf.readInt32(false), false)
                                } finally {
                                    buf.reuse()
                                }
                            }.getOrNull()

                            val cv = ContentValues().apply {
                                put("userId", uid)
                                put("dialogId", did)
                                put("messageId", mid)
                                put("groupedId", msg?.grouped_id ?: 0L)
                                put("peerId", msg?.peer_id?.let(MessageObject::getPeerId) ?: did)
                                put("fromId", msg?.from_id?.let(MessageObject::getPeerId) ?: fromId)
                                put("date", msg?.date ?: date)
                                put("flags", msg?.flags ?: 0)
                                put("editDate", msg?.edit_date ?: 0)
                                put("views", msg?.views ?: 0)
                                put("forwards", msg?.forwards ?: 0)
                                put("entityCreateDate", delAt)
                                put("text", msg?.message ?: text)
                                put("mediaPath", mediaPath ?: msg?.attachPath)
                                msg?.fwd_from?.let { fwd ->
                                    put("fwdFlags", fwd.flags)
                                    put("fwdFromId", MessageObject.getPeerId(fwd.from_id))
                                    put("fwdName", fwd.from_name)
                                    put("fwdDate", fwd.date)
                                    put("fwdPostAuthor", fwd.post_author)
                                }
                                msg?.reply_to?.let { r ->
                                    put("replyFlags", r.flags)
                                    put("replyMessageId", r.reply_to_msg_id)
                                    put("replyPeerId", MessageObject.getPeerId(r.reply_to_peer_id))
                                    put("replyTopId", r.reply_to_top_id)
                                    put("replyForumTopic", if (r.forum_topic) 1 else 0)
                                    put("replyQuote", if (r.quote) 1 else 0)
                                    put("replyQuoteText", r.quote_text)
                                    serializeMultiple(r.quote_entities)?.let { put("replyQuoteEntities", it) }
                                    serializeOne(r.reply_from)?.let { put("replyFromSerialized", it) }
                                }
                                serializeMultiple(msg?.entities)?.let { put("textEntities", it) }
                                serializeOne(msg?.reply_markup)?.let { put("replyMarkupSerialized", it) }
                                val m = msg?.media
                                val dt = documentTypeOf(m)
                                put("documentType", dt)
                                if (m != null) {
                                    put("mimeType", m.document?.mime_type)
                                    serializeOne(m)?.let { put("documentSerialized", it) }
                                    serializeMultiple(m.document?.thumbs)?.let { put("thumbsSerialized", it) }
                                    serializeMultiple(m.document?.attributes)?.let { put("documentAttributesSerialized", it) }
                                }
                            }
                            dst.insert("DeletedMessage", null, cv)
                            delCount++
                        }
                    }

                    archive.db.queryFinalized(
                        "SELECT e.dialog_id, e.msg_id, COALESCE(e.from_id, 0), COALESCE(e.date, 0), " +
                            "COALESCE(e.archived_at, 0), COALESCE(e.text, ''), f.path, e.entities, e.media " +
                            "FROM entiny_edits e LEFT JOIN entiny_files f ON f.key = e.file_key WHERE e.user_id = $uid"
                    ).useCursor { c ->
                        while (c.next()) {
                            val did = c.longValue(0)
                            val mid = c.intValue(1)
                            val fromId = c.longValue(2)
                            val date = c.intValue(3)
                            val archAt = c.intValue(4)
                            val text = c.stringValue(5).orEmpty()
                            val mediaPath = if (c.isNull(6)) null else c.stringValue(6)
                            val entitiesWrapper: TLRPC.TL_textWithEntities? = if (c.isNull(7)) null else runCatching {
                                val buf = c.byteBufferValue(7) ?: return@runCatching null
                                try {
                                    TLRPC.TL_textWithEntities.TLdeserialize(buf, buf.readInt32(false), false)
                                } finally {
                                    buf.reuse()
                                }
                            }.getOrNull()
                            val media: TLRPC.MessageMedia? = if (c.isNull(8)) null else runCatching {
                                val buf = c.byteBufferValue(8) ?: return@runCatching null
                                try {
                                    TLRPC.MessageMedia.TLdeserialize(buf, buf.readInt32(false), false)
                                } finally {
                                    buf.reuse()
                                }
                            }.getOrNull()

                            val cv = ContentValues().apply {
                                put("userId", uid)
                                put("dialogId", did)
                                put("messageId", mid)
                                put("peerId", did)
                                put("fromId", fromId)
                                put("date", date)
                                put("entityCreateDate", archAt)
                                put("text", text)
                                put("mediaPath", mediaPath)
                                serializeMultiple(entitiesWrapper?.entities)?.let { put("textEntities", it) }
                                put("documentType", documentTypeOf(media))
                                if (media != null) {
                                    put("mimeType", media.document?.mime_type)
                                    serializeOne(media)?.let { put("documentSerialized", it) }
                                    serializeMultiple(media.document?.thumbs)?.let { put("thumbsSerialized", it) }
                                    serializeMultiple(media.document?.attributes)?.let { put("documentAttributesSerialized", it) }
                                }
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

    // endregion
}
