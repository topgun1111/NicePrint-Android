package io.github.topgun1111.niceprint

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract as Docs
import android.provider.DocumentsContract.Document as Doc
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.MessageDigest

/** SAF access only to Documents/NicePrint. Private files are a durable fallback, not a cache. */
internal class SnapshotStorage(context: Context) {
    private val ctx = context.applicationContext
    private val resolver = ctx.contentResolver
    private val prefs = ctx.getSharedPreferences("snapshot_storage", Context.MODE_PRIVATE)
    val pending = File(ctx.filesDir, "snapshots").apply { mkdirs() }

    data class Entry(val name: String, val modified: Long, val size: Long,
                     val privateFile: File? = null, val uri: Uri? = null) {
        val id: String get() = if (uri == null) name else "shared:" + uri.toString()
    }

    private val tree: Uri? get() = prefs.getString("tree", null)?.let(Uri::parse)
    val hasAccess: Boolean get() = tree?.let { uri ->
        resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission && it.isWritePermission }
    } == true

    fun configure(uri: Uri, flags: Int) = synchronized(lock) {
        require(uri.authority == "com.android.externalstorage.documents") { "Select internal storage / Documents or Documents/NicePrint." }
        val id = Docs.getTreeDocumentId(uri)
        require(id == "primary:Documents" || id == "primary:Documents/NicePrint") {
            "Select internal storage / Documents or Documents/NicePrint."
        }
        val modes = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        require(flags and modes == modes) { "Read and write access is required." }
        resolver.takePersistableUriPermission(uri, modes)
        val old = tree
        try {
            directory(uri)
            check(prefs.edit().putString("tree", uri.toString()).commit())
        } catch (error: Exception) {
            if (old != uri) runCatching { resolver.releasePersistableUriPermission(uri, modes) }
            throw error
        }
        if (old != null && old != uri) runCatching { resolver.releasePersistableUriPermission(old, modes) }
    }

    private fun directory(tree: Uri): Uri {
        val id = Docs.getTreeDocumentId(tree)
        val root = Docs.buildDocumentUriUsingTree(tree, id)
        if (id == "primary:Documents/NicePrint") return root
        val children = Docs.buildChildDocumentsUriUsingTree(tree, id)
        resolver.query(children, arrayOf(Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME, Doc.COLUMN_MIME_TYPE),
            null, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == "NicePrint") {
                require(c.getString(2) == Doc.MIME_TYPE_DIR) { "Documents/NicePrint is not a folder." }
                return Docs.buildDocumentUriUsingTree(tree, c.getString(0))
            }
        } ?: throw FileNotFoundException("Cannot read Documents")
        val created = checkNotNull(Docs.createDocument(resolver, root, Doc.MIME_TYPE_DIR, "NicePrint")) {
            "Could not create Documents/NicePrint"
        }
        require(Docs.getDocumentId(created) == "primary:Documents/NicePrint") { "Unexpected snapshot folder" }
        return Docs.buildDocumentUriUsingTree(tree, Docs.getDocumentId(created))
    }

    private fun printDate(name: String, fallback: Long): Long = runCatching {
        val match = Regex("""^Print-(\d{4}-\d{2}-\d{2}_\d{2}-\d{2}-\d{2})-""").find(name)
            ?: return@runCatching fallback
        java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", java.util.Locale.ROOT).apply {
            isLenient = false
        }.parse(match.groupValues[1])?.time ?: fallback
    }.getOrDefault(fallback)

    private fun sharedEntries(dir: Uri): List<Entry> {
        val children = Docs.buildChildDocumentsUriUsingTree(dir, Docs.getDocumentId(dir))
        return resolver.query(children, arrayOf(Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME,
            Doc.COLUMN_LAST_MODIFIED, Doc.COLUMN_SIZE, Doc.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (!name.endsWith(".niceprint", true) || c.getString(4) == Doc.MIME_TYPE_DIR) continue
                    add(Entry(name, printDate(name, c.getLong(2)), c.getLong(3),
                        uri = Docs.buildDocumentUriUsingTree(dir, c.getString(0))))
                }
            }
        } ?: throw FileNotFoundException("Cannot read Documents/NicePrint")
    }

    private fun localEntries(): List<Entry> = pending.listFiles { f ->
        f.isFile && f.extension == "niceprint"
    }.orEmpty().map { Entry(it.name, printDate(it.name, it.lastModified()), it.length(), privateFile = it) }

    fun entries(): List<Entry> = synchronized(lock) {
        val shared = if (hasAccess) runCatching { sharedEntries(directory(checkNotNull(tree))) }
            .getOrDefault(emptyList()) else emptyList()
        (shared + localEntries()).sortedByDescending { it.modified }
    }

    fun entry(id: String): Entry = entries().firstOrNull { it.id == id }
        ?: throw FileNotFoundException(id)

    fun location(): String = synchronized(lock) {
        val count = localEntries().size
        val available = hasAccess && runCatching {
            sharedEntries(directory(checkNotNull(tree)))
        }.isSuccess
        when {
            available && count == 0 -> "Documents/NicePrint"
            available -> "Documents/NicePrint · " + count + " private copies awaiting migration"
            else -> "Private fallback · grant Documents access"
        }
    }

    fun input(entry: Entry): InputStream = entry.privateFile?.inputStream()
        ?: checkNotNull(resolver.openInputStream(checkNotNull(entry.uri)))

    fun open(entry: Entry): ParcelFileDescriptor = entry.privateFile?.let {
        ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY)
    } ?: checkNotNull(resolver.openFileDescriptor(checkNotNull(entry.uri), "r"))

    fun <T> withFile(entry: Entry, block: (File) -> T): T {
        entry.privateFile?.let { return block(it) }
        val tmp = File.createTempFile("snapshot-read-", ".niceprint", ctx.cacheDir)
        try {
            input(entry).use { src -> tmp.outputStream().buffered().use { dst -> src.copyTo(dst) } }
            return block(tmp)
        } finally { tmp.delete() }
    }

    fun delete(entry: Entry): Boolean = synchronized(lock) {
        entry.privateFile?.delete() ?: Docs.deleteDocument(resolver, checkNotNull(entry.uri))
    }

    /** Copy, verify the complete byte content, then remove the private original.
     * If permission/storage fails the private original remains visible and retryable.
     */
    fun migrate(): Int = synchronized(lock) {
        if (!hasAccess) return@synchronized 0
        val dir = directory(checkNotNull(tree))
        val existing = sharedEntries(dir).associateBy { it.name }.toMutableMap()
        var moved = 0
        for (entry in localEntries()) {
            val file = checkNotNull(entry.privateFile)
            val old = existing[entry.name]
            if (old != null) {
                if (input(old).use(::digest).contentEquals(file.inputStream().use(::digest))) {
                    if (file.delete()) moved++
                    continue
                }
                // Never overwrite a different snapshot with the same name.
                continue
            }
            val created = checkNotNull(Docs.createDocument(resolver, dir, SNAPSHOT_MIME_TYPE, entry.name)) {
                "Could not create snapshot in Documents/NicePrint"
            }
            val uri = Docs.buildDocumentUriUsingTree(dir, Docs.getDocumentId(created))
            try {
                file.inputStream().use { source ->
                    checkNotNull(resolver.openOutputStream(uri, "w")).buffered().use { source.copyTo(it) }
                }
                val destination = Entry(entry.name, entry.modified, entry.size, uri = uri)
                check(input(destination).use(::digest).contentEquals(file.inputStream().use(::digest))) {
                    "Snapshot copy verification failed"
                }
                existing[entry.name] = destination
                if (file.delete()) moved++
            } catch (error: Exception) {
                runCatching { Docs.deleteDocument(resolver, uri) }
                throw error
            }
        }
        moved
    }

    companion object {
        private val lock = Any()
        internal fun digest(input: InputStream): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
            return md.digest()
        }
    }
}
