package dev.cloudsaver.app

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppTest {
    private val app = ApplicationProvider.getApplicationContext<Application>().app
    private val uri = Uri.parse("content://photos/1")

    @Before fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        CookieManager.getInstance().removeAllCookies(null)
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { "hello".byteInputStream() }
    }

    @Test fun `queued file keeps its bytes and the folder chosen at that time`() {
        app.queue.add(uri, Destination("w1", "iCloud Drive / Work"))
        app.destination = Destination("w2", "iCloud Drive / Other")
        val item = app.queue.items().single()
        assertEquals("hello", item.file.readText())
        assertEquals("w1", item.folderId)
    }

    @Test fun `file links into private storage are refused`() {
        val secret = File(app.filesDir, "secret").apply { writeText("x") }
        assertThrows(IOException::class.java) { app.queue.add(Uri.fromFile(secret), app.destination) }
        assertTrue(app.queue.items().isEmpty())
    }

    @Test fun `upload without a session keeps the file and asks to sign in`() = runBlocking {
        app.queue.add(uri, app.destination)
        val item = app.queue.items().single()
        val result = TestListenableWorkerBuilder<UploadWorker>(app)
            .setInputData(workDataOf(UploadWorker.ID to item.id)).build().doWork()
        assertEquals(Result.failure(workDataOf(UploadWorker.NEEDS_SIGN_IN to true)), result)
        assertEquals("hello", app.queue.item(item.id)!!.file.readText())
    }

    @Test fun `sharing queues the file, then opens sign-in`() {
        val intent = Intent(app, ShareActivity::class.java).setAction(Intent.ACTION_SEND)
            .setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri)
        val activity = Robolectric.buildActivity(ShareActivity::class.java, intent).setup().get()
        waitUntil { activity.isFinishing }
        assertEquals(1, app.queue.items().size)
        assertEquals(SignInActivity::class.java.name, shadowOf(activity).nextStartedActivity.component!!.className)
    }

    @Test fun `main screen shows queued files`() {
        app.queue.add(uri, app.destination)
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val list = activity.findViewById<android.view.ViewGroup>(R.id.uploads)
        waitUntil { list.childCount == 1 }
    }

    @Test fun `only Apple pages stay in the sign-in screen`() {
        fun apple(url: String) = SignInActivity.isApple(Uri.parse(url))
        assertTrue(apple("https://www.icloud.com/x"))
        assertTrue(apple("https://idmsa.apple.com/"))
        assertFalse(apple("http://www.icloud.com/"))
        assertFalse(apple("https://icloud.com.evil.example/"))
        assertFalse(apple("https://notapple.com/"))
    }

    private fun waitUntil(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!condition()) {
            check(System.currentTimeMillis() < end) { "Timed out" }
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }
}
