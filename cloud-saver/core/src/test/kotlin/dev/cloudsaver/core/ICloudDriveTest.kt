package dev.cloudsaver.core

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.Collections

class ICloudDriveTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer()
    private val requests = Collections.synchronizedList(mutableListOf<Pair<RecordedRequest, String>>())
    private val overrides = mutableMapOf<String, MockResponse>()
    private var photoStatus = 200
    private val cookies = object : CookieStore {
        var header: String? = "X-APPLE-WEBAUTH-TOKEN=abc; X-APPLE-WEBAUTH-VALIDATE=\"v=1:t=TOK==:x=2\""
        val stored = mutableListOf<String>()
        override fun get(url: String) = header
        override fun set(url: String, setCookie: String) { stored += setCookie }
    }
    private lateinit var drive: ICloudDrive

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request to request.body.readUtf8()
                val path = request.requestUrl!!.encodedPath
                overrides[path]?.let { return it }
                val base = server.url("").toString().trimEnd('/')
                return MockResponse().setBody(
                    when (path) {
                        "/setup/validate" ->
                            """{"dsInfo":{"dsid":"42"},"webservices":{"drivews":{"url":"$base/drive"},"docws":{"url":"$base/doc"},"photosupload":{"url":"$base/ph"}}}"""
                        "/drive/retrieveItemDetailsInFolders" -> """[{"items":[
                            {"type":"FOLDER","zone":"com.apple.CloudDocs","drivewsid":"FOLDER::com.apple.CloudDocs::d2","docwsid":"w2","name":"Work"},
                            {"type":"FILE","zone":"com.apple.CloudDocs","drivewsid":"FOLDER::com.apple.CloudDocs::d3","docwsid":"w3","name":"a"},
                            {"type":"APP_LIBRARY","zone":"com.apple.Pages","drivewsid":"FOLDER::com.apple.CloudDocs::d4","docwsid":"w4","name":"Pages"},
                            {"type":"FOLDER","zone":"com.apple.CloudDocs","drivewsid":"FOLDER::com.apple.CloudDocs::d5","docwsid":"w5","name":"Theirs","shareID":{}},
                            {"type":"FOLDER","zone":"com.apple.CloudDocs","drivewsid":"FOLDER::com.apple.CloudDocs::d1","docwsid":"w1","name":"android"}]}]"""
                        "/drive/createFolders" ->
                            """{"folders":[{"status":"OK","drivewsid":"FOLDER::com.apple.CloudDocs::d9","docwsid":"w9","name":"New"}]}"""
                        "/doc/ws/com.apple.CloudDocs/upload/web" -> """[{"document_id":"DOC","url":"$base/content?k=1"}]"""
                        "/content" ->
                            """{"singleFile":{"fileChecksum":"fc","wrappingKey":"wk","referenceChecksum":"rc","size":5,"receipt":"r"}}"""
                        "/doc/ws/com.apple.CloudDocs/update/documents" ->
                            """{"status":{"status_code":0},"results":[{"status":{"status_code":0}}]}"""
                        "/ph/photosupload/createUploadUrl" ->
                            """{"uploadUrls":{"${JSONObject(requests.last().second).getJSONObject("assets").keys().next()}":"$base/content?p=1"}}"""
                        "/ph/photosupload/putAsset" -> """[{"cplAsset":"A","response":{"status":$photoStatus}}]"""
                        else -> error("unexpected $path")
                    },
                ).addHeader("Set-Cookie", "fresh=1; Path=/")
            }
        }
        server.start()
        drive = ICloudDrive(cookies, "UA", server.url("/setup").toString())
    }

    @After fun stop() = server.shutdown()

    private fun upload(name: String = "ảnh.jpg") {
        val file = tmp.newFile().apply { writeText("hello") }
        drive.upload(drive.openSession(), "w1", file, name, "image/jpeg", 1_700_000_000_123)
    }

    @Test fun `upload reserves, sends and commits`() {
        upload()
        assertEquals(
            listOf("/setup/validate", "/doc/ws/com.apple.CloudDocs/upload/web", "/content", "/doc/ws/com.apple.CloudDocs/update/documents"),
            requests.map { it.first.requestUrl!!.encodedPath },
        )
        val (reserve, reserveBody) = requests[1]
        assertEquals("TOK==", reserve.requestUrl!!.queryParameter("token"))
        assertEquals("42", reserve.requestUrl!!.queryParameter("dsid"))
        assertEquals(5, JSONObject(reserveBody).getInt("size"))
        assertEquals("ảnh.jpg", JSONObject(reserveBody).getString("filename"))

        assertTrue(requests[2].second.contains("filename=\"ảnh.jpg\""))
        assertTrue(requests[2].second.contains("\r\n\r\nhello\r\n"))

        val commit = JSONObject(requests[3].second)
        assertEquals("w1", commit.getJSONObject("path").getString("starting_document_id"))
        assertEquals("DOC", commit.getString("document_id"))
        assertEquals("r", commit.getJSONObject("data").getString("receipt"))
        assertEquals(1_700_000_000_123, commit.getLong("mtime"))
        assertTrue(commit.getBoolean("allow_conflict"))
    }

    @Test fun `cookies are sent and refreshed`() {
        drive.openSession()
        assertEquals(cookies.header, requests[0].first.getHeader("Cookie"))
        assertEquals(listOf("fresh=1; Path=/"), cookies.stored)
    }

    @Test fun `failure reported inside a 200 commit is not a success`() {
        overrides["/doc/ws/com.apple.CloudDocs/update/documents"] =
            MockResponse().setBody("""{"results":[{"status":{"status_code":7,"error_message":"no parent"}}]}""")
        val error = assertThrows(ICloudException::class.java) { upload() }
        assertTrue(error.message!!.contains("no parent"))
    }

    @Test fun `short upload is never committed`() {
        overrides["/content"] = MockResponse().setBody(
            """{"singleFile":{"fileChecksum":"fc","wrappingKey":"wk","referenceChecksum":"rc","size":3}}""",
        )
        assertThrows(TemporaryICloudException::class.java) { upload() }
        assertFalse(requests.any { it.first.path!!.contains("update/documents") })
    }

    @Test fun `status codes map to the right remedy`() {
        overrides["/setup/validate"] = MockResponse().setResponseCode(421)
        assertThrows(SignInRequiredException::class.java) { drive.openSession() }
        overrides["/setup/validate"] = MockResponse().setResponseCode(503)
        assertThrows(TemporaryICloudException::class.java) { drive.openSession() }
        cookies.header = null
        assertThrows(SignInRequiredException::class.java) { drive.openSession() }
    }

    @Test fun `lists only folders that can be uploaded to`() {
        assertEquals(listOf("android", "Work"), drive.listFolders(drive.openSession(), Folder.ROOT).map { it.name })
    }

    @Test fun `browsing shows files with extensions, app folders and shares`() {
        overrides["/drive/retrieveItemDetailsInFolders"] = MockResponse().setBody("""[{"items":[
            {"type":"FILE","zone":"com.apple.CloudDocs","drivewsid":"FILE::z::1","docwsid":"1","name":"b","extension":"pdf","size":9,"etag":"e"},
            {"type":"APP_LIBRARY","zone":"com.apple.Pages","drivewsid":"FOLDER::com.apple.Pages::documents","docwsid":"documents","name":"Pages"},
            {"type":"FILE","zone":"com.apple.CloudDocs","drivewsid":"FILE_IN_SHARED_FOLDER::z::2","docwsid":"2","name":"a",
             "shareID":{"shareName":"s"},"owner":{"ownerRecordName":"_own"}}]}]""")
        val items = drive.list(drive.openSession(), DriveItem.ROOT.copy(shareId = """{"shareName":"s"}"""))
        assertEquals(listOf("Pages", "a", "b.pdf"), items.map { it.name })
        assertTrue(items[0].isFolder)
        assertEquals("unknown is not empty", -1, items[1].size)
        assertEquals("_own", items[1].owner)
        assertEquals(null, items[2].owner)
        assertTrue(requests.last().second.contains("\"shareID\":{\"shareName\":\"s\"}"))
    }

    @Test fun `a folder that cannot be opened is not shown as empty`() {
        overrides["/drive/retrieveItemDetailsInFolders"] = MockResponse().setBody("""[{"status":"ID_INVALID"}]""")
        assertThrows(ICloudException::class.java) { drive.list(drive.openSession(), DriveItem.ROOT) }
    }

    private val remote = DriveItem("a.txt", false, "FILE::z::D", "D", "com.apple.CloudDocs", size = 7)

    private fun offer(kind: String, owner: String = "") {
        overrides["/doc/ws/com.apple.CloudDocs/download/by_id$owner"] =
            MockResponse().setBody("""{"$kind":{"url":"${server.url("/blob?sig=1")}"}}""")
    }

    @Test fun `downloads a file`() {
        offer("data_token")
        overrides["/blob"] = MockResponse().setBody("content")
        val target = tmp.root.resolve("out")
        var last = 0L to 0L
        assertFalse(drive.download(drive.openSession(), remote, target) { a, b -> last = a to b })
        assertEquals("content", target.readText())
        assertEquals(7L to 7L, last)
        assertEquals("D", requests[1].first.requestUrl!!.queryParameter("document_id"))
        assertEquals("/blob?sig=1", requests[2].first.path)
    }

    @Test fun `downloads packages and shared files`() {
        offer("package_token", "/_own")
        overrides["/blob"] = MockResponse().setBody("zip")
        assertTrue(drive.download(drive.openSession(), remote.copy(owner = "_own"), tmp.root.resolve("out")))
    }

    @Test fun `interrupted download leaves nothing behind`() {
        offer("data_token")
        overrides["/blob"] = MockResponse().setBody("content").setHeader("Content-Length", 100)
            .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
        assertThrows(IOException::class.java) { drive.download(drive.openSession(), remote, tmp.root.resolve("out")) }
        assertEquals(0, tmp.root.list()!!.size)
    }

    @Test fun `empty file needs no download`() {
        val target = tmp.root.resolve("out")
        drive.download(drive.openSession(), remote.copy(size = 0), target)
        assertEquals(0, target.length())
        assertEquals(1, requests.size)
    }

    private fun uploadPhoto() = drive.uploadPhoto(
        drive.openSession(), tmp.newFile().apply { writeText("hello") }, "ảnh.jpg", 1_700_000_000_123,
    )

    @Test fun `uploads a photo to the library`() {
        assertTrue(uploadPhoto())
        assertEquals("hello", requests[2].second)
        val body = JSONObject(requests[3].second)
        assertEquals("PrimarySync", body.getString("zoneName"))
        val file = body.getJSONArray("files").getJSONObject(0)
        assertEquals("ảnh.jpg", file.getString("fileName"))
        assertEquals("wk", file.getJSONObject("singleFileUploadRequest").getString("wrappingKey"))
    }

    @Test fun `photo already there is fine, refused photo is an error`() {
        photoStatus = 409
        assertFalse(uploadPhoto())
        photoStatus = 400
        assertThrows(ICloudException::class.java) { uploadPhoto() }
    }

    @Test fun `nothing is sent to a server that is not Apple's`() {
        val other = MockWebServer().apply { start() }
        val stranger = other.url("/x").newBuilder().host("localhost.localdomain").build().toString()
            .takeIf { runCatching { java.net.InetAddress.getByName("localhost.localdomain") }.isSuccess }
            ?: other.url("/x").newBuilder().host("127.0.0.1").build().toString()
        // Directly, and by way of a redirect.
        overrides["/doc/ws/com.apple.CloudDocs/upload/web"] =
            MockResponse().setBody("""[{"document_id":"D","url":"$stranger"}]""")
        assertThrows(ICloudException::class.java) { upload() }
        overrides["/doc/ws/com.apple.CloudDocs/upload/web"] =
            MockResponse().setResponseCode(307).setHeader("Location", stranger)
        assertThrows(ICloudException::class.java) { upload() }
        assertEquals(0, other.requestCount)
        other.shutdown()
    }

    @Test fun `creates folder`() {
        assertEquals(Folder("FOLDER::com.apple.CloudDocs::d9", "w9", "New"), drive.createFolder(drive.openSession(), Folder.ROOT, "New"))
    }

    @Test fun `search ignores accents, case and how accents are stored`() {
        assertEquals("dien thoai bao cao.pdf", searchKey("Điện Thoại BÁO CÁO.pdf"))
        assertEquals(searchKey("\u1ebf"), searchKey("e\u0302\u0301"))
    }

    @Test fun `file names are made safe`() {
        assertEquals("a_b.txt", safeFileName("a/b.txt"))
        assertEquals("file", safeFileName(" "))
        assertEquals("file", safeFileName(".."))
        assertEquals(".env", safeFileName(".env"))
        val long = safeFileName("ế".repeat(300) + ".pdf")
        assertTrue(long.endsWith(".pdf") && long.toByteArray().size <= 255)
        assertTrue(safeFileName("😀".repeat(100) + ".png").toByteArray().size <= 255)
    }
}
