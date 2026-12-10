package io.github.topgun1111.niceprint

import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Point
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException

internal const val SNAPSHOT_MIME_TYPE = "application/x-niceprint"
private const val ROOT = "snapshots"

class SnapshotProvider : DocumentsProvider() {
    private val folder get() = File(requireNotNull(context).filesDir, "snapshots")
    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor = cursor(projection, rootColumns, listOf(mapOf(
        Root.COLUMN_ROOT_ID to ROOT, Root.COLUMN_DOCUMENT_ID to ROOT, Root.COLUMN_TITLE to "NicePrint",
        Root.COLUMN_SUMMARY to "Recent Prints", Root.COLUMN_ICON to R.drawable.niceprint_icon,
        Root.COLUMN_FLAGS to Root.FLAG_LOCAL_ONLY, Root.COLUMN_MIME_TYPES to SNAPSHOT_MIME_TYPE
    )))

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        cursor(projection, documentColumns, listOf(if (documentId == ROOT) directory() else details(snapshot(documentId))))

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        if (parentDocumentId != ROOT) throw FileNotFoundException(parentDocumentId)
        val rows = folder.listFiles { f -> f.isFile && f.extension == "niceprint" }.orEmpty()
            .sortedByDescending(File::lastModified).map(::details)
        return cursor(projection, documentColumns, rows).apply {
            val ctx = requireNotNull(context)
            setNotificationUri(ctx.contentResolver, DocumentsContract.buildChildDocumentsUri(ctx.packageName + ".snapshots", ROOT))
        }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        parentDocumentId == ROOT && runCatching { snapshot(documentId) }.isSuccess

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("NicePrint snapshots are read-only here")
        signal?.throwIfCanceled()
        return ParcelFileDescriptor.open(snapshot(documentId), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun openDocumentThumbnail(documentId: String, sizeHint: Point, signal: CancellationSignal?): AssetFileDescriptor {
        signal?.throwIfCanceled()
        val file = snapshot(documentId)
        val bitmap = Snapshots.thumbnail(file) ?: oldThumbnail(file)
        val image = bitmap ?: throw FileNotFoundException("Snapshot preview is unavailable")
        val pipe = try {
            openPipeHelper(DocumentsContract.buildDocumentUri(requireNotNull(context).packageName + ".snapshots", documentId),
                "image/png", null, image) { output, _, _, _, preview ->
                val cover = requireNotNull(preview)
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(output).use {
                        cover.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                } finally {
                    cover.recycle()
                }
            }
        } catch (error: Exception) {
            image.recycle()
            throw error
        }
        return AssetFileDescriptor(pipe, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    private fun oldThumbnail(file: File): Bitmap? = runCatching {
        val root = java.nio.file.Files.createTempDirectory(requireNotNull(context).cacheDir.toPath(), "snapshot-cover-").toFile()
        try {
            val job = Snapshots.load(file, root)
            previewBitmap(job, job.layout.plan(0))
        } finally {
            root.deleteRecursively()
        }
    }.getOrNull()

    private fun snapshot(id: String): File {
        if (!id.matches(Regex("Print-[A-Za-z0-9_-]+\\.niceprint"))) throw FileNotFoundException(id)
        val file = File(folder, id)
        if (!file.isFile || file.canonicalFile.parentFile != folder.canonicalFile) throw FileNotFoundException(id)
        return file
    }

    private fun directory() = mapOf(
        Document.COLUMN_DOCUMENT_ID to ROOT, Document.COLUMN_DISPLAY_NAME to "NicePrint",
        Document.COLUMN_MIME_TYPE to Document.MIME_TYPE_DIR, Document.COLUMN_FLAGS to 0
    )

    private fun details(file: File) = mapOf(
        Document.COLUMN_DOCUMENT_ID to file.name, Document.COLUMN_DISPLAY_NAME to file.name,
        Document.COLUMN_MIME_TYPE to SNAPSHOT_MIME_TYPE, Document.COLUMN_LAST_MODIFIED to file.lastModified(),
        Document.COLUMN_SIZE to file.length(), Document.COLUMN_FLAGS to Document.FLAG_SUPPORTS_THUMBNAIL
    )

    private fun cursor(projection: Array<out String>?, defaults: Array<String>, rows: List<Map<String, Any>>) =
        MatrixCursor(projection ?: defaults).apply {
            rows.forEach { row -> addRow(columnNames.map(row::get)) }
        }

    companion object {
        private val rootColumns = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY, Root.COLUMN_ICON, Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES)
        private val documentColumns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE)

        internal fun invalidate(context: android.content.Context) {
            context.contentResolver.notifyChange(
                DocumentsContract.buildChildDocumentsUri(context.packageName + ".snapshots", ROOT), null
            )
        }
    }
}
