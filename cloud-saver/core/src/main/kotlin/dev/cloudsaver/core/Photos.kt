package dev.cloudsaver.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** One stored version of a photo. The address is signed and stops working after a while. */
data class PhotoFile(val url: String, val size: Long, val type: String)

data class Photo(
    val id: String,
    val name: String,
    val isVideo: Boolean,
    /** Milliseconds since 1970. */
    val takenAt: Long,
    val seconds: Int,
    val thumbnail: PhotoFile?,
    /** A JPEG large enough for a phone screen; of a video, its first picture. */
    val preview: PhotoFile?,
    /** As it looks now: the edited version if there is one, or else the original. */
    val full: PhotoFile?,
    /** A smaller copy of a video, quicker to play. */
    val video: PhotoFile?,
)

/** Loads the iCloud Photos library page by page, newest first. Blocking; use from one thread at a time. */
class PhotoPager(private val drive: ICloudDrive, private val pageSize: Int = 100) {
    private var session: Session? = null
    private var descending = false
    private var rank = 0
    private val seen = HashSet<String>()
    var atEnd = false
        private set

    /** The next photos; an empty list means that there are no more. */
    fun next(): List<Photo> {
        while (!atEnd) {
            val page = if (session == null) first() else drive.photosAt(session!!, rank, descending, pageSize)
            rank += if (descending) -page.size else page.size
            if (page.isEmpty() || rank < 0) atEnd = true
            val fresh = page.filter { seen.add(it.id) }
            if (fresh.isNotEmpty()) return fresh.sortedByDescending { it.takenAt }
        }
        return emptyList()
    }

    /** Apple does not say which end of its index is the newest, so look at both. */
    private fun first(): List<Photo> {
        val opened = drive.openSession()
        val count = drive.photoCount(opened)
        val start = drive.photosAt(opened, 0, false, pageSize)
        val end = if (count > start.size) drive.photosAt(opened, count - 1, true, pageSize) else emptyList()
        descending = (end.maxOfOrNull { it.takenAt } ?: Long.MIN_VALUE) > (start.maxOfOrNull { it.takenAt } ?: Long.MIN_VALUE)
        rank = if (descending) count - 1 else 0
        session = opened
        return if (descending) end else start
    }
}

/** What is asked for, and nothing more: in particular not where a photo was taken. */
internal val PHOTO_KEYS = listOf(
    "recordName", "masterRef", "assetDate", "duration", "filenameEnc", "itemType", "isDeleted",
    "resJPEGThumbRes", "resJPEGThumbFileType", "resJPEGMedRes", "resJPEGMedFileType",
    "resJPEGFullRes", "resJPEGFullFileType", "resVidFullRes", "resVidFullFileType",
    "resVidMedRes", "resVidMedFileType", "resOriginalRes", "resOriginalFileType",
)

/** Pairs the two records iCloud keeps per photo: the stored file, and the photo as edited. */
internal fun parsePhotos(records: JSONArray): List<Photo> {
    val all = (0 until records.length()).map(records::getJSONObject)
    val masters = all.filter { it.optString("recordType") == "CPLMaster" }.associateBy { it.optString("recordName") }
    return all.filter { it.optString("recordType") == "CPLAsset" }.mapNotNull { asset ->
        val edited = asset.optJSONObject("fields") ?: return@mapNotNull null
        val master = (edited.value("masterRef") as? JSONObject)?.optString("recordName")?.let(masters::get)
            ?.optJSONObject("fields") ?: return@mapNotNull null
        if ((edited.value("isDeleted") as? Number)?.toInt() == 1) return@mapNotNull null

        fun file(key: String) = edited.file(key) ?: master.file(key)
        val type = master.value("itemType") as? String ?: ""
        val isVideo = type in VIDEO_TYPES
        val full = (if (isVideo) edited.file("resVidFull") else edited.file("resJPEGFull")) ?: master.file("resOriginal")
        val id = asset.getString("recordName")
        Photo(
            id = id,
            name = fileName(master.value("filenameEnc") as? String, full?.type ?: type, id),
            isVideo = isVideo,
            takenAt = (edited.value("assetDate") as? Number)?.toLong() ?: 0,
            seconds = (edited.value("duration") as? Number)?.toInt() ?: 0,
            thumbnail = file("resJPEGThumb") ?: file("resJPEGMed"),
            preview = file("resJPEGMed") ?: file("resJPEGThumb"),
            full = full,
            video = if (isVideo) file("resVidMed") ?: full else null,
        )
    }
}

private val VIDEO_TYPES = setOf("com.apple.quicktime-movie", "public.mpeg-4", "com.apple.m4v-video")

private val EXTENSIONS = mapOf(
    "public.jpeg" to "jpg", "public.png" to "png", "public.heic" to "heic", "public.heif" to "heif",
    "com.compuserve.gif" to "gif", "org.webmproject.webp" to "webp",
    "com.apple.quicktime-movie" to "mov", "public.mpeg-4" to "mp4", "com.apple.m4v-video" to "m4v",
)

private fun JSONObject.value(key: String): Any? = optJSONObject(key)?.opt("value")

private fun JSONObject.file(key: String): PhotoFile? {
    val resource = value("${key}Res") as? JSONObject ?: return null
    // Apple leaves a place in the address for a name of our choice.
    val url = resource.optString("downloadURL").replace("\${f}", "file").ifEmpty { return null }
    return PhotoFile(url, resource.optLong("size", -1), value("${key}FileType") as? String ?: "")
}

/** The name as stored, with the extension of the version that is downloaded. */
private fun fileName(encoded: String?, type: String, id: String): String {
    val stored = encoded?.let {
        runCatching { String(Base64.getDecoder().decode(it)) }.getOrDefault(it)
    } ?: id.take(12)
    val extension = EXTENSIONS[type] ?: return safeFileName(stored)
    val current = stored.substringAfterLast('.', "").lowercase().replace("jpeg", "jpg")
    return safeFileName(if (current == extension) stored else stored.substringBeforeLast('.') + "." + extension)
}
