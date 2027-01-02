package dev.cloudsaver.app

import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.cloudsaver.app.databinding.ActivityBrowseBinding
import dev.cloudsaver.app.databinding.ItemPhotoBinding
import dev.cloudsaver.core.Photo
import dev.cloudsaver.core.SignInRequiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** The iCloud Photos library as a grid, newest first. */
class PhotosActivity : AppCompatActivity() {
    private lateinit var views: ActivityBrowseBinding
    private lateinit var layout: GridLayoutManager
    private val adapter = Grid()
    private var loading: Job? = null
    private var askedToSignIn = false

    private val signIn = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) load(restart = true) else showMessage(getString(R.string.needs_sign_in))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideFromRecents()
        views = ActivityBrowseBinding.inflate(layoutInflater)
        setContentView(views.root)
        views.root.padForSystemBars()
        views.toolbar.title = "iCloud Photos"
        views.toolbar.setNavigationOnClickListener { finish() }
        views.toolbar.menu.add(R.string.reload).setOnMenuItemClickListener { load(restart = true); true }
        views.retry.setOnClickListener { load(restart = true) }
        layout = GridLayoutManager(this, columns())
        views.list.layoutManager = layout
        views.list.adapter = adapter
        views.list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(list: RecyclerView, dx: Int, dy: Int) = loadIfNearEnd()
        })
        lifecycleScope.launch(Dispatchers.IO) {
            app.photos.removeOld()
            app.downloads.removeOld()
        }
        load(restart = true)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        layout.spanCount = columns()
    }

    override fun onResume() {
        super.onResume()
        // The full-screen view loads more as the user swipes.
        if (loading?.isActive == true) return
        if (app.photos.isOld) load(restart = true) else adapter.update()
    }

    private fun columns() = (resources.configuration.screenWidthDp / 120).coerceAtLeast(3)

    private fun loadIfNearEnd() {
        val nearEnd = layout.findLastVisibleItemPosition() >= adapter.itemCount - 30
        if (nearEnd && adapter.itemCount > 0 && loading?.isActive != true && !app.photos.atEnd) load(restart = false)
    }

    private fun load(restart: Boolean) {
        loading?.cancel()
        views.message.isVisible = false
        views.loading.isVisible = adapter.itemCount == 0
        loading = lifecycleScope.launch {
            try {
                app.photos.loadMore(restart)
                askedToSignIn = false
                views.loading.isVisible = false
                adapter.update()
                if (app.photos.photos.isEmpty()) showMessage(getString(R.string.no_photos))
                // The first page may not fill a large screen.
                views.list.post {
                    loading = null
                    loadIfNearEnd()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                logFailure("Photos", "Cannot load photos", e)
                // Once only: if signing in did not help, asking again would go round in circles.
                if (e is SignInRequiredException && !askedToSignIn) {
                    askedToSignIn = true
                    signIn.launch(Intent(this@PhotosActivity, SignInActivity::class.java).putExtra(SignInActivity.FOR_PHOTOS, true))
                }
                showMessage(getString(R.string.load_failed, e.message ?: e.toString()))
            }
        }
    }

    private fun showMessage(text: String) {
        views.loading.isVisible = false
        if (adapter.itemCount > 0) {
            android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()
            return
        }
        views.messageText.text = text
        views.message.isVisible = true
    }

    private inner class Grid : RecyclerView.Adapter<Cell>() {
        private var photos = emptyList<Photo>()

        @android.annotation.SuppressLint("NotifyDataSetChanged")
        fun update() {
            val old = photos
            photos = app.photos.photos
            val grew = photos.size >= old.size && photos.subList(0, old.size) == old
            if (grew) notifyItemRangeInserted(old.size, photos.size - old.size) else notifyDataSetChanged()
        }

        override fun getItemCount() = photos.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) =
            Cell(ItemPhotoBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(cell: Cell, position: Int) {
            val photo = photos[position]
            cell.job?.cancel()
            cell.views.duration.isVisible = photo.isVideo
            cell.views.duration.text = getString(R.string.video_mark, DateUtils.formatElapsedTime(photo.seconds.toLong()))
            val date = DateUtils.formatDateTime(this@PhotosActivity, photo.takenAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR)
            cell.views.image.contentDescription = getString(if (photo.isVideo) R.string.video_taken else R.string.photo_taken, date)
            cell.views.root.setOnClickListener {
                startActivity(Intent(this@PhotosActivity, PhotoActivity::class.java).putExtra(PhotoActivity.ID, photo.id))
            }
            val size = resources.displayMetrics.widthPixels / layout.spanCount
            val file = photo.thumbnail
            val ready = file?.let { app.photos.cached(it, photo, size) }
            cell.views.image.setImageBitmap(ready)
            if (file == null || ready != null) return
            cell.job = lifecycleScope.launch {
                try {
                    cell.views.image.setImageBitmap(app.photos.picture(file, photo, size))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The cell stays grey; the photo can still be opened.
                    ensureActive()
                    logFailure("Photos", "No thumbnail", e)
                }
            }
        }

        override fun onViewRecycled(cell: Cell) {
            cell.job?.cancel()
        }
    }

    private class Cell(val views: ItemPhotoBinding) : RecyclerView.ViewHolder(views.root) {
        var job: Job? = null
    }
}
