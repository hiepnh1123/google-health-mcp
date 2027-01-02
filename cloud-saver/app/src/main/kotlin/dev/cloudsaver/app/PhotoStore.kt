package dev.cloudsaver.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.SystemClock
import android.util.LruCache
import androidx.exifinterface.media.ExifInterface
import dev.cloudsaver.core.Photo
import dev.cloudsaver.core.PhotoFile
import dev.cloudsaver.core.PhotoPager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** The photos loaded so far, shared by the grid and the full-screen view, and their pictures. */
class PhotoStore(private val context: Context) {
    private val root = File(context.cacheDir, "photos")
    private val loading = Mutex()
    private val gate = Semaphore(6)
    private val memory = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private var pager: PhotoPager? = null

    @Volatile var photos: List<Photo> = emptyList()
        private set
    private var loadedAt = 0L

    /** Apple's links to the pictures work for a limited time, so an old list is loaded again. */
    val isOld get() = photos.isNotEmpty() && SystemClock.elapsedRealtime() - loadedAt > TimeUnit.MINUTES.toMillis(30)
    val atEnd get() = pager?.atEnd == true

    /** Loads the next photos, or the first ones again with [restart]. */
    suspend fun loadMore(restart: Boolean = false) = loading.withLock {
        val current = pager.takeUnless { restart } ?: PhotoPager(context.app.drive)
        val more = runInterruptible(Dispatchers.IO) { current.next() }
        if (current !== pager) loadedAt = SystemClock.elapsedRealtime()
        photos = if (current === pager) photos + more else more
        pager = current
    }

    fun cached(file: PhotoFile, photo: Photo, size: Int): Bitmap? = memory.get(key(file, photo, size))

    /** The picture in [file], at least [size] pixels on its short side if it has that many. */
    suspend fun picture(file: PhotoFile, photo: Photo, size: Int): Bitmap {
        val key = key(file, photo, size)
        memory.get(key)?.let { return it }
        return gate.withPermit {
            runInterruptible(Dispatchers.IO) {
                val local = File(root, hash("${photo.id}|${file.type}|${file.size}"))
                if (!local.exists()) {
                    if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) throw IOException("No room for pictures")
                    context.app.drive.download(file, local)
                }
                val bitmap = decode(local, size)
                if (bitmap == null) {
                    local.delete()
                    throw IOException("Not a picture")
                }
                memory.put(key, bitmap)
                bitmap
            }
        }
    }

    private fun decode(file: File, size: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        val short = minOf(options.outWidth, options.outHeight)
        if (short <= 0) return null
        options.inSampleSize = Integer.highestOneBit((short / size).coerceAtLeast(1))
        options.inJustDecodeBounds = false
        val bitmap = BitmapFactory.decodeFile(file.path, options) ?: return null
        val exif = ExifInterface(file)
        if (exif.rotationDegrees == 0 && !exif.isFlipped) return bitmap
        val turn = Matrix().apply {
            if (exif.isFlipped) postScale(-1f, 1f)
            postRotate(exif.rotationDegrees.toFloat())
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, turn, true)
    }

    private fun key(file: PhotoFile, photo: Photo, size: Int) = "${photo.id}|${file.type}|${file.size}|$size"

    private fun hash(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    fun removeOld() {
        val limit = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)
        root.listFiles().orEmpty().filter { it.lastModified() < limit }.forEach { it.delete() }
    }

    fun clear() {
        photos = emptyList()
        pager = null
        memory.evictAll()
        root.deleteRecursively()
    }
}
