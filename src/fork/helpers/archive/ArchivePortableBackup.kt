package desu.inugram.helpers.archive

import android.content.Context
import android.view.View
import android.database.sqlite.SQLiteDatabase as AndroidSQLiteDatabase
import android.net.Uri
import android.os.Environment
import desu.inugram.helpers.useCursor
import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.FileLog
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.NativeByteBuffer
import org.telegram.tgnet.SerializedData
import org.telegram.tgnet.TLRPC
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Portable Export & Import + Translator for Telegator's deleted/edited archive database.
 *
 * Exports:
 *  - .sqlite (VACUUM-compacted SQLite with AyuGram/NigramX-compatible tables + raw message BLOB)
 *  - .sqlite.gz (level-9 GZIP-compressed .sqlite for maximum lossless compression)
 *  - .json (portable JSON archive)
 *
 * Imports (via local file picker or File):
 *  - .sqlite / .db / .sqlite3 (auto-detected by SQLite magic header)
 *  - .sqlite.gz / .gz (auto-detected by GZIP magic header 0x1F 0x8B)
 *  - .json / .json array
 *
 * Properly preserves per-account owner user_id separately from sender from_id,
 * serializes TLRPC.TL_message BLOBs via NativeByteBuffer so imported deleted messages
 * render inline inside normal chats, and strictly deduplicates.
 */
object ArchivePortableBackup {
    const val EXT_T7G = ".t7g"

    @JvmStatic
    fun isT7gFileName(name: String?): Boolean =
        name != null && name.endsWith(EXT_T7G, ignoreCase = true)

    data class ImportResult(
        val deletedAdded: Int,
        val deletedUpdated: Int,
        val deletedSkipped: Int,
        val editsAdded: Int,
        val editsSkipped: Int,
        val formatDetected: String
    ) {
        fun summary(): String =
            "Format: $formatDetected\n" +
                "Deleted: +$deletedAdded added, $deletedUpdated upgraded, $deletedSkipped skipped\n" +
                "Edits: +$editsAdded added, $editsSkipped skipped"
    }

    private fun exportDir(context: Context): File {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return if (downloads != null && (downloads.isDirectory || downloads.mkdirs())) {
            downloads
        } else {
            context.getExternalFilesDir(null) ?: context.filesDir
        }
    }

    private fun collectRows(account: Int): Pair<List<DeletedRow>, List<EditRow>> {
        val del = ArrayList<DeletedRow>()
        val ed = ArrayList<EditRow>()
        ArchiveDatabase.read(account) { archive ->
            archive.db.queryFinalized(
                "SELECT user_id, dialog_id, msg_id, from_id, date, deleted_at, text, message FROM entiny_deleted WHERE ${archive.own} ORDER BY dialog_id, msg_id"
            ).useCursor { c ->
                while (c.next()) {
                    val blob = if (c.isNull(7)) null else c.byteArrayValue(7)
                    del.add(
                        DeletedRow(
                            ownerUserId = c.longValue(0),
                            dialogId = c.longValue(1),
                            msgId = c.intValue(2),
                            fromId = if (c.isNull(3)) 0L else c.longValue(3),
                            date = if (c.isNull(4)) 0L else c.longValue(4),
                            deletedAt = if (c.isNull(5)) 0L else c.longValue(5),
                            text = if (c.isNull(6)) "" else c.stringValue(6),
                            rawBlob = blob
                        )
                    )
                }
            }
            archive.db.queryFinalized(
                "SELECT user_id, dialog_id, msg_id, from_id, date, archived_at, text FROM entiny_edits WHERE ${archive.own} ORDER BY id"
            ).useCursor { c ->
                while (c.next()) {
                    ed.add(
                        EditRow(
                            ownerUserId = c.longValue(0),
                            dialogId = c.longValue(1),
                            msgId = c.intValue(2),
                            fromId = if (c.isNull(3)) 0L else c.longValue(3),
                            date = if (c.isNull(4)) 0L else c.longValue(4),
                            archivedAt = if (c.isNull(5)) 0L else c.longValue(5),
                            text = if (c.isNull(6)) "" else c.stringValue(6)
                        )
                    )
                }
            }
        }
        return del to ed
    }

    fun exportToJson(context: Context, account: Int, onProgress: ((Int, String) -> Unit)? = null): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val outFile = File(exportDir(context), "archive-$stamp.json")
        onProgress?.invoke(10, "Collecting messages…")
        val (del, ed) = collectRows(account)
        val total = (del.size + ed.size).coerceAtLeast(1)
        var done = 0

        val deletedArr = JSONArray()
        for (r in del) {
            deletedArr.put(JSONObject().apply {
                put("user_id", r.ownerUserId)
                put("dialog_id", r.dialogId)
                put("msg_id", r.msgId)
                put("from_id", r.fromId)
                put("date", r.date)
                put("deleted_at", r.deletedAt)
                put("text", r.text)
            })
            done++
            if (done % 500 == 0) onProgress?.invoke(15 + (done * 70 / total), "Exporting deleted ($done / $total)…")
        }
        val editsArr = JSONArray()
        for (r in ed) {
            editsArr.put(JSONObject().apply {
                put("user_id", r.ownerUserId)
                put("dialog_id", r.dialogId)
                put("msg_id", r.msgId)
                put("from_id", r.fromId)
                put("date", r.date)
                put("archived_at", r.archivedAt)
                put("text", r.text)
            })
            done++
            if (done % 500 == 0) onProgress?.invoke(15 + (done * 70 / total), "Exporting edits ($done / $total)…")
        }

        onProgress?.invoke(90, "Writing JSON…")
        val root = JSONObject().apply {
            put("format", "telegator-archive")
            put("version", 2)
            put("exported_at", System.currentTimeMillis())
            put("deleted", deletedArr)
            put("edits", editsArr)
        }
        outFile.writeText(root.toString(2), Charsets.UTF_8)
        onProgress?.invoke(100, "Done")
        return outFile
    }

    fun exportToSqlite(context: Context, account: Int, onProgress: ((Int, String) -> Unit)? = null): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val outFile = File(exportDir(context), "archive-$stamp.sqlite")
        if (outFile.exists()) outFile.delete()
        writeSqliteFile(account, outFile, onProgress)
        onProgress?.invoke(100, "Done")
        return outFile
    }

    fun exportToT7g(context: Context, account: Int, onProgress: ((Int, String) -> Unit)? = null): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val tempDb = File(context.cacheDir, "archive-export-$stamp.sqlite")
        val outFile = File(exportDir(context), "archive-$stamp$EXT_T7G")
        if (outFile.exists()) outFile.delete()
        try {
            writeSqliteFile(account, tempDb) { pct, stage ->
                onProgress?.invoke((pct * 0.8f).toInt(), stage)
            }
            val totalBytes = tempDb.length().coerceAtLeast(1L)
            var readBytes = 0L
            onProgress?.invoke(82, "Packing .t7g archive…")
            FileInputStream(tempDb).use { input ->
                object : GZIPOutputStream(FileOutputStream(outFile), 65536) {
                    init {
                        def.setLevel(Deflater.BEST_COMPRESSION)
                    }
                }.use { gz ->
                    val buf = ByteArray(65536)
                    var n = input.read(buf)
                    while (n >= 0) {
                        gz.write(buf, 0, n)
                        readBytes += n
                        val p = 82 + ((readBytes * 17L) / totalBytes).toInt()
                        onProgress?.invoke(p.coerceAtMost(99), "Packing .t7g archive…")
                        n = input.read(buf)
                    }
                }
            }
            onProgress?.invoke(100, "Done")
            return outFile
        } finally {
            runCatching { tempDb.delete() }
        }
    }

    fun exportToSqliteCompressed(context: Context, account: Int, onProgress: ((Int, String) -> Unit)? = null): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val tempDb = File(context.cacheDir, "archive-export-$stamp.sqlite")
        val outFile = File(exportDir(context), "archive-$stamp.sqlite.gz")
        if (outFile.exists()) outFile.delete()
        try {
            writeSqliteFile(account, tempDb) { pct, stage ->
                onProgress?.invoke((pct * 0.8f).toInt(), stage)
            }
            val totalBytes = tempDb.length().coerceAtLeast(1L)
            var readBytes = 0L
            onProgress?.invoke(82, "Compressing .sqlite.gz…")
            FileInputStream(tempDb).use { input ->
                object : GZIPOutputStream(FileOutputStream(outFile), 65536) {
                    init {
                        def.setLevel(Deflater.BEST_COMPRESSION)
                    }
                }.use { gz ->
                    val buf = ByteArray(65536)
                    var n = input.read(buf)
                    while (n >= 0) {
                        gz.write(buf, 0, n)
                        readBytes += n
                        val p = 82 + ((readBytes * 17L) / totalBytes).toInt()
                        onProgress?.invoke(p.coerceAtMost(99), "Compressing .sqlite.gz…")
                        n = input.read(buf)
                    }
                }
            }
            onProgress?.invoke(100, "Done")
            return outFile
        } finally {
            runCatching { tempDb.delete() }
        }
    }

    private fun writeSqliteFile(account: Int, outFile: File, onProgress: ((Int, String) -> Unit)? = null) {
        if (outFile.exists()) outFile.delete()
        onProgress?.invoke(8, "Collecting messages…")
        val (del, ed) = collectRows(account)
        val total = (del.size + ed.size).coerceAtLeast(1)
        var done = 0

        val db = AndroidSQLiteDatabase.openOrCreateDatabase(outFile, null)
        try {
            db.rawQuery("PRAGMA journal_mode = DELETE", null).use { it.moveToFirst() }
            db.execSQL("PRAGMA page_size = 4096")
            db.execSQL("PRAGMA auto_vacuum = NONE")
            db.execSQL(
                "CREATE TABLE DeletedMessage(" +
                    "fakeId INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "userId INTEGER, dialogId INTEGER, fromId INTEGER, " +
                    "messageId INTEGER, date INTEGER, entityCreateDate INTEGER, text TEXT, message BLOB)"
            )
            db.execSQL(
                "CREATE TABLE EditedMessage(" +
                    "fakeId INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "userId INTEGER, dialogId INTEGER, fromId INTEGER, " +
                    "messageId INTEGER, date INTEGER, editDate INTEGER, entityCreateDate INTEGER, text TEXT)"
            )
            db.beginTransaction()
            try {
                val delStmt = db.compileStatement(
                    "INSERT INTO DeletedMessage(userId, dialogId, fromId, messageId, date, entityCreateDate, text, message) VALUES(?, ?, ?, ?, ?, ?, ?, ?)"
                )
                for (r in del) {
                    delStmt.clearBindings()
                    delStmt.bindLong(1, r.ownerUserId)
                    delStmt.bindLong(2, r.dialogId)
                    delStmt.bindLong(3, r.fromId)
                    delStmt.bindLong(4, r.msgId.toLong())
                    delStmt.bindLong(5, r.date)
                    delStmt.bindLong(6, r.deletedAt)
                    delStmt.bindString(7, r.text)
                    val blob = r.rawBlob
                    if (blob != null) delStmt.bindBlob(8, blob) else delStmt.bindNull(8)
                    delStmt.executeInsert()
                    done++
                    if (done % 500 == 0) onProgress?.invoke(15 + (done * 70 / total), "Writing deleted ($done / $total)…")
                }
                delStmt.close()

                val edStmt = db.compileStatement(
                    "INSERT INTO EditedMessage(userId, dialogId, fromId, messageId, date, editDate, entityCreateDate, text) VALUES(?, ?, ?, ?, ?, ?, ?, ?)"
                )
                for (r in ed) {
                    edStmt.clearBindings()
                    edStmt.bindLong(1, r.ownerUserId)
                    edStmt.bindLong(2, r.dialogId)
                    edStmt.bindLong(3, r.fromId)
                    edStmt.bindLong(4, r.msgId.toLong())
                    edStmt.bindLong(5, r.date)
                    edStmt.bindLong(6, r.date)
                    edStmt.bindLong(7, r.archivedAt)
                    edStmt.bindString(8, r.text)
                    edStmt.executeInsert()
                    done++
                    if (done % 500 == 0) onProgress?.invoke(15 + (done * 70 / total), "Writing edits ($done / $total)…")
                }
                edStmt.close()
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            onProgress?.invoke(90, "Compacting database…")
            db.execSQL("VACUUM")
        } finally {
            runCatching { db.close() }
        }
    }

    fun importFromUri(
        context: Context,
        account: Int,
        uri: Uri,
        replace: Boolean = false,
        onProgress: ((Int, String) -> Unit)? = null
    ): ImportResult {
        val temp = File(context.cacheDir, "archive-import-${System.currentTimeMillis()}.tmp")
        return try {
            onProgress?.invoke(5, "Reading selected file…")
            val ins = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot open selected file")
            ins.use { input ->
                temp.outputStream().use { out -> input.copyTo(out) }
            }
            importFromFile(account, temp, replace, onProgress)
        } finally {
            runCatching { temp.delete() }
        }
    }

    fun importFromFile(
        account: Int,
        file: File,
        replace: Boolean = false,
        onProgress: ((Int, String) -> Unit)? = null
    ): ImportResult {
        require(file.isFile && file.length() > 0L) { "File is empty or missing" }
        val headBytes = file.inputStream().use { ins ->
            val buf = ByteArray(16)
            val n = ins.read(buf)
            if (n > 0) buf.copyOf(n) else ByteArray(0)
        }
        if (headBytes.size >= 2 && headBytes[0] == 0x1F.toByte() && headBytes[1] == 0x8B.toByte()) {
            val temp = File(file.parentFile ?: File("/data/local/tmp"), "archive-gunzip-${System.currentTimeMillis()}.tmp")
            return try {
                onProgress?.invoke(12, "Unpacking archive…")
                GZIPInputStream(FileInputStream(file), 65536).use { gz ->
                    FileOutputStream(temp).use { out -> gz.copyTo(out, bufferSize = 65536) }
                }
                val res = importFromFile(account, temp, replace, onProgress)
                val label = if (isT7gFileName(file.name)) ".t7g" else ".sqlite.gz"
                if (res.formatDetected == ".sqlite") res.copy(formatDetected = label) else res
            } finally {
                runCatching { temp.delete() }
            }
        }
        if (headBytes.size >= 4 && headBytes[0] == 0x50.toByte() && headBytes[1] == 0x4B.toByte() && headBytes[2] == 0x03.toByte() && headBytes[3] == 0x04.toByte()) {
            onProgress?.invoke(25, "Restoring cloud backup archive…")
            val r = desu.inugram.helpers.cloud.TelegatorDbSyncHelper.importTakeoutZip(account, file, replace)
            onProgress?.invoke(100, "Done")
            val label = if (isT7gFileName(file.name)) ".t7g" else ".zip"
            return ImportResult(r.deleted, 0, r.skipped, r.edited, 0, label)
        }
        val head = String(headBytes, Charsets.US_ASCII)
        return if (head.startsWith("SQLite format 3")) {
            importFromSqlite(account, file, replace, onProgress)
        } else {
            importFromJson(account, file.readText(Charsets.UTF_8), replace, onProgress)
        }
    }

    private data class DeletedRow(
        val ownerUserId: Long,
        val dialogId: Long,
        val msgId: Int,
        val fromId: Long,
        val date: Long,
        val deletedAt: Long,
        val text: String,
        val rawBlob: ByteArray? = null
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

    private fun importFromJson(
        account: Int,
        raw: String,
        replace: Boolean,
        onProgress: ((Int, String) -> Unit)?
    ): ImportResult {
        onProgress?.invoke(22, "Parsing JSON archive…")
        val trimmed = raw.trim()
        val deletedRows = ArrayList<DeletedRow>()
        val editRows = ArrayList<EditRow>()
        val formatLabel: String

        if (trimmed.startsWith("[")) {
            formatLabel = ".json array"
            parseDeletedJsonArray(JSONArray(trimmed), deletedRows)
        } else {
            val obj = JSONObject(trimmed)
            formatLabel = ".json"
            obj.optJSONArray("deleted")?.let { parseDeletedJsonArray(it, deletedRows) }
            obj.optJSONArray("deletedMessages")?.let { parseDeletedJsonArray(it, deletedRows) }
            obj.optJSONArray("deleted_messages")?.let { parseDeletedJsonArray(it, deletedRows) }
            obj.optJSONArray("edits")?.let { parseEditJsonArray(it, editRows) }
            obj.optJSONArray("editedMessages")?.let { parseEditJsonArray(it, editRows) }
            obj.optJSONArray("edited_messages")?.let { parseEditJsonArray(it, editRows) }
        }

        return insertDeduplicated(account, deletedRows, editRows, formatLabel, replace, onProgress)
    }

    private fun parseDeletedJsonArray(arr: JSONArray, out: MutableList<DeletedRow>) {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val dialogId = o.firstLong("dialog_id", "dialogId", "chat_id", "chatId", "peerId")
            val msgId = o.firstInt("msg_id", "messageId", "message_id", "id")
            if (dialogId == 0L || msgId == 0) continue
            val ownerUserId = o.firstLong("user_id", "userId")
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

    private fun importFromSqlite(
        account: Int,
        file: File,
        replace: Boolean,
        onProgress: ((Int, String) -> Unit)?
    ): ImportResult {
        onProgress?.invoke(22, "Reading SQLite archive…")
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
            onProgress?.invoke(30, "Reading edited messages…")
            val editTable = listOf("entiny_edits", "EditedMessage", "edited_messages", "edited_message").firstOrNull { it in tables }
            if (editTable != null) {
                readEditSqlite(db, editTable, editRows)
            }
            return insertDeduplicated(account, deletedRows, editRows, ".sqlite", replace, onProgress)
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
        val cBlob = col("message")
        db.rawQuery("SELECT * FROM `$table`", null).use { c ->
            while (c.moveToNext()) {
                val dialogId = c.getLong(cDialog)
                val msgId = c.getInt(cMsg)
                if (dialogId == 0L || msgId == 0) continue
                val ownerUid = if (cOwner >= 0 && !c.isNull(cOwner)) c.getLong(cOwner) else 0L
                val fromId = if (cFrom >= 0 && !c.isNull(cFrom)) c.getLong(cFrom) else 0L
                val date = if (cDate >= 0 && !c.isNull(cDate)) c.getLong(cDate) else 0L
                val delAt = if (cDel >= 0 && !c.isNull(cDel)) c.getLong(cDel) else date
                val rawBlob = if (cBlob >= 0 && !c.isNull(cBlob) && c.getType(cBlob) == android.database.Cursor.FIELD_TYPE_BLOB) c.getBlob(cBlob) else null
                val text = if (cText >= 0 && !c.isNull(cText) && c.getType(cText) == android.database.Cursor.FIELD_TYPE_STRING) c.getString(cText) ?: "" else ""
                out.add(DeletedRow(ownerUid, dialogId, msgId, fromId, date, delAt, text, rawBlob))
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
        formatLabel: String,
        replace: Boolean,
        onProgress: ((Int, String) -> Unit)?
    ): ImportResult {
        var delAdded = 0
        var delUpdated = 0
        var delSkipped = 0
        var editAdded = 0
        var editSkipped = 0
        // Map ownerUserId -> list of (dialogId, TLRPC.Message) so EVERY logged-in account gets inline chat restore!
        val restoreByUid = HashMap<Long, ArrayList<Pair<Long, TLRPC.Message>>>()
        val activeUserId = UserConfig.getInstance(account).getClientUserId()
        val accountIndexByUid = HashMap<Long, Int>()
        for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            val uc = UserConfig.getInstance(a)
            if (uc.isClientActivated && uc.clientUserId != 0L) {
                accountIndexByUid[uc.clientUserId] = a
            }
        }

        val delTotal = deletedRows.size.coerceAtLeast(1)
        val edTotal = editRows.size.coerceAtLeast(1)

        ArchiveDatabase.write(account) { archive ->
            val db = archive.db
            val fallbackUid = archive.userId

            if (replace) {
                onProgress?.invoke(35, "Clearing existing database…")
                db.executeFast("DELETE FROM entiny_deleted").stepThis().dispose()
                db.executeFast("DELETE FROM entiny_edits").stepThis().dispose()
            }

            var delDone = 0
            for (row in deletedRows) {
                val uid = if (row.ownerUserId != 0L) row.ownerUserId else fallbackUid
                val blob = row.rawBlob ?: serializeDeletedMessage(uid, row.dialogId, row.msgId, row.fromId, row.date, row.text)
                if (replace) {
                    db.insertDeleted(uid, row.dialogId, row.msgId, row.fromId, row.date, row.deletedAt, row.text, blob)
                    delAdded++
                } else {
                    val exists = db.executeInt(
                        "SELECT 1 FROM entiny_deleted WHERE user_id = ? AND dialog_id = ? AND msg_id = ? LIMIT 1",
                        uid, row.dialogId, row.msgId
                    ) != null
                    if (exists) {
                        val hasBlob = db.executeInt(
                            "SELECT 1 FROM entiny_deleted WHERE user_id = ? AND dialog_id = ? AND msg_id = ? AND message IS NOT NULL LIMIT 1",
                            uid, row.dialogId, row.msgId
                        ) != null
                        if (!hasBlob && blob != null) {
                            db.updateDeletedBlob(uid, row.dialogId, row.msgId, blob)
                            delUpdated++
                        } else {
                            delSkipped++
                        }
                    } else {
                        db.insertDeleted(uid, row.dialogId, row.msgId, row.fromId, row.date, row.deletedAt, row.text, blob)
                        delAdded++
                    }
                }
                if (blob != null && (uid in accountIndexByUid || uid == activeUserId || uid == fallbackUid)) {
                    val targetUid = if (uid in accountIndexByUid) uid else activeUserId
                    deserializeMessage(blob)?.let {
                        restoreByUid.getOrPut(targetUid) { ArrayList() }.add(row.dialogId to it)
                    }
                }
                delDone++
                if (delDone % 400 == 0 || delDone == deletedRows.size) {
                    onProgress?.invoke(38 + (delDone * 34 / delTotal), "Restoring deleted ($delDone / ${deletedRows.size})…")
                }
            }

            var edDone = 0
            for (row in editRows) {
                val uid = if (row.ownerUserId != 0L) row.ownerUserId else fallbackUid
                if (replace) {
                    db.insertEdit(uid, row.dialogId, row.msgId, row.fromId, row.date, row.archivedAt, row.text)
                    editAdded++
                } else {
                    val exists = db.executeInt(
                        "SELECT 1 FROM entiny_edits WHERE user_id = ? AND dialog_id = ? AND msg_id = ? AND COALESCE(date, 0) = ? AND COALESCE(text, '') = ? LIMIT 1",
                        uid, row.dialogId, row.msgId, row.date, row.text
                    ) != null
                    if (exists) {
                        editSkipped++
                    } else {
                        db.insertEdit(uid, row.dialogId, row.msgId, row.fromId, row.date, row.archivedAt, row.text)
                        editAdded++
                    }
                }
                edDone++
                if (edDone % 600 == 0 || edDone == editRows.size) {
                    onProgress?.invoke(72 + (edDone * 18 / edTotal), "Restoring edits ($edDone / ${editRows.size})…")
                }
            }
        }

        if (restoreByUid.isNotEmpty()) {
            onProgress?.invoke(92, "Restoring inline chats across ${restoreByUid.size} account(s)…")
            for ((uid, list) in restoreByUid) {
                val targetAccount = accountIndexByUid[uid] ?: account
                injectIntoMessagesStorage(targetAccount, list)
            }
        }

        onProgress?.invoke(100, "Done")
        return ImportResult(delAdded, delUpdated, delSkipped, editAdded, editSkipped, formatLabel)
    }

    private fun deserializeMessage(blob: ByteArray): TLRPC.Message? {
        return try {
            val data = SerializedData(blob)
            val constructor = data.readInt32(false)
            val msg = TLRPC.Message.TLdeserialize(data, constructor, false)
            data.cleanup()
            if (msg != null) {
                msg.dialog_id = org.telegram.messenger.MessageObject.getDialogId(msg)
            }
            msg
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Injects imported deleted messages into Telegram's messages_v2 storage so they
     * appear inline inside normal chats (not only inside the Deleted Messages viewer).
     * Never overwrites messages that already exist in messages_v2.
     */
    private fun injectIntoMessagesStorage(account: Int, items: List<Pair<Long, TLRPC.Message>>) {
        val storage = MessagesStorage.getInstance(account) ?: return
        val byDialog = items.groupBy({ it.first }, { it.second })
        storage.storageQueue.postRunnable {
            val db = storage.database ?: return@postRunnable
            val missing = ArrayList<TLRPC.Message>()
            for ((dialogId, msgs) in byDialog) {
                if (dialogId == 0L) continue
                val existing = HashSet<Int>()
                val ids = msgs.map { it.id }.distinct()
                for (batch in ids.chunked(200)) {
                    val placeholders = batch.joinToString(",") { "?" }
                    runCatching {
                        db.queryFinalized(
                            "SELECT mid FROM messages_v2 WHERE uid = ? AND mid IN ($placeholders)",
                            dialogId,
                            *batch.toTypedArray()
                        ).useCursor { c ->
                            while (c.next()) existing.add(c.intValue(0))
                        }
                    }
                }
                for (m in msgs) {
                    if (m.id != 0 && m.id !in existing) {
                        m.dialog_id = dialogId
                        missing.add(m)
                    }
                }
            }
            if (missing.isEmpty()) return@postRunnable
            for (batch in missing.chunked(100)) {
                runCatching {
                    storage.putMessages(ArrayList(batch), true, false, false, 0, 0, 0)
                }.onFailure { t ->
                    FileLog.w("ArchivePortableBackup: putMessages failed: ${t.message}")
                }
            }
        }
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
                flags = flags or 256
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

    private fun org.telegram.SQLite.SQLiteDatabase.insertDeleted(
        uid: Long,
        dialogId: Long,
        msgId: Int,
        fromId: Long,
        date: Long,
        deletedAt: Long,
        text: String,
        blob: ByteArray?
    ) {
        val st = executeFast(
            "INSERT OR IGNORE INTO entiny_deleted(user_id, dialog_id, msg_id, from_id, date, deleted_at, text, message) VALUES(?, ?, ?, ?, ?, ?, ?, ?)"
        )
        var nbb: NativeByteBuffer? = null
        try {
            st.requery()
            st.bindLong(1, uid)
            st.bindLong(2, dialogId)
            st.bindInteger(3, msgId)
            st.bindLong(4, fromId)
            st.bindLong(5, date)
            st.bindLong(6, deletedAt)
            st.bindString(7, text)
            if (blob != null) {
                nbb = NativeByteBuffer(blob.size)
                nbb.writeBytes(blob)
                nbb.rewind()
                st.bindByteBuffer(8, nbb)
            } else {
                st.bindNull(8)
            }
            check(st.step() == 1) { "Database is busy" }
        } finally {
            st.dispose()
            nbb?.reuse()
        }
    }

    private fun org.telegram.SQLite.SQLiteDatabase.updateDeletedBlob(
        uid: Long,
        dialogId: Long,
        msgId: Int,
        blob: ByteArray
    ) {
        val st = executeFast(
            "UPDATE entiny_deleted SET message = ? WHERE user_id = ? AND dialog_id = ? AND msg_id = ? AND message IS NULL"
        )
        var nbb: NativeByteBuffer? = null
        try {
            st.requery()
            nbb = NativeByteBuffer(blob.size)
            nbb.writeBytes(blob)
            nbb.rewind()
            st.bindByteBuffer(1, nbb)
            st.bindLong(2, uid)
            st.bindLong(3, dialogId)
            st.bindInteger(4, msgId)
            check(st.step() == 1) { "Database is busy" }
        } finally {
            st.dispose()
            nbb?.reuse()
        }
    }

    private fun org.telegram.SQLite.SQLiteDatabase.insertEdit(
        uid: Long,
        dialogId: Long,
        msgId: Int,
        fromId: Long,
        date: Long,
        archivedAt: Long,
        text: String
    ) {
        val st = executeFast(
            "INSERT INTO entiny_edits(user_id, dialog_id, msg_id, from_id, date, archived_at, text) VALUES(?, ?, ?, ?, ?, ?, ?)"
        )
        try {
            st.requery()
            st.bindLong(1, uid)
            st.bindLong(2, dialogId)
            st.bindInteger(3, msgId)
            st.bindLong(4, fromId)
            st.bindLong(5, date)
            st.bindLong(6, archivedAt)
            st.bindString(7, text)
            check(st.step() == 1) { "Database is busy" }
        } finally {
            st.dispose()
        }
    }

    @JvmStatic
    fun showRestorePromptForFile(fragment: org.telegram.ui.ActionBar.BaseFragment, file: File) {
        val ctx = fragment.context ?: fragment.parentActivity ?: return
        val account = fragment.currentAccount
        val accent = org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_featuredStickers_addButton, fragment.resourceProvider)
        val textColor = org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_dialogTextBlack, fragment.resourceProvider)
        val subColor = org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_dialogTextGray3, fragment.resourceProvider)
        val primaryTextColor = if (androidx.core.graphics.ColorUtils.calculateLuminance(accent) > 0.5) 0xFF111111.toInt() else 0xFFFFFFFF.toInt()
        fun dp(v: Float) = org.telegram.messenger.AndroidUtilities.dp(v)
        fun rounded(color: Int, r: Float, stroke: Int = 0) = android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(r).toFloat()
            if (stroke != 0) setStroke(dp(2f), stroke)
        }
        fun setRadio(v: View, checked: Boolean) {
            if (checked) {
                val outer = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(android.graphics.Color.TRANSPARENT)
                    setStroke(dp(2f), accent)
                }
                val inner = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(accent)
                }
                v.background = android.graphics.drawable.LayerDrawable(arrayOf(outer, inner)).apply {
                    setLayerInset(1, dp(5.5f), dp(5.5f), dp(5.5f), dp(5.5f))
                }
            } else {
                v.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(android.graphics.Color.TRANSPARENT)
                    setStroke(dp(2f), subColor)
                }
            }
        }

        var replaceSelected = true
        val sheet = org.telegram.ui.ActionBar.BottomSheet(ctx, false, fragment.resourceProvider)
        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding(dp(22f), dp(18f), dp(22f), dp(14f))
        }
        container.addView(android.widget.TextView(ctx).apply {
            text = "Restore Database?"
            setTextColor(textColor)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 20f)
            typeface = org.telegram.messenger.AndroidUtilities.bold()
            gravity = android.view.Gravity.CENTER
        })
        container.addView(android.widget.TextView(ctx).apply {
            text = file.name
            setTextColor(subColor)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13f)
            gravity = android.view.Gravity.CENTER
            setPadding(dp(8f), dp(6f), dp(8f), dp(14f))
        })

        fun makeRow(label: String, subtitle: String, checked: Boolean, onTap: () -> Unit): Pair<android.widget.LinearLayout, View> {
            val row = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(4f), dp(14f), dp(4f), dp(14f))
                isClickable = true
                setOnClickListener { onTap() }
            }
            val texts = android.widget.LinearLayout(ctx).apply { orientation = android.widget.LinearLayout.VERTICAL }
            texts.addView(android.widget.TextView(ctx).apply {
                text = label
                setTextColor(textColor)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 16f)
            })
            texts.addView(android.widget.TextView(ctx).apply {
                text = subtitle
                setTextColor(subColor)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            })
            row.addView(texts, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val radio = View(ctx)
            setRadio(radio, checked)
            row.addView(radio, android.widget.LinearLayout.LayoutParams(dp(22f), dp(22f)))
            return row to radio
        }

        lateinit var rReplace: View
        lateinit var rMerge: View
        val (row1, v1) = makeRow("Replace existing", "Clears all accounts first, then restores everything", true) {
            replaceSelected = true
            setRadio(rReplace, true)
            setRadio(rMerge, false)
        }
        rReplace = v1
        val (row2, v2) = makeRow("Merge messages", "Keeps existing messages and adds missing ones", false) {
            replaceSelected = false
            setRadio(rReplace, false)
            setRadio(rMerge, true)
        }
        rMerge = v2
        container.addView(row1, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
        container.addView(row2, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))

        container.addView(android.widget.TextView(ctx).apply {
            text = "Restore"
            setTextColor(primaryTextColor)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 15.5f)
            typeface = org.telegram.messenger.AndroidUtilities.bold()
            gravity = android.view.Gravity.CENTER
            background = rounded(accent, 14f)
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
            isClickable = true
            setOnClickListener {
                val replace = replaceSelected
                sheet.dismiss()
                runRestoreWithProgress(fragment, account, file, replace)
            }
        }, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16f) })

        container.addView(android.widget.TextView(ctx).apply {
            text = "No, close window"
            setTextColor(accent)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 14.5f)
            typeface = org.telegram.messenger.AndroidUtilities.bold()
            gravity = android.view.Gravity.CENTER
            setPadding(dp(16f), dp(16f), dp(16f), dp(8f))
            isClickable = true
            setOnClickListener { sheet.dismiss() }
        }, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))

        sheet.setCustomView(container)
        fragment.showDialog(sheet)
    }

    private fun isZipFile(file: File): Boolean {
        return runCatching {
            file.inputStream().use { ins ->
                val b = ByteArray(4)
                ins.read(b) == 4 && b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() && b[2] == 0x03.toByte() && b[3] == 0x04.toByte()
            }
        }.getOrDefault(false)
    }

    private fun runRestoreWithProgress(
        fragment: org.telegram.ui.ActionBar.BaseFragment,
        account: Int,
        file: File,
        replace: Boolean,
    ) {
        val ctx = fragment.context ?: fragment.parentActivity ?: return
        val accent = org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_featuredStickers_addButton, fragment.resourceProvider)
        val textColor = org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_dialogTextBlack, fragment.resourceProvider)
        val subColor = org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_dialogTextGray3, fragment.resourceProvider)
        fun dp(v: Float) = org.telegram.messenger.AndroidUtilities.dp(v)
        fun rounded(color: Int, r: Float) = android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(r).toFloat()
        }
        val progSheet = org.telegram.ui.ActionBar.BottomSheet(ctx, false, fragment.resourceProvider)
        progSheet.setCancelable(false)
        progSheet.setCanceledOnTouchOutside(false)
        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding(dp(24f), dp(22f), dp(24f), dp(26f))
        }
        container.addView(android.widget.TextView(ctx).apply {
            text = if (replace) "Replacing Database…" else "Merging Database…"
            setTextColor(textColor)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 19f)
            typeface = org.telegram.messenger.AndroidUtilities.bold()
            gravity = android.view.Gravity.CENTER
        })
        val stageView = android.widget.TextView(ctx).apply {
            text = "Reading ${file.name}…"
            setTextColor(subColor)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13.5f)
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(6f), 0, dp(16f))
        }
        container.addView(stageView)
        val track = android.widget.FrameLayout(ctx).apply {
            background = rounded(androidx.core.graphics.ColorUtils.setAlphaComponent(accent, 42), 999f)
        }
        val fill = View(ctx).apply { background = rounded(accent, 999f) }
        track.addView(fill, android.widget.FrameLayout.LayoutParams(0, dp(10f)))
        container.addView(track, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(10f)))
        val pctView = android.widget.TextView(ctx).apply {
            text = "0%"
            setTextColor(accent)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 22f)
            typeface = org.telegram.messenger.AndroidUtilities.bold()
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(14f), 0, 0)
        }
        container.addView(pctView)
        progSheet.setCustomView(container)
        fragment.showDialog(progSheet)

        fun updateProgress(pct: Int, stage: String) {
            org.telegram.messenger.AndroidUtilities.runOnUIThread {
                val c = pct.coerceIn(0, 100)
                stageView.text = stage
                pctView.text = "$c%"
                val tw = track.width
                if (tw > 0) {
                    val lp = fill.layoutParams
                    lp.width = (tw * c) / 100
                    fill.layoutParams = lp
                }
            }
        }

        org.telegram.messenger.Utilities.globalQueue.postRunnable {
            val zip = isZipFile(file)
            val result = if (zip) {
                runCatching {
                    updateProgress(25, "Restoring cloud backup archive…")
                    val r = desu.inugram.helpers.cloud.TelegatorDbSyncHelper.importTakeoutZip(account, file, replace)
                    updateProgress(100, "Done")
                    ImportResult(r.deleted, 0, r.skipped, r.edited, 0, ".t7g")
                }
            } else {
                runCatching {
                    importFromFile(account, file, replace) { p, s -> updateProgress(p, s) }
                }
            }
            org.telegram.messenger.AndroidUtilities.runOnUIThread {
                runCatching { progSheet.dismiss() }
                for (acc in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
                    if (UserConfig.getInstance(acc).isClientActivated) ArchiveCache.invalidateSlot(acc)
                }
                result.onSuccess { info ->
                    org.telegram.ui.ActionBar.AlertDialog.Builder(ctx, fragment.resourceProvider)
                        .setTitle("Archive imported")
                        .setMessage(info.summary())
                        .setPositiveButton(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.OK), null)
                        .show()
                }.onFailure { e ->
                    org.telegram.ui.Components.BulletinFactory.of(fragment)
                        .createErrorBulletin("Import failed: ${e.cause?.message ?: e.message}")
                        .show()
                }
            }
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
}
