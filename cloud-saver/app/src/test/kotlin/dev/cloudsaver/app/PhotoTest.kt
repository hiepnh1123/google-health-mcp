package dev.cloudsaver.app

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app = ApplicationProvider.getApplicationContext<Application>().app

    @Before fun setUp() = WorkManagerTestInitHelper.initializeTestWorkManager(app)

    private fun photo(format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG, located: Boolean = true): File {
        val file = tmp.newFile()
        file.outputStream().use { Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).compress(format, 90, it) }
        ExifInterface(file).run {
            if (located) setLatLong(10.7769, 106.7009)
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:12:30 10:00:00")
            setAttribute(ExifInterface.TAG_ORIENTATION, "6")
            saveAttributes()
        }
        return file
    }

    private fun refused(file: File) = assertThrows(LocationNotRemovedException::class.java) { PhotoLocation.remove(file) }

    @Test fun `location goes, date and rotation stay`() {
        listOf(Bitmap.CompressFormat.JPEG, Bitmap.CompressFormat.PNG, Bitmap.CompressFormat.WEBP_LOSSY).forEach { format ->
            val file = photo(format)
            assertTrue("$format", ExifInterface(file).latLong != null)
            PhotoLocation.remove(file)
            val exif = ExifInterface(file)
            assertNull(exif.latLong)
            assertNull(exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE_REF))
            assertEquals("2026:12:30 10:00:00", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
            assertEquals(6, exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
        }
    }

    @Test fun `location in XMP goes too`() {
        val file = photo(located = false)
        ExifInterface(file).run {
            setAttribute(ExifInterface.TAG_XMP, "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" exif:GPSLatitude=\"10,46.6N\"/>")
            saveAttributes()
        }
        assertTrue("GPSLatitude" in file.readText(Charsets.ISO_8859_1))
        PhotoLocation.remove(file)
        assertFalse("GPSLatitude" in file.readText(Charsets.ISO_8859_1))
    }

    @Test fun `photo without location is left alone`() {
        val file = photo(located = false)
        val before = file.readBytes()
        PhotoLocation.remove(file)
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun `location hidden in an appended clip or second picture is refused`() {
        val clip = photo()
        clip.appendBytes(byteArrayOf(0, 0, 0, 30, 0xA9.toByte()) + "xyz".toByteArray() + byteArrayOf(0, 18, 0x15, 0xC7.toByte()) + "+10.7769+106.7009/".toByteArray())
        refused(clip)
        val second = photo()
        second.appendBytes(photo().readBytes())
        refused(second)
        val clean = photo()
        clean.appendBytes(photo(located = false).readBytes())
        PhotoLocation.remove(clean)
    }

    @Test fun `unknown or broken files are refused`() {
        refused(tmp.newFile().apply { writeText("not a photo at all") })
        refused(tmp.newFile())
    }

    private fun share(file: File, type: String = "image/jpeg"): Uri {
        val uri = Uri.parse("content://photos/${file.name}")
        val resolver = shadowOf(app.contentResolver)
        resolver.registerInputStreamSupplier(uri) { file.inputStream() }
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("photos", TypeProvider(type))
        return uri
    }

    @Test fun `queued photo is clean and the original is untouched`() {
        val original = photo()
        app.queue.add(share(original), Destination.PHOTOS, removeLocation = true)
        val item = app.queue.items().single()
        assertTrue(item.toPhotos)
        assertNull(ExifInterface(item.file).latLong)
        assertTrue(ExifInterface(original).latLong != null)
    }

    @Test fun `refused photo leaves no copy behind`() {
        val bad = photo().apply { appendBytes(photo().readBytes()) }
        assertThrows(LocationNotRemovedException::class.java) { app.queue.add(share(bad), Destination.PHOTOS, true) }
        assertEquals(0, File(app.filesDir, "queue").listFiles()!!.size)
    }

    @Test fun `only photos go to the library`() {
        assertThrows(IOException::class.java) { app.queue.add(share(photo(), "application/pdf"), Destination.PHOTOS) }
    }

    @Test fun `removing location is the default`() = assertTrue(app.removeLocation)

    @Test fun `share sheet offers the library for photos only`() {
        fun offers(type: String) = app.packageManager
            .queryIntentActivities(Intent(Intent.ACTION_SEND).setType(type), 0).count { it.activityInfo.name.endsWith("SharePhotos") }
        assertEquals(1, offers("image/heic"))
        assertEquals(0, offers("application/pdf"))
    }

    private class TypeProvider(private val type: String) : android.content.ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = type
        override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
        override fun insert(u: Uri, v: android.content.ContentValues?) = null
        override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
        override fun update(u: Uri, v: android.content.ContentValues?, s: String?, a: Array<String>?) = 0
    }
}
