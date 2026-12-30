package dev.cloudsaver.core

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import java.util.Collections

class ICloudDriveTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer()
    private val requests = Collections.synchronizedList(mutableListOf<Pair<RecordedRequest, String>>())
    private val overrides = mutableMapOf<String, MockResponse>()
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
                            """{"dsInfo":{"dsid":"42"},"webservices":{"drivews":{"url":"$base/drive"},"docws":{"url":"$base/doc"}}}"""
                        "/drive/retrieveItemDetailsInFolders" -> """[{"items":[
                            {"type":"FOLDER","zone":"com.apple.CloudDocs","drivewsid":"d2","docwsid":"w2","name":"Work"},
                            {"type":"FILE","zone":"com.apple.CloudDocs","drivewsid":"d3","docwsid":"w3","name":"a"},
                            {"type":"APP_LIBRARY","zone":"com.apple.Pages","drivewsid":"d4","docwsid":"w4","name":"Pages"},
                            {"type":"FOLDER","zone":"com.apple.CloudDocs","drivewsid":"d5","docwsid":"w5","name":"Theirs","shareID":{}},
                            {"type":"FOLDER","zone":"com.apple.CloudDocs","drivewsid":"d1","docwsid":"w1","name":"android"}]}]"""
                        "/drive/createFolders" ->
                            """{"folders":[{"status":"OK","drivewsid":"d9","docwsid":"w9","name":"New"}]}"""
                        "/doc/ws/com.apple.CloudDocs/upload/web" -> """[{"document_id":"DOC","url":"$base/content?k=1"}]"""
                        "/content" ->
                            """{"singleFile":{"fileChecksum":"fc","wrappingKey":"wk","referenceChecksum":"rc","size":5,"receipt":"r"}}"""
                        "/doc/ws/com.apple.CloudDocs/update/documents" ->
                            """{"status":{"status_code":0},"results":[{"status":{"status_code":0}}]}"""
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

    @Test fun `creates folder`() {
        assertEquals(Folder("d9", "w9", "New"), drive.createFolder(drive.openSession(), Folder.ROOT, "New"))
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
