package dev.cloudsaver.app

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import dev.cloudsaver.core.DriveItem
import dev.cloudsaver.core.Photo
import dev.cloudsaver.core.PhotoFile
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
        val dir = folder("${item.driveId}|${item.etag}|${item.size}")
        val name = safeFileName(item.name)
        listOf(name, "$name.zip").map { File(dir, it) }
            .firstOrNull { item.etag.isNotEmpty() && it.exists() }
            ?.let { return it }

        val file = File(dir, name)
        val isPackage = context.app.drive.run { download(openSession(), item, file, onProgress) }
        if (!isPackage || name.endsWith(".zip", ignoreCase = true)) return file
        val zip = File(dir, "$name.zip")
        if (!file.renameTo(zip)) throw IOException("Cannot save the file")
        return zip
    }

    /** Downloads the current version of [photo]: what "save" and "share" hand out. Blocking. */
    fun get(photo: Photo, file: PhotoFile, name: String, onProgress: (Long, Long) -> Unit): File {
        val dir = folder("${photo.id}|${file.type}|${file.size}|$name")
        val target = File(dir, name)
        if (!target.exists()) context.app.drive.download(file, target, onProgress)
        return target
    }

    /**
     * A copy of [photo] that says nothing about where it was taken, for giving to others.
     * HEIC cannot be cleaned, so then it is the JPEG that iCloud made of it. Blocking.
     */
    fun withoutLocation(photo: Photo, onProgress: (Long, Long) -> Unit): File {
        val dir = folder("${photo.id}|${photo.full?.size}|clean")
        fun clean(version: PhotoFile, name: String): File {
            val part = File(dir, "part")
            val target = File(dir, name)
            try {
                context.app.drive.download(version, part, onProgress)
                PhotoLocation.remove(part)
                if (!part.renameTo(target)) throw IOException("Cannot save the file")
            } finally {
                part.delete()
            }
            return target
        }
        return try {
            clean(photo.full ?: throw LocationNotRemovedException("No full version"), photo.name)
        } catch (e: LocationNotRemovedException) {
            clean(photo.preview ?: throw e, photo.name.substringBeforeLast('.') + ".jpg")
        }
    }

    private fun folder(key: String): File {
        val dir = File(root, MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) })
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create the download folder")
        return dir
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
