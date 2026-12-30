package dev.cloudsaver.core

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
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

/** An authenticated session: where this account's services live. */
class Session internal constructor(
    internal val driveUrl: String,
    internal val documentUrl: String,
    internal val dsid: String,
)

private const val ZONE = "com.apple.CloudDocs"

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
            val url = chain.request().url.toString()
            val request = chain.request().newBuilder()
                .apply { cookies.get(url)?.let { header("Cookie", it) } }
                .build()
            chain.proceed(request).also { response ->
                response.headers("Set-Cookie").forEach { cookies.set(url, it) }
            }
        })
        .build()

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
        return Session(service("drivews"), service("docws"), dsid)
    }

    /** Sub-folders of [parent], by name. App libraries and folders shared by others are left out. */
    fun listFolders(session: Session, parent: Folder): List<Folder> {
        val query = JSONArray().put(
            JSONObject().put("drivewsid", parent.driveId).put("partialData", false),
        )
        val body = post("${session.driveUrl}/retrieveItemDetailsInFolders", session, query.toString())
        val items = JSONArray(body).getJSONObject(0).optJSONArray("items") ?: JSONArray()
        return (0 until items.length()).map(items::getJSONObject)
            .filter { it.optString("type") == "FOLDER" && it.optString("zone") == ZONE && !it.has("shareID") }
            .map { Folder(it.getString("drivewsid"), it.getString("docwsid"), it.getString("name")) }
            .sortedBy { it.name.lowercase() }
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

    private fun uploadToken(): String {
        val cookie = cookies.get(setupUrl).orEmpty().split(';').map { it.trim() }
            .firstOrNull { it.startsWith("X-APPLE-WEBAUTH-VALIDATE=") }
        return cookie?.let { TOKEN.find(it.substringAfter('='))?.groupValues?.get(1) }
            ?: throw SignInRequiredException("The iCloud session has no upload token")
    }

    private fun post(url: String, session: Session?, json: String, token: String? = null): String {
        val target = url.toHttpUrl().newBuilder()
            .addQueryParameter("clientBuildNumber", "2534Project66")
            .addQueryParameter("clientMasteringNumber", "2534B22")
            .addQueryParameter("clientId", clientId)
        session?.let { target.addQueryParameter("dsid", it.dsid) }
        token?.let { target.addQueryParameter("token", it) }
        return send(Request.Builder().url(target.build()).post(json.toRequestBody(TEXT)))
    }

    private fun send(request: Request.Builder): String {
        val call = http.newCall(
            request
                .header("Origin", "https://www.icloud.com")
                .header("Referer", "https://www.icloud.com/")
                .header("User-Agent", userAgent)
                .header("Accept", "application/json")
                .build(),
        )
        call.execute().use { response ->
            val body = response.body?.string().orEmpty()
            // Name the step without the query string, which carries account ids and tokens.
            val step = response.request.url.pathSegments.lastOrNull().orEmpty().take(40)
            when (response.code) {
                in 200..299 -> return body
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
        val TOKEN = Regex("""\bt=([^:"]+)""")
        val TEXT = "text/plain".toMediaType()
    }
}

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
