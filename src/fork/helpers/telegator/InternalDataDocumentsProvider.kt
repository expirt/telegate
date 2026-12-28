package desu.inugram.helpers.telegator

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import org.telegram.messenger.R
import java.io.File
import java.io.FileNotFoundException

/**
 * Exposes Telegator's app-internal data directory (`dataDir`, including `files/`, `databases/`,
 * `shared_prefs/`, `cache/`, etc.) through Android's Storage Access Framework so file managers
 * (Files, Material Files, MT Manager) can browse and copy everything cleanly without root.
 */
class InternalDataDocumentsProvider : DocumentsProvider() {
    companion object {
        private const val ROOT_ID = "telegator_internal_root"

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_MIME_TYPES,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_AVAILABLE_BYTES,
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE,
        )
    }

    private fun baseDir(): File {
        val ctx: Context = context ?: throw FileNotFoundException("Context unavailable")
        return File(ctx.applicationInfo.dataDir)
    }

    private fun getFileForDocId(docId: String): File {
        val root = baseDir()
        if (docId == ROOT_ID || docId.isEmpty()) return root
        val file = File(root, docId).canonicalFile
        val rootCanon = root.canonicalFile
        if (!file.path.startsWith(rootCanon.path)) {
            throw FileNotFoundException("Invalid document path")
        }
        return file
    }

    private fun getDocIdForFile(file: File): String {
        val rootPath = baseDir().canonicalPath
        val filePath = file.canonicalPath
        if (filePath == rootPath) return ROOT_ID
        return filePath.removePrefix(rootPath).trimStart('/')
    }

    private fun mimeTypeFor(file: File): String {
        if (file.isDirectory) return Document.MIME_TYPE_DIR
        val ext = file.extension.lowercase()
        if (ext.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun includeFile(result: MatrixCursor, file: File) {
        var flags = 0
        if (file.isDirectory) {
            if (file.canWrite()) {
                flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
            }
        } else if (file.canWrite()) {
            flags = flags or Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE
        }
        val row = result.newRow()
        row.add(Document.COLUMN_DOCUMENT_ID, getDocIdForFile(file))
        row.add(Document.COLUMN_DISPLAY_NAME, if (file.canonicalPath == baseDir().canonicalPath) "Telegator Internal" else file.name)
        row.add(Document.COLUMN_SIZE, if (file.isDirectory) 0L else file.length())
        row.add(Document.COLUMN_MIME_TYPE, mimeTypeFor(file))
        row.add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
        row.add(Document.COLUMN_FLAGS, flags)
    }

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        val root = baseDir()
        result.newRow()
            .add(Root.COLUMN_ROOT_ID, ROOT_ID)
            .add(Root.COLUMN_SUMMARY, "App internal data")
            .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_LOCAL_ONLY)
            .add(Root.COLUMN_TITLE, "Telegator Data")
            .add(Root.COLUMN_DOCUMENT_ID, ROOT_ID)
            .add(Root.COLUMN_MIME_TYPES, "*/*")
            .add(Root.COLUMN_AVAILABLE_BYTES, root.freeSpace)
            .add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        includeFile(result, getFileForDocId(documentId))
        return result
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val parent = getFileForDocId(parentDocumentId)
        val children = parent.listFiles() ?: return result
        children.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() })).forEach {
            includeFile(result, it)
        }
        return result
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val parent = getFileForDocId(parentDocumentId)
        val child = getFileForDocId(documentId)
        return child.canonicalPath.startsWith(parent.canonicalPath)
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        val file = getFileForDocId(documentId)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val parent = getFileForDocId(parentDocumentId)
        var target = File(parent, displayName)
        if (target.exists()) {
            throw FileNotFoundException("Already exists: $displayName")
        }
        if (Document.MIME_TYPE_DIR == mimeType) {
            if (!target.mkdirs()) throw FileNotFoundException("Failed to create folder: $displayName")
        } else {
            if (!target.createNewFile()) throw FileNotFoundException("Failed to create file: $displayName")
        }
        return getDocIdForFile(target)
    }

    override fun deleteDocument(documentId: String) {
        val file = getFileForDocId(documentId)
        if (!file.deleteRecursively()) {
            throw FileNotFoundException("Failed to delete: $documentId")
        }
    }
}
