package dev.cloudsaver.app

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import dev.cloudsaver.core.safeFileName
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Files waiting to be uploaded, each in its own folder of app storage.
 *
 * A file is copied in first because another app's permission to read it ends when the
 * share screen closes, long before an upload over a poor connection does. The copy is
 * deleted only after iCloud confirms the file, or when the user removes it.
 */
class UploadQueue(private val context: Context) {
    private val root = File(context.filesDir, "queue")

    class Item(private val dir: File) {
        val id: String = dir.name
        private val meta = JSONObject(File(dir, META).readText())
        val file = File(dir, DATA)
        val name: String = meta.getString("name")
        val mimeType: String? = meta.optString("mimeType").ifEmpty { null }
        val folderId: String = meta.getString("folderId")
        val toPhotos = folderId == Destination.PHOTOS.folderId
        val modifiedAt: Long = meta.getLong("modifiedAt")
        val addedAt: Long = meta.getLong("addedAt")
        fun delete() = dir.deleteRecursively()
    }

    fun items(): List<Item> = root.listFiles().orEmpty()
        .mapNotNull { runCatching { Item(it) }.getOrNull() }
        .sortedBy { it.addedAt }

    fun item(id: String): Item? = runCatching { Item(File(root, id)) }.getOrNull()

    /**
     * Copies [uri] into the queue and schedules it. Blocking.
     *
     * With [removeLocation] the copy is cleaned before it can be uploaded; the original on
     * the phone is never changed.
     */
    @Throws(IOException::class)
    fun add(uri: Uri, destination: Destination, removeLocation: Boolean = false) {
        // A file:// link could make the app read its own private storage.
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) throw IOException("Unsupported link")
        val resolver = context.contentResolver
        val dir = File(root, UUID.randomUUID().toString())
        if (!dir.mkdirs()) throw IOException("Cannot create the queue folder")
        try {
            val mimeType = resolver.getType(uri)
            if (destination == Destination.PHOTOS && mimeType?.startsWith("image/") != true) {
                throw IOException("Not a photo")
            }
            var name: String? = null
            var modifiedAt = 0L
            // Asking for everything: some providers fail on columns they do not know.
            resolver.query(uri, null, null, null, null)?.use { row ->
                if (row.moveToFirst()) {
                    name = row.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let(row::getString)
                    modifiedAt = listOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED, "datetaken")
                        .map(row::getColumnIndex).firstOrNull { it >= 0 }?.let(row::getLong) ?: 0L
                }
            }
            val input = resolver.openInputStream(uri) ?: throw IOException("Cannot open the file")
            input.use { source -> File(dir, DATA).outputStream().use { source.copyTo(it) } }
            if (removeLocation) PhotoLocation.remove(File(dir, DATA))
            val now = System.currentTimeMillis()
            // Written last, so a half-copied file never counts as queued.
            File(dir, META).writeText(
                JSONObject()
                    .put("name", withExtension(safeFileName(name ?: uri.lastPathSegment), mimeType))
                    .put("mimeType", mimeType.orEmpty())
                    .put("folderId", destination.folderId)
                    .put("modifiedAt", if (modifiedAt > 0) modifiedAt else now)
                    .put("addedAt", now)
                    .toString(),
            )
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e as? IOException ?: IOException(e)
        }
        schedule(dir.name)
    }

    /** Schedules every queued file that has no upload pending. */
    fun resume() {
        val yesterday = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
        root.listFiles().orEmpty()
            .filter { !File(it, META).exists() && it.lastModified() < yesterday }
            .forEach { it.deleteRecursively() }
        items().forEach { schedule(it.id) }
    }

    fun schedule(id: String) {
        val request = OneTimeWorkRequestBuilder<UploadWorker>()
            .setInputData(workDataOf(UploadWorker.ID to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(TAG)
            .addTag(ID_TAG + id)
            .build()
        // KEEP leaves a running upload alone but replaces one that has failed.
        WorkManager.getInstance(context).enqueueUniqueWork(id, ExistingWorkPolicy.KEEP, request)
    }

    fun remove(id: String) {
        WorkManager.getInstance(context).cancelUniqueWork(id)
        item(id)?.delete()
    }

    /** Apple devices choose the app by extension, so add one when the source gave none. */
    private fun withExtension(name: String, mimeType: String?): String {
        if ('.' in name) return name
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: return name
        return "$name.$extension"
    }

    companion object {
        const val TAG = "upload"
        const val ID_TAG = "id:"
        private const val META = "meta.json"
        private const val DATA = "data"
    }
}
