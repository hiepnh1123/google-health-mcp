package dev.cloudsaver.app

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import dev.cloudsaver.core.DriveItem
import dev.cloudsaver.core.safeFileName
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Temporary copies of iCloud files, kept in the cache so reopening one is instant. */
class Downloads(private val context: Context) {
    private val root = File(context.cacheDir, "downloads")

    /** Returns a local copy of [item], downloading it unless this version is here already. Blocking. */
    fun get(item: DriveItem, onProgress: (Long, Long) -> Unit): File {
        // The etag changes with the content, so an old version is never shown.
        val key = MessageDigest.getInstance("SHA-256")
            .digest("${item.driveId}|${item.etag}|${item.size}".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val dir = File(root, key)
        val name = safeFileName(item.name)
        listOf(name, "$name.zip").map { File(dir, it) }
            .firstOrNull { item.etag.isNotEmpty() && it.exists() }
            ?.let { return it }

        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create the download folder")
        val file = File(dir, name)
        val isPackage = context.app.drive.run { download(openSession(), item, file, onProgress) }
        if (!isPackage || name.endsWith(".zip", ignoreCase = true)) return file
        val zip = File(dir, "$name.zip")
        if (!file.renameTo(zip)) throw IOException("Cannot save the file")
        return zip
    }

    fun uri(file: File): Uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)

    fun mimeType(file: File): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"

    fun removeOld() {
        val limit = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)
        root.listFiles().orEmpty().filter { it.lastModified() < limit }.forEach { it.deleteRecursively() }
    }

    fun clear() {
        root.deleteRecursively()
    }
}
