package dev.cloudsaver.app

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.widget.ImageView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.exifinterface.media.ExifInterface
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.appbar.MaterialToolbar
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "vi-w400dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotosTest {
    private val app = ApplicationProvider.getApplicationContext<Application>().app
    private val server = MockWebServer()
    private var signedIn = true
    private var blobStatus = 200
    private var type = "public.jpeg"
    private var original: ByteArray? = null
    private val located by lazy { picture() }

    private fun picture(): ByteArray {
        val file = File(app.cacheDir, "sample.jpg")
        val bitmap = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(40, 120, 200)) }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        ExifInterface(file).run {
            setLatLong(10.77, 106.69)
            saveAttributes()
        }
        return file.readBytes()
    }

    private fun value(v: Any) = JSONObject().put("value", v)
    private fun resource(url: String, size: Int = located.size) = value(JSONObject().put("size", size).put("downloadURL", url))

    private fun records(i: Int): List<JSONObject> {
        val base = server.url("").toString().trimEnd('/')
        val fields = JSONObject()
            .put("filenameEnc", value(Base64.getEncoder().encodeToString("IMG_$i.JPG".toByteArray())))
            .put("itemType", value(type)).put("resOriginalFileType", value(type))
            .put("resOriginalRes", resource("$base/full/$i", original?.size ?: located.size))
        listOf("Thumb", "Med").forEach {
            fields.put("resJPEG${it}Res", resource("$base/small/$i")).put("resJPEG${it}FileType", value("public.jpeg"))
        }
        val date = 1_790_000_000_000 - i * 86_400_000L
        return listOf(
            JSONObject().put("recordType", "CPLMaster").put("recordName", "M$i").put("fields", fields),
            JSONObject().put("recordType", "CPLAsset").put("recordName", "A$i").put(
                "fields",
                JSONObject().put("masterRef", value(JSONObject().put("recordName", "M$i"))).put("assetDate", value(date)),
            ),
        )
    }

    private val total = 150

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val base = server.url("").toString().trimEnd('/')
                val path = request.requestUrl!!.encodedPath
                return when {
                    path == "/setup/validate" -> if (!signedIn) MockResponse().setResponseCode(421) else MockResponse().setBody(
                        """{"dsInfo":{"dsid":"4"},"webservices":{"drivews":{"url":"$base"},"docws":{"url":"$base"},"ckdatabasews":{"url":"$base"}}}""",
                    )
                    path.endsWith("/batch") ->
                        MockResponse().setBody("""{"batch":[{"records":[{"fields":{"itemCount":{"value":$total}}}]}]}""")
                    path.endsWith("/records/query") -> {
                        val query = JSONObject(request.body.readUtf8())
                        val filters = query.getJSONObject("query").getJSONArray("filterBy")
                        fun filter(i: Int) = filters.getJSONObject(i).getJSONObject("fieldValue")
                        val rank = filter(1).getInt("value")
                        val limit = query.getInt("resultsLimit") / 2
                        val picked = if (filter(0).getString("value") == "ASCENDING") (rank until total).take(limit) else (rank downTo 0).take(limit)
                        MockResponse().setBody(JSONObject().put("records", JSONArray(picked.flatMap(::records))).toString())
                    }
                    path.startsWith("/small") || path.startsWith("/full") ->
                        MockResponse().setResponseCode(blobStatus).setBody(Buffer().write(original?.takeIf { path.startsWith("/full") } ?: located))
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

    private fun grid() = Robolectric.buildActivity(PhotosActivity::class.java).setup().get()
    private fun PhotosActivity.list() = findViewById<RecyclerView>(R.id.list)

    private fun open(row: Int): PhotoActivity {
        val grid = grid()
        waitUntil { grid.list().childCount > 0 }
        grid.list().findViewHolderForAdapterPosition(row)!!.itemView.performClick()
        return Robolectric.buildActivity(PhotoActivity::class.java, shadowOf(grid).nextStartedActivity).setup().get()
    }

    private fun PhotoActivity.choose(title: Int) {
        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        val item = (0 until toolbar.menu.size()).map(toolbar.menu::getItem).first { it.title == getString(title) }
        (item as androidx.appcompat.view.menu.MenuItemImpl).invoke()
    }

    private fun PhotoActivity.shared(): File {
        var chooser: Intent? = null
        waitUntil { shadowOf(this).nextStartedActivity?.also { chooser = it } != null }
        val send = IntentCompat.getParcelableExtra(chooser!!, Intent.EXTRA_INTENT, Intent::class.java)!!
        val uri = IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, android.net.Uri::class.java)!!
        return File(app.cacheDir, "shared").apply { writeBytes(app.contentResolver.openInputStream(uri)!!.readBytes()) }
    }

    @Test fun `grid shows pictures and loads the rest when scrolled`() {
        val activity = grid()
        waitUntil { activity.list().childCount > 0 }
        assertEquals(100, activity.list().adapter!!.itemCount)
        val image = activity.list().getChildAt(0).findViewById<ImageView>(R.id.image)
        waitUntil { (image.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap != null }
        assertEquals(200.0, Color.blue(image.drawable.toBitmap().getPixel(5, 5)).toDouble(), 10.0)
        activity.list().scrollToPosition(99)
        waitUntil { activity.list().adapter!!.itemCount == total }
        assertTrue(app.photos.photos.zipWithNext().all { (a, b) -> a.takenAt > b.takenAt })
    }

    @Test fun `opens the tapped photo and swiping loads more`() {
        val activity = open(3)
        val pager = activity.findViewById<ViewPager2>(R.id.pager)
        assertEquals(3, pager.currentItem)
        assertEquals("A3", app.photos.photos[pager.currentItem].id)
        pager.setCurrentItem(95, false)
        waitUntil { pager.adapter!!.itemCount == total }
    }

    @Test fun `shared photo does not say where it was taken`() {
        val file = open(0).apply { choose(R.string.share) }.shared()
        assertNull(ExifInterface(file).latLong)
    }

    @Test fun `location stays when the user wants it`() {
        app.removeLocation = false
        val file = open(0).apply { choose(R.string.share) }.shared()
        assertEquals(10.77, ExifInterface(file).latLong!![0], 0.01)
    }

    @Test fun `original that cannot be cleaned is shared as the clean JPEG`() {
        type = "public.heic"
        original = "\u0000\u0000\u0000\u0018ftypheic".toByteArray() + ByteArray(40) + located
        val file = open(0).apply { choose(R.string.share) }.shared()
        assertNull(ExifInterface(file).latLong)
        assertEquals(0xFF.toByte(), file.readBytes()[0])
    }

    @Test fun `video asks before it is shared`() {
        type = "public.mpeg-4"
        val activity = open(0)
        activity.choose(R.string.share)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(activity).nextStartedActivity)
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        activity.shared()
    }

    @Test fun `expired session asks to sign in once`() {
        signedIn = false
        val activity = grid()
        var intent: Intent? = null
        waitUntil { shadowOf(activity).nextStartedActivity?.also { intent = it } != null }
        assertEquals(SignInActivity::class.java.name, intent!!.component!!.className)
        assertTrue(intent!!.getBooleanExtra(SignInActivity.FOR_PHOTOS, false))
        activity.findViewById<View>(R.id.retry).performClick()
        waitUntil { activity.findViewById<View>(R.id.message).visibility == View.VISIBLE }
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun `unavailable picture says so`() {
        blobStatus = 403
        val activity = open(0)
        waitUntil { activity.findViewById<View>(R.id.error)?.visibility == View.VISIBLE }
        activity.choose(R.string.save_to_phone)
        waitUntil { ShadowToast.getTextOfLatestToast() != null }
    }

    @Test fun `signing out removes every picture`() {
        val activity = grid()
        val folder = File(app.cacheDir, "photos")
        waitUntil { activity.list().childCount > 0 && !folder.list().isNullOrEmpty() }
        activity.finish()
        app.signOut()
        assertFalse(folder.exists())
        assertTrue(app.photos.photos.isEmpty())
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
