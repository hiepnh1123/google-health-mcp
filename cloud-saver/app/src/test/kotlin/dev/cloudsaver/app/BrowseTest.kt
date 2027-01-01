package dev.cloudsaver.app

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "vi-w400dp-h800dp-xhdpi")
class BrowseTest {
    private val app = ApplicationProvider.getApplicationContext<Application>().app
    private val server = MockWebServer()
    private val blobs = AtomicInteger()
    private var signedIn = true

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val base = server.url("").toString().trimEnd('/')
                val body = request.body.readUtf8()
                return when (request.requestUrl!!.encodedPath) {
                    "/setup/validate" -> if (!signedIn) MockResponse().setResponseCode(421) else MockResponse().setBody(
                        """{"dsInfo":{"dsid":"4"},"webservices":{"drivews":{"url":"$base/d"},"docws":{"url":"$base/w"}}}""",
                    )
                    "/d/retrieveItemDetailsInFolders" -> MockResponse().setBody(
                        if ("work" in body) """[{"items":[]}]""" else """[{"items":[
                        {"type":"FILE","zone":"com.apple.CloudDocs","drivewsid":"FILE::z::1","docwsid":"1","name":"Báo cáo","extension":"pdf","size":5,"etag":"e1","dateModified":"2026-12-30T04:00:00Z"},
                        {"type":"FOLDER","zone":"com.apple.CloudDocs","drivewsid":"FOLDER::z::work","docwsid":"work","name":"Công việc"}]}]""",
                    )
                    "/w/ws/com.apple.CloudDocs/download/by_id" -> MockResponse().setBody("""{"data_token":{"url":"$base/blob"}}""")
                    "/blob" -> MockResponse().setBody("hello").also { blobs.incrementAndGet() }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        app.setupUrl = server.url("/setup").toString()
        CookieManager.getInstance().setCookie(app.setupUrl, "X-APPLE-WEBAUTH-TOKEN=a")
    }

    @After fun tearDown() = server.shutdown()

    private fun browse() = Robolectric.buildActivity(BrowseActivity::class.java).setup().get()
    private fun BrowseActivity.list() = findViewById<RecyclerView>(R.id.list)
    private fun BrowseActivity.tap(row: Int) = list().findViewHolderForAdapterPosition(row)!!.itemView.performClick()

    @Test fun `tapping a file downloads it once and opens it in a viewer`() {
        val activity = browse()
        repeat(2) {
            waitUntil { activity.list().childCount == 2 }
            activity.tap(1)
            var intent: Intent? = null
            waitUntil { shadowOf(activity).nextStartedActivity?.also { intent = it } != null }
            assertEquals(Intent.ACTION_VIEW, intent!!.action)
            assertTrue(intent!!.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals("hello", app.contentResolver.openInputStream(intent!!.data!!)!!.reader().readText())
        }
        assertEquals(1, blobs.get())
    }

    @Test fun `folders open and back returns`() {
        val activity = browse()
        waitUntil { activity.list().childCount == 2 }
        activity.tap(0)
        waitUntil { activity.findViewById<View>(R.id.message).visibility == View.VISIBLE }
        activity.onBackPressedDispatcher.onBackPressed()
        waitUntil { activity.list().childCount == 2 }
        activity.onBackPressedDispatcher.onBackPressed()
        assertTrue(activity.isFinishing)
    }

    @Test fun `expired session opens sign-in`() {
        signedIn = false
        val activity = browse()
        var intent: Intent? = null
        waitUntil { shadowOf(activity).nextStartedActivity?.also { intent = it } != null }
        assertEquals(SignInActivity::class.java.name, intent!!.component!!.className)
    }

    private fun waitUntil(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!condition()) {
            check(System.currentTimeMillis() < end) { "Timed out" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }
}
