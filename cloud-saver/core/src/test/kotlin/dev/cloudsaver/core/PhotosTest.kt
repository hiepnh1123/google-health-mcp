package dev.cloudsaver.core

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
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
import java.util.Base64

class PhotosTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer()
    private val cookies = object : CookieStore {
        override fun get(url: String) = "X-APPLE-WEBAUTH-TOKEN=a"
        override fun set(url: String, setCookie: String) = Unit
    }

    /** Dates in the order of the server's index. */
    private var library = listOf<Long>()
    private var count: Int? = null
    private var blobStatus = 200
    private val queries = mutableListOf<JSONObject>()

    private fun value(v: Any) = JSONObject().put("value", v)
    private fun resource(url: String) = value(JSONObject().put("size", 4).put("downloadURL", url))

    private fun records(date: Long) = listOf(
        JSONObject().put("recordType", "CPLMaster").put("recordName", "M$date").put(
            "fields",
            JSONObject().put("filenameEnc", value(Base64.getEncoder().encodeToString("IMG_$date.HEIC".toByteArray())))
                .put("itemType", value("public.heic"))
                .put("resOriginalFileType", value("public.heic"))
                .put("resOriginalRes", resource("${server.url("/blob")}/\${f}"))
                .put("resJPEGThumbRes", resource("${server.url("/blob")}")),
        ),
        JSONObject().put("recordType", "CPLAsset").put("recordName", "A$date").put(
            "fields",
            JSONObject().put("masterRef", value(JSONObject().put("recordName", "M$date"))).put("assetDate", value(date)),
        ),
    )

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                val base = server.url("").toString().trimEnd('/')
                if (path.startsWith("/blob")) return MockResponse().setResponseCode(blobStatus).setBody("jpeg")
                val body = request.body.readUtf8()
                if (path == "/setup/validate") {
                    return MockResponse().setBody("""{"dsInfo":{"dsid":"4"},"webservices":{"drivews":{"url":"$base"},"docws":{"url":"$base"},"ckdatabasews":{"url":"$base"}}}""")
                }
                if (path.endsWith("/batch")) {
                    return MockResponse().setBody("""{"batch":[{"records":[{"fields":{"itemCount":{"value":${count ?: library.size}}}}]}]}""")
                }
                val query = JSONObject(body).also { queries += it }
                val filters = query.getJSONObject("query").getJSONArray("filterBy")
                val down = filters.getJSONObject(0).getJSONObject("fieldValue").getString("value") == "DESCENDING"
                val rank = filters.getJSONObject(1).getJSONObject("fieldValue").getInt("value")
                val limit = query.getInt("resultsLimit") / 2
                val picked = if (down) library.take(rank + 1).reversed().take(limit) else library.drop(rank).take(limit)
                return MockResponse().setBody(JSONObject().put("records", JSONArray(picked.flatMap(::records))).toString())
            }
        }
        server.start()
    }

    @After fun stop() = server.shutdown()

    private fun drive() = ICloudDrive(cookies, "UA", server.url("/setup").toString())
    private fun all(): List<Long> {
        val pager = PhotoPager(drive(), 3)
        return generateSequence { pager.next().ifEmpty { null } }.flatten().map { it.takenAt }.toList()
    }

    @Test fun `newest comes first whichever way the index runs`() {
        val dates = (1L..10L).toList()
        library = dates
        assertEquals(dates.reversed(), all())
        library = dates.reversed()
        assertEquals(dates.reversed(), all())
    }

    @Test fun `small, empty and uncounted libraries load fully`() {
        library = listOf(1, 2)
        assertEquals(listOf(2L, 1L), all())
        library = emptyList()
        assertEquals(emptyList<Long>(), all())
        library = (10L downTo 1L).toList()
        count = 0
        assertEquals(library, all())
    }

    @Test fun `location is never asked for`() {
        library = listOf(1)
        all()
        assertFalse(queries.any { "location" in it.toString().lowercase() })
        assertTrue(queries.all { it.has("desiredKeys") })
    }

    @Test fun `reads names and prefers the edited version`() {
        val pair = records(5)
        assertEquals("IMG_5.HEIC", parsePhotos(JSONArray(pair)).single().name)
        pair[1].getJSONObject("fields").put("resJPEGFullRes", resource("https://x/edited")).put("resJPEGFullFileType", value("public.jpeg"))
        val edited = parsePhotos(JSONArray(pair)).single()
        assertEquals("https://x/edited", edited.full!!.url)
        assertEquals("IMG_5.jpg", edited.name)
    }

    @Test fun `expired link does not ask to sign in`() {
        library = listOf(1)
        val photo = PhotoPager(drive()).next().single()
        drive().download(photo.full!!, tmp.root.resolve("a"))
        assertEquals("jpeg", tmp.root.resolve("a").readText())
        blobStatus = 403
        assertThrows(TemporaryICloudException::class.java) { drive().download(photo.full!!, tmp.root.resolve("b")) }
    }
}
