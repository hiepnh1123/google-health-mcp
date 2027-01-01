package dev.cloudsaver.app

import android.annotation.SuppressLint
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import android.webkit.CookieManager
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.menu.MenuBuilder
import androidx.appcompat.widget.SearchView
import androidx.core.content.FileProvider
import androidx.core.view.children
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.appbar.MaterialToolbar
import dev.cloudsaver.core.SortOrder
import kotlinx.coroutines.runBlocking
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@SuppressLint("RestrictedApi")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "vi-w400dp-h800dp-xhdpi")
class BrowseTest {
    private val app = ApplicationProvider.getApplicationContext<Application>().app
    private val server = MockWebServer()
    private val blobs = AtomicInteger()
    private var signedIn = true
    private var delayMillis = 0L
    private var workFolder = """[{"items":[]}]"""

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val base = server.url("").toString().trimEnd('/')
                val body = request.body.readUtf8()
                return when (request.requestUrl!!.encodedPath) {
                    "/setup/validate" -> if (!signedIn) MockResponse().setResponseCode(421) else MockResponse().setBody(
                        """{"dsInfo":{"dsid":"4"},"webservices":{"drivews":{"url":"$base/d"},"docws":{"url":"$base/w"}}}""",
                    )
                    "/d/retrieveItemDetailsInFolders" -> MockResponse().setHeadersDelay(delayMillis, TimeUnit.MILLISECONDS).setBody(
                        if ("work" in body) workFolder else """[{"items":[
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
        // It remembers the cache folder statically, but every test gets a new one.
        FileProvider::class.java.getDeclaredField("sCache").run {
            isAccessible = true
            (get(null) as MutableMap<*, *>).clear()
        }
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

    private fun BrowseActivity.search(text: String) {
        val item = findViewById<MaterialToolbar>(R.id.toolbar).menu.children.first { it.actionView != null }
        item.expandActionView()
        (item.actionView as SearchView).setQuery(text, false)
    }

    private fun BrowseActivity.rowText(id: Int) =
        list().findViewHolderForAdapterPosition(0)?.itemView?.findViewById<TextView>(id)?.text?.toString()

    private val nested = """[{"items":[{"type":"FILE","zone":"com.apple.CloudDocs","drivewsid":"FILE::z::2",
        "docwsid":"2","name":"Hợp đồng","extension":"txt","size":5,"etag":"E"}]}]"""

    @Test fun `search finds nested files without accents and opens the current version`() {
        workFolder = nested.replace("\"E\"", "\"old\"")
        val activity = browse()
        activity.search("hop dong")
        waitUntil { activity.rowText(R.id.name) == "Hợp đồng.txt" }
        assertEquals("iCloud Drive / Công việc", activity.rowText(R.id.details))
        waitUntil { app.index.isFresh }

        workFolder = nested.replace("\"E\"", "\"new\"")
        repeat(2) {
            activity.tap(0)
            waitUntil { shadowOf(activity).nextStartedActivity?.action == Intent.ACTION_VIEW }
        }
        assertEquals(1, blobs.get())

        workFolder = """[{"items":[]}]"""
        activity.tap(0)
        waitUntil { ShadowToast.getTextOfLatestToast()?.contains(app.getString(R.string.gone)) == true }
    }

    @Test fun `index is restored without network`() = runBlocking {
        workFolder = nested
        app.index.refresh(app.drive)
        server.shutdown()
        val restored = DriveIndex(app).apply { restore() }
        val hit = restored.search("dong hop").single()
        assertEquals(listOf("iCloud Drive", "Công việc"), hit.folders.map { it.name })
        assertEquals(null, hit.item.owner)
    }

    @Test fun `leaving a slow folder shows no error`() {
        delayMillis = 1_000
        val activity = browse()
        waitUntil { server.requestCount == 2 }
        activity.search("bao")
        waitUntil { activity.rowText(R.id.name) == "Báo cáo.pdf" }
        waitUntil { app.index.isFresh }
        assertEquals(null, ShadowToast.getLatestToast())
    }

    @Test fun `choosing a folder in the results goes there`() {
        workFolder = nested
        val activity = browse()
        activity.search("cong viec")
        waitUntil { activity.rowText(R.id.name) == "Công việc" }
        activity.tap(0)
        waitUntil { activity.rowText(R.id.name) == "Hợp đồng.txt" }
        assertEquals("Công việc", activity.findViewById<MaterialToolbar>(R.id.toolbar).title)
    }

    @Test fun `chosen order applies to folders and search, and is remembered`() {
        fun file(name: String, modified: Int, created: Int) = """{"type":"FILE","zone":"com.apple.CloudDocs",
            "drivewsid":"FILE::z::$name","docwsid":"$name","name":"$name","extension":"txt","size":5,
            "dateModified":"2026-01-0${modified}T12:00:00Z","dateCreated":"2025-01-0${created}T12:00:00Z"}"""
        workFolder = """[{"items":[${file("x1", 1, 3)},${file("x2", 3, 1)},${file("x3", 2, 2)}]}]"""
        val activity = browse()
        waitUntil { activity.list().childCount == 2 }
        activity.tap(0)
        waitUntil { activity.rowText(R.id.name) == "x1.txt" }
        val requests = server.requestCount

        activity.sortBy(R.string.sort_modified_newest)
        waitUntil { activity.rowText(R.id.name) == "x2.txt" }
        activity.sortBy(R.string.sort_created_newest)
        waitUntil { activity.rowText(R.id.name) == "x1.txt" }
        assertTrue(activity.rowText(R.id.details)!!.contains("Tạo 3 thg 1, 2025"))
        assertEquals("sorting needs no network", requests, server.requestCount)

        activity.sortBy(R.string.sort_modified_newest)
        activity.search("x")
        waitUntil { activity.rowText(R.id.name) == "x2.txt" }
        assertEquals(SortOrder.MODIFIED_NEWEST, app.sortOrder)
    }

    private fun BrowseActivity.sortBy(label: Int) {
        val menu = findViewById<MaterialToolbar>(R.id.toolbar).menu as MenuBuilder
        menu.performItemAction(menu.children.first { it.title == getString(R.string.sort) }, 0)
        val choices = (ShadowDialog.getLatestDialog() as AlertDialog).listView
        val row = (0 until choices.count).first { choices.getItemAtPosition(it) == getString(label) }
        choices.performItemClick(null, row, row.toLong())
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
