package io.github.topgun1111.niceprint

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

private const val REPOSITORY = "topgun1111/NicePrint-Android"
private const val APK_NAME = "NicePrint-Android.apk"
private const val CHECKSUM_NAME = "SHA256SUMS.txt"
internal const val APK_TYPE = "application/vnd.android.package-archive"

internal data class UpdateRelease(val tag: String, val notes: String, val code: Long, val apkSize: Long)

internal class Updates(private val context: Context) {
    private val folder get() = File(context.cacheDir, "update").apply { mkdirs() }
    private val installed get() = packageInfo(context.packageName)
    val isDebugBuild get() = context.packageName.endsWith(".debug")

    fun latest(): UpdateRelease? {
        require(!isDebugBuild) { "Install a signed NicePrint release to enable in-app updates." }
        val response = request("https://api.github.com/repos/$REPOSITORY/releases/latest", allowMissing = true) {
            JSONObject(readBounded(it, 1024 * 1024).toString(Charsets.UTF_8))
        } ?: return null
        check(!response.optBoolean("draft") && !response.optBoolean("prerelease")) { "No stable release is available." }
        val tag = response.getString("tag_name")
        val code = versionCode(tag) ?: error("The release has an unsupported version tag.")
        if (code <= installed.code()) return null
        val assets = response.getJSONArray("assets")
        val namedAssets = (0 until assets.length()).map(assets::getJSONObject).associateBy { it.getString("name") }
        require(CHECKSUM_NAME in namedAssets) { "The release checksum is missing." }
        val size = namedAssets[APK_NAME]?.getLong("size") ?: error("The release APK is missing.")
        require(size in 1..(128L * 1024 * 1024)) { "The release APK has an invalid size." }
        return UpdateRelease(tag, response.optString("body").take(6000), code, size)
    }

    fun download(release: UpdateRelease): Uri {
        val base = "https://github.com/$REPOSITORY/releases/download/${release.tag}/"
        val checksums = requireNotNull(request(base + CHECKSUM_NAME) { readBounded(it, 16384).toString(Charsets.UTF_8) })
        val checksum = checksums.lineSequence().mapNotNull {
            Regex("^([0-9a-fA-F]{64})[ \\t]+\\*?${Regex.escape(APK_NAME)}$").matchEntire(it.trim())
                ?.groupValues?.get(1)?.lowercase()
        }.singleOrNull() ?: error("A unique APK checksum was not found.")
        val temporary = File.createTempFile("update-", ".apk", folder)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            requireNotNull(request(base + APK_NAME) { input ->
                temporary.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        size += count
                        require(size <= release.apkSize) { "The download is larger than its published size." }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    require(size == release.apkSize) { "The download is incomplete." }
                }
                true
            })
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            require(actual == checksum) { "The download failed checksum verification." }
            validate(temporary, release.code)
            val destination = File(folder, APK_NAME)
            val published = temporary.renameTo(destination)
            check(published) { "Could not stage the update." }
            return updateUri(context)
        } finally {
            temporary.delete()
        }
    }

    fun verifyStaged() = validate(File(folder, APK_NAME), null)

    private fun validate(file: File, expectedVersion: Long?) {
        require(file.isFile) { "Download the update again." }
        val candidate = context.packageManager.getPackageArchiveInfo(file.path, signingFlags)
            ?: error("The download is not a valid Android package.")
        val current = installed
        require(candidate.packageName == current.packageName) { "The package belongs to a different app." }
        val version = candidate.code()
        require(version > current.code() && (expectedVersion == null || expectedVersion == version)) {
            "The package version does not match the update."
        }
        val currentSigners = current.signers()
        require(currentSigners.isNotEmpty() && candidate.signers() == currentSigners) {
            "The package signer does not match the installed app."
        }
    }

    private fun packageInfo(name: String) = context.packageManager.getPackageInfo(name, signingFlags)

    @Suppress("DEPRECATION")
    private fun PackageInfo.code() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun PackageInfo.signers() = (if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures)
        .orEmpty().map { it.toCharsString() }.toSet()

    private val signingFlags get() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES

    private fun <T> request(address: String, allowMissing: Boolean = false, consume: (InputStream) -> T): T? {
        var uri = URI(address)
        repeat(6) {
            require(uri.scheme == "https" && uri.port in listOf(-1, 443) && uri.rawUserInfo == null &&
                uri.host in listOf("api.github.com", "github.com", "release-assets.githubusercontent.com",
                    "objects.githubusercontent.com")) { "GitHub returned an unexpected download address." }
            val connection = uri.toURL().openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 12000
                connection.readTimeout = 20000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("Accept", if (uri.host == "api.github.com") "application/vnd.github+json" else "*/*")
                when (val status = connection.responseCode) {
                    200 -> return connection.inputStream.use(consume)
                    404 -> if (allowMissing) return null else error("The release download is missing.")
                    301, 302, 303, 307, 308 -> {
                        val location = connection.getHeaderField("Location") ?: error("Download redirect lacked an address.")
                        uri = uri.resolve(location)
                    }
                    else -> error("GitHub returned HTTP $status.")
                }
            } finally {
                connection.disconnect()
            }
        }
        error("Too many redirects while downloading from GitHub.")
    }

    private fun readBounded(input: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray()
            require(output.size() + count <= limit) { "GitHub response was too large." }
            output.write(buffer, 0, count)
        }
    }

    companion object {
        fun versionCode(tag: String): Long? {
            val match = Regex("v(0|[1-9][0-9]{0,3})\\.(0|[1-9][0-9]{0,2})\\.(0|[1-9][0-9]{0,2})").matchEntire(tag)
                ?: return null
            val (major, minor, patch) = match.destructured
            val code = major.toLong() * 1_000_000 + minor.toLong() * 1_000 + patch.toLong()
            return code.takeIf { it in 1..2_100_000_000 }
        }

        fun updateUri(context: Context): Uri = Uri.Builder().scheme("content")
            .authority(context.packageName + ".update").appendPath(APK_NAME).build()
    }
}

class UpdateProvider : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri): String = APK_TYPE

    private fun file(uri: Uri): File {
        val ctx = requireNotNull(context)
        if (uri != Updates.updateUri(ctx)) throw FileNotFoundException()
        val file = File(ctx.cacheDir, "update/$APK_NAME")
        if (!file.isFile) throw FileNotFoundException()
        return file
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException()
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val update = file(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply { addRow(columns.map {
            when (it) { OpenableColumns.DISPLAY_NAME -> update.name; OpenableColumns.SIZE -> update.length(); else -> null }
        }) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
