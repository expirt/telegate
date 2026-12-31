package desu.inugram.helpers.archive

import android.content.Context
import android.database.sqlite.SQLiteDatabase as AndroidSQLiteDatabase
import android.net.Uri
import android.os.Environment
import desu.inugram.helpers.useCursor
import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.FileLog
import org.telegram.tgnet.SerializedData
import org.telegram.tgnet.TLRPC
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Portable Export & Import + Translator for Telegator's deleted/edited archive database.
 *
 * Supports importing:
 *  - Telegator portable archive JSON ("format": "telegator-archive")
 *  - AyuGram / NigramX JSON exports (deletedMessages / editedMessages / array)
 *  - AyuGram / NigramX SQLite .db files (auto-detects table & column names)
 *
 * Properly preserves per-account owner user_id separately from sender from_id,
 * and strictly deduplicates (never duplicates or overwrites already-saved messages).
 */
object ArchivePortableBackup {
    data class ImportResult(
        val deletedAdded: Int,
        val deletedSkipped: Int,
        val editsAdded: Int,
        val editsSkipped: Int,
        val formatDetected: String
    ) {
        fun summary(): String =
            "Format: $formatDetected\n" +
                "Deleted: +$deletedAdded added, $deletedSkipped skipped (duplicates)\n" +
                "Edits: +$editsAdded added, $editsSkipped skipped (duplicates)"
    }

    private fun exportDir(context: Context): File {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return if (downloads != null && (downloads.isDirectory || downloads.mkdirs())) {
            downloads
        } else {
            context.getExternalFilesDir(null) ?: context.filesDir
        }
    }

    fun exportToJson(context: Context, account: Int): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val outFile = File(exportDir(context), "telegator-archive-$stamp.json")
        val deletedArr = JSONArray()
        val editsArr = JSONArray()

        ArchiveDatabase.read(account) { archive ->
            archive.db.queryFinalized(
                "SELECT user_id, dialog_id, msg_id, from_id, date, deleted_at, text FROM entiny_deleted WHERE ${archive.own} ORDER BY dialog_id, msg_id"
            ).useCursor { c ->
                while (c.next()) {
                    deletedArr.put(JSONObject().apply {
                        put("user_id", c.longValue(0))
                        put("dialog_id", c.longValue(1))
                        put("msg_id", c.intValue(2))
                        put("from_id", if (c.isNull(3)) 0L else c.longValue(3))
                        put("date", if (c.isNull(4)) 0L else c.longValue(4))
                        put("deleted_at", if (c.isNull(5)) 0L else c.longValue(5))
                        put("text", if (c.isNull(6)) "" else c.stringValue(6))
                    })
                }
            }
            archive.db.queryFinalized(
                "SELECT user_id, dialog_id, msg_id, from_id, date, archived_at, text FROM entiny_edits WHERE ${archive.own} ORDER BY id"
            ).useCursor { c ->
                while (c.next()) {
                    editsArr.put(JSONObject().apply {
                        put("user_id", c.longValue(0))
                        put("dialog_id", c.longValue(1))
                        put("msg_id", c.intValue(2))
                        put("from_id", if (c.isNull(3)) 0L else c.longValue(3))
                        put("date", if (c.isNull(4)) 0L else c.longValue(4))
                        put("archived_at", if (c.isNull(5)) 0L else c.longValue(5))
                        put("text", if (c.isNull(6)) "" else c.stringValue(6))
                    })
                }
            }
        }

        val root = JSONObject().apply {
            put("format", "telegator-archive")
            put("version", 2)
            put("exported_at", System.currentTimeMillis())
            put("deleted", deletedArr)
            put("edits", editsArr)
        }
        outFile.writeText(root.toString(2), Charsets.UTF_8)
        return outFile
    }

    fun importFromUri(context: Context, account: Int, uri: Uri): ImportResult {
        val temp = File(context.cacheDir, "telegator-import-${System.currentTimeMillis()}.tmp")
        return try {
            val ins = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot open selected file")
            ins.use { input ->
                temp.outputStream().use { out -> input.copyTo(out) }
            }
            importFromFile(account, temp)
        } finally {
            runCatching { temp.delete() }
        }
    }

    fun importFromFile(account: Int, file: File): ImportResult {
        require(file.isFile && file.length() > 0L) { "File is empty or missing" }
        val head = file.inputStream().use { ins ->
            val buf = ByteArray(16)
            val n = ins.read(buf)
            if (n > 0) String(buf, 0, n, Charsets.US_ASCII) else ""
        }
        return if (head.startsWith("SQLite format 3")) {
            importFromSqlite(account, file)
        } else {
            importFromJson(account, file.readText(Charsets.UTF_8))
        }
    }

    private data class DeletedRow(
        val ownerUserId: Long,
        val dialogId: Long,
        val msgId: Int,
        val fromId: Long,
        val date: Long,
        val deletedAt: Long,
        val text: String
    )

    private data class EditRow(
        val ownerUserId: Long,
        val dialogId: Long,
        val msgId: Int,
        val fromId: Long,
        val date: Long,
        val archivedAt: Long,
        val text: String
    )

    private fun importFromJson(account: Int, raw: String): ImportResult {
        val trimmed = raw.trim()
        val deletedRows = ArrayList<DeletedRow>()
        val editRows = ArrayList<EditRow>()
        val formatLabel: String

        if (trimmed.startsWith("[")) {
            formatLabel = "AyuGram/JSON array"
            parseDeletedJsonArray(JSONArray(trimmed), deletedRows)
        } else {
            val obj = JSONObject(trimmed)
            formatLabel = when {
                obj.optString("format") == "telegator-archive" -> "Telegator JSON"
                obj.has("deletedMessages") || obj.has("editedMessages") -> "AyuGram/NigramX JSON"
                else -> "Generic JSON"
            }
            obj.optJSONArray("deleted")?.let { parseDeletedJsonArray(it, deletedRows) }
            obj.optJSONArray("deletedMessages")?.let { parseDeletedJsonArray(it, deletedRows) }
            obj.optJSONArray("deleted_messages")?.let { parseDeletedJsonArray(it, deletedRows) }
            obj.optJSONArray("edits")?.let { parseEditJsonArray(it, editRows) }
            obj.optJSONArray("editedMessages")?.let { parseEditJsonArray(it, editRows) }
            obj.optJSONArray("edited_messages")?.let { parseEditJsonArray(it, editRows) }
        }

        return insertDeduplicated(account, deletedRows, editRows, formatLabel)
    }

    private fun parseDeletedJsonArray(arr: JSONArray, out: MutableList<DeletedRow>) {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val dialogId = o.firstLong("dialog_id", "dialogId", "chat_id", "chatId", "peerId")
            val msgId = o.firstInt("msg_id", "messageId", "message_id", "id")
            if (dialogId == 0L || msgId == 0) continue
            val ownerUserId = o.firstLong("user_id", "userId")
            // Keep sender fromId strictly separate from account owner userId
            val fromId = o.firstLong("from_id", "fromId", "senderId", "sender_id")
            val date = o.firstLong("date", "createdAt", "timestamp")
            val deletedAt = o.firstLong("deleted_at", "deletedAt", "deleteDate", "entityCreateDate", "date")
            val text = o.firstString("text", "message", "body")
            out.add(DeletedRow(ownerUserId, dialogId, msgId, fromId, date, deletedAt, text))
        }
    }

    private fun parseEditJsonArray(arr: JSONArray, out: MutableList<EditRow>) {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val dialogId = o.firstLong("dialog_id", "dialogId", "chat_id", "chatId", "peerId")
            val msgId = o.firstInt("msg_id", "messageId", "message_id", "id")
            if (dialogId == 0L || msgId == 0) continue
            val ownerUserId = o.firstLong("user_id", "userId")
            val fromId = o.firstLong("from_id", "fromId", "senderId", "sender_id")
            val date = o.firstLong("date", "editDate", "timestamp")
            val archivedAt = o.firstLong("archived_at", "archivedAt", "entityCreateDate", "editDate", "date")
            val text = o.firstString("text", "message", "body")
            out.add(EditRow(ownerUserId, dialogId, msgId, fromId, date, archivedAt, text))
        }
    }

    private fun importFromSqlite(account: Int, file: File): ImportResult {
        val deletedRows = ArrayList<DeletedRow>()
        val editRows = ArrayList<EditRow>()
        val db = AndroidSQLiteDatabase.openDatabase(file.path, null, AndroidSQLiteDatabase.OPEN_READONLY)
        try {
            val tables = HashSet<String>()
            db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                while (c.moveToNext()) tables.add(c.getString(0))
            }
            val delTable = listOf("entiny_deleted", "DeletedMessage", "deleted_messages", "deleted_message").firstOrNull { it in tables }
            if (delTable != null) {
                readDeletedSqlite(db, delTable, deletedRows)
            }
            val editTable = listOf("entiny_edits", "EditedMessage", "edited_messages", "edited_message").firstOrNull { it in tables }
            if (editTable != null) {
                readEditSqlite(db, editTable, editRows)
            }
            val label = when {
                "entiny_deleted" in tables -> "Telegator SQLite"
                "DeletedMessage" in tables || "EditedMessage" in tables -> "AyuGram/NigramX SQLite"
                else -> "SQLite ($delTable)"
            }
            return insertDeduplicated(account, deletedRows, editRows, label)
        } finally {
            runCatching { db.close() }
        }
    }

    private fun columnMap(db: AndroidSQLiteDatabase, table: String): Map<String, Int> {
        val cols = HashMap<String, Int>()
        db.rawQuery("PRAGMA table_info(`$table`)", null).use { c ->
            var idx = 0
            while (c.moveToNext()) {
                cols[c.getString(1).lowercase(Locale.US)] = idx
                idx++
            }
        }
        return cols
    }

    private fun readDeletedSqlite(db: AndroidSQLiteDatabase, table: String, out: MutableList<DeletedRow>) {
        val cols = columnMap(db, table)
        fun col(vararg names: String): Int = names.firstNotNullOfOrNull { cols[it.lowercase(Locale.US)] } ?: -1
        val cDialog = col("dialog_id", "dialogid", "chat_id", "peerid")
        val cMsg = col("msg_id", "messageid", "message_id")
        if (cDialog < 0 || cMsg < 0) return
        val cOwner = col("user_id", "userid")
        val cFrom = col("from_id", "fromid", "senderid", "sender_id")
        val cDate = col("date", "createdat")
        val cDel = col("deleted_at", "deletedat", "deletedate", "entitycreatedate")
        val cText = col("text", "message", "body")
        db.rawQuery("SELECT * FROM `$table`", null).use { c ->
            while (c.moveToNext()) {
                val dialogId = c.getLong(cDialog)
                val msgId = c.getInt(cMsg)
                if (dialogId == 0L || msgId == 0) continue
                val ownerUid = if (cOwner >= 0 && !c.isNull(cOwner)) c.getLong(cOwner) else 0L
                val fromId = if (cFrom >= 0 && !c.isNull(cFrom)) c.getLong(cFrom) else 0L
                val date = if (cDate >= 0 && !c.isNull(cDate)) c.getLong(cDate) else 0L
                val delAt = if (cDel >= 0 && !c.isNull(cDel)) c.getLong(cDel) else date
                val text = if (cText >= 0 && !c.isNull(cText)) c.getString(cText) ?: "" else ""
                out.add(DeletedRow(ownerUid, dialogId, msgId, fromId, date, delAt, text))
            }
        }
    }

    private fun readEditSqlite(db: AndroidSQLiteDatabase, table: String, out: MutableList<EditRow>) {
        val cols = columnMap(db, table)
        fun col(vararg names: String): Int = names.firstNotNullOfOrNull { cols[it.lowercase(Locale.US)] } ?: -1
        val cDialog = col("dialog_id", "dialogid", "chat_id", "peerid")
        val cMsg = col("msg_id", "messageid", "message_id")
        if (cDialog < 0 || cMsg < 0) return
        val cOwner = col("user_id", "userid")
        val cFrom = col("from_id", "fromid", "senderid", "sender_id")
        val cDate = col("date", "editdate")
        val cArch = col("archived_at", "archivedat", "entitycreatedate", "editdate")
        val cText = col("text", "message", "body")
        db.rawQuery("SELECT * FROM `$table`", null).use { c ->
            while (c.moveToNext()) {
                val dialogId = c.getLong(cDialog)
                val msgId = c.getInt(cMsg)
                if (dialogId == 0L || msgId == 0) continue
                val ownerUid = if (cOwner >= 0 && !c.isNull(cOwner)) c.getLong(cOwner) else 0L
                val fromId = if (cFrom >= 0 && !c.isNull(cFrom)) c.getLong(cFrom) else 0L
                val date = if (cDate >= 0 && !c.isNull(cDate)) c.getLong(cDate) else 0L
                val archAt = if (cArch >= 0 && !c.isNull(cArch)) c.getLong(cArch) else date
                val text = if (cText >= 0 && !c.isNull(cText)) c.getString(cText) ?: "" else ""
                out.add(EditRow(ownerUid, dialogId, msgId, fromId, date, archAt, text))
            }
        }
    }

    private fun insertDeduplicated(
        account: Int,
        deletedRows: List<DeletedRow>,
        editRows: List<EditRow>,
        formatLabel: String
    ): ImportResult {
        var delAdded = 0
        var delSkipped = 0
        var editAdded = 0
        var editSkipped = 0

        ArchiveDatabase.write(account) { archive ->
            val db = archive.db
            val fallbackUid = archive.userId

            for (row in deletedRows) {
                val uid = if (row.ownerUserId != 0L) row.ownerUserId else fallbackUid
                val blob = serializeDeletedMessage(uid, row.dialogId, row.msgId, row.fromId, row.date, row.text)
                val exists = db.executeInt(
                    "SELECT 1 FROM entiny_deleted WHERE user_id = ? AND dialog_id = ? AND msg_id = ? LIMIT 1",
                    uid, row.dialogId, row.msgId
                ) != null
                if (exists) {
                    // Backfill missing serialized TLRPC.Message BLOB so previously imported rows
                    // also render inline inside the normal chat as deleted bubbles.
                    val hasBlob = db.executeInt(
                        "SELECT 1 FROM entiny_deleted WHERE user_id = ? AND dialog_id = ? AND msg_id = ? AND message IS NOT NULL LIMIT 1",
                        uid, row.dialogId, row.msgId
                    ) != null
                    if (!hasBlob && blob != null) {
                        db.finish(
                            "UPDATE entiny_deleted SET message = ? WHERE user_id = ? AND dialog_id = ? AND msg_id = ? AND message IS NULL",
                            blob, uid, row.dialogId, row.msgId
                        )
                        delAdded++
                    } else {
                        delSkipped++
                    }
                    continue
                }
                db.finish(
                    "INSERT OR IGNORE INTO entiny_deleted(user_id, dialog_id, msg_id, from_id, date, deleted_at, text, message) VALUES(?, ?, ?, ?, ?, ?, ?, ?)",
                    uid, row.dialogId, row.msgId, row.fromId, row.date, row.deletedAt, row.text, blob
                )
                delAdded++
            }

            for (row in editRows) {
                val uid = if (row.ownerUserId != 0L) row.ownerUserId else fallbackUid
                val exists = db.executeInt(
                    "SELECT 1 FROM entiny_edits WHERE user_id = ? AND dialog_id = ? AND msg_id = ? AND COALESCE(date, 0) = ? AND COALESCE(text, '') = ? LIMIT 1",
                    uid, row.dialogId, row.msgId, row.date, row.text
                ) != null
                if (exists) {
                    editSkipped++
                    continue
                }
                db.finish(
                    "INSERT INTO entiny_edits(user_id, dialog_id, msg_id, from_id, date, archived_at, text) VALUES(?, ?, ?, ?, ?, ?, ?)",
                    uid, row.dialogId, row.msgId, row.fromId, row.date, row.archivedAt, row.text
                )
                editAdded++
            }
        }

        return ImportResult(delAdded, delSkipped, editAdded, editSkipped, formatLabel)
    }

    private fun toPeer(id: Long): TLRPC.Peer = when {
        id > 0L -> TLRPC.TL_peerUser().apply { user_id = id }
        id < -1_000_000_000_000L -> TLRPC.TL_peerChannel().apply { channel_id = -(id + 1_000_000_000_000L) }
        else -> TLRPC.TL_peerChat().apply { chat_id = -id }
    }

    private fun serializeDeletedMessage(
        ownerUid: Long,
        dialogId: Long,
        msgId: Int,
        fromId: Long,
        date: Long,
        text: String
    ): ByteArray? {
        return try {
            val sender = if (fromId != 0L) fromId else dialogId
            val msg = TLRPC.TL_message().apply {
                id = msgId
                peer_id = toPeer(dialogId)
                from_id = toPeer(sender)
                flags = flags or 256 // has from_id
                this.date = (if (date > 0L) date else (System.currentTimeMillis() / 1000L)).toInt()
                message = text
                out = ownerUid != 0L && sender == ownerUid
                media = TLRPC.TL_messageMediaEmpty()
            }
            val data = SerializedData()
            msg.serializeToStream(data)
            val bytes = data.toByteArray()
            data.cleanup()
            bytes
        } catch (t: Throwable) {
            FileLog.w("ArchivePortableBackup: serialize failed for $dialogId/$msgId: ${t.message}")
            null
        }
    }

    private fun org.telegram.SQLite.SQLiteDatabase.finish(sql: String, vararg args: Any?) {
        val statement = executeFast(sql)
        try {
            statement.query(args)
            check(statement.step() == 1) { "Database is busy" }
        } finally {
            statement.dispose()
        }
    }

    private fun JSONObject.firstLong(vararg keys: String): Long {
        for (k in keys) {
            if (has(k) && !isNull(k)) {
                val v = optLong(k, Long.MIN_VALUE)
                if (v != Long.MIN_VALUE) return v
            }
        }
        return 0L
    }

    private fun JSONObject.firstInt(vararg keys: String): Int {
        for (k in keys) {
            if (has(k) && !isNull(k)) {
                val v = optInt(k, Int.MIN_VALUE)
                if (v != Int.MIN_VALUE) return v
            }
        }
        return 0
    }

    private fun JSONObject.firstString(vararg keys: String): String {
        for (k in keys) {
            if (has(k) && !isNull(k)) {
                val s = optString(k, "")
                if (s.isNotEmpty()) return s
            }
        }
        return ""
    }

    fun findLatestBackupFile(context: Context): File? {
        return try {
            exportDir(context).listFiles()
                ?.filter { it.isFile && (it.name.endsWith(".json") || it.name.endsWith(".db")) }
                ?.filter {
                    val n = it.name.lowercase(Locale.US)
                    n.contains("archive") || n.contains("deleted") || n.contains("ayu") || n.contains("nigram")
                }
                ?.maxByOrNull { it.lastModified() }
        } catch (t: Throwable) {
            FileLog.w("ArchivePortableBackup: scan failed: ${t.message}")
            null
        }
    }
}
