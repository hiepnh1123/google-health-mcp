package dev.cloudsaver.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Where session cookies live. On Android this is the WebView the user signed in with. */
interface CookieStore {
    /** Value for a `Cookie` request header, or null when there is none for [url]. */
    fun get(url: String): String?

    /** Stores one raw `Set-Cookie` header value. */
    fun set(url: String, setCookie: String)
}

/** A failure that trying again unchanged will not fix. */
open class ICloudException(message: String) : Exception(message)

/** The user has to sign in to (or approve access on) icloud.com again. */
class SignInRequiredException(message: String) : ICloudException(message)

/** Server-side or connection trouble; worth retrying later. */
class TemporaryICloudException(message: String) : IOException(message)

data class Folder(
    /** Id used by the listing service, `FOLDER::com.apple.CloudDocs::...`. */
    val driveId: String,
    /** Id used by the document service when a file is added to the folder. */
    val documentId: String,
    val name: String,
) {
    companion object {
        val ROOT = Folder("FOLDER::$ZONE::root", "root", "iCloud Drive")
    }
}

/** A file or folder as shown in iCloud Drive. */
data class DriveItem(
    val name: String,
    val isFolder: Boolean,
    val driveId: String,
    val documentId: String,
    val zone: String,
    /** Changes whenever the content does. */
    val etag: String = "",
    /** In bytes, -1 when iCloud gives none. */
    val size: Long = -1,
    /** ISO 8601, empty when iCloud gives none. */
    val modifiedAt: String = "",
    /** Like [modifiedAt]; the only date iCloud gives for folders. */
    val createdAt: String = "",
    /** JSON needed to list a folder that is shared. */
    val shareId: String? = null,
    /** Set when the file lives in someone else's shared folder. */
    val owner: String? = null,
) {
    companion object {
        val ROOT = DriveItem(Folder.ROOT.name, true, Folder.ROOT.driveId, Folder.ROOT.documentId, ZONE)
    }
}

/** An authenticated session: where this account's services live. */
class Session internal constructor(
    internal val driveUrl: String,
    internal val documentUrl: String,
    internal val dsid: String,
    /** Null when the account has no iCloud Photos on the web. */
    internal val photosUrl: String?,
    /** Where the photo library can be read; null like [photosUrl]. */
    internal val databaseUrl: String?,
)

private const val ZONE = "com.apple.CloudDocs"
private const val PHOTO_ZONE = "PrimarySync"

/**
 * Minimal client for the private web API that icloud.com itself uses for iCloud Drive.
 * Apple publishes no iCloud Drive API for Android, so this can break without notice.
 *
 * All calls block; run them off the main thread.
 */
class ICloudDrive(
    private val cookies: CookieStore,
    private val userAgent: String,
    private val setupUrl: String = "https://setup.icloud.com/setup/ws/1",
) {
    private val clientId = UUID.randomUUID().toString().uppercase()

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        // A network interceptor runs for every hop, so a redirect to another host
        // only ever receives the cookies that belong to that host.
        .addNetworkInterceptor(Interceptor { chain ->
            // Addresses for file contents come from server answers. Nothing is sent, not even
            // cookies, before this confirms that the server is Apple's and encrypted.
            if (!isTrusted(chain.request().url)) {
                throw ICloudException("Refused to send data to ${chain.request().url.host}")
            }
            val url = chain.request().url.toString()
            val request = chain.request().newBuilder()
                .apply { cookies.get(url)?.let { header("Cookie", it) } }
                .build()
            chain.proceed(request).also { response ->
                response.headers("Set-Cookie").forEach { cookies.set(url, it) }
            }
        })
        .build()

    private fun isTrusted(url: HttpUrl): Boolean {
        val setup = setupUrl.toHttpUrl()
        if (url.scheme == setup.scheme && url.host == setup.host) return true
        return url.isHttps && APPLE_HOSTS.any { url.host == it || url.host.endsWith(".$it") }
    }

    fun hasSessionCookie(): Boolean =
        cookies.get(setupUrl)?.contains("X-APPLE-WEBAUTH-TOKEN=") == true

    /** Checks the stored cookies with Apple, refreshes them, and finds the account's servers. */
    fun openSession(): Session {
        if (!hasSessionCookie()) throw SignInRequiredException("Not signed in to iCloud")
        val account = JSONObject(post("$setupUrl/validate", null, "null"))
        val services = account.optJSONObject("webservices")
        fun service(name: String) =
            services?.optJSONObject(name)?.optString("url").orEmpty().ifEmpty {
                throw SignInRequiredException("iCloud Drive is not available for this session ($name)")
            }
        val dsid = account.optJSONObject("dsInfo")?.optString("dsid").orEmpty()
        if (dsid.isEmpty()) throw SignInRequiredException("Sign-in is not complete")
        fun optional(name: String) = services?.optJSONObject(name)?.optString("url")?.ifEmpty { null }
        return Session(service("drivews"), service("docws"), dsid, optional("photosupload"), optional("ckdatabasews"))
    }

    /** Everything in [folder]: folders first, then files, by name. */
    fun list(session: Session, folder: DriveItem): List<DriveItem> {
        val query = JSONObject().put("drivewsid", folder.driveId).put("partialData", false)
        folder.shareId?.let { query.put("shareID", JSONObject(it)) }
        val body = post("${session.driveUrl}/retrieveItemDetailsInFolders", session, JSONArray().put(query).toString())
        val details = JSONArray(body).getJSONObject(0)
        val items = details.optJSONArray("items")
        if (items == null) {
            val status = details.optString("status", "OK")
            if (status != "OK") throw ICloudException("iCloud could not open the folder ($status)")
            return emptyList()
        }
        return (0 until items.length()).map(items::getJSONObject)
            .filter { it.optString("type") in setOf("FILE", "FOLDER", "APP_LIBRARY") }
            .map(::toItem)
            .let { found -> SortOrder.NAME_ASC.sort(found) { it } }
    }

    private fun toItem(json: JSONObject): DriveItem {
        val driveId = json.getString("drivewsid")
        val extension = json.optString("extension")
        val shareId = json.optJSONObject("shareID")
        val shared = shareId != null || json.has("share")
        val inSharedFolder = driveId.substringBefore("::") in setOf("FILE_IN_SHARED_FOLDER", "FOLDER_IN_SHARED_FOLDER")
        return DriveItem(
            name = json.optString("name", driveId) + if (extension.isEmpty()) "" else ".$extension",
            isFolder = json.getString("type") != "FILE",
            driveId = driveId,
            documentId = json.optString("docwsid"),
            zone = json.optString("zone", ZONE),
            etag = json.optString("etag"),
            size = json.optLong("size", -1),
            modifiedAt = json.optString("dateModified"),
            createdAt = json.optString("dateCreated"),
            shareId = shareId?.toString(),
            owner = json.optJSONObject("owner")?.optString("ownerRecordName")
                ?.takeIf { it.isNotEmpty() && shared && inSharedFolder },
        )
    }

    /** Folders in [parent] that can be uploaded to: no app libraries, nothing shared. */
    fun listFolders(session: Session, parent: Folder): List<Folder> =
        list(session, DriveItem(parent.name, true, parent.driveId, parent.documentId, ZONE))
            .filter { it.isFolder && it.zone == ZONE && it.shareId == null && it.driveId.startsWith("FOLDER::") }
            .map { Folder(it.driveId, it.documentId, it.name) }

    /**
     * Downloads [item] into [target], which appears only once it is complete.
     *
     * Returns true when the document is a package (a folder Apple shows as one file);
     * iCloud delivers those as a zip archive.
     */
    fun download(
        session: Session,
        item: DriveItem,
        target: File,
        onProgress: (received: Long, total: Long) -> Unit = { _, _ -> },
    ): Boolean {
        // iCloud answers 400 for empty files.
        if (item.size == 0L) {
            target.writeBytes(ByteArray(0))
            return false
        }
        val address = session.documentUrl.toHttpUrl().newBuilder()
            .addPathSegments("ws").addPathSegment(item.zone).addPathSegments("download/by_id")
        item.owner?.let(address::addPathSegment)
        address.addQueryParameter("document_id", item.documentId)
        val answer = JSONObject(send(Request.Builder().url(signed(address, session, null))))
        fun link(kind: String) = answer.optJSONObject(kind)?.optString("url")?.ifEmpty { null }
        val data = link("data_token")
        val url = data ?: link("package_token") ?: throw ICloudException("iCloud gave no download link")

        save(url, item.size, target, onProgress)
        return data == null
    }

    private fun save(url: String, expected: Long, target: File, onProgress: (Long, Long) -> Unit) {
        // A cancelled download may still be cleaning up while the next one for the same file starts.
        val part = File("${target.path}.${UUID.randomUUID()}.part")
        try {
            execute(Request.Builder().url(url)) { response ->
                val body = response.body ?: throw TemporaryICloudException("Empty answer from iCloud")
                val total = body.contentLength().takeIf { it > 0 } ?: expected
                part.outputStream().use { output ->
                    val input = body.byteStream()
                    val buffer = ByteArray(64 * 1024)
                    var received = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        received += read
                        onProgress(received, total)
                    }
                }
            }
            if (!part.renameTo(target)) throw IOException("Cannot save the file")
        } finally {
            part.delete()
        }
    }

    fun createFolder(session: Session, parent: Folder, name: String): Folder {
        val body = JSONObject()
            .put("destinationDrivewsId", parent.driveId)
            .put(
                "folders",
                JSONArray().put(
                    JSONObject()
                        .put("clientId", "FOLDER::UNKNOWN_ZONE::TempId-${UUID.randomUUID()}")
                        .put("name", name),
                ),
            )
        val created = JSONObject(post("${session.driveUrl}/createFolders", session, body.toString()))
            .getJSONArray("folders").getJSONObject(0)
        val status = created.optString("status", "OK")
        if (status != "OK") throw ICloudException("iCloud could not create the folder ($status)")
        return Folder(created.getString("drivewsid"), created.getString("docwsid"), created.optString("name", name))
    }

    /**
     * Uploads [file] into the folder whose document id is [folderId].
     *
     * Three steps: reserve a document, send the bytes to the content server, then add
     * the document to the folder. Nothing is visible in iCloud Drive before the last one.
     */
    fun upload(
        session: Session,
        folderId: String,
        file: File,
        name: String,
        mimeType: String?,
        modifiedAt: Long,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
    ) {
        val size = file.length()
        val token = uploadToken()

        val reservation = JSONArray(
            post(
                "${session.documentUrl}/ws/$ZONE/upload/web",
                session,
                JSONObject()
                    .put("filename", name)
                    .put("type", "FILE")
                    .put("content_type", mimeType.orEmpty())
                    .put("size", size)
                    .toString(),
                token,
            ),
        ).getJSONObject(0)
        val documentId = reservation.getString("document_id")

        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart(name, name, FileBody(file, size, onProgress))
            .build()
        val content = JSONObject(send(Request.Builder().url(reservation.getString("url")).post(multipart)))
            .getJSONObject("singleFile")
        val received = content.getLong("size")
        if (received != size) throw TemporaryICloudException("iCloud received $received of $size bytes")

        val data = JSONObject()
            .put("signature", content.getString("fileChecksum"))
            .put("wrapping_key", content.getString("wrappingKey"))
            .put("reference_signature", content.getString("referenceChecksum"))
            .put("size", received)
        // Absent for empty files.
        content.optString("receipt").takeIf { it.isNotEmpty() }?.let { data.put("receipt", it) }

        val committed = JSONObject(
            post(
                "${session.documentUrl}/ws/$ZONE/update/documents",
                session,
                JSONObject()
                    .put("data", data)
                    .put("command", "add_file")
                    .put("create_short_guid", true)
                    .put("document_id", documentId)
                    .put("path", JSONObject().put("starting_document_id", folderId).put("path", name))
                    // Keep both files when the name is taken; never overwrite.
                    .put("allow_conflict", true)
                    .put(
                        "file_flags",
                        JSONObject().put("is_writable", true).put("is_executable", false).put("is_hidden", false),
                    )
                    .put("mtime", modifiedAt)
                    .put("btime", modifiedAt)
                    .toString(),
                token,
            ),
        )
        // This call can answer HTTP 200 and still report a failure inside the body.
        val results = committed.optJSONArray("results") ?: JSONArray()
        for (i in 0 until results.length()) {
            val status = results.getJSONObject(i).optJSONObject("status") ?: continue
            val code = status.optInt("status_code")
            if (code != 0) {
                throw ICloudException("iCloud refused the file: ${status.optString("error_message")} ($code)")
            }
        }
    }

    /**
     * Adds [file] to the iCloud Photos library. Returns false when the library has it already.
     *
     * Like [upload] this reserves a place, sends the bytes, and then registers the photo.
     */
    fun uploadPhoto(
        session: Session,
        file: File,
        name: String,
        modifiedAt: Long,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
    ): Boolean {
        val service = session.photosUrl ?: throw ICloudException("iCloud Photos is not available for this account")
        val size = file.length()
        val id = UUID.randomUUID().toString()
        val reserved = JSONObject(
            post(
                "$service/photosupload/createUploadUrl",
                session,
                JSONObject().put("zoneName", PHOTO_ZONE).put("assets", JSONObject().put(id, size)).toString(),
                type = JSON,
            ),
        )
        val url = reserved.optJSONObject("uploadUrls")?.optString(id)?.ifEmpty { null }
            ?: throw ICloudException("iCloud Photos gave no upload address")

        val receipt = JSONObject(send(Request.Builder().url(url).post(FileBody(file, size, onProgress))))
            .getJSONObject("singleFile")
        val received = receipt.optLong("size", size)
        if (received != size) throw TemporaryICloudException("iCloud received $received of $size bytes")

        val zone = TimeZone.getDefault()
        val photo = JSONObject()
            .put("fileName", name)
            .put("lastModDate", modifiedAt)
            // Minutes from local time to UTC, the way browsers count.
            .put("timeZoneOffset", -zone.getOffset(modifiedAt) / 60_000)
            .put("singleFileUploadRequest", receipt)
        val results = JSONArray(
            post(
                "$service/photosupload/putAsset",
                session,
                JSONObject()
                    .put("zoneName", PHOTO_ZONE)
                    .put("files", JSONArray().put(photo))
                    .put("localTimeZoneId", zone.id)
                    .put("importGroup", id)
                    .toString(),
                type = JSON,
            ),
        )
        if (results.length() != 1) throw ICloudException("iCloud Photos gave an unexpected answer")
        val response = results.getJSONObject(0).optJSONObject("response")
        val status = response?.optInt("status") ?: 0
        return when {
            status == 409 -> false
            status < 400 -> true
            response?.optBoolean("isRetryable") == true ->
                throw TemporaryICloudException("iCloud Photos is unavailable ($status)")
            else -> throw ICloudException("iCloud Photos refused the photo ($status)")
        }
    }

    private fun photoQuery(session: Session, path: String, body: JSONObject): JSONObject {
        val database = session.databaseUrl ?: throw ICloudException("iCloud Photos is not available for this account")
        val url = "$database/database/1/com.apple.photos.cloud/production/private/$path?remapEnums=true&getCurrentSyncToken=true"
        return JSONObject(post(url, session, body.toString()))
    }

    private fun photoZone() = JSONObject().put("zoneName", PHOTO_ZONE).put("zoneType", "REGULAR_CUSTOM_ZONE")

    private fun filter(name: String, comparator: String, type: String, value: Any) = JSONObject()
        .put("fieldName", name).put("comparator", comparator)
        .put("fieldValue", JSONObject().put("type", type).put("value", value))

    /** Number of photos and videos in the library, or 0 when iCloud does not say. */
    internal fun photoCount(session: Session): Int {
        val ids = JSONArray().put("CPLAssetByAssetDateWithoutHiddenOrDeleted")
        val query = JSONObject().put("recordType", "HyperionIndexCountLookup")
            .put("filterBy", filter("indexCountID", "IN", "STRING_LIST", ids))
        val batch = JSONArray().put(
            JSONObject().put("resultsLimit", 1).put("query", query).put("zoneWide", true).put("zoneID", photoZone()),
        )
        val answer = photoQuery(session, "internal/records/query/batch", JSONObject().put("batch", batch))
        return answer.optJSONArray("batch")?.optJSONObject(0)?.optJSONArray("records")?.optJSONObject(0)
            ?.optJSONObject("fields")?.optJSONObject("itemCount")?.optInt("value") ?: 0
    }

    /** Up to [limit] photos from position [rank] of the library, going up or down. */
    internal fun photosAt(session: Session, rank: Int, descending: Boolean, limit: Int): List<Photo> {
        val query = JSONObject().put("recordType", "CPLAssetAndMasterByAssetDateWithoutHiddenOrDeleted").put(
            "filterBy",
            JSONArray()
                .put(filter("direction", "EQUALS", "STRING", if (descending) "DESCENDING" else "ASCENDING"))
                .put(filter("startRank", "EQUALS", "INT64", rank)),
        )
        val body = JSONObject()
            .put("query", query)
            .put("zoneID", photoZone())
            .put("desiredKeys", JSONArray(PHOTO_KEYS))
            // Every photo takes two records.
            .put("resultsLimit", limit * 2)
        return parsePhotos(photoQuery(session, "records/query", body).optJSONArray("records") ?: JSONArray())
    }

    /** Downloads one version of a photo into [target], which appears only once it is complete. */
    fun download(file: PhotoFile, target: File, onProgress: (received: Long, total: Long) -> Unit = { _, _ -> }) = try {
        save(file.url, file.size, target, onProgress)
    } catch (e: SignInRequiredException) {
        // These addresses carry their own permission, so a refusal is about the address.
        throw TemporaryICloudException("The link to this photo has expired; reload the list")
    }

    private fun uploadToken(): String {
        val cookie = cookies.get(setupUrl).orEmpty().split(';').map { it.trim() }
            .firstOrNull { it.startsWith("X-APPLE-WEBAUTH-VALIDATE=") }
        return cookie?.let { TOKEN.find(it.substringAfter('='))?.groupValues?.get(1) }
            ?: throw SignInRequiredException("The iCloud session has no upload token")
    }

    private fun post(
        url: String,
        session: Session?,
        json: String,
        token: String? = null,
        type: MediaType = TEXT,
    ): String {
        val target = signed(url.toHttpUrl().newBuilder(), session, token)
        return send(Request.Builder().url(target).post(json.toRequestBody(type)))
    }

    private fun signed(target: HttpUrl.Builder, session: Session?, token: String?): HttpUrl {
        target.addQueryParameter("clientBuildNumber", "2534Project66")
            .addQueryParameter("clientMasteringNumber", "2534B22")
            .addQueryParameter("clientId", clientId)
        session?.let { target.addQueryParameter("dsid", it.dsid) }
        token?.let { target.addQueryParameter("token", it) }
        return target.build()
    }

    private fun send(request: Request.Builder): String = execute(request) { it.body?.string().orEmpty() }

    private fun <T> execute(request: Request.Builder, read: (Response) -> T): T {
        val call = http.newCall(
            request
                .header("Origin", "https://www.icloud.com")
                .header("Referer", "https://www.icloud.com/")
                .header("User-Agent", userAgent)
                .header("Accept", "application/json")
                .build(),
        )
        call.execute().use { response ->
            // Name the step without the query string, which carries account ids and tokens.
            val step = response.request.url.pathSegments.lastOrNull().orEmpty().take(40)
            when (response.code) {
                in 200..299 -> return read(response)
                401, 403, 409, 421, 450 ->
                    throw SignInRequiredException("iCloud asked to sign in again (HTTP ${response.code})")
                408, 429, in 500..599 ->
                    throw TemporaryICloudException("iCloud is unavailable at $step (HTTP ${response.code})")
                else -> throw ICloudException("iCloud rejected $step (HTTP ${response.code})")
            }
        }
    }

    private class FileBody(
        private val file: File,
        private val size: Long,
        private val onProgress: (Long, Long) -> Unit,
    ) : RequestBody() {
        override fun contentType() = "application/octet-stream".toMediaType()
        override fun contentLength() = size
        override fun writeTo(sink: BufferedSink) {
            var sent = 0L
            file.source().use { source ->
                while (true) {
                    val read = source.read(sink.buffer, 64 * 1024)
                    if (read == -1L) break
                    sink.emitCompleteSegments()
                    sent += read
                    onProgress(sent, size)
                }
            }
        }
    }

    private companion object {
        val APPLE_HOSTS = listOf("icloud.com", "icloud-content.com", "apple.com")
        val JSON = "application/json".toMediaType()
        val TOKEN = Regex("""\bt=([^:"]+)""")
        val TEXT = "text/plain".toMediaType()
    }
}

/**
 * Form of a name used for searching: no case and no accents, so "bao cao" finds "Báo cáo".
 * It also makes the two ways of storing an accented letter equal; Macs often use the other one.
 */
fun searchKey(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD)
    .replace(ACCENTS, "").lowercase(Locale.ROOT).replace('đ', 'd')

private val ACCENTS = Regex("""\p{Mn}+""")

/** Turns a display name from another app into one iCloud Drive accepts. */
fun safeFileName(name: String?): String {
    val cleaned = name.orEmpty().map { if (it == '/' || it.isISOControl()) '_' else it }
        .joinToString("").trim()
    if (cleaned.isEmpty() || cleaned.all { it == '.' }) return "file"
    // Apple file systems limit a name to 255 UTF-8 bytes; keep the extension.
    val extension = cleaned.substringAfterLast('.', "").takeIf { it.length in 1..15 }?.let { ".$it" }.orEmpty()
    var stem = cleaned.removeSuffix(extension)
    while ((stem + extension).toByteArray().size > 255) {
        stem = stem.dropLast(if (stem.last().isLowSurrogate()) 2 else 1)
    }
    return stem + extension
}
