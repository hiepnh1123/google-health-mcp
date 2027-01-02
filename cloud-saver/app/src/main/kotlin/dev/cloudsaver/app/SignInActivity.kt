package dev.cloudsaver.app

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.lifecycleScope
import dev.cloudsaver.app.databinding.ActivitySignInBinding
import dev.cloudsaver.core.Folder
import dev.cloudsaver.core.PhotoPager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shows Apple's own iCloud Drive page. The app adds no script to it and reads nothing
 * from it except the session cookies Apple sets once sign-in is done.
 */
class SignInActivity : AppCompatActivity() {
    private lateinit var views: ActivitySignInBinding
    private lateinit var web: WebView
    private var checking = false
    private val forPhotos by lazy { intent.getBooleanExtra(FOR_PHOTOS, false) }
    private val startPage get() = if (forPhotos) PHOTOS_PAGE else DRIVE_PAGE

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keeps the password page out of screenshots, recordings and the recent apps list.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        views = ActivitySignInBinding.inflate(layoutInflater)
        setContentView(views.root)
        views.root.padForSystemBars()

        web = WebView(this)
        views.webContainer.addView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        // Apple's sign-in form (idmsa.apple.com) is a frame inside icloud.com.
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame || isApple(request.url)) return false
                openOutside(request.url)
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                views.address.text = Uri.parse(url).run { "$scheme://$host" }
            }
        }

        views.toolbar.menu.run {
            add(R.string.done).setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            add(R.string.reload)
            add(R.string.desktop_site).isCheckable = true
        }
        views.toolbar.setOnMenuItemClickListener { item ->
            when (item.title) {
                getString(R.string.done) -> lifecycleScope.launch { check(explain = true) }
                getString(R.string.reload) -> web.reload()
                else -> {
                    item.isChecked = !item.isChecked
                    useDesktopSite(item.isChecked)
                }
            }
            true
        }
        onBackPressedDispatcher.addCallback(this) {
            if (web.canGoBack()) web.goBack() else finish()
        }

        web.loadUrl(startPage)
        lifecycleScope.launch {
            while (true) {
                delay(4_000)
                check(explain = false)
            }
        }
    }

    /**
     * Finishes only once a folder listing works, not as soon as cookies exist: with Advanced
     * Data Protection the user must also approve web access, on this same page.
     */
    private suspend fun check(explain: Boolean) {
        if (checking) return
        checking = true
        try {
            withContext(Dispatchers.IO) {
                if (forPhotos) PhotoPager(app.drive).next() else app.drive.listFolders(app.drive.openSession(), Folder.ROOT)
                CookieManager.getInstance().flush()
                app.queue.resume()
            }
            NotificationManagerCompat.from(this).cancel(UploadWorker.SIGN_IN_NOTIFICATION)
            setResult(RESULT_OK)
            finish()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (explain) Toast.makeText(this, getString(R.string.not_ready, e.message), Toast.LENGTH_LONG).show()
        } finally {
            checking = false
        }
    }

    private fun useDesktopSite(desktop: Boolean) {
        val default = WebSettings.getDefaultUserAgent(this)
        web.settings.userAgentString = if (desktop) {
            default.replace(Regex("""\(Linux; Android[^)]*\)"""), "(X11; Linux x86_64)").replace(" Mobile", "")
        } else {
            default
        }
        web.settings.useWideViewPort = desktop
        web.settings.loadWithOverviewMode = desktop
        web.settings.builtInZoomControls = desktop
        web.settings.displayZoomControls = false
        web.loadUrl(startPage)
    }

    private fun openOutside(uri: Uri) {
        if (uri.scheme != "https") return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_browser, Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        views.webContainer.removeAllViews()
        web.destroy()
        super.onDestroy()
    }

    companion object {
        /** Ask for access to the photo library; with Advanced Data Protection it is granted apart. */
        const val FOR_PHOTOS = "forPhotos"
        private const val PHOTOS_PAGE = "https://www.icloud.com/photos/"
        private const val DRIVE_PAGE = "https://www.icloud.com/iclouddrive/"

        fun isApple(uri: Uri): Boolean {
            val host = uri.host?.lowercase() ?: return false
            return uri.scheme == "https" &&
                listOf("icloud.com", "apple.com").any { host == it || host.endsWith(".$it") }
        }
    }
}
