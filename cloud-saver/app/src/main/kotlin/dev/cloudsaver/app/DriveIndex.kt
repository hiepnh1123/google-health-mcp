package dev.cloudsaver.app

import android.content.Context
import android.util.Log
import dev.cloudsaver.core.DriveItem
import dev.cloudsaver.core.ICloudDrive
import dev.cloudsaver.core.ICloudException
import dev.cloudsaver.core.Session
import dev.cloudsaver.core.SignInRequiredException
import dev.cloudsaver.core.SortOrder
import dev.cloudsaver.core.searchKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * The names of everything in iCloud Drive, for searching. iCloud offers no search to
 * this app, so it walks all folders once and keeps the result on the phone.
 */
class DriveIndex(context: Context) {
    class Entry(val item: DriveItem, val parent: Entry?) {
        internal val key = searchKey(item.name)

        /** From the top of iCloud Drive down to the folder this is in. */
        val folders: List<DriveItem>
            get() = listOf(DriveItem.ROOT) + generateSequence(parent) { it.parent }.map { it.item }.toList().reversed()
    }

    private val file = File(context.cacheDir, "index.json")

    /** The last finished walk; null before the first one. */
    @Volatile private var complete: List<Entry>? = null

    /** What the walk now running has found so far. */
    @Volatile private var partial: List<Entry> = emptyList()
    private var finishedAt = 0L

    /** Folders the last walk could not read. */
    @Volatile var unreadable = 0
        private set

    val count get() = (complete ?: partial).size
    val isFresh get() = complete != null && System.currentTimeMillis() - finishedAt in 0..FRESH_MILLIS

    /**
     * Entries whose name contains every word of [query], in the given [order]. Without one,
     * names that start with the query come first.
     */
    fun search(query: String, order: SortOrder? = null): List<Entry> {
        val words = searchKey(query).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        return (complete ?: partial)
            .filter { entry -> words.all { it in entry.key } }
            .let { found ->
                order?.sort(found) { it.item }
                    ?: found.sortedWith(compareBy({ !it.key.startsWith(words[0]) }, { it.key }))
            }
            .take(MAX_RESULTS)
    }

    /** Loads the index saved by an earlier run, so a search can answer before the first walk ends. */
    suspend fun restore() = withContext(Dispatchers.IO) {
        if (complete != null || !file.exists()) return@withContext
        try {
            val saved = JSONArray(file.readText())
            val entries = ArrayList<Entry>(saved.length())
            for (i in 0 until saved.length()) {
                val json = saved.getJSONObject(i)
                // A folder is always saved before what it contains.
                entries += Entry(fromJson(json), json.optInt("parent", -1).takeIf { it >= 0 }?.let(entries::get))
            }
            complete = entries
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring a damaged index", e)
            file.delete()
        }
    }

    /** Walks all of iCloud Drive, a few folders at a time. */
    suspend fun refresh(drive: ICloudDrive) = coroutineScope {
        partial = emptyList()
        val session = runInterruptible(Dispatchers.IO) { drive.openSession() }
        val gate = Semaphore(PARALLEL)
        val found = ArrayList<Entry>()
        val seen = hashSetOf(DriveItem.ROOT.driveId)
        var failures = 0
        var level: List<Entry?> = listOf(null)
        while (level.isNotEmpty()) {
            val next = ArrayList<Entry?>()
            level.map { folder ->
                async {
                    val items = gate.withPermit { read(drive, session, folder?.item ?: DriveItem.ROOT) }
                    synchronized(found) {
                        if (items == null) failures++
                        items.orEmpty().filter { seen.add(it.driveId) }.forEach { item ->
                            val entry = Entry(item, folder)
                            found += entry
                            if (item.isFolder) next += entry
                        }
                        // Copying is only worth it while there is nothing better to search.
                        if (complete == null) partial = ArrayList(found)
                    }
                }
            }.awaitAll()
            level = next
        }
        if (failures > 0 && found.isEmpty()) throw IOException("iCloud Drive could not be read")
        complete = found
        partial = emptyList()
        unreadable = failures
        finishedAt = System.currentTimeMillis()
        withContext(Dispatchers.IO) { save(found) }
    }

    /** Null when the folder cannot be read; one bad folder must not stop the walk. */
    private suspend fun read(drive: ICloudDrive, session: Session, folder: DriveItem): List<DriveItem>? {
        repeat(2) { attempt ->
            try {
                return runInterruptible(Dispatchers.IO) { drive.list(session, folder) }
            } catch (e: SignInRequiredException) {
                throw e
            } catch (e: ICloudException) {
                Log.w(TAG, "Skipping a folder", e)
                return null
            } catch (e: IOException) {
                Log.w(TAG, "Folder failed, attempt $attempt", e)
            }
        }
        return null
    }

    fun clear() {
        complete = null
        partial = emptyList()
        finishedAt = 0
        file.delete()
    }

    private fun save(entries: List<Entry>) {
        val positions = HashMap<Entry, Int>()
        val json = JSONArray()
        entries.forEachIndexed { i, entry ->
            positions[entry] = i
            json.put(toJson(entry.item).put("parent", entry.parent?.let(positions::get) ?: -1))
        }
        val part = File(file.path + ".part")
        part.writeText(json.toString())
        part.renameTo(file)
    }

    private fun toJson(item: DriveItem) = JSONObject()
        .put("name", item.name).put("folder", item.isFolder)
        .put("driveId", item.driveId).put("documentId", item.documentId).put("zone", item.zone)
        .put("etag", item.etag).put("size", item.size).put("modifiedAt", item.modifiedAt)
        .put("createdAt", item.createdAt)
        .put("shareId", item.shareId).put("owner", item.owner)

    private fun fromJson(json: JSONObject) = DriveItem(
        json.getString("name"), json.getBoolean("folder"),
        json.getString("driveId"), json.getString("documentId"), json.getString("zone"),
        json.getString("etag"), json.getLong("size"), json.getString("modifiedAt"),
        json.optString("createdAt"),
        json.optString("shareId").ifEmpty { null }, json.optString("owner").ifEmpty { null },
    )

    private companion object {
        const val TAG = "DriveIndex"
        const val PARALLEL = 4
        const val MAX_RESULTS = 300
        const val FRESH_MILLIS = 60_000L
    }
}
