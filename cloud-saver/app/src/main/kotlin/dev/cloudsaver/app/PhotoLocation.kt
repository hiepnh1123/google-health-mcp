package dev.cloudsaver.app

import android.os.Build
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** The photo may still say where it was taken, so it must not be sent. */
class LocationNotRemovedException(message: String) : IOException(message)

/**
 * Removes the place a photo was taken from the file itself.
 *
 * Whatever is removed, the result is then checked from scratch, and anything that is not
 * certainly clean is refused. Formats that cannot be rewritten (HEIC) pass only if they
 * hold no location to begin with.
 */
object PhotoLocation {
    private val GPS_TAGS = ExifInterface::class.java.fields
        .filter { it.name.startsWith("TAG_GPS_") }.map { it.get(null) as String }

    private val WRITABLE = setOf(Format.JPEG, Format.PNG, Format.WEBP)

    private enum class Format { JPEG, PNG, WEBP, GIF, BMP, HEIF, OTHER }

    @Throws(IOException::class)
    fun remove(photo: File) {
        val format = formatOf(photo)
        // Reading HEIC metadata needs Android 9; without it nothing can be promised.
        if (format == Format.OTHER || (format == Format.HEIF && Build.VERSION.SDK_INT < Build.VERSION_CODES.P)) {
            throw LocationNotRemovedException("Unsupported photo format")
        }
        try {
            if (format in WRITABLE) rewrite(photo)
            check(photo, format)
        } catch (e: LocationNotRemovedException) {
            throw e
        } catch (e: Exception) {
            throw LocationNotRemovedException("The photo's metadata could not be checked")
        }
    }

    private fun rewrite(photo: File) {
        val exif = ExifInterface(photo)
        val inExif = hasLocation(exif)
        val inXmp = exif.getAttributeBytes(ExifInterface.TAG_XMP)?.decodeToString()?.contains("GPS") == true
        if (!inExif && !inXmp) return
        GPS_TAGS.forEach { exif.setAttribute(it, null) }
        if (inXmp) exif.setAttribute(ExifInterface.TAG_XMP, null)
        exif.saveAttributes()
    }

    private fun hasLocation(exif: ExifInterface) = GPS_TAGS.any { exif.getAttribute(it) != null }

    private fun check(photo: File, format: Format) {
        fun refuse(): Nothing = throw LocationNotRemovedException("The photo still holds a location")
        if (format != Format.GIF && format != Format.BMP && hasLocation(ExifInterface(photo))) refuse()
        // The library sees only the main picture. A phone may append more to the same file:
        // a second picture, or the clip of a motion photo.
        RandomAccessFile(photo, "r").use { file ->
            val bytes = file.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length())
            for (i in 0 until bytes.limit()) {
                when (bytes[i]) {
                    'E'.code.toByte() -> if (bytes.has(i, EXIF_MARK) && embeddedExifHasLocation(bytes, i)) refuse()
                    'G'.code.toByte() -> if (XMP_MARKS.any { bytes.has(i, it) }) refuse()
                    'c'.code.toByte() -> if (bytes.has(i, APPLE_VIDEO_MARK)) refuse()
                    // Video location: the name, a length, a language, then "+10.77+106.69/".
                    0xA9.toByte() -> if (bytes.has(i, VIDEO_MARK) && i + 8 < bytes.limit() &&
                        bytes[i + 8].toInt().toChar() in "+-"
                    ) refuse()
                }
            }
        }
    }

    private fun embeddedExifHasLocation(bytes: ByteBuffer, at: Int): Boolean {
        val start = at + EXIF_MARK.size
        // An Exif block cannot be longer than this.
        val block = ByteArray(minOf(64 * 1024, bytes.limit() - start))
        for (i in block.indices) block[i] = bytes[start + i]
        val isTiff = block.size > 8 && (block.startsWith("II*\u0000") || block.startsWith("MM\u0000*"))
        if (!isTiff) return false
        // This reader expects the mark in front.
        val exif = ExifInterface(ByteArrayInputStream(EXIF_MARK + block), ExifInterface.STREAM_TYPE_EXIF_DATA_ONLY)
        return hasLocation(exif)
    }

    private fun formatOf(photo: File): Format {
        val head = ByteArray(12)
        photo.inputStream().use { if (it.read(head) < head.size) return Format.OTHER }
        val brand = head.decodeToString(8, 12)
        return when {
            head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() -> Format.JPEG
            head[0] == 0x89.toByte() && head.decodeToString(1, 4) == "PNG" -> Format.PNG
            head.startsWith("RIFF") && brand == "WEBP" -> Format.WEBP
            head.startsWith("GIF8") -> Format.GIF
            head.startsWith("BM") -> Format.BMP
            head.decodeToString(4, 8) == "ftyp" && brand in setOf("heic", "heix", "mif1", "msf1", "hevc") -> Format.HEIF
            else -> Format.OTHER
        }
    }

    private fun ByteArray.startsWith(text: String) =
        size >= text.length && text.indices.all { this[it] == text[it].code.toByte() }

    private fun ByteBuffer.has(at: Int, mark: ByteArray): Boolean =
        at + mark.size <= limit() && mark.indices.all { this[at + it] == mark[it] }

    private val EXIF_MARK = "Exif\u0000\u0000".toByteArray()
    private val XMP_MARKS = listOf("GPSLatitude", "GPSLongitude", "GPSPosition").map { it.toByteArray() }
    private val APPLE_VIDEO_MARK = "com.apple.quicktime.location".toByteArray()
    private val VIDEO_MARK = byteArrayOf(0xA9.toByte(), 'x'.code.toByte(), 'y'.code.toByte(), 'z'.code.toByte())
}
