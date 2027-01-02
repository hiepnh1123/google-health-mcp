package dev.cloudsaver.app

import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebStorage
import androidx.annotation.VisibleForTesting
import androidx.core.content.edit
import dev.cloudsaver.core.CookieStore
import dev.cloudsaver.core.Folder
import dev.cloudsaver.core.ICloudDrive
import dev.cloudsaver.core.SortOrder

class App : Application() {
    @VisibleForTesting var setupUrl = "https://setup.icloud.com/setup/ws/1"

    /** Created on first use: it starts WebView, which is slow. */
    val drive by lazy { ICloudDrive(WebViewCookies, WebSettings.getDefaultUserAgent(this), setupUrl) }
    val queue by lazy { UploadQueue(this) }

    val downloads by lazy { Downloads(this) }
    val photos by lazy { PhotoStore(this) }
    val index by lazy { DriveIndex(this) }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW),
        )
    }

    /** The folder new files go to, with a readable path. */
    var destination: Destination
        get() = prefs().run {
            Destination(
                getString("folderId", null) ?: Folder.ROOT.documentId,
                getString("folderPath", null) ?: Folder.ROOT.name,
            )
        }
        set(value) = prefs().edit {
            putString("folderId", value.folderId)
            putString("folderPath", value.path)
        }

    var sortOrder: SortOrder
        get() = prefs().getString("sort", null)
            ?.let { saved -> SortOrder.entries.find { it.name == saved } } ?: SortOrder.NAME_ASC
        set(value) = prefs().edit { putString("sort", value.name) }

    /** Whether picked photos go to the photo library rather than the chosen folder. */
    var photosToLibrary: Boolean
        get() = prefs().getBoolean("photosToLibrary", true)
        set(value) = prefs().edit { putBoolean("photosToLibrary", value) }

    var removeLocation: Boolean
        get() = prefs().getBoolean("removeLocation", true)
        set(value) = prefs().edit { putBoolean("removeLocation", value) }

    /** Forgets everything tied to the account; queued files are left to the user. */
    fun signOut() {
        CookieManager.getInstance().run {
            removeAllCookies(null)
            flush()
        }
        WebStorage.getInstance().deleteAllData()
        prefs().edit { clear() }
        downloads.clear()
        index.clear()
        photos.clear()
    }

    private fun prefs() = getSharedPreferences("settings", Context.MODE_PRIVATE)

    companion object {
        const val CHANNEL = "uploads"
    }
}

data class Destination(val folderId: String, val path: String) {
    companion object {
        /** The photo library instead of a folder. */
        val PHOTOS = Destination("icloud-photos", "iCloud Photos")
    }
}

/** Logs the kind of failure only: messages can hold file names, and logs get shared. */
fun logFailure(tag: String, what: String, e: Throwable) {
    Log.w(tag, "$what: ${e.javaClass.simpleName}")
}

/** Keeps what this screen shows out of the recent apps list; screenshots still work. */
fun Activity.hideFromRecents() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(false)
}

val Context.app get() = applicationContext as App

/** Shares the cookies of the WebView the user signed in with. */
private object WebViewCookies : CookieStore {
    private val manager get() = CookieManager.getInstance()
    override fun get(url: String): String? = manager.getCookie(url)
    override fun set(url: String, setCookie: String) {
        manager.setCookie(url, setCookie)
        manager.flush()
    }
}
