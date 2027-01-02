package dev.cloudsaver.app

import android.os.Bundle
import android.text.format.DateUtils
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.cloudsaver.app.databinding.ActivityPhotoBinding
import dev.cloudsaver.app.databinding.PagePhotoBinding
import dev.cloudsaver.core.Photo
import dev.cloudsaver.core.PhotoFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** One photo at a time, full screen; swipe for the next. */
class PhotoActivity : AppCompatActivity() {
    private lateinit var views: ActivityPhotoBinding
    private val files = FileActions(this, ::failed)
    private var photos = emptyList<Photo>()
    private var loading: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideFromRecents()
        photos = app.photos.photos
        val id = savedInstanceState?.getString(ID) ?: intent.getStringExtra(ID)
        val start = photos.indexOfFirst { it.id == id }
        if (start < 0) {
            // Android dropped the app from memory; the grid loads the list again.
            finish()
            return
        }
        views = ActivityPhotoBinding.inflate(layoutInflater)
        setContentView(views.root)
        views.root.padForSystemBars()
        views.toolbar.setNavigationOnClickListener { finish() }
        views.toolbar.menu.run {
            add(R.string.save_to_phone).setOnMenuItemClickListener { save(current()); true }
            add(R.string.share).setOnMenuItemClickListener { share(current()); true }
        }
        views.pager.adapter = Pages()
        views.pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL
                views.toolbar.title = DateUtils.formatDateTime(this@PhotoActivity, photos[position].takenAt, flags)
                if (position >= photos.size - 10) loadMore()
            }
        })
        views.pager.setCurrentItem(start, false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (photos.isNotEmpty() && ::views.isInitialized) outState.putString(ID, current().id)
    }

    private fun current() = photos[views.pager.currentItem]

    private fun loadMore() {
        if (loading?.isActive == true || app.photos.atEnd) return
        loading = lifecycleScope.launch {
            try {
                app.photos.loadMore()
                val old = photos.size
                val all = app.photos.photos
                // Reloaded meanwhile: positions would no longer match.
                if (all.size <= old || all[old - 1].id != photos[old - 1].id) return@launch
                photos = all
                views.pager.adapter?.notifyItemRangeInserted(old, all.size - old)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                // The next swipe tries again, and the grid reports lasting trouble.
                logFailure("Photo", "Cannot load more", e)
            }
        }
    }

    private fun failed(e: Exception) {
        logFailure("Photo", "Request failed", e)
        Toast.makeText(this, getString(R.string.load_failed, e.message ?: e.toString()), Toast.LENGTH_LONG).show()
    }

    private fun fetch(photo: Photo, file: PhotoFile?, name: String, use: (java.io.File) -> Unit) {
        if (file == null) return failed(java.io.IOException(getString(R.string.photo_failed)))
        files.download(name, { progress -> app.downloads.get(photo, file, name, progress) }, use)
    }

    /** The user's own copy, so with everything in it. */
    private fun save(photo: Photo) = fetch(photo, photo.full, photo.name, files::save)

    private fun play(photo: Photo) {
        val extension = if (photo.video?.type == "com.apple.quicktime-movie") "mov" else "mp4"
        fetch(photo, photo.video, photo.name.substringBeforeLast('.') + "." + extension, files::view)
    }

    private fun share(photo: Photo) {
        when {
            photo.isVideo -> MaterialAlertDialogBuilder(this)
                .setTitle(R.string.share_video_title)
                .setMessage(R.string.share_video)
                .setPositiveButton(R.string.share) { _, _ -> fetch(photo, photo.full, photo.name, files::share) }
                .setNegativeButton(R.string.cancel, null)
                .show()
            app.removeLocation ->
                files.download(photo.name, { progress -> app.downloads.withoutLocation(photo, progress) }, files::share)
            else -> fetch(photo, photo.full, photo.name, files::share)
        }
    }

    private inner class Pages : RecyclerView.Adapter<Page>() {
        override fun getItemCount() = photos.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) =
            Page(PagePhotoBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(page: Page, position: Int) {
            val photo = photos[position]
            page.job?.cancel()
            page.views.run {
                play.isVisible = photo.isVideo
                play.setOnClickListener { play(photo) }
                error.isVisible = false
                image.contentDescription = photo.name
                // The thumbnail from the grid fills in until the sharp picture is here.
                image.setImageBitmap(photo.thumbnail?.let { app.photos.cached(it, photo, gridSize()) })
                loading.isVisible = true
            }
            page.job = lifecycleScope.launch {
                try {
                    val file = photo.preview ?: throw java.io.IOException("No preview")
                    page.views.image.setImageBitmap(app.photos.picture(file, photo, resources.displayMetrics.widthPixels))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ensureActive()
                    logFailure("Photo", "No picture", e)
                    page.views.error.isVisible = true
                }
                page.views.loading.isVisible = false
            }
        }

        override fun onViewRecycled(page: Page) {
            page.job?.cancel()
            page.views.image.setImageBitmap(null)
        }
    }

    private fun gridSize() = resources.displayMetrics.widthPixels / (resources.configuration.screenWidthDp / 120).coerceAtLeast(3)

    private class Page(val views: PagePhotoBinding) : RecyclerView.ViewHolder(views.root) {
        var job: Job? = null
    }

    companion object {
        const val ID = "id"
    }
}
