package desu.inugram.helpers.archive

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.sqlite.SQLiteBlobTooBigException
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
        val skipped: Int = 0,
        val sanitized: Int = 0,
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
                        if (res.sanitized > 0) append("\nIncompatible fields trimmed: ${res.sanitized}")
                        if (res.skipped > 0) append("\nSkipped corrupt rows: ${res.skipped}")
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
                    val chain = generateSequence(err) { it.cause }
                        .joinToString(" -> ") { "${it.javaClass.simpleName}: ${it.message ?: "no message"}" }
                    val root = generateSequence(err) { it.cause }.last()
                    FileLog.e("AyuBackupHelper.import failed: $chain", root)
                    BulletinFactory.of(fragment)
                        .createErrorBulletin("Import failed: ${root.javaClass.simpleName}: ${root.message ?: "unknown"}")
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
            data.buffer.put(bytes)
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
        if (id != 0L) (mc.getPeer(id) ?: TLRPC.TL_peerUser().apply { user_id = id }) else TLRPC.TL_peerUser()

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

    /**
     * Rebuilds TL_message flags strictly from populated non-null fields so serializeToStream()
     * inside ArchiveStore.saveDeletedMessage() can never NPE on AyuGram bits whose backing
     * objects aren't stored in AyuGram's SQLite schema.
     */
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
        if (msg.reply_markup != null) {
            msg.reply_markup = null
            syncMessageFlags(msg)
            if (canSerialize(msg)) return 1
        }
        if (msg.media != null) {
            msg.media = null
            syncMessageFlags(msg)
            if (canSerialize(msg)) return 1
        }
        if (msg.entities.isNotEmpty()) {
            msg.entities = ArrayList()
            syncMessageFlags(msg)
            if (canSerialize(msg)) return 1
        }
        if (msg.reply_to != null || msg.fwd_from != null) {
            msg.reply_to = null
            msg.fwd_from = null
            syncMessageFlags(msg)
            if (canSerialize(msg)) return 1
        }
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
            val w = if (opts.outWidth > 0) opts.outWidth else 500
            val h = if (opts.outHeight > 0) opts.outHeight else 500
            val media = TLRPC.TL_messageMediaPhoto().apply {
                flags = 1
                photo = TLRPC.TL_photo().apply {
                    has_stickers = false
                    file_reference = ByteArray(0)
                    date = msgDate
                    sizes.add(TLRPC.TL_photoSize().apply {
                        size = existingFile.length().toInt()
                        this.w = w
                        this.h = h
                        type = "y"
                    })
                }
            }
            return sanitizeMedia(media) to resolvedPath
        }
        if (docType == DOC_FILE) {
            val deserializedMedia = deserializeOne(docBytes) { d -> TLRPC.MessageMedia.TLdeserialize(d, d.readInt32(false), false) }
            if (deserializedMedia != null) {
                if (resolvedPath != null) deserializedMedia.document?.localPath = resolvedPath
                val clean = sanitizeMedia(deserializedMedia)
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
                val media = TLRPC.TL_messageMediaDocument().apply {
                    flags = 1
                    document = doc
                }
                return sanitizeMedia(media) to resolvedPath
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
        var skipped = 0
        var sanitized = 0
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
                skipped = r.skipped
                sanitized = r.sanitized
            }
        } finally {
            extractedDb.delete()
        }
        return ImportResult(deleted, edited, mediaLinked, contactEmojis, replace, skipped = skipped, sanitized = sanitized)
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

    private class PreparedDeleted(
        val dialogId: Long,
        val msgId: Int,
        val fromId: Long,
        val text: String,
        val date: Int,
        val deletedAt: Int,
        val resolvedPath: String?,
        val msg: TLRPC.TL_message,
    )

    private class PreparedEdit(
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

    private fun readDeletedRow(
        c: Cursor,
        mc: MessagesController,
        nowSec: Int,
        mediaRemap: Map<String, String>,
    ): PreparedDeleted? {
        val dialogId = c.optLong(c.idx("dialogId", "dialog_id"))
        val msgId = c.optInt(c.idx("messageId", "msg_id"))
        if (dialogId == 0L || msgId == 0) return null
        val fromId = c.optLong(c.idx("fromId", "from_id"))
        val date = c.optInt(c.idx("date", "entityCreateDate"), nowSec)
        val deletedAt = c.optInt(c.idx("entityCreateDate", "date"), nowSec)
        val flags = c.optInt(c.idx("flags"))
        val text = c.optString(c.idx("text")).orEmpty()
        val rawPath = resolveRemappedPath(c.optString(c.idx("mediaPath")), mediaRemap)

        val msg = TLRPC.TL_message().apply {
            id = msgId
            realId = msgId
            dialog_id = dialogId
            grouped_id = c.optLong(c.idx("groupedId"))
            peer_id = peerFromId(mc, c.optLong(c.idx("peerId"), dialogId))
            from_id = peerFromId(mc, if (fromId != 0L) fromId else dialogId)
            this.date = date
            edit_date = c.optInt(c.idx("editDate"))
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
            views = c.optInt(c.idx("views"))
            forwards = c.optInt(c.idx("forwards"))
            message = text
            entities = deserializeMultiple(c.optBlob(c.idx("textEntities"))) { d ->
                TLRPC.MessageEntity.TLdeserialize(d, d.readInt32(false), false)
            }
            val fwdFromId = c.optLong(c.idx("fwdFromId"))
            val fwdName = c.optString(c.idx("fwdName"))
            if ((flags and 4) != 0 || fwdFromId != 0L || !fwdName.isNullOrEmpty()) {
                fwd_from = TLRPC.TL_messageFwdHeader().apply {
                    if (fwdFromId != 0L) from_id = mc.getPeer(fwdFromId)
                    from_name = fwdName
                    this.date = c.optInt(c.idx("fwdDate"))
                    post_author = c.optString(c.idx("fwdPostAuthor"))
                }
            }
            val rMsgId = c.optInt(c.idx("replyMessageId"))
            if ((flags and 8) != 0 || rMsgId != 0) {
                val rp = c.optLong(c.idx("replyPeerId"))
                reply_to = TLRPC.TL_messageReplyHeader().apply {
                    reply_to_msg_id = rMsgId
                    if (rp != 0L) reply_to_peer_id = mc.getPeer(rp)
                    reply_to_top_id = c.optInt(c.idx("replyTopId"))
                    forum_topic = c.optInt(c.idx("replyForumTopic")) != 0
                    quote = c.optInt(c.idx("replyQuote")) != 0
                    quote_text = c.optString(c.idx("replyQuoteText"))
                    quote_entities = deserializeMultiple(c.optBlob(c.idx("replyQuoteEntities"))) { d ->
                        TLRPC.MessageEntity.TLdeserialize(d, d.readInt32(false), false)
                    }
                    reply_from = deserializeOne(c.optBlob(c.idx("replyFromSerialized"))) { d ->
                        TLRPC.MessageFwdHeader.TLdeserialize(d, d.readInt32(false), false)
                    }
                }
            }
            reply_markup = deserializeOne(c.optBlob(c.idx("replyMarkupSerialized"))) { d ->
                TLRPC.ReplyMarkup.TLdeserialize(d, d.readInt32(false), false)
            }
        }

        val (mediaObj, resolvedPath) = buildMedia(
            c.optInt(c.idx("documentType")),
            c.optBlob(c.idx("documentSerialized")),
            c.optBlob(c.idx("thumbsSerialized")),
            c.optBlob(c.idx("documentAttributesSerialized")),
            c.optString(c.idx("mimeType")),
            rawPath,
            date,
        )
        if (mediaObj != null) msg.media = mediaObj
        if (resolvedPath != null) msg.attachPath = resolvedPath
        return PreparedDeleted(dialogId, msgId, fromId, text, date, deletedAt, resolvedPath, msg)
    }

    private fun readEditedRow(
        c: Cursor,
        nowSec: Int,
        mediaRemap: Map<String, String>,
    ): PreparedEdit? {
        val dialogId = c.optLong(c.idx("dialogId", "dialog_id"))
        val msgId = c.optInt(c.idx("messageId", "msg_id"))
        if (dialogId == 0L || msgId == 0) return null
        val fromId = c.optLong(c.idx("fromId", "from_id"))
        val date = c.optInt(c.idx("date", "entityCreateDate"), nowSec)
        val archivedAt = c.optInt(c.idx("entityCreateDate", "date"), nowSec)
        val text = c.optString(c.idx("text")).orEmpty()
        val entities = deserializeMultiple(c.optBlob(c.idx("textEntities"))) { d ->
            TLRPC.MessageEntity.TLdeserialize(d, d.readInt32(false), false)
        }
        val entitiesWrapper = if (entities.isEmpty()) null else TLRPC.TL_textWithEntities().apply {
            this.text = text
            this.entities = entities
        }.takeIf(::canSerialize)
        val rawPath = resolveRemappedPath(c.optString(c.idx("mediaPath")), mediaRemap)
        val (mediaObj, resolvedPath) = buildMedia(
            c.optInt(c.idx("documentType")),
            c.optBlob(c.idx("documentSerialized")),
            c.optBlob(c.idx("thumbsSerialized")),
            c.optBlob(c.idx("documentAttributesSerialized")),
            c.optString(c.idx("mimeType")),
            rawPath,
            date,
        )
        return PreparedEdit(dialogId, msgId, fromId, date, archivedAt, text, entitiesWrapper, mediaObj, resolvedPath)
    }

    private val NON_BLOB_DELETED_COLS = listOf(
        "dialogId", "dialog_id", "messageId", "msg_id", "peerId", "fromId", "from_id",
        "groupedId", "date", "editDate", "entityCreateDate", "flags", "views", "forwards",
        "fwdFromId", "fwdName", "fwdDate", "fwdPostAuthor",
        "replyMessageId", "replyPeerId", "replyTopId", "replyForumTopic", "replyQuote", "replyQuoteText",
        "text", "mediaPath", "documentType", "mimeType",
    )

    private val NON_BLOB_EDITED_COLS = listOf(
        "dialogId", "dialog_id", "messageId", "msg_id", "fromId", "from_id",
        "date", "entityCreateDate", "text", "mediaPath", "documentType", "mimeType",
    )

    /**
     * Iterates a source SQLite table in rowid pages so a single >2 MB row can never crash
     * Android's CursorWindow; oversized rows fall back to reading metadata columns without blobs.
     */
    private fun forEachRowPaged(
        src: SQLiteDatabase,
        table: String,
        fallbackCols: List<String>,
        onRow: (Cursor, Boolean) -> Unit,
    ) {
        val availableCols = tableColumns(src, table).keys
        val safeCols = fallbackCols.filter { it in availableCols }.joinToString(", ") { "`$it`" }
        var lastRowId = Long.MIN_VALUE
        var useRowId = true
        while (useRowId) {
            val ids = ArrayList<Long>()
            var fetched = 0
            try {
                src.rawQuery(
                    "SELECT rowid AS _ayu_rid, * FROM `$table` WHERE rowid > $lastRowId ORDER BY rowid LIMIT 200",
                    null,
                ).use { c ->
                    val iRid = c.getColumnIndex("_ayu_rid")
                    if (iRid < 0) {
                        useRowId = false
                    } else {
                        while (c.moveToNext()) {
                            lastRowId = c.getLong(iRid)
                            fetched++
                            onRow(c, false)
                        }
                    }
                }
                if (!useRowId) break
                if (fetched < 200) return
            } catch (e: SQLiteBlobTooBigException) {
                FileLog.e("AyuBackupHelper: oversized row in $table near rowid $lastRowId, retrying row-by-row", e)
                src.rawQuery(
                    "SELECT rowid FROM `$table` WHERE rowid > $lastRowId ORDER BY rowid LIMIT 200",
                    null,
                ).use { c ->
                    while (c.moveToNext()) ids.add(c.getLong(0))
                }
                if (ids.isEmpty()) return
                for (rid in ids) {
                    lastRowId = rid
                    try {
                        src.rawQuery("SELECT * FROM `$table` WHERE rowid = $rid", null).use { rc ->
                            if (rc.moveToFirst()) onRow(rc, false)
                        }
                    } catch (re: SQLiteBlobTooBigException) {
                        if (safeCols.isNotEmpty()) {
                            src.rawQuery("SELECT $safeCols FROM `$table` WHERE rowid = $rid", null).use { sc ->
                                if (sc.moveToFirst()) onRow(sc, true)
                            }
                        }
                    }
                }
                if (ids.size < 200) return
            } catch (e: Exception) {
                if (lastRowId == Long.MIN_VALUE) {
                    useRowId = false
                } else {
                    throw e
                }
            }
        }
        src.rawQuery("SELECT * FROM `$table`", null).use { c ->
            while (c.moveToNext()) onRow(c, false)
        }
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
        var skipped = 0
        var sanitized = 0
        var loggedRowErrors = 0
        val mc = MessagesController.getInstance(account)

        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { src ->
            if (!src.isDatabaseIntegrityOk) error("SQLite integrity check failed")
            val hasDeleted = hasTable(src, "DeletedMessage")
            val hasEdited = hasTable(src, "EditedMessage")
            if (!hasDeleted && !hasEdited) {
                error("No DeletedMessage or EditedMessage table found in SQLite database")
            }
            val nowSec = (System.currentTimeMillis() / 1000L).toInt()
            var clearedForReplace = false

            fun flushDeleted(batch: MutableList<PreparedDeleted>) {
                if (batch.isEmpty() && !(replace && !clearedForReplace)) return
                val snapshot = ArrayList(batch)
                batch.clear()
                ArchiveDatabase.write(account) { archive ->
                    val dst = archive.db
                    val own = archive.userId
                    if (replace && !clearedForReplace) {
                        dst.exec("DELETE FROM entiny_deleted WHERE user_id = ?", own)
                        dst.exec("DELETE FROM entiny_edits WHERE user_id = ?", own)
                        clearedForReplace = true
                    }
                    for (item in snapshot) {
                        var fileKey: String? = null
                        if (item.resolvedPath != null && registerLegacyFile(archive, item.resolvedPath, item.deletedAt.toLong())) {
                            fileKey = item.resolvedPath
                            mediaLinked++
                        }
                        ArchiveStore.saveDeletedMessage(
                            archive, item.dialogId, item.msgId, item.fromId,
                            item.text, item.date, item.deletedAt, fileKey, item.msg,
                        )
                        deletedCount++
                    }
                }
            }

            fun flushEdited(batch: MutableList<PreparedEdit>) {
                if (batch.isEmpty() && !(replace && !clearedForReplace)) return
                val snapshot = ArrayList(batch)
                batch.clear()
                ArchiveDatabase.write(account) { archive ->
                    val dst = archive.db
                    val own = archive.userId
                    if (replace && !clearedForReplace) {
                        dst.exec("DELETE FROM entiny_deleted WHERE user_id = ?", own)
                        dst.exec("DELETE FROM entiny_edits WHERE user_id = ?", own)
                        clearedForReplace = true
                    }
                    for (item in snapshot) {
                        var fileKey: String? = null
                        if (item.resolvedPath != null && registerLegacyFile(archive, item.resolvedPath, item.archivedAt.toLong())) {
                            fileKey = item.resolvedPath
                            mediaLinked++
                        }
                        val stmt = dst.executeFast(
                            "INSERT INTO entiny_edits(user_id, dialog_id, msg_id, from_id, date, archived_at, text, entities, media, file_key) " +
                                "VALUES($own, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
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
                        editedCount++
                    }
                }
            }

            // Read & serialize-check outside ArchiveDatabase.write() so source DB / TL errors are never masked as "Archive is unavailable".
            val delBatch = ArrayList<PreparedDeleted>(200)
            if (hasDeleted) {
                forEachRowPaged(src, "DeletedMessage", NON_BLOB_DELETED_COLS) { c, trimmedBlobs ->
                    try {
                        val item = readDeletedRow(c, mc, nowSec, mediaRemap) ?: return@forEachRowPaged
                        val status = prepareMessageForArchive(item.msg)
                        if (status < 0) {
                            skipped++
                            return@forEachRowPaged
                        }
                        if (status > 0 || trimmedBlobs) sanitized++
                        delBatch.add(item)
                        if (delBatch.size >= 200) flushDeleted(delBatch)
                    } catch (e: Exception) {
                        skipped++
                        if (loggedRowErrors++ < 5) FileLog.e("AyuBackupHelper: skipped DeletedMessage row", e)
                    }
                }
                flushDeleted(delBatch)
            }

            val editBatch = ArrayList<PreparedEdit>(200)
            if (hasEdited) {
                forEachRowPaged(src, "EditedMessage", NON_BLOB_EDITED_COLS) { c, trimmedBlobs ->
                    try {
                        val item = readEditedRow(c, nowSec, mediaRemap) ?: return@forEachRowPaged
                        if (trimmedBlobs) sanitized++
                        editBatch.add(item)
                        if (editBatch.size >= 200) flushEdited(editBatch)
                    } catch (e: Exception) {
                        skipped++
                        if (loggedRowErrors++ < 5) FileLog.e("AyuBackupHelper: skipped EditedMessage row", e)
                    }
                }
                flushEdited(editBatch)
            }

            if (replace && !clearedForReplace) {
                flushDeleted(delBatch)
            }
        }
        return ImportResult(deletedCount, editedCount, mediaLinked, contactEmojis = false, replaced = replace, skipped = skipped, sanitized = sanitized)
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
